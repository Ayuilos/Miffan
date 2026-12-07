package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
)

const (
	dgramHeaderSize    = 17
	dgramMaxPacket     = 2048
	dgramMaxPayload    = dgramMaxPacket - dgramHeaderSize
	dgramTokenSize     = 16
	dgramReflexReqSize = 48

	dgramFlowVideo        byte = 0x01
	dgramFlowCtrl         byte = 0x02
	dgramFlowAudio        byte = 0x03
	dgramFlowP2pClose     byte = 0xFA
	dgramFlowP2pKeepalive byte = 0xFB
	dgramFlowReflexAck    byte = 0xFC
	dgramFlowReflexReq    byte = 0xFD
	dgramFlowAck          byte = 0xFE
	dgramFlowProbe        byte = 0xFF

	dgramKeepaliveInterval  = 15 * time.Second
	dgramProbeTimeout       = 2500 * time.Millisecond
	dgramProbeRetry         = 250 * time.Millisecond
	dgramSocketBufBytes     = 4 << 20
	p2pOnlyDirectTimeout    = 12 * time.Second
	p2pOnlyKeepalive        = 3 * time.Second
	p2pOnlyInitPunchTimeout = 12 * time.Second
	p2pOnlyWsCloseGrace     = 4500 * time.Millisecond
)

type udpEndpoint struct {
	Port  int    `json:"port"`
	Host  string `json:"host"`
	Token string `json:"token"`
}

type dgramFlowSocket struct {
	flow   byte
	target *net.UDPAddr
	// targetAddrPort is target as a value, so a packet is sent to it, and its source compared with
	// it, without allocating an address.
	targetAddrPort netip.AddrPort
	sock           *net.UDPConn
}

var defaultSunshineUDPTargets = map[byte]string{
	dgramFlowVideo: "127.0.0.1:47998",
	dgramFlowCtrl:  "127.0.0.1:47999",
	dgramFlowAudio: "127.0.0.1:48000",
}

func tuneUDPSocket(conn *net.UDPConn) {
	if conn == nil {
		return
	}
	disableUDPConnReset(conn)
	_ = conn.SetReadBuffer(dgramSocketBufBytes)
	_ = conn.SetWriteBuffer(dgramSocketBufBytes)
}

func resolveSunshineFlowTargets(overrides map[byte]string) (map[byte]*net.UDPAddr, error) {
	out := make(map[byte]*net.UDPAddr, 3)
	for _, flow := range []byte{dgramFlowVideo, dgramFlowCtrl, dgramFlowAudio} {
		raw := defaultSunshineUDPTargets[flow]
		if overrides != nil {
			if custom, ok := overrides[flow]; ok && custom != "" {
				raw = custom
			}
		}
		addr, err := net.ResolveUDPAddr("udp4", raw)
		if err != nil {
			return nil, err
		}
		if addr.IP == nil || !addr.IP.IsLoopback() {
			return nil, errors.New("UDP flow target must be loopback")
		}
		out[flow] = addr
	}
	return out, nil
}

func openFlowSockets(targets map[byte]*net.UDPAddr) (map[byte]*dgramFlowSocket, error) {
	flows := make(map[byte]*dgramFlowSocket, len(targets))
	cleanup := func() {
		for _, f := range flows {
			_ = f.sock.Close()
		}
	}
	for flow, target := range targets {
		sock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
		if err != nil {
			cleanup()
			return nil, err
		}
		tuneUDPSocket(sock)
		flows[flow] = &dgramFlowSocket{
			flow:           flow,
			target:         target,
			targetAddrPort: target.AddrPort(),
			sock:           sock,
		}
	}
	return flows, nil
}

func openRelayUDPSocket() (*net.UDPConn, error) {
	conn, err := net.ListenUDP("udp", &net.UDPAddr{Port: 0})
	if err != nil {
		conn, err = net.ListenUDP("udp4", &net.UDPAddr{Port: 0})
	}
	return conn, err
}

