package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	p2pHKDFInfo        = "miffan-p2p/v1"
	p2pCandsMacPrefix  = "miffan-p2p/v1 cands\n"
	p2pPunchSize       = 53
	p2pPunchPing  byte = 0x01
	p2pPunchPong  byte = 0x02
	p2pDirClient  byte = 'C'
	p2pDirHost    byte = 'H'

	p2pMaxCandidates        = 12
	p2pMaxTrackedCandidates = 16
	p2pMaxPongPerSec        = 20
	p2pMaxPendingPings      = 64
	p2pDefaultDirectTimeout = 2500 * time.Millisecond
	p2pDefaultKeepalive     = 1000 * time.Millisecond
	p2pWatchdogTick         = 500 * time.Millisecond
	p2pSwitchHysteresis     = 3 * time.Second
	p2pSwitchMinImproveMs   = 15
	p2pRepunchCooldown      = 15 * time.Second
	p2pMaxRepunchCycles     = 3
)

var (
	p2pPunchMagic  = [4]byte{0x10, 'M', 'F', 'P'}
	p2pBurstDelays = []time.Duration{
		0,
		150 * time.Millisecond,
		350 * time.Millisecond,
		700 * time.Millisecond,
		1200 * time.Millisecond,
		2000 * time.Millisecond,
		3500 * time.Millisecond,
		5500 * time.Millisecond,
		8000 * time.Millisecond,
	}
)

type p2pKeys struct {
	c2hToken    [dgramTokenSize]byte
	h2cToken    [dgramTokenSize]byte
	punchMacKey [32]byte
	sessionTag  [8]byte
}

// deriveP2pKeys implements RFC 5869 HKDF-SHA256 matching PROTOCOL §5.6 and Kotlin RelayP2pCrypto.
func deriveP2pKeys(sharedSecret []byte, hostID, sid, ch, nonce string) (*p2pKeys, error) {
	if len(sharedSecret) != 32 {
		return nil, errors.New("shared secret must be 32 bytes")
	}
	var acc byte
	for _, b := range sharedSecret {
		acc |= b
	}
	if acc == 0 {
		return nil, errors.New("all-zero shared secret")
	}

	salt := sha256.Sum256([]byte(hostID + "\n" + sid + "\n" + ch + "\n" + nonce))
	extract := hmac.New(sha256.New, salt[:])
	extract.Write(sharedSecret)
	prk := extract.Sum(nil)

	info := []byte(p2pHKDFInfo)
	expand1 := hmac.New(sha256.New, prk)
	expand1.Write(info)
	expand1.Write([]byte{0x01})
	t1 := expand1.Sum(nil)

	expand2 := hmac.New(sha256.New, prk)
	expand2.Write(t1)
	expand2.Write(info)
	expand2.Write([]byte{0x02})
	t2 := expand2.Sum(nil)

	k := &p2pKeys{}
	copy(k.c2hToken[:], t1[0:16])
	copy(k.h2cToken[:], t1[16:32])
	copy(k.punchMacKey[:], t2[0:32])

	tagHash := sha256.New()
	tagHash.Write(k.punchMacKey[:])
	tagHash.Write([]byte("tag"))
	copy(k.sessionTag[:], tagHash.Sum(nil)[:8])
	return k, nil
}

type p2pCandidate struct {
	IP   string `json:"ip"`
	Port int    `json:"port"`
	Kind string `json:"kind"`
}

type p2pSignalMsg struct {
	T       string         `json:"t"`
	Cands   []p2pCandidate `json:"cands"`
	SSHPort int            `json:"sshPort,omitempty"`
	Mac     string         `json:"mac"`
}

func canonicalCandidates(cands []p2pCandidate) string {
	if len(cands) == 0 {
		return ""
	}
	var sb strings.Builder
	for i, c := range cands {
		if i > 0 {
			sb.WriteByte('\n')
		}
		fmt.Fprintf(&sb, "%s|%s|%d", c.Kind, c.IP, c.Port)
	}
	return sb.String()
}

func (k *p2pKeys) signCandidates(role string, cands []p2pCandidate) string {
	return k.signCandidatesWithSSH(role, cands, 0)
}

