package main

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestP2PCryptoCrossLanguageVectors(t *testing.T) {
	shared := make([]byte, 32)
	for i := range shared {
		shared[i] = byte(i)
	}
	keys, err := deriveP2pKeys(
		shared,
		"abcdefghijklmnopqrstuvwxyz",
		"0123456789abcdef0123456789abcdef",
		"media-dgram",
		"fixed-nonce-for-cross-lang-test",
	)
	if err != nil {
		t.Fatalf("deriveP2pKeys failed: %v", err)
	}
	if got := hex.EncodeToString(keys.c2hToken[:]); got != "99bf5f5cbb5cf6e8a1e4d5ea7c92cb4c" {
		t.Fatalf("c2hToken = %s", got)
	}
	if got := hex.EncodeToString(keys.h2cToken[:]); got != "9299bfc6c2c6b16698c8bfd95621aea2" {
		t.Fatalf("h2cToken = %s", got)
	}
	if got := hex.EncodeToString(keys.punchMacKey[:]); got != "c831a2c0e6447da6e94783bbe32e5f6ac28e1ed517bfa252974b297844afa717" {
		t.Fatalf("punchMacKey = %s", got)
	}
	if got := hex.EncodeToString(keys.sessionTag[:]); got != "4503d4ea0f1a4668" {
		t.Fatalf("sessionTag = %s", got)
	}

	cands := []p2pCandidate{
		{IP: "192.168.1.42", Port: 54321, Kind: "host"},
		{IP: "203.0.113.5", Port: 41002, Kind: "srflx"},
	}
	mac := keys.signCandidates("h", cands)
	if mac != "k-R9v03UQRGmccEheNzxAd3lvWl0pMMqMUDj8X33tes" {
		t.Fatalf("cands mac = %s", mac)
	}
	if !keys.verifyCandidates("h", p2pSignalMsg{T: "p2p", Cands: cands, Mac: mac}) {
		t.Fatalf("expected valid candidate MAC to verify")
	}
	if keys.verifyCandidates("c", p2pSignalMsg{T: "p2p", Cands: cands, Mac: mac}) {
		t.Fatalf("expected wrong role to fail candidate MAC verification")
	}

	punchNonce := [8]byte{0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88}
	pkt := encodePunchPacket(keys, p2pPunchPing, p2pDirClient, punchNonce)
	wantHex := "104d4650014503d4ea0f1a466811223344556677880dfe7e5edf00e0fe03f409d53858eba91883ec798037ef84300b8a293baec43b"
	if got := hex.EncodeToString(pkt[:]); got != wantHex {
		t.Fatalf("punch pkt = %s, want %s", got, wantHex)
	}
	kind, nonce, ok := decodePunchPacket(keys, p2pDirClient, pkt[:])
	if !ok || kind != p2pPunchPing || nonce != punchNonce {
		t.Fatalf("decodePunchPacket failed: ok=%v kind=%d", ok, kind)
	}
	if _, _, ok := decodePunchPacket(keys, p2pDirHost, pkt[:]); ok {
		t.Fatalf("expected wrong direction byte to fail punch decode")
	}

	if _, err := deriveP2pKeys(make([]byte, 32), "a", "b", "c", "d"); err == nil {
		t.Fatalf("expected all-zero shared secret to be rejected")
	}
}