func parseReflexAck(buf []byte, token [dgramTokenSize]byte, nonce [8]byte) (netip.AddrPort, bool) {
	if len(buf) != 32 && len(buf) != 44 {
		return netip.AddrPort{}, false
	}
	if !bytes.Equal(buf[:dgramTokenSize], token[:]) || buf[dgramTokenSize] != dgramFlowReflexAck {
		return netip.AddrPort{}, false
	}
	if !bytes.Equal(buf[dgramHeaderSize:25], nonce[:]) {
		return netip.AddrPort{}, false
	}
	family := buf[25]
	port := binary.BigEndian.Uint16(buf[26:28])
	if port == 0 {
		return netip.AddrPort{}, false
	}
	switch family {
	case 4:
		if len(buf) != 32 {
			return netip.AddrPort{}, false
		}
		var ip [4]byte
		copy(ip[:], buf[28:32])
		return netip.AddrPortFrom(netip.AddrFrom4(ip), port), true
	case 6:
		if len(buf) != 44 {
			return netip.AddrPort{}, false
		}
		var ip [16]byte
		copy(ip[:], buf[28:44])
		return netip.AddrPortFrom(netip.AddrFrom16(ip).Unmap(), port), true
	default:
		return netip.AddrPort{}, false
	}
}

// probeRelayUDP verifies reachability to the relay's UDP port using either 0xFD/0xFC (when wantReflex
// is true, returning the observed external AddrPort in 1 RTT) or 0xFF/0xFE (legacy relays), binding
// this connector's UDP address/port on the relay before streaming starts.
func probeRelayUDP(
	ctx context.Context,
	relayConn *net.UDPConn,
	relayAddr netip.AddrPort,
	token [dgramTokenSize]byte,
	timeout time.Duration,
	wantReflex bool,
) (*netip.AddrPort, error) {
	var nonce [8]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return nil, err
	}
	var req []byte
	if wantReflex {
		req = make([]byte, dgramReflexReqSize)
		copy(req[:dgramTokenSize], token[:])
		req[dgramTokenSize] = dgramFlowReflexReq
		copy(req[dgramHeaderSize:25], nonce[:])
	} else {
		req = make([]byte, dgramHeaderSize+len(nonce))
		copy(req[:dgramTokenSize], token[:])
		req[dgramTokenSize] = dgramFlowProbe
		copy(req[dgramHeaderSize:], nonce[:])
	}

	var buf [dgramMaxPacket]byte
	deadline := time.Now().Add(timeout)
	defer func() { _ = relayConn.SetReadDeadline(time.Time{}) }()

	for {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if _, err := relayConn.WriteToUDPAddrPort(req, relayAddr); err != nil && !isTransientUDPReadErr(err) {
			return nil, err
		}
		waitUntil := time.Now().Add(dgramProbeRetry)
		if waitUntil.After(deadline) {
			waitUntil = deadline
		}
		for time.Now().Before(waitUntil) {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			_ = relayConn.SetReadDeadline(waitUntil)
			n, src, err := relayConn.ReadFromUDPAddrPort(buf[:])
			if err != nil {
				var ne net.Error
				if errors.As(err, &ne) && ne.Timeout() {
					break
				}
				if isTransientUDPReadErr(err) {
					if sleepCtx(ctx, 25*time.Millisecond) != nil {
						return nil, ctx.Err()
					}
					break
				}
				return nil, err
			}
			src = netip.AddrPortFrom(src.Addr().Unmap(), src.Port())
			if src != relayAddr {
				continue
			}
			if wantReflex {
				if reflex, ok := parseReflexAck(buf[:n], token, nonce); ok {
					return &reflex, nil
				}
				continue
			}
			if n == len(req) &&
				bytes.Equal(buf[:dgramTokenSize], token[:]) &&
				buf[dgramTokenSize] == dgramFlowAck &&
				bytes.Equal(buf[dgramHeaderSize:n], nonce[:]) {
				return nil, nil
			}
		}
		if !time.Now().Before(deadline) {
			return nil, errors.New("UDP probe timed out")
		}
	}
}