func (k *p2pKeys) signCandidatesWithSSH(role string, cands []p2pCandidate, sshPort int) string {
	mac := hmac.New(sha256.New, k.punchMacKey[:])
	mac.Write([]byte(p2pCandsMacPrefix))
	mac.Write([]byte(role))
	mac.Write([]byte("\n"))
	mac.Write([]byte(canonicalCandidates(cands)))
	if sshPort > 0 && sshPort <= 65535 {
		mac.Write([]byte("\nssh:"))
		mac.Write([]byte(strconv.Itoa(sshPort)))
	}
	return b64u.EncodeToString(mac.Sum(nil))
}

func (k *p2pKeys) verifyCandidates(role string, msg p2pSignalMsg) bool {
	if msg.T != "p2p" || msg.Mac == "" || msg.SSHPort < 0 || msg.SSHPort > 65535 {
		return false
	}
	got, err := b64u.DecodeString(msg.Mac)
	if err != nil || len(got) != sha256.Size {
		return false
	}
	mac := hmac.New(sha256.New, k.punchMacKey[:])
	mac.Write([]byte(p2pCandsMacPrefix))
	mac.Write([]byte(role))
	mac.Write([]byte("\n"))
	mac.Write([]byte(canonicalCandidates(msg.Cands)))
	if msg.SSHPort > 0 {
		mac.Write([]byte("\nssh:"))
		mac.Write([]byte(strconv.Itoa(msg.SSHPort)))
	}
	return hmac.Equal(got, mac.Sum(nil))
}

func encodePunchPacket(keys *p2pKeys, kind, dir byte, nonce [8]byte) [p2pPunchSize]byte {
	var pkt [p2pPunchSize]byte
	copy(pkt[0:4], p2pPunchMagic[:])
	pkt[4] = kind
	copy(pkt[5:13], keys.sessionTag[:])
	copy(pkt[13:21], nonce[:])
	mac := hmac.New(sha256.New, keys.punchMacKey[:])
	mac.Write(pkt[:21])
	mac.Write([]byte{dir})
	copy(pkt[21:53], mac.Sum(nil))
	return pkt
}

func decodePunchPacket(keys *p2pKeys, expectedDir byte, pkt []byte) (kind byte, nonce [8]byte, ok bool) {
	if len(pkt) != p2pPunchSize || !bytes.Equal(pkt[0:4], p2pPunchMagic[:]) {
		return 0, nonce, false
	}
	kind = pkt[4]
	if kind != p2pPunchPing && kind != p2pPunchPong {
		return 0, nonce, false
	}
	if !bytes.Equal(pkt[5:13], keys.sessionTag[:]) {
		return 0, nonce, false
	}
	mac := hmac.New(sha256.New, keys.punchMacKey[:])
	mac.Write(pkt[:21])
	mac.Write([]byte{expectedDir})
	if !hmac.Equal(pkt[21:53], mac.Sum(nil)) {
		return 0, nonce, false
	}
	copy(nonce[:], pkt[13:21])
	return kind, nonce, true
}

func isAllowedCandidateAddr(addr netip.Addr, allowLoopback bool) bool {
	if !addr.IsValid() {
		return false
	}
	addr = addr.Unmap()
	if addr.IsUnspecified() || addr.IsMulticast() || addr.IsLinkLocalUnicast() || addr.IsLinkLocalMulticast() {
		return false
	}
	if addr.IsLoopback() {
		return allowLoopback
	}
	if addr.Is6() {
		// Allow global unicast (2000::/3) and ULA (fc00::/7, includes Tailscale fd7a:115c:a1e0::/48).
		b0 := addr.As16()[0]
		isGlobal := (b0 & 0xe0) == 0x20
		isULA := (b0 & 0xfe) == 0xfc
		return isGlobal || isULA
	}
	return true
}

func isVirtualBridgeIface(name string) bool {
	n := strings.ToLower(strings.TrimSpace(name))
	for _, prefix := range []string{
		"docker", "br-", "veth", "virbr", "vmnet", "vboxnet",
		"cni", "flannel", "podman", "kube", "wsl", "vethernet",
	} {
		if strings.HasPrefix(n, prefix) {
			return true
		}
	}
	return false
}

func isTailscaleAddr(addr netip.Addr) bool {
	addr = addr.Unmap()
	if addr.Is4() {
		b := addr.As4()
		return b[0] == 100 && b[1] >= 64 && b[1] <= 127
	}
	if addr.Is6() {
		b := addr.As16()
		return b[0] == 0xfd && b[1] == 0x7a && b[2] == 0x11 && b[3] == 0x5c && b[4] == 0xa1 && b[5] == 0xe0
	}
	return false
}

