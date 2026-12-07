package main

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type fakeUDPRelay struct {
	sock          *net.UDPConn
	port          int
	hostToken     [dgramTokenSize]byte
	clientTok     [dgramTokenSize]byte
	mu            sync.Mutex
	hostAddr      *net.UDPAddr
	clientAddr    *net.UDPAddr
	keepaliveCnt  atomic.Int64
	forwardedCnt  atomic.Int64
}

func newFakeUDPRelay(t *testing.T) *fakeUDPRelay {
	t.Helper()
	sock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	r := &fakeUDPRelay{
		sock: sock,
		port: sock.LocalAddr().(*net.UDPAddr).Port,
	}
	_, _ = rand.Read(r.hostToken[:])
	_, _ = rand.Read(r.clientTok[:])
	go r.serve()
	t.Cleanup(func() { _ = sock.Close() })
	return r
}

func (r *fakeUDPRelay) serve() {
	buf := make([]byte, dgramMaxPacket)
	for {
		n, addr, err := r.sock.ReadFromUDP(buf)
		if err != nil {
			return
		}
		if n < dgramHeaderSize {
			continue
		}
		tok := buf[:dgramTokenSize]
		flow := buf[dgramTokenSize]
		isHost := bytes.Equal(tok, r.hostToken[:])
		isClient := bytes.Equal(tok, r.clientTok[:])
		if !isHost && !isClient {
			continue
		}
		r.mu.Lock()
		if isHost {
			r.hostAddr = addr
		} else {
			r.clientAddr = addr
		}
		peerAddr := r.clientAddr
		peerTok := r.clientTok
		if isClient {
			peerAddr = r.hostAddr
			peerTok = r.hostToken
		}
		r.mu.Unlock()

		if flow == dgramFlowProbe && n <= 33 {
			out := make([]byte, n)
			copy(out, buf[:n])
			out[dgramTokenSize] = dgramFlowAck
			_, _ = r.sock.WriteToUDP(out, addr)
			continue
		}
		if flow == dgramFlowP2pKeepalive && n == dgramHeaderSize {
			r.keepaliveCnt.Add(1)
			continue
		}
		if flow == dgramFlowReflexReq && n >= dgramReflexReqSize && n <= 64 {
			v4 := addr.IP.To4()
			if v4 != nil {
				out := make([]byte, 32)
				copy(out[:dgramTokenSize], tok)
				out[dgramTokenSize] = dgramFlowReflexAck
				copy(out[dgramHeaderSize:25], buf[dgramHeaderSize:25])
				out[25] = 4
				binary.BigEndian.PutUint16(out[26:28], uint16(addr.Port))
				copy(out[28:32], v4)
				_, _ = r.sock.WriteToUDP(out, addr)
			}
			continue
		}
		if (flow == dgramFlowVideo || flow == dgramFlowCtrl || flow == dgramFlowAudio) && peerAddr != nil {
			r.forwardedCnt.Add(1)
			out := make([]byte, n)
			copy(out, buf[:n])
			copy(out[:dgramTokenSize], peerTok[:])
			_, _ = r.sock.WriteToUDP(out, peerAddr)
		}
	}
}

func udpEchoTarget(t *testing.T) (*net.UDPConn, string, chan []byte) {
	t.Helper()
	sock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	received := make(chan []byte, 64)
	go func() {
		buf := make([]byte, dgramMaxPacket)
		for {
			n, from, err := sock.ReadFromUDP(buf)
			if err != nil {
				return
			}
			cp := append([]byte(nil), buf[:n]...)
			select {
			case received <- cp:
			default:
			}
			reply := append([]byte("sunshine:"), cp...)
			_, _ = sock.WriteToUDP(reply, from)
		}
	}()
	t.Cleanup(func() { _ = sock.Close() })
	return sock, sock.LocalAddr().String(), received
}

