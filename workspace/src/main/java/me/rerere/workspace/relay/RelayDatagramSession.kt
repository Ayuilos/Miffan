package me.rerere.workspace.relay

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString

/**
 * Native unreliable UDP datagram transport for `ch=media-dgram` sessions (PROTOCOL §5.5 & §5.6).
 *
 * Uses an unconnected dual-stack UDP socket so the same local port communicates with both the
 * relay UDP forwarder and NAT-punched P2P direct peer endpoints. The companion WebSocket / HTTP
 * stream [controlSocket] stays open for handshake, P2P signaling, ping/pong, and close signals;
 * ending either side tears down the other.
 */
class RelayDatagramSession internal constructor(
    val controlSocket: RelaySocket,
    val udpHost: String?,
    val udpPort: Int,
    clientToken: ByteArray?,
    private val udpSocket: DatagramSocket,
    private val keepaliveIntervalMillis: Long = KEEPALIVE_INTERVAL_MILLIS,
    private val p2pKeys: RelayP2pKeys? = controlSocket.p2pKeys,
    private val p2pUdp: Boolean = controlSocket.ready.capabilities?.p2p == "udp",
    p2pDirectTimeoutMillis: Long = RelayP2pPuncher.DEFAULT_DIRECT_TIMEOUT_MILLIS,
    p2pKeepaliveIntervalMillis: Long = RelayP2pPuncher.DEFAULT_KEEPALIVE_INTERVAL_MILLIS,
    val p2pOnly: Boolean = false,
    allowLoopbackOverride: Boolean = false,
) : Closeable {
    private val token: ByteArray? = clientToken?.copyOf()
    private val closed = AtomicBoolean(false)
    private val detachedControl = AtomicBoolean(false)
    private val relayCandidates: List<InetSocketAddress>
    @Volatile
    private var relayAddress: InetSocketAddress?
    private val allowLoopback: Boolean
    private val p2pPuncher: RelayP2pPuncher?
    private val staticRelayPath = MutableStateFlow<RelayDatagramPath>(RelayDatagramPath.Relay).asStateFlow()
    private val rxBuf = ByteArray(MAX_PACKET_SIZE)
    private val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
    /** One reusable packet (and its buffer) per sending thread: media goes out at hundreds of datagrams a second. */
    private val txLocal = ThreadLocal.withInitial { DatagramPacket(ByteArray(MAX_PACKET_SIZE), MAX_PACKET_SIZE) }
    private val schedulerLock = Any()
    private var scheduler: ScheduledExecutorService? = null

    val ready: RelayReady get() = controlSocket.ready
    val isClosed: Boolean get() = closed.get()
    val p2pEnabled: Boolean get() = p2pKeys != null
    val path: StateFlow<RelayDatagramPath> get() = p2pPuncher?.path ?: staticRelayPath

    init {
        if (p2pOnly) {
            require(p2pKeys != null) { "P2P-only datagram session requires E2E P2P keys" }
        } else {
            require(token != null && token.size == TOKEN_SIZE) { "Client token must be $TOKEN_SIZE bytes" }
            require(udpHost != null && udpPort in 1..65535) { "Invalid UDP endpoint $udpHost:$udpPort" }
        }
        try {
            if (p2pOnly) {
                relayCandidates = emptyList()
                relayAddress = null
                allowLoopback = allowLoopbackOverride
            } else {
                val resolvedHost = requireNotNull(udpHost)
                val allResolved = runCatching { InetAddress.getAllByName(resolvedHost).toList() }
                    .getOrElse { listOf(InetAddress.getByName(resolvedHost)) }
                val picked = buildList {
                    allResolved.firstOrNull { it is Inet6Address }?.let { add(InetSocketAddress(it, udpPort)) }
                    allResolved.firstOrNull { it is Inet4Address }?.let { add(InetSocketAddress(it, udpPort)) }
                    if (isEmpty()) add(InetSocketAddress(allResolved.first(), udpPort))
                }
                relayCandidates = picked
                relayAddress = picked.first()
                allowLoopback = picked.any { it.address.isLoopbackAddress } || allowLoopbackOverride
            }
            runCatching { udpSocket.receiveBufferSize = SOCKET_BUFFER_BYTES }
            runCatching { udpSocket.sendBufferSize = SOCKET_BUFFER_BYTES }
            p2pPuncher = p2pKeys?.let { keys ->
                RelayP2pPuncher(
                    keys = keys,
                    udpSocket = udpSocket,
                    allowLoopback = allowLoopback,
                    directTimeoutMillis = p2pDirectTimeoutMillis,
                    keepaliveIntervalMillis = p2pKeepaliveIntervalMillis,
                    onDirectLost = if (p2pOnly) { { close() } } else null,
                )
            }
        } catch (t: Throwable) {
            runCatching { udpSocket.close() }
            runCatching { controlSocket.close() }
            throw t
        }
        if (!p2pOnly) {
            controlSocket.addCloseListener { close() }
        }
    }

    /**
     * Verifies reachability to the relay UDP port using either `0xFD`/`0xFC` (when `p2pUdp` and
     * E2E P2P keys are active, binding our address and returning our reflexive endpoint in 1 RTT)
     * or `0xFF`/`0xFE` (legacy relays). Starts standby keepalives and P2P signaling on success.
     */
    internal fun probe(timeoutMillis: Long = DEFAULT_PROBE_TIMEOUT_MILLIS): Boolean {
        val tok = token ?: return false
        if (p2pOnly || relayAddress == null || closed.get()) return false
        val wantReflex = p2pUdp && p2pKeys != null
        val nonce = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val req = if (wantReflex) {
            ByteArray(REFLEX_REQ_SIZE).also {
                System.arraycopy(tok, 0, it, 0, TOKEN_SIZE)
                it[TOKEN_SIZE] = FLOW_REFLEX_REQ
                System.arraycopy(nonce, 0, it, HEADER_SIZE, nonce.size)
            }
        } else {
            ByteArray(HEADER_SIZE + nonce.size).also {
                System.arraycopy(tok, 0, it, 0, TOKEN_SIZE)
                it[TOKEN_SIZE] = FLOW_PROBE
                System.arraycopy(nonce, 0, it, HEADER_SIZE, nonce.size)
            }
        }

        val ackBuf = ByteArray(MAX_PACKET_SIZE)
        val ackPkt = DatagramPacket(ackBuf, ackBuf.size)
        val totalDeadline = System.nanoTime() + timeoutMillis.coerceAtLeast(1) * 1_000_000L
        val perCandidateBudgetMs = if (relayCandidates.size > 1) {
            minOf(1_200L, (timeoutMillis / relayCandidates.size).coerceAtLeast(400L))
        } else {
            timeoutMillis.coerceAtLeast(1)
        }
        try {
            for (candidate in relayCandidates) {
                if (closed.get()) return false
                val nowStart = System.nanoTime()
                if (nowStart >= totalDeadline) return false
                val deadline = minOf(totalDeadline, nowStart + perCandidateBudgetMs * 1_000_000L)
                relayAddress = candidate
                while (!closed.get()) {
                    val now = System.nanoTime()
                    if (now >= deadline) break
                    try {
                        udpSocket.send(DatagramPacket(req, req.size, candidate))
                    } catch (_: PortUnreachableException) {
                        // Transient ICMP port unreachable while socket/path settles; retry until deadline.
                    } catch (_: IOException) {
                        // Address family unreachable (e.g. IPv6 ENETUNREACH on IPv4-only network): try next family.
                        break
                    }
                    val retryEnd = minOf(deadline, System.nanoTime() + PROBE_RETRY_MILLIS * 1_000_000L)
                    while (!closed.get()) {
                        val waitMs = ((retryEnd - System.nanoTime()) / 1_000_000L).toInt()
                        if (waitMs <= 0) break
                        udpSocket.soTimeout = waitMs
                        ackPkt.length = ackBuf.size
                        try {
                            udpSocket.receive(ackPkt)
                        } catch (_: SocketTimeoutException) {
                            break
                        } catch (_: PortUnreachableException) {
                            continue
                        } catch (_: IOException) {
                            return false
                        }
                        val src = ackPkt.socketAddress as? InetSocketAddress ?: continue
                        if (src.port != candidate.port || src.address != candidate.address) continue
                        if (wantReflex) {
                            val reflex = RelayP2pPuncher.parseReflexAck(ackBuf, ackPkt.length, tok, nonce)
                            if (reflex != null) {
                                relayAddress = candidate
                                startKeepalive()
                                startP2p(reflex)
                                return true
                            }
                            continue
                        }
                        if (ackPkt.length == req.size &&
                            matchesToken(ackBuf, tok) &&
                            ackBuf[TOKEN_SIZE] == FLOW_ACK &&
                            matchesSlice(ackBuf, HEADER_SIZE, nonce)
                        ) {
                            relayAddress = candidate
                            startKeepalive()
                            startP2p(null)
                            return true
                        }
                    }
                }
            }
            return false
        } finally {
            runCatching { if (!udpSocket.isClosed) udpSocket.soTimeout = 0 }
        }
    }

    /** Starts P2P-only candidate exchange and hole punching without a relay UDP endpoint. */
    internal fun startP2pOnly() {
        if (closed.get()) return
        startP2p(null)
    }

    /** Detaches and closes the signaling WebSocket once P2P-only direct UDP has been established. */
    internal fun detachControlAfterP2pOnlyPunch() {
        detachedControl.set(true)
        controlSocket.setTextMessageListener(null)
        runCatching { controlSocket.close() }
    }

    /**
     * Briefly pumps incoming UDP punch packets right after [probe] (before [receive] starts) so
     * fast LAN/Tailscale/full-cone P2P upgrades finish before Sunshine negotiates stream bitrate.
     * Returns true if P2P direct became active before [maxWaitMillis].
     */
    internal fun awaitInitialPunch(maxWaitMillis: Long = DEFAULT_INITIAL_PUNCH_WAIT_MILLIS): Boolean {
        val puncher = p2pPuncher ?: return false
        if (closed.get() || maxWaitMillis <= 0L) return puncher.activeDirect != null
        val buf = ByteArray(MAX_PACKET_SIZE)
        val pkt = DatagramPacket(buf, buf.size)
        val deadline = System.nanoTime() + maxWaitMillis * 1_000_000L
        var replyDeadline = 0L
        try {
            while (!closed.get()) {
                val now = System.nanoTime()
                if (puncher.activeDirect != null) {
                    if (!p2pOnly || puncher.repliedToHostPing) return true
                    if (replyDeadline == 0L) {
                        replyDeadline = minOf(deadline, now + 120_000_000L)
                    }
                    if (now >= replyDeadline) return true
                }
                val activeDeadline = if (replyDeadline != 0L) replyDeadline else deadline
                val remainingMs = (activeDeadline - now) / 1_000_000L
                if (remainingMs <= 0L) return puncher.activeDirect != null
                udpSocket.soTimeout = remainingMs.coerceAtMost(40L).toInt().coerceAtLeast(1)
                pkt.length = buf.size
                try {
                    udpSocket.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: PortUnreachableException) {
                    continue
                } catch (_: IOException) {
                    return puncher.activeDirect != null
                }
                if (RelayP2pCrypto.isPunchMagic(buf, pkt.length)) {
                    (pkt.socketAddress as? InetSocketAddress)?.let { src ->
                        puncher.handlePunchPacket(buf, pkt.length, src)
                    }
                }
            }
            return puncher.activeDirect != null
        } finally {
            runCatching { if (!udpSocket.isClosed) udpSocket.soTimeout = 0 }
        }
    }

    private fun startP2p(srflx: InetSocketAddress?) {
        val puncher = p2pPuncher ?: return
        val keys = p2pKeys ?: return
        controlSocket.setTextMessageListener { text -> puncher.handleControlText(text) }
        val localCands = RelayP2pPuncher.gatherLocalCandidates(udpSocket.localPort, srflx, allowLoopback)
        val signal = RelayP2pSignal(
            t = "p2p",
            cands = localCands,
            mac = RelayP2pCrypto.signCandidates(keys, "c", localCands),
        )
        controlSocket.sendControlText(relayJson.encodeToString(signal))
        puncher.start()
    }

    /** Sends one datagram on [flow] (`0x01`/`0x02`/`0x03`). Returns false if closed or oversized. */
    fun send(flow: Byte, payload: ByteArray, offset: Int = 0, length: Int = payload.size): Boolean {
        if (closed.get() || length <= 0 || length > MAX_PAYLOAD_SIZE) return false
        if (offset < 0 || offset + length > payload.size) return false
        val packet = txLocal.get()!!
        val buf = packet.data
        val direct = p2pPuncher?.activeDirect
        val keys = p2pKeys
        val dest: InetSocketAddress
        if (direct != null && keys != null) {
            System.arraycopy(keys.c2hToken, 0, buf, 0, TOKEN_SIZE)
            dest = direct.addr
        } else {
            if (p2pOnly) return false
            val tok = token ?: return false
            val relayDest = relayAddress ?: return false
            System.arraycopy(tok, 0, buf, 0, TOKEN_SIZE)
            dest = relayDest
        }
        buf[TOKEN_SIZE] = flow
        System.arraycopy(payload, offset, buf, HEADER_SIZE, length)
        return try {
            packet.setData(buf, 0, HEADER_SIZE + length)
            packet.socketAddress = dest
            udpSocket.send(packet)
            if (direct != null) p2pPuncher.markDirectSend()
            true
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Reads the next media/control datagram into [outPayload], writing its flow byte to
     * [outFlow][0] and returning the payload byte length, or `-1` when closed. Single-reader only.
     * Handles incoming P2P punch packets inline without allocating or copying media buffers.
     */
    fun receive(outPayload: ByteArray, outFlow: ByteArray): Int {
        require(outFlow.isNotEmpty()) { "outFlow must have length >= 1" }
        val puncher = p2pPuncher
        val keys = p2pKeys
        while (!closed.get()) {
            rxPacket.length = rxBuf.size
            try {
                udpSocket.receive(rxPacket)
            } catch (_: PortUnreachableException) {
                continue
            } catch (_: IOException) {
                return -1
            }
            val n = rxPacket.length
            if (puncher != null && RelayP2pCrypto.isPunchMagic(rxBuf, n)) {
                (rxPacket.socketAddress as? InetSocketAddress)?.let { src ->
                    puncher.handlePunchPacket(rxBuf, n, src)
                }
                continue
            }
            if (n < HEADER_SIZE) continue
            val isDirect = keys != null && matchesToken(rxBuf, keys.h2cToken)
            val isRelay = !p2pOnly && !isDirect && token != null && matchesToken(rxBuf, token)
            if (!isDirect && !isRelay) continue
            val flow = rxBuf[TOKEN_SIZE]
            if (flow != FLOW_VIDEO && flow != FLOW_CONTROL && flow != FLOW_AUDIO) continue
            if (isDirect) {
                (rxPacket.socketAddress as? InetSocketAddress)?.let { src ->
                    puncher?.markDirectMediaRecv(src)
                }
            }
            val payloadLen = (n - HEADER_SIZE).coerceAtMost(outPayload.size)
            System.arraycopy(rxBuf, HEADER_SIZE, outPayload, 0, payloadLen)
            outFlow[0] = flow
            return payloadLen
        }
        return -1
    }

    private fun startKeepalive() {
        val tok = token ?: return
        if (p2pOnly || relayAddress == null) return
        val interval = keepaliveIntervalMillis
        if (interval <= 0) return
        synchronized(schedulerLock) {
            if (closed.get() || scheduler != null) return
            val keepalive = ByteArray(HEADER_SIZE).also {
                System.arraycopy(tok, 0, it, 0, TOKEN_SIZE)
                it[TOKEN_SIZE] = FLOW_PROBE
            }
            val p2pStandby = ByteArray(HEADER_SIZE).also {
                System.arraycopy(tok, 0, it, 0, TOKEN_SIZE)
                it[TOKEN_SIZE] = FLOW_P2P_KEEPALIVE
            }
            val exec = Executors.newSingleThreadScheduledExecutor(ThreadFactory { runnable ->
                Thread(runnable, "RelayDgramKeepalive").apply { isDaemon = true }
            })
            scheduler = exec
            exec.scheduleAtFixedRate({
                val dest = relayAddress
                if (!closed.get() && dest != null) {
                    runCatching { udpSocket.send(DatagramPacket(keepalive, keepalive.size, dest)) }
                    if (p2pPuncher?.hasRecentDirectActivity(30_000L) == true) {
                        runCatching { udpSocket.send(DatagramPacket(p2pStandby, p2pStandby.size, dest)) }
                    }
                }
            }, interval, interval, TimeUnit.MILLISECONDS)
        }
    }

    private fun sameRelaySource(src: InetSocketAddress): Boolean {
        val dest = relayAddress ?: return false
        return src.port == dest.port && src.address == dest.address
    }

    private fun matchesToken(packet: ByteArray, expected: ByteArray): Boolean {
        for (i in 0 until TOKEN_SIZE) {
            if (packet[i] != expected[i]) return false
        }
        return true
    }

    private fun matchesSlice(packet: ByteArray, offset: Int, expected: ByteArray): Boolean {
        for (i in expected.indices) {
            if (packet[offset + i] != expected[i]) return false
        }
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val directPeer = p2pPuncher?.activeDirect?.addr ?: p2pPuncher?.lastActiveDirectAddr
        val keys = p2pKeys
        controlSocket.setTextMessageListener(null)
        p2pPuncher?.close()
        synchronized(schedulerLock) {
            scheduler?.shutdownNow()
            scheduler = null
        }
        if (!detachedControl.get()) {
            runCatching { controlSocket.close() }
        }
        if (p2pOnly && directPeer != null && keys != null) {
            val closePkt = ByteArray(HEADER_SIZE).also {
                System.arraycopy(keys.c2hToken, 0, it, 0, TOKEN_SIZE)
                it[TOKEN_SIZE] = FLOW_P2P_CLOSE
            }
            // Dispatch off the caller thread: UI/ViewModel teardown may invoke close() on Dispatchers.Main,
            // where DatagramSocket.send() would throw NetworkOnMainThreadException under Android StrictMode.
            CLOSE_EXECUTOR.execute {
                try {
                    repeat(3) {
                        runCatching { udpSocket.send(DatagramPacket(closePkt, closePkt.size, directPeer)) }
                    }
                } finally {
                    runCatching { udpSocket.close() }
                }
            }
        } else {
            runCatching { udpSocket.close() }
        }
    }

    companion object {
        private val CLOSE_EXECUTOR = Executors.newSingleThreadExecutor(ThreadFactory { runnable ->
            Thread(runnable, "RelayDgramClose").apply { isDaemon = true }
        })
        const val TOKEN_SIZE = 16
        const val HEADER_SIZE = 17
        const val MAX_PACKET_SIZE = 2048
        const val MAX_PAYLOAD_SIZE = MAX_PACKET_SIZE - HEADER_SIZE
        const val REFLEX_REQ_SIZE = 48

        const val FLOW_VIDEO: Byte = 0x01
        const val FLOW_CONTROL: Byte = 0x02
        const val FLOW_AUDIO: Byte = 0x03
        const val FLOW_P2P_CLOSE: Byte = 0xFA.toByte()
        const val FLOW_P2P_KEEPALIVE: Byte = 0xFB.toByte()
        const val FLOW_REFLEX_ACK: Byte = 0xFC.toByte()
        const val FLOW_REFLEX_REQ: Byte = 0xFD.toByte()
        const val FLOW_ACK: Byte = 0xFE.toByte()
        const val FLOW_PROBE: Byte = 0xFF.toByte()

        const val KEEPALIVE_INTERVAL_MILLIS = 15_000L
        const val DEFAULT_PROBE_TIMEOUT_MILLIS = 2_500L
        const val DEFAULT_INITIAL_PUNCH_WAIT_MILLIS = 900L
        const val P2P_ONLY_PUNCH_WAIT_MILLIS = 3_500L
        const val P2P_ONLY_DIRECT_TIMEOUT_MILLIS = 12_000L
        const val P2P_ONLY_KEEPALIVE_INTERVAL_MILLIS = 3_000L
        private const val PROBE_RETRY_MILLIS = 250L
        private const val SOCKET_BUFFER_BYTES = 1 shl 20
    }
}