func candidatePriority(ifaceName string, addr netip.Addr, allowLoopback bool) int {
	addr = addr.Unmap()
	if isTailscaleAddr(addr) || (allowLoopback && addr.IsLoopback()) {
		return 0
	}
	if isVirtualBridgeIface(ifaceName) {
		return 4
	}
	if addr.Is4() {
		return 1
	}
	if addr.Is6() {
		b0 := addr.As16()[0]
		if (b0 & 0xe0) == 0x20 {
			return 1
		}
		if (b0 & 0xfe) == 0xfc {
			return 2
		}
	}
	return 3
}

func gatherLocalCandidates(localPort int, srflx *netip.AddrPort, allowLoopback bool) []p2pCandidate {
	if localPort <= 0 || localPort > 65535 {
		return nil
	}
	type rankedCand struct {
		ip       string
		priority int
	}
	seenHost := make(map[string]bool)
	var ranked []rankedCand

	if ifaces, err := net.Interfaces(); err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 {
				continue
			}
			if iface.Flags&net.FlagLoopback != 0 && !allowLoopback {
				continue
			}
			addrs, err := iface.Addrs()
			if err != nil {
				continue
			}
			for _, a := range addrs {
				var ip net.IP
				switch v := a.(type) {
				case *net.IPNet:
					ip = v.IP
				case *net.IPAddr:
					ip = v.IP
				}
				if ip == nil {
					continue
				}
				parsed, ok := netip.AddrFromSlice(ip)
				if !ok {
					continue
				}
				parsed = parsed.Unmap().WithZone("")
				if !isAllowedCandidateAddr(parsed, allowLoopback) {
					continue
				}
				s := parsed.String()
				if seenHost[s] {
					continue
				}
				seenHost[s] = true
				ranked = append(ranked, rankedCand{
					ip:       s,
					priority: candidatePriority(iface.Name, parsed, allowLoopback),
				})
			}
		}
	}

	sort.SliceStable(ranked, func(i, j int) bool {
		return ranked[i].priority < ranked[j].priority
	})

	seen := make(map[string]bool, p2pMaxCandidates)
	out := make([]p2pCandidate, 0, p2pMaxCandidates)
	add := func(ip string, port int, kind string) {
		if len(out) >= p2pMaxCandidates || port <= 0 || port > 65535 {
			return
		}
		key := fmt.Sprintf("%s:%d", ip, port)
		if seen[key] {
			return
		}
		seen[key] = true
		out = append(out, p2pCandidate{IP: ip, Port: port, Kind: kind})
	}

	// Reserve room for srflx if present by keeping host candidates <= p2pMaxCandidates-1.
	hostLimit := p2pMaxCandidates
	if srflx != nil && srflx.IsValid() {
		hostLimit = p2pMaxCandidates - 1
	}
	for _, rc := range ranked {
		if len(out) >= hostLimit {
			break
		}
		add(rc.ip, localPort, "host")
	}

	if srflx != nil && srflx.IsValid() {
		addr := srflx.Addr().Unmap().WithZone("")
		if isAllowedCandidateAddr(addr, allowLoopback) {
			add(addr.String(), int(srflx.Port()), "srflx")
		}
	}
	return out
}

func filterRemoteCandidates(cands []p2pCandidate, allowLoopback bool) []netip.AddrPort {
	if len(cands) == 0 {
		return nil
	}
	limit := len(cands)
	if limit > p2pMaxCandidates {
		limit = p2pMaxCandidates
	}
	seen := make(map[netip.AddrPort]bool, limit)
	out := make([]netip.AddrPort, 0, limit)
	for i := 0; i < limit; i++ {
		c := cands[i]
		if c.Port <= 0 || c.Port > 65535 {
			continue
		}
		addr, err := netip.ParseAddr(strings.TrimSpace(c.IP))
		if err != nil {
			continue
		}
		addr = addr.Unmap()
		if !isAllowedCandidateAddr(addr, allowLoopback) {
			continue
		}
		ap := netip.AddrPortFrom(addr, uint16(c.Port))
		if seen[ap] {
			continue
		}
		seen[ap] = true
		out = append(out, ap)
	}
	return out
}

