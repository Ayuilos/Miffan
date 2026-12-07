package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"errors"
	"io"
	"math/big"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	"github.com/quic-go/quic-go"
)

const (
	p2pQuicALPN              = "miffan-p2p-v1"
	p2pQuicAcceptTimeout     = 15 * time.Second
	p2pQuicKeepAlive         = 10 * time.Second
	p2pQuicMaxIdle           = 35 * time.Second
	p2pQuicMaxIncomingStream = 64
	p2pQuicInitStreamWin     = 2 << 20
	p2pQuicMaxStreamWin      = 8 << 20
	p2pQuicInitConnWin       = 4 << 20
	p2pQuicMaxConnWin        = 16 << 20
	p2pQuicTargetDialTimeout = 5 * time.Second
)

// generateEphemeralQuicCert creates a short-lived self-signed ECDSA P-256 certificate for one
// `ch=p2p` QUIC tunnel and returns both the tls.Certificate and its raw DER SHA-256 fingerprint.
func generateEphemeralQuicCert() (tls.Certificate, [32]byte, error) {
	var zero [32]byte
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return tls.Certificate{}, zero, err
	}
	serialLimit := new(big.Int).Lsh(big.NewInt(1), 128)
	serial, err := rand.Int(rand.Reader, serialLimit)
	if err != nil {
		return tls.Certificate{}, zero, err
	}
	now := time.Now()
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject:      pkix.Name{CommonName: "miffan-p2p"},
		DNSNames:     []string{"miffan-p2p"},
		NotBefore:    now.Add(-5 * time.Minute),
		NotAfter:     now.Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		return tls.Certificate{}, zero, err
	}
	hash := sha256.Sum256(der)
	cert := tls.Certificate{
		Certificate: [][]byte{der},
		PrivateKey:  key,
	}
	return cert, hash, nil
}

func targetSSHPort(target string) int {
	_, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return 0
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return 0
	}
	return port
}

func isLoopbackHostname(host string) bool {
	h := strings.TrimSpace(strings.Trim(host, "[]"))
	if strings.EqualFold(h, "localhost") {
		return true
	}
	addr, err := netip.ParseAddr(h)
	return err == nil && addr.Unmap().IsLoopback()
}