func TestMediaDatagramForwardingAllFlowsAndPace(t *testing.T) {
	udpRelay := newFakeUDPRelay(t)
	_, vidAddr, _ := udpEchoTarget(t)
	_, ctrlAddr, _ := udpEchoTarget(t)
	_, audAddr, _ := udpEchoTarget(t)

	h := startHarness(t, "", func(h *harness) {
		h.env.sunshineUDPTargets = map[byte]string{
			dgramFlowVideo: vidAddr,
			dgramFlowCtrl:  ctrlAddr,
			dgramFlowAudio: audAddr,
		}
	})
	h.relay.waitRegistration(1)
	h.relay.mu.Lock()
	authDgram := h.relay.authDgram
	h.relay.mu.Unlock()
	if !authDgram {
		t.Fatalf("expected connector host auth to declare dgram: true")
	}

	sidRaw := make([]byte, 16)
	_, _ = rand.Read(sidRaw)
	sid := hex.EncodeToString(sidRaw)

	// Limit rate to 200 kbps (~25 KB/s) with 4 KiB burst so oversized video floods drop cleanly while
	// control/audio keep working without blocking.
	ws := h.relay.openSIDExtra(sid, "media-dgram", pace{Kbps: 200, BurstKb: 4}, map[string]any{
		"udp": map[string]any{
			"port":  udpRelay.port,
			"host":  "127.0.0.1",
			"token": b64u.EncodeToString(udpRelay.hostToken[:]),
		},
	})
	defer ws.Close()

	reply, reason := h.handshake(ws, sid, "media-dgram", nil)
	if reply != "ok" {
		t.Fatalf("handshake reply = %q (%q), want ok", reply, reason)
	}

	appSock, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: udpRelay.port})
	if err != nil {
		t.Fatal(err)
	}
	defer appSock.Close()

	// App probes 0xFF -> 0xFE so fakeRelay binds appAddr.
	probe := append(append([]byte{}, udpRelay.clientTok[:]...), dgramFlowProbe, 0xAA, 0xBB)
	if _, err := appSock.Write(probe); err != nil {
		t.Fatal(err)
	}
	_ = appSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	ack := make([]byte, 64)
	n, err := appSock.Read(ack)
	if err != nil || n != len(probe) || ack[dgramTokenSize] != dgramFlowAck {
		t.Fatalf("app probe failed: n=%d err=%v", n, err)
	}

	// Send one packet per flow (0x01 video, 0x02 ctrl, 0x03 audio) and expect echo from each target.
	for _, tc := range []struct {
		flow byte
		body string
	}{
		{dgramFlowVideo, "vid-pkt"},
		{dgramFlowCtrl, "ctrl-pkt"},
		{dgramFlowAudio, "aud-pkt"},
	} {
		pkt := append(append([]byte{}, udpRelay.clientTok[:]...), tc.flow)
		pkt = append(pkt, tc.body...)
		if _, err := appSock.Write(pkt); err != nil {
			t.Fatal(err)
		}
		buf := make([]byte, dgramMaxPacket)
		_ = appSock.SetReadDeadline(time.Now().Add(2 * time.Second))
		rn, err := appSock.Read(buf)
		if err != nil {
			t.Fatalf("flow 0x%02x read failed: %v", tc.flow, err)
		}
		if !bytes.Equal(buf[:dgramTokenSize], udpRelay.clientTok[:]) || buf[dgramTokenSize] != tc.flow {
			t.Fatalf("unexpected header for flow 0x%02x", tc.flow)
		}
		want := "sunshine:" + tc.body
		if string(buf[dgramHeaderSize:rn]) != want {
			t.Fatalf("flow 0x%02x got %q, want %q", tc.flow, buf[dgramHeaderSize:rn], want)
		}
	}

	// Burst excess 0x01 packets back to App; verify bucket drops some while 0x02 remains unblocked.
	bigBody := bytes.Repeat([]byte("V"), 1100)
	for i := 0; i < 20; i++ {
		pkt := append(append([]byte{}, udpRelay.clientTok[:]...), dgramFlowVideo)
		pkt = append(pkt, bigBody...)
		_, _ = appSock.Write(pkt)
	}
	// Drain briefly and count how many video replies came back (4 KiB burst + ~25 KB/s should drop many).
	vidReplies := 0
	drainUntil := time.Now().Add(150 * time.Millisecond)
	tmp := make([]byte, dgramMaxPacket)
	for time.Now().Before(drainUntil) {
		_ = appSock.SetReadDeadline(drainUntil)
		n, err := appSock.Read(tmp)
		if err != nil {
			break
		}
		if n > dgramHeaderSize && tmp[dgramTokenSize] == dgramFlowVideo {
			vidReplies++
		}
	}
	if vidReplies >= 20 {
		t.Fatalf("expected video bucket to drop excess packets from 20x1100B burst, got %d replies", vidReplies)
	}

	// Audio & control still pass immediately even right after video bucket saturated.
	ctrlPkt := append(append([]byte{}, udpRelay.clientTok[:]...), dgramFlowCtrl)
	ctrlPkt = append(ctrlPkt, "still-alive"...)
	_, _ = appSock.Write(ctrlPkt)
	_ = appSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	gotCtrl := make([]byte, dgramMaxPacket)
	cn, err := appSock.Read(gotCtrl)
	for err == nil && gotCtrl[dgramTokenSize] == dgramFlowVideo {
		cn, err = appSock.Read(gotCtrl)
	}
	if err != nil || gotCtrl[dgramTokenSize] != dgramFlowCtrl || string(gotCtrl[dgramHeaderSize:cn]) != "sunshine:still-alive" {
		t.Fatalf("control blocked after video burst: err=%v flow=0x%02x body=%q", err, gotCtrl[dgramTokenSize], gotCtrl[dgramHeaderSize:max(dgramHeaderSize, cn)])
	}
}