type p2pActivePeer struct {
	addr       netip.AddrPort
	rttMs      int64
	promotedAt time.Time
}

type p2pPendingPing struct {
	target netip.AddrPort
	sentAt time.Time
}

type p2pManager struct {
	keys          *p2pKeys
	conn          *net.UDPConn
	writeFn       func([]byte, netip.AddrPort) error
	relayAddr     netip.AddrPort
	allowLoopback bool
	log           *logger
	short         string

	directTimeout time.Duration
	keepalive     time.Duration
	p2pOnly       bool
	onDirectActive func()
	onDirectLost   func()

	active              atomic.Pointer[p2pActivePeer]
	lastDirectRecv      atomic.Int64
	lastDirectActivity  atomic.Int64
	hasRemoteCands      atomic.Bool
	everActive          atomic.Bool
	repliedToClientPing atomic.Bool

	wakeCh chan struct{}

	mu              sync.Mutex
	candidates      []netip.AddrPort
	candSet         map[netip.AddrPort]bool
	pendingPings    map[[8]byte]p2pPendingPing
	pongWindowStart time.Time
	pongCount       int
	burstNeeded     bool
	repunchCount    int
	lastRepunchAt   time.Time
}

func newP2pManager(keys *p2pKeys, conn *net.UDPConn, relayAddr netip.AddrPort, allowLoopback bool, log *logger, short string) *p2pManager {
	return &p2pManager{
		keys:          keys,
		conn:          conn,
		relayAddr:     relayAddr,
		allowLoopback: allowLoopback,
		log:           log,
		short:         short,
		directTimeout: p2pDefaultDirectTimeout,
		keepalive:     p2pDefaultKeepalive,
		wakeCh:        make(chan struct{}, 1),
		candSet:       make(map[netip.AddrPort]bool),
		pendingPings:  make(map[[8]byte]p2pPendingPing),
	}
}

func (m *p2pManager) activePeer() (netip.AddrPort, bool) {
	p := m.active.Load()
	if p == nil {
		return netip.AddrPort{}, false
	}
	return p.addr, true
}

func (m *p2pManager) markDirectMediaRecv(src netip.AddrPort) {
	src = netip.AddrPortFrom(src.Addr().Unmap().WithZone(""), src.Port())
	now := time.Now().UnixNano()
	m.lastDirectActivity.Store(now)
	if p := m.active.Load(); p != nil {
		if p.addr == src {
			m.lastDirectRecv.Store(now)
		}
		return
	}
	if isAllowedCandidateAddr(src.Addr(), m.allowLoopback) {
		m.mu.Lock()
		added := m.addCandidateLocked(src)
		m.hasRemoteCands.Store(true)
		if added {
			m.burstNeeded = true
		}
		m.mu.Unlock()
		if added {
			m.wake()
		}
	}
}

func (m *p2pManager) markDirectSend() {
	m.lastDirectActivity.Store(time.Now().UnixNano())
}

func (m *p2pManager) hasRecentDirectActivity(window time.Duration) bool {
	if m.active.Load() == nil {
		return false
	}
	last := m.lastDirectActivity.Load()
	if last == 0 {
		return false
	}
	return time.Since(time.Unix(0, last)) <= window
}

func (m *p2pManager) wake() {
	select {
	case m.wakeCh <- struct{}{}:
	default:
	}
}

func (m *p2pManager) addCandidateLocked(ap netip.AddrPort) bool {
	if !ap.IsValid() || m.candSet[ap] || len(m.candidates) >= p2pMaxTrackedCandidates {
		return false
	}
	m.candSet[ap] = true
	m.candidates = append(m.candidates, ap)
	return true
}

// tryHandleSignal inspects an incoming text frame on the session control socket.
// Returns true if the message was a `{"t":"p2p",...}` signaling frame (valid or rejected MAC).
func (m *p2pManager) tryHandleSignal(raw []byte) bool {
	var msg p2pSignalMsg
	if json.Unmarshal(raw, &msg) != nil || msg.T != "p2p" {
		return false
	}
	if !m.keys.verifyCandidates("c", msg) {
		if m.log != nil {
			m.log.printf("session %s: ignored p2p signal with invalid MAC", m.short)
		}
		return true
	}
	m.hasRemoteCands.Store(true)
	filtered := filterRemoteCandidates(msg.Cands, m.allowLoopback)
	if len(filtered) == 0 {
		return true
	}
	m.mu.Lock()
	added := false
	for _, ap := range filtered {
		if m.addCandidateLocked(ap) {
			added = true
		}
	}
	if added || m.active.Load() == nil {
		m.burstNeeded = true
	}
	m.mu.Unlock()
	m.wake()
	return true
}

