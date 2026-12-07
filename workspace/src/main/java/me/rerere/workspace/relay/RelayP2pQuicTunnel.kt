package me.rerere.workspace.relay

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Thrown when the shared host-level P2P QUIC tunnel itself is dead or unable to open streams. */
class P2pTunnelDeadException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A host direct SSH address dynamically learned from a signed `ch=p2p` host signal. */
data class DiscoveredDirectSsh(val host: String, val port: Int)

/** Outcome of one short-lived `ch=p2p` negotiation (PROTOCOL §5.7). */
data class P2pNegotiationResult(
    val tunnel: RelayP2pQuicTunnel?,
    val discoveredSsh: List<DiscoveredDirectSsh>,
    val ready: RelayReady,
)

/** Abstraction over the native OpenSSL 3.5.9 QUIC client so JVM unit tests can exercise `ch=p2p`. */
internal interface P2pQuicBackend : Closeable {
    val localPort: Int
    val clientCertSha256: ByteArray
    val isAlive: Boolean

    fun sendDatagram(data: ByteArray, length: Int, ip: String, port: Int): Boolean
    fun recvDatagram(outBuf: ByteArray, timeoutMs: Int, outSender: Array<String?>, outPort: IntArray): Int
    fun connectQuic(peerIp: String, peerPort: Int, expectedHostCertSha256: ByteArray, timeoutMs: Int): Boolean
    fun openStream(timeoutMs: Int): Long
    fun streamRead(streamId: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int
    fun streamWrite(streamId: Long, buf: ByteArray, off: Int, len: Int): Boolean
    fun streamClose(streamId: Long)
}

internal object NativeP2pQuicJni {
    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("p2pquic")
                loaded = true
            }
        }
    }

    @JvmStatic external fun nativeCreate(): Long
    @JvmStatic external fun nativeGetLocalPort(handle: Long): Int
    @JvmStatic external fun nativeGetClientCertSha256(handle: Long): ByteArray?
    @JvmStatic external fun nativeSendDatagram(handle: Long, data: ByteArray, length: Int, ip: String, port: Int): Boolean
    @JvmStatic external fun nativeRecvDatagram(
        handle: Long,
        outBuf: ByteArray,
        timeoutMs: Int,
        outSender: Array<String?>,
        outPort: IntArray,
    ): Int
    @JvmStatic external fun nativeConnectQuic(
        handle: Long,
        peerIp: String,
        peerPort: Int,
        expectedHostCertSha256: ByteArray,
        timeoutMs: Int,
    ): Boolean
    @JvmStatic external fun nativeOpenStream(handle: Long, timeoutMs: Int): Long
    @JvmStatic external fun nativeStreamRead(
        handle: Long,
        streamId: Long,
        buf: ByteArray,
        off: Int,
        len: Int,
        timeoutMs: Int,
    ): Int
    @JvmStatic external fun nativeStreamWrite(
        handle: Long,
        streamId: Long,
        buf: ByteArray,
        off: Int,
        len: Int,
    ): Boolean
    @JvmStatic external fun nativeStreamClose(handle: Long, streamId: Long)
    @JvmStatic external fun nativeIsAlive(handle: Long): Boolean
    @JvmStatic external fun nativeDestroy(handle: Long)
}

internal class NativeP2pQuicBackend : P2pQuicBackend {
    private val handle: Long
    override val localPort: Int
    override val clientCertSha256: ByteArray
    private val closed = AtomicBoolean(false)

    init {
        NativeP2pQuicJni.ensureLoaded()
        val created = NativeP2pQuicJni.nativeCreate()
        if (created == 0L) throw IOException("Failed to create native P2P QUIC socket")
        handle = created
        val port = NativeP2pQuicJni.nativeGetLocalPort(handle)
        val certHash = NativeP2pQuicJni.nativeGetClientCertSha256(handle)
        if (port !in 1..65535 || certHash == null || certHash.size != 32) {
            NativeP2pQuicJni.nativeDestroy(handle)
            throw IOException("Failed to initialize native P2P QUIC identity")
        }
        localPort = port
        clientCertSha256 = certHash
    }