func TestMediaDatagramP2PUpgradeBypassPaceAndRelayFallback(t *testing.T) {
	udpRelay := newFakeUDPRelay(t)
	_, vidAddr, _ := udpEchoTarget(t)
	_, ctrlAddr, _ := udpEchoTarget(t)
	_, audAddr, _ := udpEchoTarget(t)

	h := startHarness(t, "", func(h *harness) {
		h.relay.p2pCap = "udp"
		h.env.sunshineUDPTargets = map[byte]string{
			dgramFlowVideo: vidAddr,
			dgramFlowCtrl:  ctrlAddr,
			dgramFlowAudio: audAddr,
		}
	})
	h.relay.waitRegistration(1)
	h.relay.mu.Lock()
	authP2p := h.relay.authP2p
	h.relay.mu.Unlock()
	if !authP2p {
		t.Fatalf("expected connector host auth to declare p2p: true")
	}

	sidRaw := make([]byte, 16)
	_, _ = rand.Read(sidRaw)
	sid := hex.EncodeToString(sidRaw)

	// Very tight relay pace (160 kbps, 2 KiB burst) to prove P2P direct bypasses relay pacing!
	ws := h.relay.openSIDExtra(sid, "media-dgram", pace{Kbps: 160, BurstKb: 2}, map[string]any{
		"udp": map[string]any{
			"port":  udpRelay.port,
			"host":  "127.0.0.1",
			"token": b64u.EncodeToString(udpRelay.hostToken[:]),
		},
	})
	defer ws.Close()

	// 1. Read challenge with hostPub + ephPub + hostSig and verify Ed25519 signature.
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
		t.Fatalf("expected P2P challenge fields, got %+v", ch)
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

	// 3. Expect ok, then connector's signed {"t":"p2p",...}.
	var okMsg struct{ T string }
	if err := ws.ReadJSON(&okMsg); err != nil || okMsg.T != "ok" {
		t.Fatalf("expected ok, got %+v err=%v", okMsg, err)
	}
	var hostSignal p2pSignalMsg
	if err := ws.ReadJSON(&hostSignal); err != nil {
		t.Fatalf("read host p2p signal: %v", err)
	}
	if !p2pKeys.verifyCandidates("h", hostSignal) {
		t.Fatalf("host p2p signal MAC invalid: %+v", hostSignal)
	}
	hostCands := filterRemoteCandidates(hostSignal.Cands, true)
	if len(hostCands) == 0 {
		t.Fatalf("expected at least one host candidate (srflx loopback)")
	}
	hostDirectAddr := hostCands[0]
	for _, c := range hostSignal.Cands {
		if c.Kind == "srflx" {
			if addr, err := netip.ParseAddr(c.IP); err == nil {
				hostDirectAddr = netip.AddrPortFrom(addr.Unmap(), uint16(c.Port))
			}
		}
	}

	// 4. Open unconnected App UDP socket, bind on relay via 0xFF, send signed App candidates to connector.
	appSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer appSock.Close()
	appPort := appSock.LocalAddr().(*net.UDPAddr).Port
	relayAddrPort := netip.AddrPortFrom(netip.AddrFrom4([4]byte{127, 0, 0, 1}), uint16(udpRelay.port))

	bindProbe := append(append([]byte{}, udpRelay.clientTok[:]...), dgramFlowProbe, 1, 2, 3, 4)
	if _, err := appSock.WriteToUDPAddrPort(bindProbe, relayAddrPort); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, dgramMaxPacket)
	_ = appSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err := appSock.ReadFromUDPAddrPort(buf)
	if err != nil || n != len(bindProbe) || buf[dgramTokenSize] != dgramFlowAck {
		t.Fatalf("app relay bind failed: n=%d err=%v", n, err)
	}

	appCands := []p2pCandidate{{IP: "127.0.0.1", Port: appPort, Kind: "srflx"}}
	if err := ws.WriteJSON(p2pSignalMsg{
		T:     "p2p",
		Cands: appCands,
		Mac:   p2pKeys.signCandidates("c", appCands),
	}); err != nil {
		t.Fatal(err)
	}

	// 5. Complete bidirectional UDP punch (send client PUNCH_PING, reply PUNCH_PONG to connector's PUNCH_PING).
	myNonce := [8]byte{9, 8, 7, 6, 5, 4, 3, 2}
	ping := encodePunchPacket(p2pKeys, p2pPunchPing, p2pDirClient, myNonce)
	_, _ = appSock.WriteToUDPAddrPort(ping[:], hostDirectAddr)

	gotHostPong := false
	answeredHostPing := false
	deadline := time.Now().Add(3 * time.Second)
	for (!gotHostPong || !answeredHostPing) && time.Now().Before(deadline) {
		_ = appSock.SetReadDeadline(deadline)
		rn, src, err := appSock.ReadFromUDPAddrPort(buf)
		if err != nil {
			t.Fatalf("waiting for punch handshake: %v (gotHostPong=%v answeredHostPing=%v)", err, gotHostPong, answeredHostPing)
		}
		src = netip.AddrPortFrom(src.Addr().Unmap(), src.Port())
		kind, nonce, ok := decodePunchPacket(p2pKeys, p2pDirHost, buf[:rn])
		if !ok {
			continue
		}
		if kind == p2pPunchPong && nonce == myNonce {
			gotHostPong = true
			hostDirectAddr = src
		} else if kind == p2pPunchPing {
			pong := encodePunchPacket(p2pKeys, p2pPunchPong, p2pDirClient, nonce)
			_, _ = appSock.WriteToUDPAddrPort(pong[:], src)
			answeredHostPing = true
			hostDirectAddr = src
		}
	}
	if !gotHostPong || !answeredHostPing {
		t.Fatalf("punch handshake incomplete: gotHostPong=%v answeredHostPing=%v", gotHostPong, answeredHostPing)
	}
	// Give connector a brief moment to process our PUNCH_PONG and promote activePeer.
	time.Sleep(50 * time.Millisecond)

	// 6. Send 20x1100B video burst directly using c2hToken; verify ALL 20 replies return DIRECTLY
	// with h2cToken (bypassing the 160 kbps relay bucket!) and fakeUDPRelay forwarded 0 packets!
	relayCountBefore := udpRelay.forwardedCnt.Load()
	bigBody := bytes.Repeat([]byte("P"), 1100)
	for i := 0; i < 20; i++ {
		pkt := make([]byte, dgramHeaderSize+len(bigBody))
		copy(pkt[:dgramTokenSize], p2pKeys.c2hToken[:])
		pkt[dgramTokenSize] = dgramFlowVideo
		copy(pkt[dgramHeaderSize:], bigBody)
		if _, err := appSock.WriteToUDPAddrPort(pkt, hostDirectAddr); err != nil {
			t.Fatal(err)
		}
	}
	directReplies := 0
	collectDeadline := time.Now().Add(2 * time.Second)
	for directReplies < 20 && time.Now().Before(collectDeadline) {
		_ = appSock.SetReadDeadline(collectDeadline)
		rn, src, err := appSock.ReadFromUDPAddrPort(buf)
		if err != nil {
			break
		}
		src = netip.AddrPortFrom(src.Addr().Unmap(), src.Port())
		if rn == p2pPunchSize {
			if kind, nonce, ok := decodePunchPacket(p2pKeys, p2pDirHost, buf[:rn]); ok && kind == p2pPunchPing {
				pong := encodePunchPacket(p2pKeys, p2pPunchPong, p2pDirClient, nonce)
				_, _ = appSock.WriteToUDPAddrPort(pong[:], src)
			}
			continue
		}
		if rn > dgramHeaderSize && bytes.Equal(buf[:dgramTokenSize], p2pKeys.h2cToken[:]) && buf[dgramTokenSize] == dgramFlowVideo {
			directReplies++
		}
	}
	if directReplies != 20 {
		t.Fatalf("expected all 20 direct video packets to bypass relay pacing, got %d", directReplies)
	}
	if got := udpRelay.forwardedCnt.Load() - relayCountBefore; got != 0 {
		t.Fatalf("expected 0 packets forwarded through relay while P2P direct active, got %d", got)
	}

	// 7. Simulate P2P blackhole: ignore direct pings for >3.1s so connector's 2.5s watchdog fails back to relay.
	time.Sleep(3200 * time.Millisecond)

	// Send control packet via relay (clientTok) and expect reply via relay (clientTok), proving seamless failback!
	ctrlPkt := append(append([]byte{}, udpRelay.clientTok[:]...), dgramFlowCtrl)
	ctrlPkt = append(ctrlPkt, "after-fallback"...)
	if _, err := appSock.WriteToUDPAddrPort(ctrlPkt, relayAddrPort); err != nil {
		t.Fatal(err)
	}
	fallbackDeadline := time.Now().Add(2 * time.Second)
	gotRelayReply := false
	for time.Now().Before(fallbackDeadline) {
		_ = appSock.SetReadDeadline(fallbackDeadline)
		rn, _, err := appSock.ReadFromUDPAddrPort(buf)
		if err != nil {
			break
		}
		if rn > dgramHeaderSize &&
			bytes.Equal(buf[:dgramTokenSize], udpRelay.clientTok[:]) &&
			buf[dgramTokenSize] == dgramFlowCtrl &&
			string(buf[dgramHeaderSize:rn]) == "sunshine:after-fallback" {
			gotRelayReply = true
			break
		}
	}
	if !gotRelayReply {
		t.Fatalf("expected seamless fallback reply over relay after P2P blackhole")
	}
}

