package main

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"net"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const (
	closeDenied = 4403
	closeNormal = 1000
	closeTooBig = 1009
	closeError  = 1011
)

// session serves one `open`: data connection → end-to-end handshake → forward to the configured target.
func (c *connector) session(ctx context.Context, l *link, sid, ch string, p pace, udpInfo *udpEndpoint, edges []string, warm *tlsWarmer, viaStream bool, activeEdge string, streamCapable bool, h3 *h3Pool) {
	short := sid[:8]
	start := time.Now()
	deadline := start.Add(c.timing.handshake)

	client, err := newRelayClient(l.url, l.token, c.env)
	if err != nil {
		c.log.printf("session %s: bad relay in config", short)
		return
	}
	client.h3 = h3
	client.warm = warm
	dialCtx, cancel := context.WithDeadline(ctx, deadline)
	// The session data connection is authorised by the sid alone (PROTOCOL §3), so no access code is sent.
	path := "/v1/host/" + c.id.hostID + "/session/" + sid
	var ws relayConn
	if viaStream || (client.h3Enabled() && streamCapable) {
		target := activeEdge
		if target == "" && len(edges) > 0 {
			target = edges[0]
		}
		h3Ctx, h3Cancel := context.WithTimeout(dialCtx, 3*time.Second)
		sc, h3Err := client.dialStream(ctx, h3Ctx, target, path, false)
		h3Cancel()
		if h3Err == nil {
			ws = sc
			err = nil
		} else {
			var re *relayError
			if errors.As(h3Err, &re) && re.Status != 405 && re.Status != 501 {
				err = h3Err
			} else {
				ws, _, err = client.dialWSAny(dialCtx, edges, path, false)
			}
		}
	} else {
		ws, _, err = client.dialWSAny(dialCtx, edges, path, false)
	}
	cancel()
	if warm != nil {
		logWarm(c.log, short, client.warmed)
	}
	if err != nil {
		c.log.printf("session %s: cannot open data connection: %v", short, err)
		return
	}
	defer ws.Close()

	var wmu sync.Mutex
	writeText := func(v any) error {
		raw, _ := json.Marshal(v)
		wmu.Lock()
		defer wmu.Unlock()
		_ = ws.SetWriteDeadline(time.Now().Add(15 * time.Second))
		return ws.WriteMessage(websocket.TextMessage, raw)
	}
	closeWith := func(code int, reason string) {
		_ = ws.WriteClose(code, reason, time.Now().Add(time.Second))
	}

	// 1. challenge
	nonceRaw := make([]byte, 32)
	if _, err := rand.Read(nonceRaw); err != nil {
		closeWith(closeError, "internal")
		return
	}
	nonce := b64u.EncodeToString(nonceRaw)
	p2pUdp := ch == "media-dgram" && l.p2pCapable() == "udp"
	p2pOnlyDgram := ch == "media-dgram" && udpInfo == nil && l.p2pCapable() != ""
	p2pDgram := p2pUdp || p2pOnlyDgram
	p2pQuic := ch == "p2p" && l.p2pCapable() != ""
	if ch == "p2p" && !p2pQuic {
		closeWith(closeError, "p2p_unsupported")
		return
	}
	var hostEphPriv *ecdh.PrivateKey
	var hostEphPubB64 string
	var hostQuicCert tls.Certificate
	var hostQuicCertB64 string
	challengeMsg := map[string]any{"t": "challenge", "v": 1, "nonce": nonce}
	if p2pDgram {
		if priv, err := ecdh.X25519().GenerateKey(rand.Reader); err == nil {
			hostEphPriv = priv
			hostEphPubB64 = b64u.EncodeToString(priv.PublicKey().Bytes())
			challengeMsg["hostPub"] = b64u.EncodeToString(c.id.pub())
			challengeMsg["ephPub"] = hostEphPubB64
			challengeMsg["hostSig"] = c.id.signP2pHost(c.id.hostID, sid, ch, nonce, hostEphPubB64)
		}
	} else if p2pQuic {
		priv, err := ecdh.X25519().GenerateKey(rand.Reader)
		if err != nil {
			closeWith(closeError, "internal")
			return
		}
		cert, certHash, err := generateEphemeralQuicCert()
		if err != nil {
			closeWith(closeError, "internal")
			return
		}
		hostEphPriv = priv
		hostEphPubB64 = b64u.EncodeToString(priv.PublicKey().Bytes())
		hostQuicCert = cert
		hostQuicCertB64 = b64u.EncodeToString(certHash[:])
		challengeMsg["hostPub"] = b64u.EncodeToString(c.id.pub())
		challengeMsg["ephPub"] = hostEphPubB64
		challengeMsg["hostCert"] = hostQuicCertB64
		challengeMsg["hostSig"] = c.id.signP2pHostWithCert(c.id.hostID, sid, ch, nonce, hostEphPubB64, hostQuicCertB64)
	}
	ws.SetReadLimit(maxTextFrame)
	if err := writeText(challengeMsg); err != nil {
		return
	}
	// The app answers as soon as the challenge arrives (one round trip and a signature). A session that
	// stays silent is cut early: until it ends it holds one of the relay's per-computer session slots.
	_ = ws.SetReadDeadline(time.Now().Add(c.timing.authWait))

	// 2. auth (relay answers pings itself, but tolerate a stray text "ping"; binary before ok is refused)
	var msg authMessage
	for {
		kind, data, err := ws.ReadMessage()
		if err != nil {
			c.log.printf("session %s: handshake did not complete", short)
			return
		}
		if kind == websocket.BinaryMessage {
			c.limiter.fail("")
			closeWith(closeDenied, "denied")
			return
		}
		if string(data) == "ping" || string(data) == "pong" {
			continue
		}
		if json.Unmarshal(data, &msg) != nil {
			c.limiter.fail("")
			_ = writeText(map[string]string{"t": "denied", "reason": reasonBadSignature})
			closeWith(closeDenied, "denied")
			return
		}
		break
	}

	// 3. verify against the allowlist as it is now (pair/unpair take effect on the next handshake)
	cfg, err := loadConfigCached(c.paths)
	if err != nil {
		closeWith(closeError, "internal")
		return
	}
	deviceID, devicePub, reason := verifyAuthKey(cfg, c.limiter, c.id.hostID, sid, ch, nonce, msg)
	if reason != "" {
		c.log.printf("session %s: device refused (%s)", short, reason)
		_ = writeText(map[string]string{"t": "denied", "reason": reason})
		closeWith(closeDenied, "denied")
		return
	}
	var p2pSessionKeys *p2pKeys
	var expectedClientCert [32]byte
	if p2pQuic {
		clientEphRaw, decEphErr := b64u.DecodeString(msg.EphPub)
		clientCertRaw, decCertErr := b64u.DecodeString(msg.ClientCert)
		var shared []byte
		var ecdhErr error
		if decEphErr == nil && len(clientEphRaw) == 32 &&
			decCertErr == nil && len(clientCertRaw) == 32 &&
			verifyP2pClientSigWithCerts(
				devicePub, c.id.hostID, sid, ch, nonce,
				hostEphPubB64, msg.EphPub, hostQuicCertB64, msg.ClientCert, msg.P2pSig,
			) {
			copy(expectedClientCert[:], clientCertRaw)
			var remotePub *ecdh.PublicKey
			remotePub, ecdhErr = ecdh.X25519().NewPublicKey(clientEphRaw)
			if ecdhErr == nil {
				shared, ecdhErr = hostEphPriv.ECDH(remotePub)
			}
		} else {
			ecdhErr = errors.New("invalid p2p quic client auth")
		}
		if ecdhErr != nil {
			c.limiter.fail(deviceID)
			c.log.printf("session %s: device refused (bad p2p quic signature)", short)
			_ = writeText(map[string]string{"t": "denied", "reason": reasonBadSignature})
			closeWith(closeDenied, "denied")
			return
		}
		derived, kerr := deriveP2pKeys(shared, c.id.hostID, sid, ch, nonce)
		if kerr != nil {
			c.limiter.fail(deviceID)
			_ = writeText(map[string]string{"t": "denied", "reason": reasonBadSignature})
			closeWith(closeDenied, "denied")
			return
		}
		p2pSessionKeys = derived
	} else if hostEphPriv != nil && (msg.EphPub != "" || msg.P2pSig != "") {
		clientEphRaw, decErr := b64u.DecodeString(msg.EphPub)
		var shared []byte
		var ecdhErr error
		if decErr == nil && len(clientEphRaw) == 32 &&
			verifyP2pClientSig(devicePub, c.id.hostID, sid, ch, nonce, hostEphPubB64, msg.EphPub, msg.P2pSig) {
			var remotePub *ecdh.PublicKey
			remotePub, ecdhErr = ecdh.X25519().NewPublicKey(clientEphRaw)
			if ecdhErr == nil {
				shared, ecdhErr = hostEphPriv.ECDH(remotePub)
			}
		} else {
			ecdhErr = errors.New("invalid p2p client auth")
		}
		if ecdhErr != nil {
			c.limiter.fail(deviceID)
			c.log.printf("session %s: device refused (bad p2p signature)", short)
			_ = writeText(map[string]string{"t": "denied", "reason": reasonBadSignature})
			closeWith(closeDenied, "denied")
			return
		}
		derived, kerr := deriveP2pKeys(shared, c.id.hostID, sid, ch, nonce)
		if kerr != nil {
			c.limiter.fail(deviceID)
			_ = writeText(map[string]string{"t": "denied", "reason": reasonBadSignature})
			closeWith(closeDenied, "denied")
			return
		}
		p2pSessionKeys = derived
	}
	if ch == "media-dgram" {
		c.sessionDatagram(ctx, client, ws, &wmu, closeWith, short, deviceID, start, p, udpInfo, p2pUdp, p2pSessionKeys)
		return
	}
	target, err := validateTarget(cfg.Target)
	if err != nil {
		closeWith(closeError, "internal")
		return
	}
	if ch == "p2p" {
		c.sessionP2pQuic(ctx, client, ws, &wmu, closeWith, short, deviceID, start, target, udpInfo, p2pSessionKeys, hostQuicCert, expectedClientCert)
		return
	}
	// 4. the only place a connection to the local machine is made, and only to the configured target.
	// Dialled while `ok` is on its way, so the phone does not wait for the two one after the other.
	type dialResult struct {
		conn net.Conn
		err  error
	}
	dialed := make(chan dialResult, 1)
	go func() {
		conn, err := net.DialTimeout("tcp", target, 5*time.Second)
		dialed <- dialResult{conn, err}
	}()
	if err := writeText(map[string]string{"t": "ok"}); err != nil {
		go func() {
			if r := <-dialed; r.conn != nil {
				_ = r.conn.Close()
			}
		}()
		return
	}
	dr := <-dialed
	if dr.err != nil {
		c.log.printf("session %s: cannot reach the local target", short)
		closeWith(closeError, "target_unavailable")
		return
	}
	local := dr.conn
	defer local.Close()
	if tc, ok := local.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	c.log.printf("session %s ch=%s device=%s up in %s", short, ch, deviceID[:6], time.Since(start).Round(time.Millisecond))

	up, down := c.forward(ctx, ws, local, &wmu, p, l.lowLatencyFraming())
	c.log.printf("session %s closed after %s: %d B to relay, %d B from relay", short, time.Since(start).Round(time.Second), up, down)
}