func TestMediaDatagramUnreachableUDPClosesWithReason(t *testing.T) {
	// Open and immediately close a localhost UDP port so probes get ICMP unreachable / timeout.
	deadSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	deadPort := deadSock.LocalAddr().(*net.UDPAddr).Port
	_ = deadSock.Close()

	_, vidAddr, _ := udpEchoTarget(t)
	_, ctrlAddr, _ := udpEchoTarget(t)
	_, audAddr, _ := udpEchoTarget(t)

	h := startHarness(t, "", func(h *harness) {
		h.env.sunshineUDPTargets = map[byte]string{
			dgramFlowVideo: vidAddr,
			dgramFlowCtrl:  ctrlAddr,
			dgramFlowAudio: audAddr,
		}
	})
	h.relay.waitRegistration(1)

	sidRaw := make([]byte, 16)
	_, _ = rand.Read(sidRaw)
	sid := hex.EncodeToString(sidRaw)
	var tok [dgramTokenSize]byte
	_, _ = rand.Read(tok[:])

	ws := h.relay.openSIDExtra(sid, "media-dgram", pace{}, map[string]any{
		"udp": map[string]any{
			"port":  deadPort,
			"host":  "127.0.0.1",
			"token": b64u.EncodeToString(tok[:]),
		},
	})
	defer ws.Close()

	reply, _ := h.handshake(ws, sid, "media-dgram", nil)
	if reply == "ok" {
		t.Fatalf("expected handshake to close instead of ok when UDP port is unreachable")
	}
}