    override val isAlive: Boolean
        get() = !closed.get() && NativeP2pQuicJni.nativeIsAlive(handle)

    override fun sendDatagram(data: ByteArray, length: Int, ip: String, port: Int): Boolean =
        !closed.get() && NativeP2pQuicJni.nativeSendDatagram(handle, data, length, ip, port)

    override fun recvDatagram(outBuf: ByteArray, timeoutMs: Int, outSender: Array<String?>, outPort: IntArray): Int =
        if (closed.get()) -1 else NativeP2pQuicJni.nativeRecvDatagram(handle, outBuf, timeoutMs, outSender, outPort)

    override fun connectQuic(peerIp: String, peerPort: Int, expectedHostCertSha256: ByteArray, timeoutMs: Int): Boolean =
        !closed.get() && NativeP2pQuicJni.nativeConnectQuic(handle, peerIp, peerPort, expectedHostCertSha256, timeoutMs)

    override fun openStream(timeoutMs: Int): Long =
        if (closed.get()) -1L else NativeP2pQuicJni.nativeOpenStream(handle, timeoutMs)

    override fun streamRead(streamId: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int =
        if (closed.get()) -1 else NativeP2pQuicJni.nativeStreamRead(handle, streamId, buf, off, len, timeoutMs)

    override fun streamWrite(streamId: Long, buf: ByteArray, off: Int, len: Int): Boolean =
        !closed.get() && NativeP2pQuicJni.nativeStreamWrite(handle, streamId, buf, off, len)

    override fun streamClose(streamId: Long) {
        if (!closed.get()) NativeP2pQuicJni.nativeStreamClose(handle, streamId)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            NativeP2pQuicJni.nativeDestroy(handle)
        }
    }
}

/**
 * Host-level multiplexed P2P QUIC tunnel negotiated via `ch=p2p` (PROTOCOL §5.7).
 * Each call to [openSocket] opens a lightweight bidirectional QUIC stream that the connector
 * bridges directly to the host's configured SSH target (`127.0.0.1:22`).
 */
class RelayP2pQuicTunnel internal constructor(
    private val backend: P2pQuicBackend,
    val peerAddress: String,
    val rttMillis: Long?,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val retired = AtomicBoolean(false)
    private val activeStreams = AtomicInteger(0)
    private val closeListeners = CopyOnWriteArrayList<(RelayP2pQuicTunnel) -> Unit>()

    val isAlive: Boolean
        get() = !closed.get() && !retired.get() && backend.isAlive

    fun addCloseListener(listener: (RelayP2pQuicTunnel) -> Unit) {
        closeListeners += listener
        if (closed.get() && closeListeners.remove(listener)) {
            runCatching { listener(this) }
        }
    }

    /**
     * Marks this tunnel retired so no new streams will open on it; if no streams are currently
     * active it closes immediately, otherwise it closes as soon as the last active stream closes.
     */
    fun retire() {
        retired.set(true)
        if (activeStreams.get() <= 0) {
            close()
        }
    }

    /** Opens a new bidirectional QUIC stream wrapped as a [Socket] for JSch. */
    fun openSocket(timeoutMillis: Int = 5_000): Socket {
        if (!isAlive) throw P2pTunnelDeadException("P2P QUIC tunnel is closed")
        activeStreams.incrementAndGet()
        val streamId = try {
            backend.openStream(timeoutMillis)
        } catch (error: Throwable) {
            releaseStreamSlot()
            throw if (error is P2pTunnelDeadException) error else P2pTunnelDeadException("Failed to open P2P QUIC stream", error)
        }
        if (streamId <= 0L) {
            releaseStreamSlot()
            throw P2pTunnelDeadException("Failed to open P2P QUIC stream")
        }
        return P2pQuicStreamSocket(backend, streamId, ::releaseStreamSlot)
    }

    private fun releaseStreamSlot() {
        if (activeStreams.decrementAndGet() <= 0 && retired.get()) {
            close()
        }
    }

    fun jschSocketFactory(timeoutMillis: Int = 5_000): com.jcraft.jsch.SocketFactory =
        object : com.jcraft.jsch.SocketFactory {
            override fun createSocket(host: String, port: Int): Socket = openSocket(timeoutMillis)
            override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
            override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
        }

    override fun close() {
        retired.set(true)
        if (closed.compareAndSet(false, true)) {
            runCatching { backend.close() }
            closeListeners.toList().forEach { listener ->
                if (closeListeners.remove(listener)) runCatching { listener(this) }
            }
        }
    }
}