func TestMediaDatagramP2PRejectsTamperedSigAndSupportsLegacyApp(t *testing.T) {
	udpRelay := newFakeUDPRelay(t)
	_, vidAddr, _ := udpEchoTarget(t)
	_, ctrlAddr, _ := udpEchoTarget(t)
	_, audAddr, _ := udpEchoTarget(t)

	h := startHarness(t, "", func(h *harness) {
		h.relay.p2pCap = "udp"
		h.env.sunshineUDPTargets = map[byte]string{
			dgramFlowVideo: vidAddr,
			dgramFlowCtrl:  ctrlAddr,
			dgramFlowAudio: audAddr,
		}
	})
	h.relay.waitRegistration(1)

	// 1. Tampered p2pSig must be denied (4403), even when v1 sig is valid.
	{
		sidRaw := make([]byte, 16)
		_, _ = rand.Read(sidRaw)
		sid := hex.EncodeToString(sidRaw)
		ws := h.relay.openSIDExtra(sid, "media-dgram", pace{}, map[string]any{
			"udp": map[string]any{"port": udpRelay.port, "host": "127.0.0.1", "token": b64u.EncodeToString(udpRelay.hostToken[:])},
		})
		defer ws.Close()
		var ch struct{ T, Nonce, EphPub string }
		_ = ws.SetReadDeadline(time.Now().Add(5 * time.Second))
		if err := ws.ReadJSON(&ch); err != nil {
			t.Fatal(err)
		}
		v1Digest := sha256.Sum256(sessionMessage(h.id.hostID, sid, "media-dgram", ch.Nonce))
		v1Sig, _ := ecdsa.SignASN1(rand.Reader, h.app.key, v1Digest[:])
		fakeEph := make([]byte, 32)
		_, _ = rand.Read(fakeEph)
		_ = ws.WriteJSON(map[string]any{
			"t":      "auth",
			"device": b64u.EncodeToString(h.app.der),
			"sig":    b64u.EncodeToString(v1Sig),
			"ephPub": b64u.EncodeToString(fakeEph),
			"p2pSig": b64u.EncodeToString([]byte("tampered-signature")),
		})
		var resp struct{ T, Reason string }
		if err := ws.ReadJSON(&resp); err != nil {
			t.Fatal(err)
		}
		if resp.T != "denied" || resp.Reason != reasonBadSignature {
			t.Fatalf("expected denied/bad_signature for tampered p2pSig, got %+v", resp)
		}
	}

	// 2. Legacy App (no ephPub / no p2pSig) still succeeds on a P2P-capable relay + connector!
	{
		sidRaw := make([]byte, 16)
		_, _ = rand.Read(sidRaw)
		sid := hex.EncodeToString(sidRaw)
		ws := h.relay.openSIDExtra(sid, "media-dgram", pace{}, map[string]any{
			"udp": map[string]any{"port": udpRelay.port, "host": "127.0.0.1", "token": b64u.EncodeToString(udpRelay.hostToken[:])},
		})
		defer ws.Close()
		reply, reason := h.handshake(ws, sid, "media-dgram", nil)
		if reply != "ok" {
			t.Fatalf("legacy app handshake = %q (%q), want ok", reply, reason)
		}
		// Sending a forged {"t":"p2p",...} when P2P wasn't negotiated should simply be ignored (PROTOCOL §10), not crash.
		raw, _ := json.Marshal(p2pSignalMsg{T: "p2p", Cands: []p2pCandidate{{IP: "127.0.0.1", Port: 9999, Kind: "host"}}, Mac: "bogus"})
		if err := ws.WriteMessage(websocket.TextMessage, raw); err != nil {
			t.Fatal(err)
		}
	}
}