func (c *connector) sessionP2pQuic(
	ctx context.Context,
	client *relayClient,
	ws relayConn,
	wmu *sync.Mutex,
	closeWith func(int, string),
	short, deviceID string,
	start time.Time,
	target string,
	udpInfo *udpEndpoint,
	p2pKeys *p2pKeys,
	hostCert tls.Certificate,
	expectedClientCert [32]byte,
) {
	if p2pKeys == nil {
		closeWith(closeError, "internal")
		return
	}
	select {
	case c.p2pTunnels <- struct{}{}:
	default:
		c.log.printf("session %s: too many active P2P QUIC tunnels", short)
		closeWith(closeError, "busy")
		return
	}
	handedOff := false
	defer func() {
		if !handedOff {
			<-c.p2pTunnels
		}
	}()

	udpConn, err := openRelayUDPSocket()
	if err != nil {
		c.log.printf("session %s: cannot open P2P QUIC UDP socket: %v", short, err)
		closeWith(closeError, "internal")
		return
	}
	defer func() {
		if !handedOff {
			_ = udpConn.Close()
		}
	}()
	tuneUDPSocket(udpConn)

	allowLoopback := isLoopbackHostname(client.hostname())
	var relayAddrPort netip.AddrPort
	var srflxList []netip.AddrPort

	// On Bun relays (`capabilities.p2p == "udp"`), observe our external reflexive addresses across
	// both IPv6 and IPv4 via 0xFD/0xFC BEFORE handing udpConn to quic.Transport, so IPv4-only
	// phones still receive a valid IPv4 srflx candidate when the relay is dual-stack.
	if udpInfo != nil && udpInfo.Port > 0 && udpInfo.Port <= 65535 && udpInfo.Token != "" {
		if tokenRaw, err := b64u.DecodeString(udpInfo.Token); err == nil && len(tokenRaw) == dgramTokenSize {
			var hostToken [dgramTokenSize]byte
			copy(hostToken[:], tokenRaw)
			host := strings.TrimSpace(udpInfo.Host)
			if host == "" {
				host = client.hostname()
			}
			probeTargets := resolveRelayUDPTargets(ctx, host, udpInfo.Port)
			probeTimeout := dgramProbeTimeout
			if c.timing.handshake > 0 && c.timing.handshake < probeTimeout {
				probeTimeout = c.timing.handshake
			}
			perFamilyTimeout := probeTimeout
			if len(probeTargets) > 1 && perFamilyTimeout > 1500*time.Millisecond {
				perFamilyTimeout = 1500 * time.Millisecond
			}
			for _, targetAP := range probeTargets {
				if !relayAddrPort.IsValid() {
					relayAddrPort = targetAP
				}
				if targetAP.Addr().IsLoopback() {
					allowLoopback = true
				}
				if observed, perr := probeRelayUDP(ctx, udpConn, targetAP, hostToken, perFamilyTimeout, true); perr == nil && observed != nil {
					relayAddrPort = targetAP
					dup := false
					for _, existing := range srflxList {
						if existing == *observed {
							dup = true
							break
						}
					}
					if !dup {
						srflxList = append(srflxList, *observed)
					}
				} else if perr != nil {
					c.log.printf("session %s: ch=p2p reflexive UDP probe (%s) skipped/failed: %v", short, targetAP, perr)
				}
			}
		}
	}

	tr := &quic.Transport{Conn: udpConn}
	defer func() {
		if !handedOff {
			_ = tr.Close()
		}
	}()

	tlsCfg := &tls.Config{
		MinVersion:   tls.VersionTLS13,
		NextProtos:   []string{p2pQuicALPN},
		Certificates: []tls.Certificate{hostCert},
		ClientAuth:   tls.RequireAnyClientCert,
		VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				return errors.New("missing client certificate")
			}
			got := sha256.Sum256(rawCerts[0])
			if subtle.ConstantTimeCompare(got[:], expectedClientCert[:]) != 1 {
				return errors.New("client certificate fingerprint mismatch")
			}
			return nil
		},
	}
	quicCfg := &quic.Config{
		KeepAlivePeriod:                p2pQuicKeepAlive,
		MaxIdleTimeout:                 p2pQuicMaxIdle,
		MaxIncomingStreams:             p2pQuicMaxIncomingStream,
		InitialStreamReceiveWindow:     p2pQuicInitStreamWin,
		MaxStreamReceiveWindow:         p2pQuicMaxStreamWin,
		InitialConnectionReceiveWindow: p2pQuicInitConnWin,
		MaxConnectionReceiveWindow:     p2pQuicMaxConnWin,
	}

	ln, err := tr.Listen(tlsCfg, quicCfg)
	if err != nil {
		c.log.printf("session %s: cannot start P2P QUIC listener: %v", short, err)
		closeWith(closeError, "internal")
		return
	}

	writeText := func(v any) error {
		raw, _ := json.Marshal(v)
		wmu.Lock()
		defer wmu.Unlock()
		_ = ws.SetWriteDeadline(time.Now().Add(15 * time.Second))
		return ws.WriteMessage(websocket.TextMessage, raw)
	}
	if err := writeText(map[string]string{"t": "ok"}); err != nil {
		_ = ln.Close()
		return
	}

	localPort := 0
	if laddr, ok := udpConn.LocalAddr().(*net.UDPAddr); ok {
		localPort = laddr.Port
	}
	sshPort := targetSSHPort(target)
	var firstSrflx *netip.AddrPort
	if len(srflxList) > 0 {
		firstSrflx = &srflxList[0]
	}
	cands := gatherLocalCandidates(localPort, firstSrflx, allowLoopback)
	if len(srflxList) > 1 {
		seen := make(map[string]struct{}, len(cands))
		for _, cand := range cands {
			seen[cand.IP+":"+strconv.Itoa(cand.Port)] = struct{}{}
		}
		for _, extra := range srflxList[1:] {
			if len(cands) >= p2pMaxCandidates {
				break
			}
			if !isAllowedCandidateAddr(extra.Addr(), allowLoopback) {
				continue
			}
			key := extra.Addr().String() + ":" + strconv.Itoa(int(extra.Port()))
			if _, ok := seen[key]; ok {
				continue
			}
			seen[key] = struct{}{}
			cands = append(cands, p2pCandidate{IP: extra.Addr().String(), Port: int(extra.Port()), Kind: "srflx"})
		}
	}
	sigMsg := p2pSignalMsg{
		T:       "p2p",
		Cands:   cands,
		SSHPort: sshPort,
		Mac:     p2pKeys.signCandidatesWithSSH("h", cands, sshPort),
	}
	if err := writeText(sigMsg); err != nil {
		_ = ln.Close()
		return
	}

	puncher := newP2pManager(p2pKeys, nil, relayAddrPort, allowLoopback, c.log, short)
	puncher.writeFn = func(pkt []byte, dst netip.AddrPort) error {
		_, err := tr.WriteTo(pkt, net.UDPAddrFromAddrPort(dst))
		return err
	}

	setupCtx, setupCancel := context.WithTimeout(ctx, p2pQuicAcceptTimeout)
	var setupWg sync.WaitGroup

	// 1. Punch burst & keepalive driver.
	setupWg.Add(1)
	go func() {
		defer setupWg.Done()
		puncher.run(setupCtx)
	}()

	// 2. Non-QUIC packet demux (RFC 9443): receives 0x10 'M' 'F' 'P' punch packets while QUIC listens.
	setupWg.Add(1)
	go func() {
		defer setupWg.Done()
		var buf [dgramMaxPacket]byte
		for {
			n, addr, err := tr.ReadNonQUICPacket(setupCtx, buf[:])
			if err != nil {
				return
			}
			ua, ok := addr.(*net.UDPAddr)
			if !ok {
				continue
			}
			ap := ua.AddrPort()
			ap = netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port())
			puncher.handlePunchPacket(buf[:n], ap)
		}
	}()

	// 3. Relay signaling reader for client `{"t":"p2p",...}` candidate messages.
	setupWg.Add(1)
	go func() {
		defer setupWg.Done()
		ws.SetReadLimit(maxTextFrame)
		for setupCtx.Err() == nil {
			_ = ws.SetReadDeadline(time.Now().Add(p2pQuicAcceptTimeout))
			kind, data, err := ws.ReadMessage()
			if err != nil {
				return
			}
			if kind != websocket.TextMessage {
				return
			}
			if string(data) == "ping" || string(data) == "pong" {
				continue
			}
			puncher.tryHandleSignal(data)
		}
	}()

	qconn, err := ln.Accept(setupCtx)
	setupCancel()
	_ = ln.Close()
	_ = ws.SetReadDeadline(time.Now())
	setupWg.Wait()

	if err != nil {
		c.log.printf("session %s: P2P QUIC handshake did not complete (%v)", short, err)
		closeWith(closeNormal, "p2p_timeout")
		return
	}

	c.log.printf("session %s: P2P QUIC tunnel established device=%s peer=%s in %s",
		short, deviceID[:6], qconn.RemoteAddr().String(), time.Since(start).Round(time.Millisecond))

	// Hand off ownership of udpConn, tr, qconn, and c.p2pTunnels slot to a long-lived worker
	// so `session()` returns immediately and closes the short-lived `ch=p2p` relay WebSocket.
	handedOff = true
	closeWith(closeNormal, "p2p_upgraded")
	c.wg.Add(1)
	go func() {
		defer c.wg.Done()
		c.serveP2pQuicTunnel(ctx, udpConn, tr, qconn, target, short, start)
	}()
}