private class P2pQuicStreamSocket(
    private val backend: P2pQuicBackend,
    private val streamId: Long,
    private val onClosed: () -> Unit,
) : Socket() {
    private val closed = AtomicBoolean(false)
    @Volatile private var soTimeoutMillis = 0

    private val rawInput = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (closed.get()) return -1
            val n = backend.streamRead(streamId, b, off, len, soTimeoutMillis)
            if (n == -2) throw SocketTimeoutException("P2P QUIC stream read timed out")
            return n
        }
    }

    // Buffer small JSch header reads (4/16 B) into 64 KiB JNI reads without blocking interactive traffic.
    private val input: InputStream = BufferedInputStream(rawInput, 64 * 1024)

    private val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            if (closed.get()) throw IOException("P2P QUIC stream closed")
            if (!backend.streamWrite(streamId, b, off, len)) {
                throw IOException("P2P QUIC stream write failed")
            }
        }
    }

    override fun getInputStream(): InputStream = input
    override fun getOutputStream(): OutputStream = output
    override fun isConnected(): Boolean = !closed.get() && backend.isAlive
    override fun isClosed(): Boolean = closed.get()
    override fun getInetAddress(): InetAddress? = null
    override fun setTcpNoDelay(on: Boolean) = Unit
    override fun setKeepAlive(on: Boolean) = Unit
    override fun setSoTimeout(timeout: Int) {
        soTimeoutMillis = timeout.coerceAtLeast(0)
    }
    override fun getSoTimeout(): Int = soTimeoutMillis

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { backend.streamClose(streamId) }
            runCatching { onClosed() }
        }
    }
}

private val P2P_QUIC_BURST_DELAYS_MS = longArrayOf(0L, 150L, 350L, 700L, 1200L, 2000L, 3500L, 5000L)

internal fun isLoopbackHostName(host: String): Boolean {
    val clean = host.trim().removePrefix("[").removeSuffix("]")
    if (clean.equals("localhost", ignoreCase = true) || clean == "10.0.2.2") return true
    if (!RelayP2pPuncher.isNumericIpLiteral(clean)) return false
    return runCatching { InetAddress.getByName(clean).isLoopbackAddress }.getOrDefault(false)
}

