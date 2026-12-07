package me.rerere.workspace.relay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages P2P UDP candidate discovery, HMAC-authenticated hole punching, RTT measurement,
 * lock-free active direct peer promotion, and 2.5s direct silence failback to relay (PROTOCOL §5.6).
 */
internal class RelayP2pPuncher(
    val keys: RelayP2pKeys,
    private val udpSocket: DatagramSocket,
    private val allowLoopback: Boolean,
    private val directTimeoutMillis: Long = DEFAULT_DIRECT_TIMEOUT_MILLIS,
    private val keepaliveIntervalMillis: Long = DEFAULT_KEEPALIVE_INTERVAL_MILLIS,
    private val onDirectLost: (() -> Unit)? = null,
) {
    internal data class ActivePeer(
        val addr: InetSocketAddress,
        val displayAddress: String,
        val rttMillis: Long?,
        val promotedNanos: Long,
    )

    private data class PendingPing(val target: InetSocketAddress, val sentNanos: Long)

    @Volatile
    var activeDirect: ActivePeer? = null
        private set

    @Volatile
    var lastActiveDirectAddr: InetSocketAddress? = null
        private set

    @Volatile
    var repliedToHostPing: Boolean = false
        private set

    @Volatile
    private var lastDirectRecvNanos: Long = 0L

    @Volatile
    private var lastDirectActivityNanos: Long = 0L

    private val _path = MutableStateFlow<RelayDatagramPath>(RelayDatagramPath.Relay)
    val path: StateFlow<RelayDatagramPath> = _path.asStateFlow()

    private val lock = Any()
    private val candidates = ArrayList<InetSocketAddress>()
    private val candidateKeys = HashSet<String>()
    private val pendingPings = LinkedHashMap<Long, PendingPing>()
    private val random = SecureRandom()
    private var pongWindowStartNanos = 0L
    private var pongCount = 0
    private var repunchCount = 0
    private var lastRepunchNanos = 0L
    private var closed = false
    private var scheduler: ScheduledExecutorService? = null
    private val burstFutures = ArrayList<ScheduledFuture<*>>()

    fun start() {
        synchronized(lock) {
            if (closed || scheduler != null) return
            val exec = Executors.newSingleThreadScheduledExecutor(ThreadFactory { r ->
                Thread(r, "RelayP2pPuncher").apply { isDaemon = true }
            })
            scheduler = exec
            val watchdogTick = minOf(WATCHDOG_TICK_MILLIS, (directTimeoutMillis / 4).coerceAtLeast(50L))
            exec.scheduleAtFixedRate(::onWatchdogTick, watchdogTick, watchdogTick, TimeUnit.MILLISECONDS)
            exec.scheduleAtFixedRate(::onKeepaliveTick, keepaliveIntervalMillis, keepaliveIntervalMillis, TimeUnit.MILLISECONDS)
            if (candidates.isNotEmpty() && activeDirect == null) {
                scheduleBurstLocked(exec)
            }
        }
    }

    fun close() {
        val exec: ScheduledExecutorService?
        synchronized(lock) {
            if (closed) return
            closed = true
            cancelBurstLocked()
            activeDirect = null
            lastActiveDirectAddr = null
            _path.value = RelayDatagramPath.Relay
            exec = scheduler
            scheduler = null
        }
        exec?.shutdownNow()
    }

    fun markDirectMediaRecv(src: InetSocketAddress) {
        val now = System.nanoTime()
        lastDirectActivityNanos = now
        val cur = activeDirect
        if (cur != null && sameEndpoint(cur.addr, src)) {
            lastDirectRecvNanos = now
        }
    }

    fun markDirectSend() {
        lastDirectActivityNanos = System.nanoTime()
    }

    fun hasRecentDirectActivity(windowMillis: Long): Boolean {
        if (activeDirect == null) return false
        val last = lastDirectActivityNanos
        if (last == 0L) return false
        return (System.nanoTime() - last) <= windowMillis * 1_000_000L
    }

    /** Handles an incoming post-`ok` text frame from the connector (`role = "h"`). */
    fun handleControlText(text: String) {
        val signal = runCatching { relayJson.decodeFromString<RelayP2pSignal>(text) }.getOrNull() ?: return
        if (signal.t != "p2p") return
        if (!RelayP2pCrypto.verifyCandidates(keys, "h", signal.cands, signal.mac)) return
        val remote = filterRemoteCandidates(signal.cands, allowLoopback)
        if (remote.isEmpty()) return
        var execToStart: ScheduledExecutorService? = null
        synchronized(lock) {
            if (closed) return
            var added = false
            for (ep in remote) {
                if (addCandidateLocked(ep)) added = true
            }
            if ((added || activeDirect == null) && scheduler != null) {
                execToStart = scheduler
                scheduleBurstLocked(scheduler!!)
            }
        }
        // If start() hasn't run yet, candidates are already queued and will fire on start().
        if (execToStart == null) {
            remote.forEach { sendPing(it) }
        }
    }

    fun handlePunchPacket(packet: ByteArray, length: Int, src: InetSocketAddress): Boolean {
        val decoded = RelayP2pCrypto.decodePunchPacket(keys, RelayP2pCrypto.DIR_HOST, packet, length) ?: return false
        if (!isAllowedCandidateAddress(src.address, allowLoopback)) return true
        val now = System.nanoTime()
        when (decoded.kind) {
            RelayP2pCrypto.PUNCH_PING -> {
                var allowReply = false
                var pingBack = false
                val cur = activeDirect
                synchronized(lock) {
                    if (closed) return true
                    if (now - pongWindowStartNanos >= 1_000_000_000L) {
                        pongWindowStartNanos = now
                        pongCount = 0
                    }
                    if (pongCount < MAX_PONG_PER_SEC) {
                        pongCount++
                        allowReply = true
                    }
                    addCandidateLocked(src)
                    if (allowReply && (cur == null || !sameEndpoint(cur.addr, src))) {
                        pingBack = true
                    }
                }
                if (cur != null && sameEndpoint(cur.addr, src)) {
                    lastDirectRecvNanos = now
                    lastDirectActivityNanos = now
                }
                if (allowReply) {
                    val pong = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PONG, RelayP2pCrypto.DIR_CLIENT, decoded.nonce)
                    if (runCatching { udpSocket.send(DatagramPacket(pong, pong.size, src)) }.isSuccess) {
                        repliedToHostPing = true
                    }
                }
                if (pingBack) {
                    sendPing(src)
                }
                return true
            }

            RelayP2pCrypto.PUNCH_PONG -> {
                val nonceKey = nonceToLong(decoded.nonce)
                val display = formatEndpoint(src)
                synchronized(lock) {
                    if (closed) return true
                    val pending = pendingPings.remove(nonceKey) ?: return true
                    val rttMs = ((now - pending.sentNanos) / 1_000_000L).coerceAtLeast(0L)
                    val prevRecvNanos = lastDirectRecvNanos
                    val cur = activeDirect
                    when {
                        cur == null -> {
                            lastDirectRecvNanos = now
                            lastDirectActivityNanos = now
                            activeDirect = ActivePeer(src, display, rttMs, now)
                            lastActiveDirectAddr = src
                            _path.value = RelayDatagramPath.P2pDirect(display, rttMs)
                            cancelBurstLocked()
                        }
                        sameEndpoint(cur.addr, src) -> {
                            lastDirectRecvNanos = now
                            lastDirectActivityNanos = now
                            activeDirect = cur.copy(rttMillis = rttMs)
                            lastActiveDirectAddr = src
                            _path.value = RelayDatagramPath.P2pDirect(cur.displayAddress, rttMs)
                        }
                        else -> {
                            val betterRtt = now - cur.promotedNanos >= SWITCH_HYSTERESIS_NANOS &&
                                rttMs + SWITCH_MIN_IMPROVE_MILLIS < (cur.rttMillis ?: Long.MAX_VALUE)
                            val staleCur = prevRecvNanos > 0L && now - prevRecvNanos >= 2L * keepaliveIntervalMillis * 1_000_000L
                            if (betterRtt || staleCur) {
                                lastDirectRecvNanos = now
                                lastDirectActivityNanos = now
                                activeDirect = ActivePeer(src, display, rttMs, now)
                                lastActiveDirectAddr = src
                                _path.value = RelayDatagramPath.P2pDirect(display, rttMs)
                            }
                        }
                    }
                }
                return true
            }
        }
        return false
    }

    private fun sendPing(target: InetSocketAddress) {
        val nonce = ByteArray(8).also { random.nextBytes(it) }
        val key = nonceToLong(nonce)
        val now = System.nanoTime()
        synchronized(lock) {
            if (closed) return
            if (pendingPings.size >= MAX_PENDING_PINGS) {
                val iter = pendingPings.entries.iterator()
                while (iter.hasNext() && pendingPings.size >= MAX_PENDING_PINGS) {
                    val e = iter.next()
                    if (now - e.value.sentNanos > 10_000_000_000L || pendingPings.size >= MAX_PENDING_PINGS) {
                        iter.remove()
                    }
                }
            }
            pendingPings[key] = PendingPing(target, now)
        }
        val pkt = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PING, RelayP2pCrypto.DIR_CLIENT, nonce)
        runCatching { udpSocket.send(DatagramPacket(pkt, pkt.size, target)) }
    }

    private fun onKeepaliveTick() {
        val cur = activeDirect ?: return
        sendPing(cur.addr)
    }

    private fun onWatchdogTick() {
        var lost = false
        synchronized(lock) {
            if (closed) return
            if (activeDirect == null) return
            val last = lastDirectRecvNanos
            val now = System.nanoTime()
            if (last > 0L && now - last > directTimeoutMillis * 1_000_000L) {
                activeDirect = null
                _path.value = RelayDatagramPath.Relay
                if (onDirectLost != null) {
                    lost = true
                } else {
                    val canRepunch = repunchCount < MAX_REPUNCH_CYCLES &&
                        (lastRepunchNanos == 0L || now - lastRepunchNanos >= REPUNCH_COOLDOWN_NANOS)
                    val exec = scheduler
                    if (canRepunch && candidates.isNotEmpty() && exec != null) {
                        repunchCount++
                        lastRepunchNanos = now
                        scheduleBurstLocked(exec)
                    }
                }
            }
        }
        if (lost) {
            onDirectLost?.invoke()
        }
    }

    private fun scheduleBurstLocked(exec: ScheduledExecutorService) {
        cancelBurstLocked()
        for (delayMs in BURST_DELAYS_MILLIS) {
            val future = exec.schedule({
                if (activeDirect != null) return@schedule
                val targets = synchronized(lock) {
                    if (closed) emptyList() else candidates.toList()
                }
                for (target in targets) {
                    if (activeDirect != null) break
                    sendPing(target)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
            burstFutures += future
        }
    }

    private fun cancelBurstLocked() {
        for (f in burstFutures) f.cancel(false)
        burstFutures.clear()
    }

    private fun addCandidateLocked(ep: InetSocketAddress): Boolean {
        if (candidates.size >= MAX_TRACKED_CANDIDATES) return false
        val key = formatEndpoint(ep)
        if (!candidateKeys.add(key)) return false
        candidates += ep
        return true
    }

    companion object {
        const val MAX_CANDIDATES = 12
        private const val MAX_TRACKED_CANDIDATES = 16
        private const val MAX_PONG_PER_SEC = 20
        private const val MAX_PENDING_PINGS = 64
        const val DEFAULT_DIRECT_TIMEOUT_MILLIS = 2_500L
        const val DEFAULT_KEEPALIVE_INTERVAL_MILLIS = 1_000L
        private const val WATCHDOG_TICK_MILLIS = 500L
        private const val SWITCH_HYSTERESIS_NANOS = 3_000_000_000L
        private const val SWITCH_MIN_IMPROVE_MILLIS = 15L
        private const val REPUNCH_COOLDOWN_NANOS = 15_000_000_000L
        private const val MAX_REPUNCH_CYCLES = 3

        private val BURST_DELAYS_MILLIS = longArrayOf(0L, 150L, 350L, 700L, 1200L, 2000L, 3500L, 5500L, 8000L)
        private val VIRTUAL_BRIDGE_PREFIXES = listOf(
            "docker", "br-", "veth", "virbr", "vmnet", "vboxnet",
            "cni", "flannel", "podman", "kube", "wsl", "vethernet",
        )

        internal fun parseReflexAck(
            buf: ByteArray,
            length: Int,
            expectedToken: ByteArray,
            expectedNonce: ByteArray,
        ): InetSocketAddress? {
            if (length != 32 && length != 44) return null
            for (i in 0 until RelayDatagramSession.TOKEN_SIZE) {
                if (buf[i] != expectedToken[i]) return null
            }
            if (buf[RelayDatagramSession.TOKEN_SIZE] != RelayDatagramSession.FLOW_REFLEX_ACK) return null
            for (i in 0 until 8) {
                if (buf[RelayDatagramSession.HEADER_SIZE + i] != expectedNonce[i]) return null
            }
            val family = buf[25].toInt() and 0xff
            val port = ((buf[26].toInt() and 0xff) shl 8) or (buf[27].toInt() and 0xff)
            if (port !in 1..65535) return null
            val ipBytes = when (family) {
                4 -> if (length == 32) buf.copyOfRange(28, 32) else return null
                6 -> if (length == 44) buf.copyOfRange(28, 44) else return null
                else -> return null
            }
            return runCatching { InetSocketAddress(InetAddress.getByAddress(ipBytes), port) }.getOrNull()
        }

        private fun isVirtualBridgeInterface(name: String?): Boolean {
            val n = name?.trim()?.lowercase() ?: return false
            return VIRTUAL_BRIDGE_PREFIXES.any { n.startsWith(it) }
        }

        private fun isTailscaleAddress(addr: InetAddress): Boolean {
            val bytes = addr.address
            return when {
                addr is Inet4Address && bytes.size == 4 ->
                    (bytes[0].toInt() and 0xff) == 100 && (bytes[1].toInt() and 0xff) in 64..127
                addr is Inet6Address && bytes.size == 16 ->
                    (bytes[0].toInt() and 0xff) == 0xfd &&
                        (bytes[1].toInt() and 0xff) == 0x7a &&
                        (bytes[2].toInt() and 0xff) == 0x11 &&
                        (bytes[3].toInt() and 0xff) == 0x5c &&
                        (bytes[4].toInt() and 0xff) == 0xa1 &&
                        (bytes[5].toInt() and 0xff) == 0xe0
                else -> false
            }
        }

        internal fun candidatePriority(ifaceName: String?, addr: InetAddress, allowLoopback: Boolean): Int {
            if (isTailscaleAddress(addr) || (allowLoopback && addr.isLoopbackAddress)) return 0
            if (isVirtualBridgeInterface(ifaceName)) return 4
            if (addr is Inet4Address) return 1
            if (addr is Inet6Address) {
                val b0 = addr.address[0].toInt() and 0xff
                if ((b0 and 0xe0) == 0x20) return 1
                if ((b0 and 0xfe) == 0xfc) return 2
            }
            return 3
        }

        internal fun gatherLocalCandidates(
            localPort: Int,
            srflx: InetSocketAddress?,
            allowLoopback: Boolean,
        ): List<RelayP2pCandidate> {
            if (localPort !in 1..65535) return emptyList()
            val seenHost = HashSet<String>()
            val ranked = ArrayList<Pair<String, Int>>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp) continue
                    if (iface.isLoopback && !allowLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (!isAllowedCandidateAddress(addr, allowLoopback)) continue
                        val host = addr.hostAddress?.substringBefore('%') ?: continue
                        if (seenHost.add(host)) {
                            ranked += host to candidatePriority(iface.name, addr, allowLoopback)
                        }
                    }
                }
            }
            ranked.sortBy { it.second }

            val seen = HashSet<String>()
            val out = ArrayList<RelayP2pCandidate>(MAX_CANDIDATES)
            val hostLimit = if (srflx != null) MAX_CANDIDATES - 1 else MAX_CANDIDATES

            fun add(ip: String, port: Int, kind: String) {
                if (out.size >= MAX_CANDIDATES || port !in 1..65535) return
                val clean = ip.substringBefore('%')
                if (seen.add("$clean:$port")) {
                    out += RelayP2pCandidate(clean, port, kind)
                }
            }

            for ((host, _) in ranked) {
                if (out.size >= hostLimit) break
                add(host, localPort, "host")
            }

            if (srflx != null && isAllowedCandidateAddress(srflx.address, allowLoopback)) {
                val host = srflx.address.hostAddress?.substringBefore('%')
                if (host != null) {
                    add(host, srflx.port, "srflx")
                }
            }
            return out
        }

        internal fun filterRemoteCandidates(
            cands: List<RelayP2pCandidate>,
            allowLoopback: Boolean,
        ): List<InetSocketAddress> {
            if (cands.isEmpty()) return emptyList()
            val out = ArrayList<InetSocketAddress>(minOf(cands.size, MAX_CANDIDATES))
            val seen = HashSet<String>()
            for (cand in cands.take(MAX_CANDIDATES)) {
                if (cand.port !in 1..65535) continue
                val rawIp = cand.ip.trim().substringBefore('%')
                if (!isNumericIpLiteral(rawIp)) continue
                val addr = runCatching { InetAddress.getByName(rawIp) }.getOrNull() ?: continue
                if (!isAllowedCandidateAddress(addr, allowLoopback)) continue
                val ep = InetSocketAddress(addr, cand.port)
                if (seen.add(formatEndpoint(ep))) {
                    out += ep
                }
            }
            return out
        }

        internal fun isAllowedCandidateAddress(addr: InetAddress?, allowLoopback: Boolean): Boolean {
            if (addr == null) return false
            if (addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) return false
            if (addr.isLoopbackAddress) return allowLoopback
            if (addr is Inet6Address) {
                val b0 = addr.address[0].toInt() and 0xff
                val isGlobal = (b0 and 0xe0) == 0x20
                val isUla = (b0 and 0xfe) == 0xfc
                return isGlobal || isUla
            }
            return addr is Inet4Address
        }

        internal fun isNumericIpLiteral(ip: String): Boolean {
            if (ip.isEmpty()) return false
            if (ip.contains(':')) {
                return ip.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
            }
            val parts = ip.split('.')
            return parts.size == 4 && parts.all { p -> p.length in 1..3 && p.all { it in '0'..'9' } && (p.toIntOrNull() in 0..255) }
        }

        internal fun formatEndpoint(ep: InetSocketAddress): String {
            val host = ep.address?.hostAddress?.substringBefore('%') ?: ep.hostString
            return if (host.contains(':')) "[$host]:${ep.port}" else "$host:${ep.port}"
        }

        private fun sameEndpoint(a: InetSocketAddress, b: InetSocketAddress): Boolean =
            a.port == b.port && a.address == b.address

        private fun nonceToLong(nonce: ByteArray): Long {
            var v = 0L
            for (i in 0 until 8) {
                v = (v shl 8) or (nonce[i].toLong() and 0xffL)
            }
            return v
        }
    }
}
