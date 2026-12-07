package main

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"github.com/quic-go/quic-go"
)

func TestP2pQuicSignedSSHPortMAC(t *testing.T) {
	shared := make([]byte, 32)
	for i := range shared {
		shared[i] = byte(i)
	}
	keys, err := deriveP2pKeys(
		shared,
		"abcdefghijklmnopqrstuvwxyz",
		"0123456789abcdef0123456789abcdef",
		"p2p",
		"fixed-nonce-for-p2p-quic-test",
	)
	if err != nil {
		t.Fatal(err)
	}
	cands := []p2pCandidate{
		{IP: "192.168.1.42", Port: 54321, Kind: "host"},
		{IP: "203.0.113.5", Port: 41002, Kind: "srflx"},
	}
	mac := keys.signCandidatesWithSSH("h", cands, 2222)
	if !keys.verifyCandidates("h", p2pSignalMsg{T: "p2p", Cands: cands, SSHPort: 2222, Mac: mac}) {
		t.Fatalf("expected valid sshPort MAC to verify")
	}
	if keys.verifyCandidates("h", p2pSignalMsg{T: "p2p", Cands: cands, SSHPort: 22, Mac: mac}) {
		t.Fatalf("expected tampered sshPort to fail MAC verification")
	}
	if keys.verifyCandidates("h", p2pSignalMsg{T: "p2p", Cands: cands, SSHPort: 0, Mac: mac}) {
		t.Fatalf("expected stripped sshPort to fail MAC verification")
	}
}