func (m *p2pManager) writePacket(pkt []byte, target netip.AddrPort) {
	if m.writeFn != nil {
		_ = m.writeFn(pkt, target)
		return
	}
	if m.conn != nil {
		_, _ = m.conn.WriteToUDPAddrPort(pkt, target)
	}
}

func (m *p2pManager) sendPing(target netip.AddrPort) {
	var nonce [8]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return
	}
	now := time.Now()
	m.mu.Lock()
	if len(m.pendingPings) >= p2pMaxPendingPings {
		for k, v := range m.pendingPings {
			if now.Sub(v.sentAt) > 10*time.Second {
				delete(m.pendingPings, k)
			}
		}
		if len(m.pendingPings) >= p2pMaxPendingPings {
			for k := range m.pendingPings {
				delete(m.pendingPings, k)
				break
			}
		}
	}
	m.pendingPings[nonce] = p2pPendingPing{target: target, sentAt: now}
	m.mu.Unlock()

	pkt := encodePunchPacket(m.keys, p2pPunchPing, p2pDirHost, nonce)
	m.writePacket(pkt[:], target)
}

func (m *p2pManager) handlePunchPacket(pkt []byte, src netip.AddrPort) bool {
	src = netip.AddrPortFrom(src.Addr().Unmap().WithZone(""), src.Port())
	kind, nonce, ok := decodePunchPacket(m.keys, p2pDirClient, pkt)
	if !ok {
		return false
	}
	if !isAllowedCandidateAddr(src.Addr(), m.allowLoopback) {
		return true
	}
	now := time.Now()
	switch kind {
	case p2pPunchPing:
		allowReply := false
		shouldPingBack := false
		wakeBurst := false
		cur := m.active.Load()
		m.mu.Lock()
		if now.Sub(m.pongWindowStart) >= time.Second {
			m.pongWindowStart = now
			m.pongCount = 0
		}
		if m.pongCount < p2pMaxPongPerSec {
			m.pongCount++
			allowReply = true
		}
		added := m.addCandidateLocked(src)
		m.hasRemoteCands.Store(true)
		if cur == nil && added {
			m.burstNeeded = true
			wakeBurst = true
		}
		if allowReply && (cur == nil || cur.addr != src) {
			shouldPingBack = true
		}
		m.mu.Unlock()

		if wakeBurst {
			m.wake()
		}
		if cur != nil && cur.addr == src {
			m.lastDirectRecv.Store(now.UnixNano())
			m.lastDirectActivity.Store(now.UnixNano())
		}
		if allowReply {
			pong := encodePunchPacket(m.keys, p2pPunchPong, p2pDirHost, nonce)
			m.writePacket(pong[:], src)
			m.repliedToClientPing.Store(true)
		}
		if shouldPingBack {
			m.sendPing(src)
		}
		return true

	case p2pPunchPong:
		m.mu.Lock()
		pending, found := m.pendingPings[nonce]
		if found {
			delete(m.pendingPings, nonce)
		}
		m.mu.Unlock()
		if !found {
			return true
		}
		rttMs := now.Sub(pending.sentAt).Milliseconds()
		if rttMs < 0 {
			rttMs = 0
		}
		prevRecv := m.lastDirectRecv.Load()
		cur := m.active.Load()
		if cur == nil {
			m.lastDirectRecv.Store(now.UnixNano())
			m.lastDirectActivity.Store(now.UnixNano())
			firstActive := !m.everActive.Swap(true)
			m.active.Store(&p2pActivePeer{addr: src, rttMs: rttMs, promotedAt: now})
			if m.log != nil {
				m.log.printf("session %s: P2P direct active peer=%s rtt=%dms", m.short, src.String(), rttMs)
			}
			if firstActive && m.onDirectActive != nil {
				m.onDirectActive()
			}
		} else if cur.addr == src {
			m.lastDirectRecv.Store(now.UnixNano())
			m.lastDirectActivity.Store(now.UnixNano())
			m.active.Store(&p2pActivePeer{addr: src, rttMs: rttMs, promotedAt: cur.promotedAt})
		} else {
			betterRtt := now.Sub(cur.promotedAt) >= p2pSwitchHysteresis && rttMs+p2pSwitchMinImproveMs < cur.rttMs
			staleCur := prevRecv > 0 && now.Sub(time.Unix(0, prevRecv)) >= 2*m.keepalive
			if betterRtt || staleCur {
				m.lastDirectRecv.Store(now.UnixNano())
				m.lastDirectActivity.Store(now.UnixNano())
				m.active.Store(&p2pActivePeer{addr: src, rttMs: rttMs, promotedAt: now})
				if m.log != nil {
					m.log.printf("session %s: P2P direct switched peer=%s rtt=%dms", m.short, src.String(), rttMs)
				}
			}
		}
		return true
	}
	return false
}