func (c *connector) sessionDatagram(
	ctx context.Context,
	client *relayClient,
	ws relayConn,
	wmu *sync.Mutex,
	closeWith func(int, string),
	short, deviceID string,
	start time.Time,
	p pace,
	udpInfo *udpEndpoint,
	p2pUdp bool,
	p2pSessionKeys *p2pKeys,
) {
	p2pOnly := udpInfo == nil
	var hostToken [dgramTokenSize]byte
	if p2pOnly {
		if p2pSessionKeys == nil {
			closeWith(closeError, "p2p_unsupported")
			return
		}
		select {
		case c.p2pDgrams <- struct{}{}:
			defer func() { <-c.p2pDgrams }()
		default:
			c.log.printf("session %s: too many P2P datagram sessions (%d), refusing", short, cap(c.p2pDgrams))
			closeWith(closeError, "busy")
			return
		}
	} else {
		if udpInfo.Port <= 0 || udpInfo.Port > 65535 {
			closeWith(closeError, "internal")
			return
		}
		tokenRaw, err := b64u.DecodeString(udpInfo.Token)
		if err != nil || len(tokenRaw) != dgramTokenSize {
			closeWith(closeError, "internal")
			return
		}
		copy(hostToken[:], tokenRaw)
	}

	targets, err := resolveSunshineFlowTargets(c.env.sunshineUDPTargets)
	if err != nil {
		closeWith(closeError, "internal")
		return
	}
	flows, err := openFlowSockets(targets)
	if err != nil {
		c.log.printf("session %s: cannot open local UDP sockets: %v", short, err)
		closeWith(closeError, "internal")
		return
	}
	defer func() {
		for _, f := range flows {
			_ = f.sock.Close()
		}
	}()

	relayConn, err := openRelayUDPSocket()
	if err != nil {
		c.log.printf("session %s: cannot open relay UDP socket: %v", short, err)
		closeWith(closeError, "internal")
		return
	}
	defer relayConn.Close()
	tuneUDPSocket(relayConn)

	var relayAddrPort netip.AddrPort
	var srflx *netip.AddrPort
	if !p2pOnly {
		host := strings.TrimSpace(udpInfo.Host)
		if host == "" {
			host = client.hostname()
		}
		probeTargets := resolveRelayUDPTargets(ctx, host, udpInfo.Port)
		if len(probeTargets) == 0 {
			c.log.printf("session %s: cannot resolve relay UDP address %s:%d", short, host, udpInfo.Port)
			closeWith(closeError, "internal")
			return
		}

		probeTimeout := dgramProbeTimeout
		if c.timing.handshake > 0 && c.timing.handshake < probeTimeout {
			probeTimeout = c.timing.handshake
		}
		perFamilyTimeout := probeTimeout
		if len(probeTargets) > 1 && perFamilyTimeout > 1500*time.Millisecond {
			perFamilyTimeout = 1500 * time.Millisecond
		}
		wantReflex := p2pUdp && p2pSessionKeys != nil
		var probeErr error
		for _, targetAP := range probeTargets {
			obs, perr := probeRelayUDP(ctx, relayConn, targetAP, hostToken, perFamilyTimeout, wantReflex)
			if perr == nil {
				relayAddrPort = targetAP
				srflx = obs
				probeErr = nil
				break
			}
			probeErr = perr
		}
		if probeErr != nil || !relayAddrPort.IsValid() {
			c.log.printf("session %s: relay UDP unreachable (%s:%d): %v", short, host, udpInfo.Port, probeErr)
			closeWith(closeError, "udp_unreachable")
			return
		}
	}

	okMsg, _ := jsonMarshalOk()
	wmu.Lock()
	_ = ws.SetWriteDeadline(time.Now().Add(15 * time.Second))
	err = ws.WriteMessage(websocket.TextMessage, okMsg)
	wmu.Unlock()
	if err != nil {
		return
	}

	var p2pMgr *p2pManager
	if p2pSessionKeys != nil {
		allowLoopback := relayAddrPort.Addr().IsLoopback()
		if p2pOnly {
			allowLoopback = isLoopbackHostname(client.hostname())
		}
		p2pMgr = newP2pManager(p2pSessionKeys, relayConn, relayAddrPort, allowLoopback, c.log, short)
		if p2pOnly {
			p2pMgr.p2pOnly = true
			p2pMgr.directTimeout = p2pOnlyDirectTimeout
			p2pMgr.keepalive = p2pOnlyKeepalive
		}
		localPort := 0
		if la, ok := relayConn.LocalAddr().(*net.UDPAddr); ok {
			localPort = la.Port
		}
		cands := gatherLocalCandidates(localPort, srflx, allowLoopback)
		sigMsg := p2pSignalMsg{
			T:     "p2p",
			Cands: cands,
			Mac:   p2pSessionKeys.signCandidates("h", cands),
		}
		if raw, merr := json.Marshal(sigMsg); merr == nil {
			wmu.Lock()
			_ = ws.SetWriteDeadline(time.Now().Add(15 * time.Second))
			_ = ws.WriteMessage(websocket.TextMessage, raw)
			wmu.Unlock()
		}
	}

	c.log.printf("session %s ch=media-dgram p2pOnly=%v device=%s up in %s", short, p2pOnly, deviceID[:6], time.Since(start).Round(time.Millisecond))
	up, down := c.forwardDatagram(ctx, ws, wmu, relayConn, relayAddrPort, hostToken, flows, p, p2pMgr)
	c.log.printf("session %s closed after %s: %d B to peer, %d B from peer", short, time.Since(start).Round(time.Second), up, down)
}