// forward copies in both directions until either side ends and returns the byte counts
// (toRelay, fromRelay).
func (c *connector) forward(ctx context.Context, ws relayConn, local net.Conn, wmu *sync.Mutex, p pace, lowLatency bool) (int64, int64) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	var toRelay, fromRelay int64
	var once sync.Once
	var closeCode = closeNormal
	var closeText = "eof"
	finish := func(code int, text string) {
		once.Do(func() {
			closeCode, closeText = code, text
			cancel()
			_ = local.Close()
			// Unblock the reader goroutine that is waiting on the WebSocket.
			_ = ws.SetReadDeadline(time.Now())
		})
	}
	var wg sync.WaitGroup

	// relay → local
	wg.Add(1)
	go func() {
		defer wg.Done()
		ws.SetReadLimit(maxBinaryFrame)
		for {
			_ = ws.SetReadDeadline(time.Now().Add(c.timing.readIdle))
			kind, data, err := ws.ReadMessage()
			if err != nil {
				if code, _, ok := asRelayClose(err); ok && code == 4413 {
					finish(closeTooBig, "frame_too_large")
					return
				}
				finish(closeNormal, "peer_closed")
				return
			}
			if kind == websocket.TextMessage {
				if len(data) > maxTextFrame {
					finish(closeTooBig, "frame_too_large")
					return
				}
				continue
			}
			n, err := local.Write(data)
			fromRelay += int64(n)
			if err != nil {
				finish(closeNormal, "peer_closed")
				return
			}
		}
	}()

	// keepalive: text ping every 30 s, nothing else
	wg.Add(1)
	go func() {
		defer wg.Done()
		t := time.NewTicker(c.timing.ping)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
				wmu.Lock()
				_ = ws.SetWriteDeadline(time.Now().Add(15 * time.Second))
				err := ws.WriteMessage(websocket.TextMessage, []byte("ping"))
				wmu.Unlock()
				if err != nil {
					finish(closeNormal, "peer_closed")
					return
				}
			}
		}
	}()

	// local → relay, paced and coalesced
	bkt := newBucket(p)
	buf := make([]byte, bkt.frameLimit())
	fr := newFramer()
	if lowLatency {
		fr = newLowLatencyFramer()
	}
	for ctx.Err() == nil {
		n, err := fr.read(local, buf)
		if n > 0 {
			if werr := bkt.take(ctx, n); werr != nil {
				break
			}
			wmu.Lock()
			_ = ws.SetWriteDeadline(time.Now().Add(60 * time.Second))
			werr := ws.WriteMessage(websocket.BinaryMessage, buf[:n])
			wmu.Unlock()
			if werr != nil {
				finish(closeNormal, "peer_closed")
				break
			}
			toRelay += int64(n)
		}
		if err != nil {
			if errors.Is(err, io.EOF) || !errors.Is(err, net.ErrClosed) {
				finish(closeNormal, "eof")
			}
			break
		}
	}
	finish(closeNormal, "eof")
	_ = ws.WriteClose(closeCode, closeText, time.Now().Add(time.Second))
	_ = ws.Close()
	wg.Wait()
	return toRelay, fromRelay
}

// logWarm records whether a session's data connection used the spare TLS connection, so the hit rate
// (and how long the edge keeps an idle connection) can be read from the log.
func logWarm(log *logger, short string, o warmOutcome) {
	switch o.kind {
	case "warm":
		log.printf("session %s: data connection reused the warm TLS connection (%s old)", short, o.age.Round(time.Second))
	case "stale":
		log.printf("session %s: the warm TLS connection had been closed by the edge (%s old); dialed a new one", short, o.age.Round(time.Second))
	default:
		log.printf("session %s: no warm TLS connection ready; dialed a new one", short)
	}
}