func (c *connector) serveP2pQuicTunnel(
	ctx context.Context,
	udpConn *net.UDPConn,
	tr *quic.Transport,
	qconn *quic.Conn,
	target string,
	short string,
	started time.Time,
) {
	defer func() { <-c.p2pTunnels }()
	defer udpConn.Close()
	defer tr.Close()
	defer qconn.CloseWithError(0, "closed")

	tunnelCtx, cancel := context.WithCancel(ctx)
	defer cancel()

	var streamWg sync.WaitGroup
	var streamCount int
	for {
		stream, err := qconn.AcceptStream(tunnelCtx)
		if err != nil {
			break
		}
		streamCount++
		streamWg.Add(1)
		go func(st *quic.Stream) {
			defer streamWg.Done()
			bridgeQuicStreamToTarget(tunnelCtx, st, target, c.log, short)
		}(stream)
	}
	cancel()
	streamWg.Wait()
	c.log.printf("session %s: P2P QUIC tunnel closed after %s (streams=%d)",
		short, time.Since(started).Round(time.Second), streamCount)
}

func bridgeQuicStreamToTarget(ctx context.Context, stream *quic.Stream, target string, log *logger, short string) {
	started := time.Now()
	defer func() {
		stream.CancelRead(0)
		_ = stream.Close()
	}()
	dialer := net.Dialer{Timeout: p2pQuicTargetDialTimeout}
	local, err := dialer.DialContext(ctx, "tcp", target)
	if err != nil {
		stream.CancelWrite(1)
		return
	}
	defer local.Close()
	if tc, ok := local.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}

	done := make(chan struct{})
	defer close(done)
	go func() {
		select {
		case <-ctx.Done():
			_ = local.Close()
			stream.CancelRead(0)
			stream.CancelWrite(0)
		case <-done:
		}
	}()

	var fromPeer int64
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		buf := make([]byte, 256*1024)
		fromPeer, _ = io.CopyBuffer(local, stream, buf)
		if tc, ok := local.(*net.TCPConn); ok {
			_ = tc.CloseWrite()
		}
	}()

	outBuf := make([]byte, 256*1024)
	toPeer, outErr := io.CopyBuffer(stream, local, outBuf)
	if outErr != nil {
		stream.CancelRead(0)
		_ = local.Close()
	} else {
		_ = stream.Close()
		drainTimer := time.AfterFunc(5*time.Second, func() {
			stream.CancelRead(0)
			_ = local.Close()
		})
		defer drainTimer.Stop()
	}
	wg.Wait()

	if log != nil && (toPeer >= 1<<20 || fromPeer >= 1<<20) {
		dur := time.Since(started)
		sec := dur.Seconds()
		if sec <= 0 {
			sec = 0.001
		}
		mbps := float64(toPeer+fromPeer) / (1024.0 * 1024.0) / sec
		log.printf("session %s: P2P QUIC stream done: %d B to peer, %d B from peer in %s (%.2f MB/s)",
			short, toPeer, fromPeer, dur.Round(time.Millisecond), mbps)
	}
}