func jsonMarshalOk() ([]byte, error) {
	return []byte(`{"t":"ok"}`), nil
}

func (c *connector) forwardDatagram(
	ctx context.Context,
	ws relayConn,
	wmu *sync.Mutex,
	relayConn *net.UDPConn,
	relayAddrPort netip.AddrPort,
	hostToken [dgramTokenSize]byte,
	flows map[byte]*dgramFlowSocket,
	p pace,
	p2pMgr *p2pManager,
) (int64, int64) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()

	p2pOnly := !relayAddrPort.IsValid()

	var toRelay, fromRelay atomic.Int64
	var once sync.Once
	var wsCloseOnce sync.Once
	wsClosed := make(chan struct{})
	closeWS := func(code int, text string) {
		wsCloseOnce.Do(func() {
			close(wsClosed)
			wmu.Lock()
			_ = ws.WriteClose(code, text, time.Now().Add(time.Second))
			wmu.Unlock()
			_ = ws.Close()
		})
	}
	var closeCode = closeNormal
	var closeText = "eof"
	finish := func(code int, text string) {
		once.Do(func() {
			closeCode, closeText = code, text
			cancel()
			_ = relayConn.Close()
			for _, f := range flows {
				_ = f.sock.Close()
			}
			_ = ws.SetReadDeadline(time.Now())
		})
	}

	var wg sync.WaitGroup

	// The three flows by their byte, for a lookup without hashing.
	var flowByID [4]*dgramFlowSocket
	for id, f := range flows {
		if int(id) < len(flowByID) {
			flowByID[id] = f
		}
	}

	if p2pOnly && p2pMgr != nil {
		p2pMgr.onDirectActive = func() {
			wg.Add(1)
			go func() {
				defer wg.Done()
				deadline := time.NewTimer(200 * time.Millisecond)
				defer deadline.Stop()
				tick := time.NewTicker(20 * time.Millisecond)
				defer tick.Stop()
				for !p2pMgr.repliedToClientPing.Load() {
					select {
					case <-ctx.Done():
						return
					case <-deadline.C:
						closeWS(closeNormal, "p2p_active")
						return
					case <-tick.C:
					}
				}
				closeWS(closeNormal, "p2p_active")
			}()
		}
		p2pMgr.onDirectLost = func() { finish(closeNormal, "p2p_lost") }
		wg.Add(1)
		go func() {
			defer wg.Done()
			timer := time.NewTimer(p2pOnlyInitPunchTimeout)
			defer timer.Stop()
			select {
			case <-ctx.Done():
			case <-timer.C:
				if !p2pMgr.everActive.Load() {
					finish(closeNormal, "p2p_timeout")
				}
			}
		}()
	}

	if p2pMgr != nil {
		wg.Add(1)
		go func() {
			defer wg.Done()
			p2pMgr.run(ctx)
		}()
	}

	// Unblock blocking socket reads if the parent context is cancelled.
	wg.Add(1)
	go func() {
		defer wg.Done()
		<-ctx.Done()
		finish(closeNormal, "eof")
	}()

	// Control stream reader: handles pong, signed P2P candidate signals, and closure notifications.
	wg.Add(1)
	go func() {
		defer wg.Done()
		ws.SetReadLimit(maxTextFrame)
		for {
			_ = ws.SetReadDeadline(time.Now().Add(c.timing.readIdle))
			kind, data, err := ws.ReadMessage()
			if err != nil {
				if p2pOnly && p2pMgr != nil {
					if p2pMgr.everActive.Load() {
						return
					}
					if p2pMgr.hasRemoteCands.Load() {
						grace := time.NewTimer(p2pOnlyWsCloseGrace)
						select {
						case <-ctx.Done():
							grace.Stop()
							return
						case <-grace.C:
							if !p2pMgr.everActive.Load() {
								finish(closeNormal, "peer_closed")
							}
							return
						}
					}
				}
				finish(closeNormal, "peer_closed")
				return
			}
			if kind == websocket.TextMessage {
				if string(data) == "pong" {
					continue
				}
				if p2pMgr != nil && p2pMgr.tryHandleSignal(data) {
					continue
				}
				var envelope struct {
					T string `json:"t"`
				}
				if json.Unmarshal(data, &envelope) == nil && envelope.T != "" {
					continue // PROTOCOL §10: ignore unknown message types
				}
			}
			finish(closeNormal, "peer_closed")
			return
		}
	}()

	// Control stream ping keepalive (PROTOCOL §5.4).
	wg.Add(1)
	go func() {
		defer wg.Done()
		t := time.NewTicker(c.timing.ping)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-wsClosed:
				return
			case <-t.C:
				wmu.Lock()
				_ = ws.SetWriteDeadline(time.Now().Add(15 * time.Second))
				err := ws.WriteMessage(websocket.TextMessage, []byte("ping"))
				wmu.Unlock()
				if err != nil {
					if p2pOnly && p2pMgr != nil && (p2pMgr.everActive.Load() || p2pMgr.hasRemoteCands.Load()) {
						return
					}
					finish(closeNormal, "peer_closed")
					return
				}
			}
		}
	}()

	// UDP NAT keepalive (PROTOCOL §5.5 & §5.6): empty 0xFF every 15s, plus 0xFB while P2P direct is active.
	if !p2pOnly {
		wg.Add(1)
		go func() {
			defer wg.Done()
			var ka [dgramHeaderSize]byte
			copy(ka[:dgramTokenSize], hostToken[:])
			ka[dgramTokenSize] = dgramFlowProbe
			var p2pKa [dgramHeaderSize]byte
			copy(p2pKa[:dgramTokenSize], hostToken[:])
			p2pKa[dgramTokenSize] = dgramFlowP2pKeepalive
			t := time.NewTicker(dgramKeepaliveInterval)
			defer t.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-t.C:
					if _, err := relayConn.WriteToUDPAddrPort(ka[:], relayAddrPort); err != nil && errors.Is(err, net.ErrClosed) {
						return
					}
					if p2pMgr != nil && p2pMgr.hasRecentDirectActivity(30*time.Second) {
						if _, err := relayConn.WriteToUDPAddrPort(p2pKa[:], relayAddrPort); err != nil && errors.Is(err, net.ErrClosed) {
							return
						}
					}
				}
			}
		}()
	}

	// remote UDP (relay OR P2P direct) -> local Sunshine UDP ports.
	wg.Add(1)
	go func() {
		defer wg.Done()
		buf := make([]byte, dgramMaxPacket)
		for ctx.Err() == nil {
			n, src, err := relayConn.ReadFromUDPAddrPort(buf)
			if err != nil {
				if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
					return
				}
				if isTransientUDPReadErr(err) {
					if sleepCtx(ctx, 10*time.Millisecond) != nil {
						return
					}
					continue
				}
				finish(closeNormal, "peer_closed")
				return
			}
			src = netip.AddrPortFrom(src.Addr().Unmap().WithZone(""), src.Port())
			if p2pMgr != nil && n == p2pPunchSize && bytes.Equal(buf[:4], p2pPunchMagic[:]) {
				p2pMgr.handlePunchPacket(buf[:n], src)
				continue
			}
			if n < dgramHeaderSize {
				continue
			}
			tok := *(*[dgramTokenSize]byte)(buf[:dgramTokenSize])
			isDirect := p2pMgr != nil && tok == p2pMgr.keys.c2hToken
			if p2pOnly {
				if !isDirect {
					continue
				}
				if buf[dgramTokenSize] == dgramFlowP2pClose && n == dgramHeaderSize {
					finish(closeNormal, "peer_closed")
					return
				}
			} else if !isDirect && tok != hostToken {
				continue
			}
			flow := buf[dgramTokenSize]
			if int(flow) >= len(flowByID) {
				continue
			}
			f := flowByID[flow]
			if f == nil {
				continue
			}
			payload := buf[dgramHeaderSize:n]
			if len(payload) == 0 {
				continue
			}
			if isDirect {
				p2pMgr.markDirectMediaRecv(src)
			}
			if _, err := f.sock.WriteToUDPAddrPort(payload, f.targetAddrPort); err == nil {
				fromRelay.Add(int64(len(payload)))
			}
		}
	}()

	// local Sunshine UDP -> remote UDP (P2P direct bypasses relay bucket; relay applies video bucket).
	bkt := newBucket(p)
	for _, f := range flows {
		f := f
		wg.Add(1)
		go func() {
			defer wg.Done()
			pkt := make([]byte, dgramMaxPacket+1)
			pkt[dgramTokenSize] = f.flow
			for ctx.Err() == nil {
				n, src, err := f.sock.ReadFromUDPAddrPort(pkt[dgramHeaderSize:])
				if err != nil {
					if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
						return
					}
					if isTransientUDPReadErr(err) {
						if sleepCtx(ctx, 10*time.Millisecond) != nil {
							return
						}
						continue
					}
					var ne net.Error
					if errors.As(err, &ne) && ne.Timeout() {
						continue
					}
					continue
				}
				if n <= 0 || n > dgramMaxPayload {
					continue
				}
				if !src.IsValid() || !src.Addr().Unmap().IsLoopback() || src.Port() != f.targetAddrPort.Port() {
					continue
				}
				total := dgramHeaderSize + n
				if p2pMgr != nil {
					if peer, ok := p2pMgr.activePeer(); ok {
						copy(pkt[:dgramTokenSize], p2pMgr.keys.h2cToken[:])
						if _, err := relayConn.WriteToUDPAddrPort(pkt[:total], peer); err == nil {
							p2pMgr.markDirectSend()
							toRelay.Add(int64(n))
						}
						continue
					}
				}
				if p2pOnly {
					continue
				}
				if f.flow == dgramFlowVideo && !bkt.tryTake(total) {
					continue
				}
				copy(pkt[:dgramTokenSize], hostToken[:])
				if _, err := relayConn.WriteToUDPAddrPort(pkt[:total], relayAddrPort); err == nil {
					toRelay.Add(int64(n))
				}
			}
		}()
	}

	wg.Wait()
	closeWS(closeCode, closeText)
	return toRelay.Load(), fromRelay.Load()
}