internal fun RelayClient.openP2pTunnelInternal(
    endpoint: RelayEndpoint,
    hostId: String,
    signer: RelayDeviceSigner,
    networkKey: String,
    timeoutMillis: Long = 15_000L,
    onCancelRegister: (((() -> Unit)?) -> Unit)? = null,
    backendFactory: () -> P2pQuicBackend = { NativeP2pQuicBackend() },
): P2pNegotiationResult {
    val deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L
    val backend = backendFactory()
    val activeSocket = java.util.concurrent.atomic.AtomicReference<RelaySocket?>(null)
    val cancelled = AtomicBoolean(false)
    onCancelRegister?.invoke {
        cancelled.set(true)
        runCatching { activeSocket.get()?.close() }
        runCatching { backend.close() }
    }
    var transferred = false
    try {
        if (cancelled.get()) throw java.io.InterruptedIOException("P2P negotiation cancelled")
        val remainingOpenMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
        if (remainingOpenMs <= 0L) throw SocketTimeoutException("P2P negotiation timed out")
        val socket = open(
            endpoint = endpoint,
            hostId = hostId,
            channel = RelayChannel.P2P,
            signer = signer,
            networkKey = networkKey,
            timeoutMillis = remainingOpenMs,
            clientCertSha256 = backend.clientCertSha256,
        )
        activeSocket.set(socket)
        if (cancelled.get()) {
            runCatching { socket.close() }
            throw java.io.InterruptedIOException("P2P negotiation cancelled")
        }
        try {
            val keys = socket.p2pKeys
                ?: throw RelayException("bad_signature", message = "Missing P2P session keys")
            val hostCertSha256 = socket.p2pHostCertSha256
                ?: throw RelayException("bad_signature", message = "Missing P2P host certificate pin")
            val ready = socket.ready

            var allowLoopback = isLoopbackHostName(endpoint.host)
            val srflxList = ArrayList<InetSocketAddress>(2)

            // Step 1: On Bun relays (`udp` present), run dual-family (IPv6 + IPv4) 0xFD/0xFC reflexive
            // observation on the same UDP fd so IPv6 direct paths are discovered even when IPv4 traverses a VPN.
            val udp = ready.udp
            if (udp != null && udp.port in 1..65535 && udp.token.isNotEmpty()) {
                val token = runCatching { Base64.getUrlDecoder().decode(udp.token) }.getOrNull()
                if (token != null && token.size == RelayDatagramSession.TOKEN_SIZE) {
                    val udpHost = udp.host?.takeIf { it.isNotBlank() } ?: endpoint.baseUrl.toHttpUrl().host
                    val resolvedAddrs = runCatching { InetAddress.getAllByName(udpHost).toList() }.getOrDefault(emptyList())
                    val probeTargets = buildList {
                        resolvedAddrs.firstOrNull { it is Inet6Address }?.let { add(it) }
                        resolvedAddrs.firstOrNull { it is Inet4Address }?.let { add(it) }
                    }
                    for (addr in probeTargets) {
                        val relayIp = addr.hostAddress?.substringBefore('%') ?: continue
                        if (addr.isLoopbackAddress || isLoopbackHostName(relayIp)) allowLoopback = true
                        val probeBudgetMs = minOf(1_200L, ((deadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L))
                        if (probeBudgetMs >= 200L) {
                            probeReflexViaBackend(backend, relayIp, udp.port, token, probeBudgetMs)?.let { observed ->
                                if (srflxList.none { it.address == observed.address && it.port == observed.port }) {
                                    srflxList += observed
                                }
                            }
                        }
                    }
                }
            }

            // Step 2: Send our signed local + reflexive candidates over `ch=p2p`.
            val baseCands = RelayP2pPuncher.gatherLocalCandidates(backend.localPort, srflxList.firstOrNull(), allowLoopback)
            val localCands = if (srflxList.size > 1) {
                val seen = baseCands.mapTo(HashSet()) { "${it.ip}:${it.port}" }
                val merged = ArrayList(baseCands)
                for (extra in srflxList.drop(1)) {
                    if (merged.size >= 12) break
                    if (!RelayP2pPuncher.isAllowedCandidateAddress(extra.address, allowLoopback)) continue
                    val host = extra.address.hostAddress?.substringBefore('%') ?: continue
                    if (seen.add("$host:${extra.port}")) {
                        merged += RelayP2pCandidate(host, extra.port, "srflx")
                    }
                }
                merged
            } else {
                baseCands
            }
            val clientSignal = RelayP2pSignal(
                t = "p2p",
                cands = localCands,
                mac = RelayP2pCrypto.signCandidates(keys, "c", localCands),
            )
            socket.sendControlText(relayJson.encodeToString(clientSignal))

            // Step 3: Receive host signed candidates (+ sshPort) and punch over the same UDP fd.
            val candLock = Any()
            val remoteCands = ArrayList<InetSocketAddress>()
            val remoteCandKeys = HashSet<String>()
            val discoveredSsh = ArrayList<DiscoveredDirectSsh>()
            val discoveredSshKeys = HashSet<String>()
            val candVersion = AtomicInteger(0)

            socket.setTextMessageListener { text ->
                val sig = runCatching { relayJson.decodeFromString<RelayP2pSignal>(text) }.getOrNull() ?: return@setTextMessageListener
                if (sig.t != "p2p") return@setTextMessageListener
                if (!RelayP2pCrypto.verifyCandidates(keys, "h", sig.cands, sig.mac, sig.sshPort)) {
                    return@setTextMessageListener
                }
                val filtered = RelayP2pPuncher.filterRemoteCandidates(sig.cands, allowLoopback)
                val sshPort = sig.sshPort?.takeIf { it in 1..65535 }
                synchronized(candLock) {
                    for (ep in filtered) {
                        val key = RelayP2pPuncher.formatEndpoint(ep)
                        if (remoteCandKeys.add(key)) {
                            remoteCands += ep
                        }
                    }
                    if (sshPort != null) {
                        for (cand in sig.cands.take(12)) {
                            if (cand.kind != "host") continue
                            val ip = cand.ip.trim().substringBefore('%')
                            if (!RelayP2pPuncher.isNumericIpLiteral(ip)) continue
                            val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: continue
                            if (!RelayP2pPuncher.isAllowedCandidateAddress(addr, allowLoopback)) continue
                            val cleanHost = addr.hostAddress?.substringBefore('%') ?: continue
                            if (discoveredSshKeys.add("$cleanHost:$sshPort")) {
                                discoveredSsh += DiscoveredDirectSsh(cleanHost, sshPort)
                            }
                        }
                    }
                    if (filtered.isNotEmpty()) {
                        candVersion.incrementAndGet()
                    }
                }
            }

            val remainingPunchMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            val punchBudgetMs = minOf(6_000L, remainingPunchMs)
            val punchResult = if (punchBudgetMs > 0L) {
                runPunchLoop(
                    backend = backend,
                    keys = keys,
                    allowLoopback = allowLoopback,
                    candLock = candLock,
                    remoteCands = remoteCands,
                    remoteCandKeys = remoteCandKeys,
                    candVersion = candVersion,
                    budgetMs = punchBudgetMs,
                )
            } else {
                null
            }

            val sshList = synchronized(candLock) { discoveredSsh.toList() }
            if (punchResult == null) {
                return P2pNegotiationResult(tunnel = null, discoveredSsh = sshList, ready = ready)
            }

            // Step 4: Establish TLS 1.3 mTLS QUIC connection on the exact same UDP fd.
            val remainingQuicMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingQuicMs < 200L) {
                return P2pNegotiationResult(tunnel = null, discoveredSsh = sshList, ready = ready)
            }
            val quicTimeoutMs = minOf(8_000L, remainingQuicMs).toInt()
            val peerIp = punchResult.peer.address.hostAddress?.substringBefore('%')
                ?: return P2pNegotiationResult(tunnel = null, discoveredSsh = sshList, ready = ready)
            val connected = backend.connectQuic(
                peerIp = peerIp,
                peerPort = punchResult.peer.port,
                expectedHostCertSha256 = hostCertSha256,
                timeoutMs = quicTimeoutMs,
            )
            if (!connected) {
                return P2pNegotiationResult(tunnel = null, discoveredSsh = sshList, ready = ready)
            }

            val tunnel = RelayP2pQuicTunnel(
                backend = backend,
                peerAddress = RelayP2pPuncher.formatEndpoint(punchResult.peer),
                rttMillis = punchResult.rttMillis,
            )
            transferred = true
            return P2pNegotiationResult(tunnel = tunnel, discoveredSsh = sshList, ready = ready)
        } finally {
            activeSocket.set(null)
            // Always close `ch=p2p` immediately so zero `sessionsPerHost` slots remain occupied.
            runCatching { socket.close() }
        }
    } finally {
        onCancelRegister?.invoke(null)
        if (!transferred) {
            runCatching { backend.close() }
        }
    }
}