func runP2pQuicEndToEnd(t *testing.T, mode string, useWrongClientCert bool) {
	t.Helper()

	var udpRelay *fakeUDPRelay
	if mode == "udp" {
		udpRelay = newFakeUDPRelay(t)
	}

	h := startHarness(t, "", func(h *harness) {
		h.relay.p2pCap = mode
	})
	wantSSHPort := targetSSHPort(h.echo.addr())
	h.relay.waitRegistration(1)

	sidRaw := make([]byte, 16)
	_, _ = rand.Read(sidRaw)
	sid := hex.EncodeToString(sidRaw)

	var extra map[string]any
	if udpRelay != nil {
		extra = map[string]any{
			"udp": map[string]any{
				"port":  udpRelay.port,
				"host":  "127.0.0.1",
				"token": b64u.EncodeToString(udpRelay.hostToken[:]),
			},
		}
	}
	ws := h.relay.openSIDExtra(sid, "p2p", pace{Kbps: 1000, BurstKb: 256}, extra)
	defer ws.Close()

	// 1. Read challenge with hostPub + ephPub + hostCert + hostSig.
	var ch struct {
		T        string `json:"t"`
		Nonce    string `json:"nonce"`
		HostPub  string `json:"hostPub"`
		EphPub   string `json:"ephPub"`
		HostCert string `json:"hostCert"`
		HostSig  string `json:"hostSig"`
	}
	_ = ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	if err := ws.ReadJSON(&ch); err != nil {
		t.Fatalf("read challenge: %v", err)
	}
	if ch.T != "challenge" || ch.HostPub == "" || ch.EphPub == "" || ch.HostCert == "" || ch.HostSig == "" {
		t.Fatalf("incomplete ch=p2p challenge: %+v", ch)
	}
	hostPubRaw, err := b64u.DecodeString(ch.HostPub)
	if err != nil || idOf(hostPubRaw) != h.id.hostID {
		t.Fatalf("hostPub mismatch")
	}
	hostCertHash, err := b64u.DecodeString(ch.HostCert)
	if err != nil || len(hostCertHash) != 32 {
		t.Fatalf("invalid hostCert hash")
	}
	hostTranscript := []byte(p2pHostSigPrefix + h.id.hostID + "\n" + sid + "\np2p\n" + ch.Nonce + "\n" + ch.EphPub + "\n" + ch.HostCert)
	hostSigRaw, _ := b64u.DecodeString(ch.HostSig)
	if !ed25519.Verify(ed25519.PublicKey(hostPubRaw), hostTranscript, hostSigRaw) {
		t.Fatalf("invalid hostSig")
	}

	// 2. Generate client ephemeral X25519 + ephemeral mTLS cert, send signed auth.
	clientEphPriv, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	clientEphPubB64 := b64u.EncodeToString(clientEphPriv.PublicKey().Bytes())
	clientCert, clientCertHash, err := generateEphemeralQuicCert()
	if err != nil {
		t.Fatal(err)
	}
	clientCertB64 := b64u.EncodeToString(clientCertHash[:])
	hostEphRaw, _ := b64u.DecodeString(ch.EphPub)
	hostEphPub, err := ecdh.X25519().NewPublicKey(hostEphRaw)
	if err != nil {
		t.Fatal(err)
	}
	shared, err := clientEphPriv.ECDH(hostEphPub)
	if err != nil {
		t.Fatal(err)
	}
	p2pKeys, err := deriveP2pKeys(shared, h.id.hostID, sid, "p2p", ch.Nonce)
	if err != nil {
		t.Fatal(err)
	}

	sessDigest := sha256.Sum256(sessionMessage(h.id.hostID, sid, "p2p", ch.Nonce))
	sessSig, err := ecdsa.SignASN1(rand.Reader, h.app.key, sessDigest[:])
	if err != nil {
		t.Fatal(err)
	}
	p2pDigest := sha256.Sum256(p2pClientMessageWithCerts(
		h.id.hostID, sid, "p2p", ch.Nonce, ch.EphPub, clientEphPubB64, ch.HostCert, clientCertB64,
	))
	p2pSig, err := ecdsa.SignASN1(rand.Reader, h.app.key, p2pDigest[:])
	if err != nil {
		t.Fatal(err)
	}

	if err := ws.WriteJSON(map[string]any{
		"t":          "auth",
		"device":     b64u.EncodeToString(h.app.der),
		"sig":        b64u.EncodeToString(sessSig),
		"ephPub":     clientEphPubB64,
		"clientCert": clientCertB64,
		"p2pSig":     b64u.EncodeToString(p2pSig),
	}); err != nil {
		t.Fatalf("write auth: %v", err)
	}

	// 3. Read `ok` and host's signed `p2p` candidate + sshPort frame.
	var okMsg struct {
		T string `json:"t"`
	}
	if err := ws.ReadJSON(&okMsg); err != nil || okMsg.T != "ok" {
		t.Fatalf("expected ok, got %+v err=%v", okMsg, err)
	}
	var hostSigMsg p2pSignalMsg
	if err := ws.ReadJSON(&hostSigMsg); err != nil {
		t.Fatalf("read host p2p signal: %v", err)
	}
	if !p2pKeys.verifyCandidates("h", hostSigMsg) {
		t.Fatalf("host p2p signal MAC failed")
	}
	if hostSigMsg.SSHPort != wantSSHPort {
		t.Fatalf("sshPort = %d, want %d", hostSigMsg.SSHPort, wantSSHPort)
	}
	var hostCand netip.AddrPort
	for _, cand := range hostSigMsg.Cands {
		addr, err := netip.ParseAddr(cand.IP)
		if err == nil && addr.Unmap().IsLoopback() {
			hostCand = netip.AddrPortFrom(addr.Unmap(), uint16(cand.Port))
			break
		}
	}
	if !hostCand.IsValid() {
		t.Fatalf("expected a loopback candidate from host, got %+v", hostSigMsg.Cands)
	}

	// 4. Open client UDP socket, send signed client candidate, exchange punch PING/PONG on the
	//    EXACT same socket, then dial QUIC over that socket.
	clientUDP, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer clientUDP.Close()
	clientPort := clientUDP.LocalAddr().(*net.UDPAddr).Port
	clientCands := []p2pCandidate{{IP: "127.0.0.1", Port: clientPort, Kind: "host"}}
	if err := ws.WriteJSON(p2pSignalMsg{
		T:     "p2p",
		Cands: clientCands,
		Mac:   p2pKeys.signCandidates("c", clientCands),
	}); err != nil {
		t.Fatalf("write client p2p signal: %v", err)
	}

	var pingNonce [8]byte
	_, _ = rand.Read(pingNonce[:])
	pingPkt := encodePunchPacket(p2pKeys, p2pPunchPing, p2pDirClient, pingNonce)
	if _, err := clientUDP.WriteToUDPAddrPort(pingPkt[:], hostCand); err != nil {
		t.Fatal(err)
	}
	gotPong := false
	_ = clientUDP.SetReadDeadline(time.Now().Add(3 * time.Second))
	var rbuf [2048]byte
	for !gotPong {
		n, _, err := clientUDP.ReadFromUDPAddrPort(rbuf[:])
		if err != nil {
			t.Fatalf("waiting for punch pong: %v", err)
		}
		kind, nonce, ok := decodePunchPacket(p2pKeys, p2pDirHost, rbuf[:n])
		if ok && kind == p2pPunchPong && nonce == pingNonce {
			gotPong = true
		}
	}
	_ = clientUDP.SetReadDeadline(time.Time{})

	// 5. Dial QUIC with TLS 1.3 mTLS on the same clientUDP socket.
	presentedCert := clientCert
	if useWrongClientCert {
		wrongCert, _, err := generateEphemeralQuicCert()
		if err != nil {
			t.Fatal(err)
		}
		presentedCert = wrongCert
	}
	clientTr := &quic.Transport{Conn: clientUDP}
	defer clientTr.Close()
	clientTLS := &tls.Config{
		MinVersion:         tls.VersionTLS13,
		NextProtos:         []string{p2pQuicALPN},
		ServerName:         "miffan-p2p",
		InsecureSkipVerify: true,
		Certificates:       []tls.Certificate{presentedCert},
		VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				return errors.New("missing server cert")
			}
			got := sha256.Sum256(rawCerts[0])
			if subtle.ConstantTimeCompare(got[:], hostCertHash) != 1 {
				return errors.New("server cert fingerprint mismatch")
			}
			return nil
		},
	}

	dialCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	qconn, err := clientTr.Dial(dialCtx, net.UDPAddrFromAddrPort(hostCand), clientTLS, &quic.Config{
		KeepAlivePeriod: 5 * time.Second,
		MaxIdleTimeout:  15 * time.Second,
	})
	if useWrongClientCert {
		// In TLS 1.3 over QUIC, the client completes its local handshake as soon as it sends
		// Finished, 0.5 RTT before the server validates the client cert and sends CONNECTION_CLOSE.
		// Verify that either Dial fails immediately OR the connection is terminated before any stream works.
		if err == nil {
			defer qconn.CloseWithError(0, "unexpected")
			st, serr := qconn.OpenStreamSync(dialCtx)
			if serr == nil {
				_, _ = st.Write([]byte("probe"))
				_ = st.Close()
				buf := make([]byte, 16)
				_, serr = st.Read(buf)
			}
			if serr == nil {
				t.Fatalf("expected QUIC mTLS session with wrong client cert to be rejected by server")
			}
		}
		return
	}
	if err != nil {
		t.Fatalf("QUIC dial failed: %v", err)
	}
	defer qconn.CloseWithError(0, "test done")

	// 6. Verify the short-lived `ch=p2p` signaling WS is closed immediately by connector!
	_ = ws.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, _, wsErr := ws.ReadMessage()
	if wsErr == nil {
		t.Fatalf("expected ch=p2p WebSocket to close immediately after QUIC connect")
	}
	var ce *websocket.CloseError
	if errors.As(wsErr, &ce) && ce.Code != websocket.CloseNormalClosure {
		t.Fatalf("expected 1000 close on ch=p2p, got %v", ce)
	}

	// 7. Multiplex 3 concurrent bidirectional QUIC streams against local TCP echo target!
	var wg sync.WaitGroup
	errs := make(chan error, 3)
	for i := 0; i < 3; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			st, err := qconn.OpenStreamSync(context.Background())
			if err != nil {
				errs <- err
				return
			}
			payload := bytes.Repeat([]byte{byte('A' + idx)}, 64*1024+idx*137)
			if _, err := st.Write(payload); err != nil {
				errs <- err
				return
			}
			if err := st.Close(); err != nil {
				errs <- err
				return
			}
			got, err := io.ReadAll(st)
			if err != nil {
				errs <- err
				return
			}
			if !bytes.Equal(got, payload) {
				errs <- errors.New("echo mismatch")
				return
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatalf("multiplexed QUIC stream failed: %v", err)
		}
	}
}

func TestP2pQuicTunnelBunUdpMode(t *testing.T) {
	runP2pQuicEndToEnd(t, "udp", false)
}

func TestP2pQuicTunnelWorkersSignalMode(t *testing.T) {
	runP2pQuicEndToEnd(t, "signal", false)
}

func TestP2pQuicTunnelRejectsWrongClientCert(t *testing.T) {
	runP2pQuicEndToEnd(t, "signal", true)
}

func TestResolveRelayUDPTargets(t *testing.T) {
	ctx := context.Background()
	v4 := resolveRelayUDPTargets(ctx, "127.0.0.1", 8444)
	if len(v4) != 1 || v4[0].String() != "127.0.0.1:8444" {
		t.Fatalf("unexpected v4 targets: %v", v4)
	}
	v6 := resolveRelayUDPTargets(ctx, "[::1]", 8444)
	if len(v6) != 1 || v6[0].String() != "[::1]:8444" {
		t.Fatalf("unexpected v6 targets: %v", v6)
	}
	if bad := resolveRelayUDPTargets(ctx, "127.0.0.1", 0); len(bad) != 0 {
		t.Fatalf("expected empty for port 0, got %v", bad)
	}
}

var _ = json.Marshal