// resolveRelayUDPTargets returns up to one IPv6 and one IPv4 UDP target for host:port so
// dual-stack hosts probe both families (and fall back cleanly when one family is blackholed).
func resolveRelayUDPTargets(ctx context.Context, host string, port int) []netip.AddrPort {
	if port <= 0 || port > 65535 {
		return nil
	}
	clean := strings.TrimSpace(strings.Trim(host, "[]"))
	if clean == "" {
		return nil
	}
	if addr, err := netip.ParseAddr(clean); err == nil {
		return []netip.AddrPort{netip.AddrPortFrom(addr.Unmap(), uint16(port))}
	}
	lookupCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	ips, err := net.DefaultResolver.LookupNetIP(lookupCtx, "ip", clean)
	if err != nil || len(ips) == 0 {
		return nil
	}
	var v6, v4 *netip.Addr
	for _, raw := range ips {
		ip := raw.Unmap()
		if ip.Is6() && v6 == nil {
			cp := ip
			v6 = &cp
		} else if ip.Is4() && v4 == nil {
			cp := ip
			v4 = &cp
		}
		if v6 != nil && v4 != nil {
			break
		}
	}
	out := make([]netip.AddrPort, 0, 2)
	if v6 != nil {
		out = append(out, netip.AddrPortFrom(*v6, uint16(port)))
	}
	if v4 != nil {
		out = append(out, netip.AddrPortFrom(*v4, uint16(port)))
	}
	return out
}