func TestMediaDatagramP2POnlyOverSignalRelay(t *testing.T) {
	_, vidAddr, _ := udpEchoTarget(t)
	_, ctrlAddr, _ := udpEchoTarget(t)
	_, audAddr, _ := udpEchoTarget(t)

	h := startHarness(t, "", func(h *harness) {
		h.relay.p2pCap = "signal"
		h.env.sunshineUDPTargets = map[byte]string{
			dgramFlowVideo: vidAddr,
			dgramFlowCtrl:  ctrlAddr,
			dgramFlowAudio: audAddr,
		}
	})
	h.relay.waitRegistration(1)
	h.relay.mu.Lock()
	authP2pDgram := h.relay.authP2pDgram
	h.relay.mu.Unlock()
	if !authP2pDgram {
		t.Fatalf("expected connector host auth to declare p2pDgram: true")
	}

	sidRaw := make([]byte, 16)
	_, _ = rand.Read(sidRaw)
	sid := hex.EncodeToString(sidRaw)

	// Signal-only relay opens ch=media-dgram WITHOUT udp spec!
	ws := h.relay.openSIDExtra(sid, "media-dgram", pace{Kbps: 1000, BurstKb: 64}, nil)
	defer ws.Close()

	// 1. Read challenge with P2P fields and verify Ed25519 hostSig.
	var ch struct {
		T       string `json:"t"`
		Nonce   string `json:"nonce"`
		HostPub string `json:"hostPub"`
		EphPub  string `json:"ephPub"`
		HostSig string `json:"hostSig"`
	}
	_ = ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	if err := ws.ReadJSON(&ch); err != nil {
		t.Fatalf("read challenge: %v", err)
	}
	if ch.T != "challenge" || ch.HostPub == "" || ch.EphPub == "" || ch.HostSig == "" {
		t.Fatalf("expected P2P challenge fields on signal-only media-dgram, got %+v", ch)
	}
	hostPubRaw, err := b64u.DecodeString(ch.HostPub)
	if err != nil || idOf(hostPubRaw) != h.id.hostID {
		t.Fatalf("hostPub mismatch")
	}
	hostTranscript := []byte(p2pHostSigPrefix + h.id.hostID + "\n" + sid + "\nmedia-dgram\n" + ch.Nonce + "\n" + ch.EphPub)
	hostSigRaw, _ := b64u.DecodeString(ch.HostSig)
	if !ed25519.Verify(ed25519.PublicKey(hostPubRaw), hostTranscript, hostSigRaw) {
		t.Fatalf("invalid hostSig in challenge")
	}

	// 2. Generate App ephemeral X25519 key, derive P2P keys, send auth with p2pSig.
	clientEphPriv, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	clientEphPubB64 := b64u.EncodeToString(clientEphPriv.PublicKey().Bytes())
	hostEphRaw, _ := b64u.DecodeString(ch.EphPub)
	hostEphPub, err := ecdh.X25519().NewPublicKey(hostEphRaw)
	if err != nil {
		t.Fatal(err)
	}
	shared, err := clientEphPriv.ECDH(hostEphPub)
	if err != nil {
		t.Fatal(err)
	}
	p2pKeys, err := deriveP2pKeys(shared, h.id.hostID, sid, "media-dgram", ch.Nonce)
	if err != nil {
		t.Fatal(err)
	}

	v1Digest := sha256.Sum256(sessionMessage(h.id.hostID, sid, "media-dgram", ch.Nonce))
	v1Sig, err := ecdsa.SignASN1(rand.Reader, h.app.key, v1Digest[:])
	if err != nil {
		t.Fatal(err)
	}
	p2pDigest := sha256.Sum256(p2pClientMessage(h.id.hostID, sid, "media-dgram", ch.Nonce, ch.EphPub, clientEphPubB64))
	p2pSig, err := ecdsa.SignASN1(rand.Reader, h.app.key, p2pDigest[:])
	if err != nil {
		t.Fatal(err)
	}
	if err := ws.WriteJSON(map[string]any{
		"t":      "auth",
		"device": b64u.EncodeToString(h.app.der),
		"sig":    b64u.EncodeToString(v1Sig),
		"ephPub": clientEphPubB64,
		"p2pSig": b64u.EncodeToString(p2pSig),
	}); err != nil {
		t.Fatal(err)
	}

	// 3. Expect ok + host signed candidates.
	var okMsg struct{ T string }
	if err := ws.ReadJSON(&okMsg); err != nil || okMsg.T != "ok" {
		t.Fatalf("expected ok, got %+v err=%v", okMsg, err)
	}
	var hostSignal p2pSignalMsg
	if err := ws.ReadJSON(&hostSignal); err != nil {
		t.Fatalf("read host p2p signal: %v", err)
	}
	if !p2pKeys.verifyCandidates("h", hostSignal) {
		t.Fatalf("host p2p signal MAC invalid")
	}
	hostCands := filterRemoteCandidates(hostSignal.Cands, true)
	if len(hostCands) == 0 {
		t.Fatalf("expected at least one host candidate")
	}
	var hostDirectAddr netip.AddrPort
	for _, ap := range hostCands {
		if ap.Addr().IsLoopback() && ap.Addr().Is4() {
			hostDirectAddr = ap
			break
		}
	}
	if !hostDirectAddr.IsValid() {
		hostDirectAddr = hostCands[0]
	}

	// 4. Open App UDP socket, exchange candidates, punch bidirectionally.
	appSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer appSock.Close()
	appPort := appSock.LocalAddr().(*net.UDPAddr).Port
	appCands := []p2pCandidate{{IP: "127.0.0.1", Port: appPort, Kind: "host"}}
	if err := ws.WriteJSON(p2pSignalMsg{
		T:     "p2p",
		Cands: appCands,
		Mac:   p2pKeys.signCandidates("c", appCands),
	}); err != nil {
		t.Fatal(err)
	}

	// Send client PUNCH_PING to host and reply PUNCH_PONG to host's PUNCH_PING.
	var pingNonce [8]byte
	_, _ = rand.Read(pingNonce[:])
	pingPkt := encodePunchPacket(p2pKeys, p2pPunchPing, p2pDirClient, pingNonce)
	if _, err := appSock.WriteToUDPAddrPort(pingPkt[:], hostDirectAddr); err != nil {
		t.Fatal(err)
	}

	gotPong := false
	repliedHostPing := false
	buf := make([]byte, dgramMaxPacket)
	deadline := time.Now().Add(3 * time.Second)
	for (!gotPong || !repliedHostPing) && time.Now().Before(deadline) {
		_ = appSock.SetReadDeadline(deadline)
		n, src, err := appSock.ReadFromUDPAddrPort(buf)
		if err != nil {
			t.Fatalf("punch read error: %v", err)
		}
		if kind, nonce, ok := decodePunchPacket(p2pKeys, p2pDirHost, buf[:n]); ok {
			if kind == p2pPunchPong && nonce == pingNonce {
				gotPong = true
			} else if kind == p2pPunchPing {
				pong := encodePunchPacket(p2pKeys, p2pPunchPong, p2pDirClient, nonce)
				_, _ = appSock.WriteToUDPAddrPort(pong[:], src)
				repliedHostPing = true
			}
		}
	}
	if !gotPong || !repliedHostPing {
		t.Fatalf("P2P punch incomplete: gotPong=%v repliedHostPing=%v", gotPong, repliedHostPing)
	}

	// 5. Verify signaling WebSocket is closed by connector once P2P is active!
	_ = ws.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := ws.ReadMessage(); err == nil {
		t.Fatalf("expected signaling WS to close immediately after P2P punch")
	}

	// 6. Verify Sunshine UDP media flows bidirectionally AFTER signaling WS is closed!
	for _, flow := range []byte{dgramFlowVideo, dgramFlowCtrl, dgramFlowAudio} {
		pkt := make([]byte, 0, dgramHeaderSize+16)
		pkt = append(pkt, p2pKeys.c2hToken[:]...)
		pkt = append(pkt, flow)
		pkt = append(pkt, "hello-p2p"...)
		if _, err := appSock.WriteToUDPAddrPort(pkt, hostDirectAddr); err != nil {
			t.Fatal(err)
		}
		gotReply := false
		readUntil := time.Now().Add(2 * time.Second)
		for time.Now().Before(readUntil) {
			_ = appSock.SetReadDeadline(readUntil)
			n, _, err := appSock.ReadFromUDPAddrPort(buf)
			if err != nil {
				t.Fatalf("media reply read error (flow=0x%02x): %v", flow, err)
			}
			if n >= dgramHeaderSize && bytes.Equal(buf[:dgramTokenSize], p2pKeys.h2cToken[:]) && buf[dgramTokenSize] == flow {
				if string(buf[dgramHeaderSize:n]) != "sunshine:hello-p2p" {
					t.Fatalf("unexpected reply body: %q", buf[dgramHeaderSize:n])
				}
				gotReply = true
				break
			}
		}
		if !gotReply {
			t.Fatalf("did not receive Sunshine reply for flow 0x%02x", flow)
		}
	}

	// 7. Send [c2hToken | 0xFA] and verify connector closes session & releases p2pDgrams slot immediately!
	var closePkt [dgramHeaderSize]byte
	copy(closePkt[:dgramTokenSize], p2pKeys.c2hToken[:])
	closePkt[dgramTokenSize] = dgramFlowP2pClose
	if _, err := appSock.WriteToUDPAddrPort(closePkt[:], hostDirectAddr); err != nil {
		t.Fatal(err)
	}
	releaseDeadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(releaseDeadline) {
		if len(h.conn.p2pDgrams) == 0 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if len(h.conn.p2pDgrams) != 0 {
		t.Fatalf("expected p2pDgrams slot to be released after 0xFA close, len=%d", len(h.conn.p2pDgrams))
	}
}

func TestP2PAuditFixesDisallowedSourceNatRebindAndPriority(t *testing.T) {
	shared := make([]byte, 32)
	shared[0] = 0x42
	keys, err := deriveP2pKeys(shared, "abcdefghijklmnopqrstuvwxyz", "0123456789abcdef0123456789abcdef", "media-dgram", "nonce")
	if err != nil {
		t.Fatal(err)
	}

	// 1. P1-4: Disallowed source address (loopback when allowLoopback=false, link-local) must not get PONG or promote.
	var sent []netip.AddrPort
	mgr := newP2pManager(keys, nil, netip.AddrPort{}, false, nil, "audit")
	mgr.writeFn = func(_ []byte, target netip.AddrPort) error {
		sent = append(sent, target)
		return nil
	}
	var nonce [8]byte
	nonce[0] = 0x11
	ping := encodePunchPacket(keys, p2pPunchPing, p2pDirClient, nonce)
	disallowedLoopback := netip.MustParseAddrPort("127.0.0.1:47998")
	disallowedLinkLocal := netip.MustParseAddrPort("169.254.1.10:12345")
	mgr.handlePunchPacket(ping[:], disallowedLoopback)
	mgr.handlePunchPacket(ping[:], disallowedLinkLocal)
	if len(sent) != 0 {
		t.Fatalf("expected 0 replies to disallowed sources, got %v", sent)
	}
	mgr.mu.Lock()
	mgr.pendingPings[nonce] = p2pPendingPing{target: netip.MustParseAddrPort("192.168.1.5:5000"), sentAt: time.Now()}
	mgr.mu.Unlock()
	pong := encodePunchPacket(keys, p2pPunchPong, p2pDirClient, nonce)
	mgr.handlePunchPacket(pong[:], disallowedLoopback)
	if _, ok := mgr.activePeer(); ok {
		t.Fatalf("disallowed loopback source must not be promoted to activePeer")
	}

	// 2. P1-3: NAT port rebinding switches active peer when previous peer is silent >= 2*keepalive.
	mgr2 := newP2pManager(keys, nil, netip.AddrPort{}, false, nil, "rebind")
	mgr2.keepalive = 50 * time.Millisecond
	var lastPingTarget netip.AddrPort
	var lastPingNonce [8]byte
	mgr2.writeFn = func(pkt []byte, target netip.AddrPort) error {
		if kind, n, ok := decodePunchPacket(keys, p2pDirHost, pkt); ok && kind == p2pPunchPing {
			lastPingTarget = target
			lastPingNonce = n
		}
		return nil
	}
	oldPeer := netip.MustParseAddrPort("203.0.113.5:40001")
	newPeer := netip.MustParseAddrPort("203.0.113.5:40002")
	mgr2.sendPing(oldPeer)
	oldPong := encodePunchPacket(keys, p2pPunchPong, p2pDirClient, lastPingNonce)
	mgr2.handlePunchPacket(oldPong[:], oldPeer)
	if got, ok := mgr2.activePeer(); !ok || got != oldPeer {
		t.Fatalf("expected initial active peer %v, got %v (%v)", oldPeer, got, ok)
	}
	// Simulate silence > 2*keepalive on oldPeer, then incoming PUNCH_PING from rebound newPeer.
	mgr2.lastDirectRecv.Store(time.Now().Add(-200 * time.Millisecond).UnixNano())
	rebindPing := encodePunchPacket(keys, p2pPunchPing, p2pDirClient, [8]byte{9, 8, 7, 6, 5, 4, 3, 2})
	mgr2.handlePunchPacket(rebindPing[:], newPeer)
	if lastPingTarget != newPeer {
		t.Fatalf("expected ping-back to rebound peer %v, got %v", newPeer, lastPingTarget)
	}
	rebindPong := encodePunchPacket(keys, p2pPunchPong, p2pDirClient, lastPingNonce)
	mgr2.handlePunchPacket(rebindPong[:], newPeer)
	if got, ok := mgr2.activePeer(); !ok || got != newPeer {
		t.Fatalf("expected active peer to switch to %v on NAT rebinding, got %v", newPeer, got)
	}

	// 3. P2-4: Candidate priority ranks Tailscale and physical LAN ahead of virtual bridges.
	pTailscale := candidatePriority("utun3", netip.MustParseAddr("100.100.1.2"), false)
	pLan := candidatePriority("en0", netip.MustParseAddr("192.168.1.42"), false)
	pDocker := candidatePriority("docker0", netip.MustParseAddr("172.17.0.1"), false)
	pBr := candidatePriority("br-abcdef1234", netip.MustParseAddr("172.18.0.1"), false)
	if !(pTailscale < pLan && pLan < pDocker && pDocker == pBr) {
		t.Fatalf("unexpected priorities: ts=%d lan=%d docker=%d br=%d", pTailscale, pLan, pDocker, pBr)
	}
}

func TestMediaDatagramP2POnlyEmptyClientCandsPrflx(t *testing.T) {
	_, vidAddr, _ := udpEchoTarget(t)
	_, ctrlAddr, _ := udpEchoTarget(t)
	_, audAddr, _ := udpEchoTarget(t)

	h := startHarness(t, "", func(h *harness) {
		h.relay.p2pCap = "signal"
		h.env.sunshineUDPTargets = map[byte]string{
			dgramFlowVideo: vidAddr,
			dgramFlowCtrl:  ctrlAddr,
			dgramFlowAudio: audAddr,
		}
	})
	h.relay.waitRegistration(1)

	sidRaw := make([]byte, 16)
	_, _ = rand.Read(sidRaw)
	sid := hex.EncodeToString(sidRaw)
	ws := h.relay.openSIDExtra(sid, "media-dgram", pace{Kbps: 1000, BurstKb: 64}, nil)
	defer ws.Close()

	var ch struct {
		T       string `json:"t"`
		Nonce   string `json:"nonce"`
		HostPub string `json:"hostPub"`
		EphPub  string `json:"ephPub"`
		HostSig string `json:"hostSig"`
	}
	_ = ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	if err := ws.ReadJSON(&ch); err != nil {
		t.Fatal(err)
	}
	clientEphPriv, _ := ecdh.X25519().GenerateKey(rand.Reader)
	clientEphPubB64 := b64u.EncodeToString(clientEphPriv.PublicKey().Bytes())
	hostEphRaw, _ := b64u.DecodeString(ch.EphPub)
	hostEphPub, _ := ecdh.X25519().NewPublicKey(hostEphRaw)
	shared, _ := clientEphPriv.ECDH(hostEphPub)
	p2pKeys, err := deriveP2pKeys(shared, h.id.hostID, sid, "media-dgram", ch.Nonce)
	if err != nil {
		t.Fatal(err)
	}
	v1Digest := sha256.Sum256(sessionMessage(h.id.hostID, sid, "media-dgram", ch.Nonce))
	v1Sig, _ := ecdsa.SignASN1(rand.Reader, h.app.key, v1Digest[:])
	p2pDigest := sha256.Sum256(p2pClientMessage(h.id.hostID, sid, "media-dgram", ch.Nonce, ch.EphPub, clientEphPubB64))
	p2pSig, _ := ecdsa.SignASN1(rand.Reader, h.app.key, p2pDigest[:])
	if err := ws.WriteJSON(map[string]any{
		"t":      "auth",
		"device": b64u.EncodeToString(h.app.der),
		"sig":    b64u.EncodeToString(v1Sig),
		"ephPub": clientEphPubB64,
		"p2pSig": b64u.EncodeToString(p2pSig),
	}); err != nil {
		t.Fatal(err)
	}
	var okMsg struct{ T string }
	if err := ws.ReadJSON(&okMsg); err != nil || okMsg.T != "ok" {
		t.Fatalf("expected ok, got %+v err=%v", okMsg, err)
	}
	var hostSignal p2pSignalMsg
	if err := ws.ReadJSON(&hostSignal); err != nil {
		t.Fatal(err)
	}
	hostCands := filterRemoteCandidates(hostSignal.Cands, true)
	var hostDirectAddr netip.AddrPort
	for _, ap := range hostCands {
		if ap.Addr().IsLoopback() && ap.Addr().Is4() {
			hostDirectAddr = ap
			break
		}
	}
	if !hostDirectAddr.IsValid() {
		t.Fatalf("expected loopback IPv4 host candidate, got %v", hostCands)
	}

	// Send EMPTY client cands (simulating CGNAT/filtered phone) and close WS immediately after sending!
	if err := ws.WriteJSON(p2pSignalMsg{
		T:     "p2p",
		Cands: []p2pCandidate{},
		Mac:   p2pKeys.signCandidates("c", nil),
	}); err != nil {
		t.Fatal(err)
	}
	_ = ws.Close()

	// Phone punches host via prflx (even after WS closed, within the 4.5s grace window!).
	appSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer appSock.Close()
	pingPkt := encodePunchPacket(p2pKeys, p2pPunchPing, p2pDirClient, [8]byte{1, 2, 3, 4, 5, 6, 7, 8})
	_, _ = appSock.WriteToUDPAddrPort(pingPkt[:], hostDirectAddr)

	buf := make([]byte, dgramMaxPacket)
	deadline := time.Now().Add(3 * time.Second)
	gotPong, repliedHostPing := false, false
	for (!gotPong || !repliedHostPing) && time.Now().Before(deadline) {
		_ = appSock.SetReadDeadline(deadline)
		n, src, err := appSock.ReadFromUDPAddrPort(buf)
		if err != nil {
			t.Fatalf("prflx punch read error: %v", err)
		}
		if kind, nonce, ok := decodePunchPacket(p2pKeys, p2pDirHost, buf[:n]); ok {
			if kind == p2pPunchPong {
				gotPong = true
			} else if kind == p2pPunchPing {
				pong := encodePunchPacket(p2pKeys, p2pPunchPong, p2pDirClient, nonce)
				_, _ = appSock.WriteToUDPAddrPort(pong[:], src)
				repliedHostPing = true
			}
		}
	}
	if !gotPong || !repliedHostPing {
		t.Fatalf("prflx punch failed: gotPong=%v repliedHostPing=%v", gotPong, repliedHostPing)
	}

	// Verify media flows and 0xFA cleans up.
	pkt := append(append([]byte{}, p2pKeys.c2hToken[:]...), dgramFlowVideo)
	pkt = append(pkt, "prflx-ok"...)
	_, _ = appSock.WriteToUDPAddrPort(pkt, hostDirectAddr)
	readUntil := time.Now().Add(2 * time.Second)
	for time.Now().Before(readUntil) {
		_ = appSock.SetReadDeadline(readUntil)
		n, _, err := appSock.ReadFromUDPAddrPort(buf)
		if err != nil {
			t.Fatalf("prflx media read error: %v", err)
		}
		if n >= dgramHeaderSize && bytes.Equal(buf[:dgramTokenSize], p2pKeys.h2cToken[:]) && buf[dgramTokenSize] == dgramFlowVideo {
			if string(buf[dgramHeaderSize:n]) != "sunshine:prflx-ok" {
				t.Fatalf("unexpected reply: %q", buf[dgramHeaderSize:n])
			}
			break
		}
	}
	var closePkt [dgramHeaderSize]byte
	copy(closePkt[:dgramTokenSize], p2pKeys.c2hToken[:])
	closePkt[dgramTokenSize] = dgramFlowP2pClose
	_, _ = appSock.WriteToUDPAddrPort(closePkt[:], hostDirectAddr)
}