private data class QuicPunchHit(val peer: InetSocketAddress, val rttMillis: Long)

private fun probeReflexViaBackend(
    backend: P2pQuicBackend,
    relayIp: String,
    relayPort: Int,
    token: ByteArray,
    timeoutMs: Long,
): InetSocketAddress? {
    val random = SecureRandom()
    val nonce = ByteArray(8).also { random.nextBytes(it) }
    val req = ByteArray(RelayDatagramSession.REFLEX_REQ_SIZE)
    System.arraycopy(token, 0, req, 0, RelayDatagramSession.TOKEN_SIZE)
    req[RelayDatagramSession.TOKEN_SIZE] = RelayDatagramSession.FLOW_REFLEX_REQ
    System.arraycopy(nonce, 0, req, RelayDatagramSession.HEADER_SIZE, 8)

    val buf = ByteArray(256)
    val senderOut = arrayOfNulls<String>(1)
    val portOut = IntArray(1)
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L

    while (System.nanoTime() < deadline) {
        if (!backend.sendDatagram(req, req.size, relayIp, relayPort)) return null
        val stepDeadline = minOf(deadline, System.nanoTime() + 250_000_000L)
        while (System.nanoTime() < stepDeadline) {
            val waitMs = ((stepDeadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L).toInt()
            val n = backend.recvDatagram(buf, waitMs, senderOut, portOut)
            if (n < 0) return null
            if (n == 0) break
            val reflex = RelayP2pPuncher.parseReflexAck(buf, n, token, nonce)
            if (reflex != null) return reflex
        }
    }
    return null
}

private const val P2P_QUIC_SETTLE_WINDOW_NANOS = 300_000_000L
private const val P2P_QUIC_FAST_HIT_RTT_MS = 40L

private fun candidatePriority(ep: InetSocketAddress): Int {
    val addr = ep.address ?: return 3
    if (addr.isLoopbackAddress || addr.isSiteLocalAddress) return 0
    if (addr is Inet6Address) {
        val b0 = addr.address[0].toInt() and 0xff
        val isUla = (b0 and 0xfe) == 0xfc
        return if (isUla) 0 else 1
    }
    return 2
}

private fun isBetterPunchHit(candidate: QuicPunchHit, current: QuicPunchHit): Boolean {
    if (candidate.rttMillis < current.rttMillis) return true
    if (candidate.rttMillis <= current.rttMillis + 5L &&
        candidate.peer.address is Inet6Address &&
        current.peer.address !is Inet6Address
    ) return true
    return false
}

private fun runPunchLoop(
    backend: P2pQuicBackend,
    keys: RelayP2pKeys,
    allowLoopback: Boolean,
    candLock: Any,
    remoteCands: ArrayList<InetSocketAddress>,
    remoteCandKeys: HashSet<String>,
    candVersion: AtomicInteger,
    budgetMs: Long,
): QuicPunchHit? {
    val random = SecureRandom()
    val pendingPings = LinkedHashMap<Long, Long>() // nonceLong -> sentNanos
    val buf = ByteArray(2048)
    val senderOut = arrayOfNulls<String>(1)
    val portOut = IntArray(1)

    val startNanos = System.nanoTime()
    val deadlineNanos = startNanos + budgetMs * 1_000_000L
    var lastSeenVersion = -1
    var burstStartNanos = startNanos
    var nextBurstIdx = 0
    var bestHit: QuicPunchHit? = null
    var settleDeadlineNanos = 0L

    fun sendPing(target: InetSocketAddress) {
        val ip = target.address?.hostAddress?.substringBefore('%') ?: return
        val nonce = ByteArray(8).also { random.nextBytes(it) }
        val key = ByteBuffer.wrap(nonce).long
        if (pendingPings.size >= 64) {
            pendingPings.entries.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
        }
        pendingPings[key] = System.nanoTime()
        val pkt = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PING, RelayP2pCrypto.DIR_CLIENT, nonce)
        backend.sendDatagram(pkt, pkt.size, ip, target.port)
    }

    while (System.nanoTime() < deadlineNanos) {
        val now = System.nanoTime()
        if (bestHit != null && now >= settleDeadlineNanos) {
            return bestHit
        }

        val ver = candVersion.get()
        if (ver != lastSeenVersion) {
            lastSeenVersion = ver
            burstStartNanos = now
            nextBurstIdx = 0
        }

        val snapshot = synchronized(candLock) { remoteCands.sortedBy(::candidatePriority) }
        if (snapshot.isNotEmpty() && nextBurstIdx < P2P_QUIC_BURST_DELAYS_MS.size) {
            val due = burstStartNanos + P2P_QUIC_BURST_DELAYS_MS[nextBurstIdx] * 1_000_000L
            if (now >= due) {
                for (ep in snapshot) {
                    sendPing(ep)
                }
                nextBurstIdx++
            }
        }

        val loopCap = if (bestHit != null) minOf(deadlineNanos, settleDeadlineNanos) else deadlineNanos
        val nextWake = if (snapshot.isNotEmpty() && nextBurstIdx < P2P_QUIC_BURST_DELAYS_MS.size) {
            minOf(loopCap, burstStartNanos + P2P_QUIC_BURST_DELAYS_MS[nextBurstIdx] * 1_000_000L)
        } else {
            minOf(loopCap, now + 50_000_000L)
        }
        val waitMs = ((nextWake - System.nanoTime()) / 1_000_000L).coerceIn(1L, 50L).toInt()
        val n = backend.recvDatagram(buf, waitMs, senderOut, portOut)
        if (n < 0) return bestHit
        if (n == 0) continue

        val senderIp = senderOut[0] ?: continue
        val senderPort = portOut[0]
        if (senderPort !in 1..65535) continue
        val decoded = RelayP2pCrypto.decodePunchPacket(keys, RelayP2pCrypto.DIR_HOST, buf, n) ?: continue
        val srcAddr = runCatching { InetAddress.getByName(senderIp) }.getOrNull() ?: continue
        if (!RelayP2pPuncher.isAllowedCandidateAddress(srcAddr, allowLoopback)) continue
        val src = InetSocketAddress(srcAddr, senderPort)

        when (decoded.kind) {
            RelayP2pCrypto.PUNCH_PING -> {
                val pong = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PONG, RelayP2pCrypto.DIR_CLIENT, decoded.nonce)
                backend.sendDatagram(pong, pong.size, senderIp, senderPort)
                synchronized(candLock) {
                    if (remoteCandKeys.add(RelayP2pPuncher.formatEndpoint(src))) {
                        remoteCands += src
                    }
                }
                sendPing(src)
            }
            RelayP2pCrypto.PUNCH_PONG -> {
                val sent = pendingPings.remove(ByteBuffer.wrap(decoded.nonce).long)
                if (sent != null) {
                    val rttMs = ((System.nanoTime() - sent) / 1_000_000L).coerceAtLeast(0L)
                    val hit = QuicPunchHit(peer = src, rttMillis = rttMs)
                    val prevBest = bestHit
                    if (prevBest == null) {
                        bestHit = hit
                        val singleOrFastDirect = rttMs <= P2P_QUIC_FAST_HIT_RTT_MS &&
                            (src.address is Inet6Address || snapshot.size <= 1)
                        if (singleOrFastDirect) {
                            return hit
                        }
                        // Give faster direct IPv6/LAN candidates a 300ms settle window to beat a slow VPN/proxy path.
                        settleDeadlineNanos = minOf(deadlineNanos, System.nanoTime() + P2P_QUIC_SETTLE_WINDOW_NANOS)
                        for (ep in snapshot) {
                            if (ep.address != src.address || ep.port != src.port) {
                                sendPing(ep)
                            }
                        }
                    } else if (isBetterPunchHit(hit, prevBest)) {
                        bestHit = hit
                    }
                }
            }
        }
    }
    return bestHit
}