func (m *p2pManager) snapshotCandidates() []netip.AddrPort {
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.candidates) == 0 {
		return nil
	}
	out := make([]netip.AddrPort, len(m.candidates))
	copy(out, m.candidates)
	return out
}

func (m *p2pManager) run(ctx context.Context) {
	watchdog := time.NewTicker(p2pWatchdogTick)
	defer watchdog.Stop()
	keepalive := time.NewTicker(m.keepalive)
	defer keepalive.Stop()

	var burstTimer *time.Timer
	var burstCh <-chan time.Time
	burstIdx := -1
	burstStart := time.Time{}

	stopBurst := func() {
		if burstTimer != nil {
			if !burstTimer.Stop() {
				select {
				case <-burstTimer.C:
				default:
				}
			}
			burstTimer = nil
		}
		burstCh = nil
		burstIdx = -1
	}
	defer stopBurst()

	scheduleBurstStep := func() {
		if burstIdx < 0 || burstIdx >= len(p2pBurstDelays) {
			stopBurst()
			return
		}
		wait := time.Until(burstStart.Add(p2pBurstDelays[burstIdx]))
		if wait < 0 {
			wait = 0
		}
		if burstTimer == nil {
			burstTimer = time.NewTimer(wait)
		} else {
			if !burstTimer.Stop() {
				select {
				case <-burstTimer.C:
				default:
				}
			}
			burstTimer.Reset(wait)
		}
		burstCh = burstTimer.C
	}

	startBurst := func() {
		burstStart = time.Now()
		burstIdx = 0
		scheduleBurstStep()
	}

	for {
		select {
		case <-ctx.Done():
			return

		case <-m.wakeCh:
			m.mu.Lock()
			need := m.burstNeeded
			m.burstNeeded = false
			m.mu.Unlock()
			if need && m.active.Load() == nil {
				startBurst()
			}

		case <-burstCh:
			if m.active.Load() != nil {
				stopBurst()
				continue
			}
			for _, ap := range m.snapshotCandidates() {
				m.sendPing(ap)
			}
			burstIdx++
			scheduleBurstStep()

		case <-keepalive.C:
			if p := m.active.Load(); p != nil {
				m.sendPing(p.addr)
			}

		case <-watchdog.C:
			p := m.active.Load()
			if p == nil {
				continue
			}
			last := m.lastDirectRecv.Load()
			if last > 0 && time.Since(time.Unix(0, last)) > m.directTimeout {
				m.active.Store(nil)
				if m.p2pOnly {
					if m.log != nil {
						m.log.printf("session %s: P2P direct lost (p2p-only), closing", m.short)
					}
					if m.onDirectLost != nil {
						m.onDirectLost()
					}
					return
				}
				if m.log != nil {
					m.log.printf("session %s: P2P direct lost, falling back to relay", m.short)
				}
				m.mu.Lock()
				canRepunch := m.repunchCount < p2pMaxRepunchCycles &&
					(m.lastRepunchAt.IsZero() || time.Since(m.lastRepunchAt) >= p2pRepunchCooldown)
				if canRepunch && len(m.candidates) > 0 {
					m.repunchCount++
					m.lastRepunchAt = time.Now()
					m.mu.Unlock()
					startBurst()
				} else {
					m.mu.Unlock()
				}
			}
		}
	}
}
