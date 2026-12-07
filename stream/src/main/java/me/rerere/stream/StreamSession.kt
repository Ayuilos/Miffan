package me.rerere.stream

import android.content.Context
import android.view.Surface
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.stream.StreamProtocol.value
import java.io.Closeable
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class StreamSession(private val host: StreamHost, private val app: StreamApp, private val udpAddress: String,
    private val config: StreamConfig, surface: Surface, audioContext: Context? = null,
    udpTransport: StreamUdpTransport? = null,
    /** What the caller's preflight just fetched; the first attempt starts from it instead of asking again. */
    private val initialServerInfo: StreamServerInfo? = null) : Closeable {
    private val mutableState = MutableStateFlow<StreamState>(StreamState.Connecting)
    val state: StateFlow<StreamState> = mutableState.asStateFlow()
    private val mutableStats = MutableStateFlow(StreamStats())
    val stats: StateFlow<StreamStats> = mutableStats.asStateFlow()
    private val received = AtomicLong()
    /** Video + audio UDP payloads including RTP/encryption/FEC; excludes IP/UDP headers and TCP. */
    val bytesReceived: Long get() = received.get()
    val audio: StreamAudioControl? = audioContext?.let { StreamAudioControl(it.applicationContext,
        { change -> mutableStats.update(change) }, onEnabledChange = { on ->
            // Native code drops the audio packets while nobody plays them, without a call into Java.
            if (nativeActive) StreamNative.setAudioEnabled(on)
        }) }
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val finished = CountDownLatch(1)
    @Volatile private var stop = CountDownLatch(1)
    @Volatile private var bridge = TcpBridge(host.connector)
    private val udpBridge = udpTransport?.let { UdpBridge(it, onTransportClosed = ::onUdpTransportClosed) }
    @Volatile private var currentSurface: Surface? = surface
    @Volatile private var stage = 0
    @Volatile private var failure: StreamState.Failed? = null
    @Volatile private var decoderFailure = false
    @Volatile private var worker: Thread? = null
    private var watcher: Job? = null
    @Volatile private var decoder: StreamDecoder? = null
    internal var allowSoftwareDecoder = false
    private val inputs = Any()
    private val pressedKeys = mutableMapOf<Int, Int>()
    private val pressedButtons = mutableSetOf<StreamMouseButton>()
    private val metrics = Any()
    private var firstFrameTime = 0L
    private var bytes = 0L
    private var meanTotal = 0.0
    private var previousFrame = -1
    // Frame counters live here and reach [stats] once per [publish], not with a StateFlow update per frame.
    private var receivedFrames = 0L
    private var renderedFrames = 0L
    private var droppedFrames = 0L
    private var decodeMaxMs = 0.0
    @Volatile private var hasReceivedFrame = false
    @Volatile private var hasRenderedFrame = false
    @Volatile private var nativeActive = false
    @Volatile private var nativeEstablished = false
    @Volatile private var connectionDeadline = Long.MAX_VALUE
    @Volatile private var decoderConfiguring = false
    private var launchCompletedAt = 0L
    private var controlReady = false

    init { require(StreamProtocol.numericAddress(udpAddress)) { "UDP address must be numeric IPv4 or IPv6" } }

    fun start(scope: CoroutineScope) {
        check(!closed.get() && started.compareAndSet(false, true)) { "Session already started or closed" }
        synchronized(processLock) {
            if (active != null) {
                audio?.close(); udpBridge?.close(); mutableState.value = StreamState.Failed(StreamFailureReason.BUSY, 0, -201); finished.countDown(); return
            }
            active = this
        }
        watcher = scope.launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { close() } }
        worker = Thread({ run() }, "StreamSession").apply { start() }
    }
    private fun run() {
        connectionDeadline = Long.MAX_VALUE
        val watchdog = Thread({
            while (finished.count > 0) {
                if (!closed.get() && mutableState.value !is StreamState.Streaming && System.nanoTime() >= connectionDeadline && failure == null) {
                    failure = StreamState.Failed(when {
                        decoderConfiguring || hasReceivedFrame -> StreamFailureReason.DECODER
                        stage >= 8 -> StreamFailureReason.UDP_UNREACHABLE
                        else -> StreamFailureReason.TCP_RTSP
                    }, stage, -202)
                    stop.countDown(); bridge.close(); udpBridge?.resetChannels()
                }
                if (closed.get() || failure != null) interruptOwned()
                Thread.sleep(20)
            }
        }, "StreamDeadline").apply { isDaemon = true; start() }
        try {
            while (!closed.get() && host.retryAfterMillis > 0) {
                mutableStats.update { it.copy(retryAfterMillis = host.retryAfterMillis) }
                Thread.sleep(minOf(50, host.retryAfterMillis.coerceAtLeast(1)))
            }
            mutableStats.update { it.copy(retryAfterMillis = 0) }
            connectionDeadline = System.nanoTime() + config.connectTimeoutMillis * 1_000_000
            var codecs = config.codecs
            var prefetchedInfo = initialServerInfo
            while (!closed.get() && failure == null) {
                stage = 0; launchCompletedAt = 0; controlReady = false; nativeEstablished = false; decoderFailure = false; stop = CountDownLatch(1); decoder = StreamDecoder(this)
                val info = prefetchedInfo?.also { prefetchedInfo = null }
                    ?: StreamProtocol.server(host.request("serverinfo", bridge = bridge, timeout = remaining(connectionDeadline)))
                if (!info.paired) throw StreamException(StreamFailureReason.HOST_REJECTED)
                val random = SecureRandom(); val key = ByteArray(16).also(random::nextBytes)
                val iv = ByteArray(16); random.nextBytes(iv); iv.fill(0, 4)
                val keyId = ((iv[0].toInt() and 255) shl 24) or ((iv[1].toInt() and 255) shl 16) or
                    ((iv[2].toInt() and 255) shl 8) or (iv[3].toInt() and 255)
                val response = try { host.request(if (info.currentApp != 0) "resume" else "launch", mapOf(
                    "appid" to app.id.toString(), "mode" to "${config.width}x${config.height}x${config.fps}",
                    "additionalStates" to "1", "sops" to "0", "rikey" to StreamProtocol.hex(key), "rikeyid" to keyId.toString(),
                    "localAudioPlayMode" to "0", "surroundAudioInfo" to "196610", "remoteControllersBitmap" to "0",
                    "gcmap" to "0", "corever" to "1"), bridge = bridge, timeout = remaining(connectionDeadline))
                } finally {
                    // Start after the response, not before a potentially slow forwarded HTTP request.
                    // If the reply is lost, use the request's end as a conservative anchor.
                    launchCompletedAt = System.nanoTime()
                }
                if (response.value("gamesession") == "0" || response.value("resume") == "0") throw StreamException(StreamFailureReason.HOST_REJECTED)
                val url = response.value("sessionUrl0")
                if (!url.startsWith("rtspenc://")) throw StreamException(StreamFailureReason.ENCRYPTION_REQUIRED)
                if (closed.get() || failure != null) break
                nativeActive = true
                StreamNative.setAudioEnabled(audio?.enabled?.value == true)
                val result = try {
                    StreamNative.run(this, udpAddress, info.version, info.gfeVersion, info.codecModeSupport, url,
                        config.width, config.height, config.fps, config.bitrateKbps,
                        (if (StreamCodec.H264 in codecs) 1 else 0) or (if (StreamCodec.HEVC in codecs) 0x100 else 0),
                        key, iv, udpBridge != null)
                } finally { nativeActive = false; key.fill(0); iv.fill(0) }
                decoder?.close(); decoder = null; bridge.close(); bridge.awaitStopped(2000); udpBridge?.resetChannels()
                if (!controlReady && launchCompletedAt != 0L) host.deferLaunch(launchCompletedAt)
                val wasStreaming = mutableState.value is StreamState.Streaming
                if (decoderFailure && wasStreaming) connectionDeadline = System.nanoTime() + config.connectTimeoutMillis * 1_000_000
                if (decoderFailure && StreamCodec.HEVC in codecs && StreamCodec.H264 in codecs && !closed.get() && System.nanoTime() < connectionDeadline) {
                    codecs = setOf(StreamCodec.H264); failure = null; mutableState.value = StreamState.Connecting
                    bridge = TcpBridge(host.connector); resetMetrics(); continue
                }
                if (decoderFailure && !closed.get() && failure == null) failure = StreamState.Failed(StreamFailureReason.DECODER, stage, -200)
                if (!closed.get() && failure == null && result != 0) failure = streamFailure(stage, result)
                break
            }
        } catch (e: Throwable) {
            if (!closed.get() && failure == null) failure = if (e is StreamException) StreamState.Failed(e.reason, e.stage, e.code)
                else StreamState.Failed(StreamFailureReason.TCP_RTSP, stage, -203)
        } finally {
            if (!controlReady && launchCompletedAt != 0L) host.deferLaunch(launchCompletedAt)
            audio?.close(); releaseAllInput(); bridge.close(); bridge.awaitStopped(2000); udpBridge?.close(); decoder?.close(); decoder = null
            mutableState.value = failure ?: StreamState.Closed
            synchronized(processLock) { if (active === this) active = null }
            finished.countDown(); watchdog.join(1000); watcher?.cancel()
        }
    }
    private fun remaining(deadline: Long) = ((deadline - System.nanoTime()) / 1_000_000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    private fun interruptOwned() = synchronized(processLock) { if (active === this && nativeActive) StreamNative.interrupt() }
    private fun onUdpTransportClosed() {
        if (closed.get()) return
        if (failure == null) {
            failure = StreamState.Failed(StreamFailureReason.UDP_UNREACHABLE, stage, -204)
        }
        stop.countDown()
        bridge.close()
        interruptOwned()
    }
    // JNI callbacks, only called while this session owns common-c.
    private fun receivedUdpBytes(bytes: Long) { received.addAndGet(bytes) }
    private fun setupAudio(rate: Int, channels: Int, streams: Int, coupled: Int, samples: Int, mapping: ByteArray) {
        audio?.configure(StreamOpusConfig(rate, channels, streams, coupled, samples, mapping))
    }
    private fun submitAudio(data: ByteArray) { audio?.packet(data) }
    private fun openTcp(port: Int): Int = if (closed.get() || failure != null || decoderFailure) -1 else bridge.open(port)
    private fun openUdp(flow: Int): Int = if (closed.get() || failure != null || decoderFailure) -1 else (udpBridge?.open(flow.toByte()) ?: -1)
    private fun setupDecoder(format: Int, width: Int, height: Int, fps: Int): Boolean {
        mutableStats.update { it.copy(codec = if (format and 0x100 != 0) StreamCodec.HEVC else StreamCodec.H264, width = width, height = height, fps = fps) }
        decoderConfiguring = true
        val ok = try { decoder!!.setup(format, width, height, currentSurface) } finally { decoderConfiguring = false }
        if (!ok) decoderFailure = true
        return ok
    }
    // JNI callback: the frame is [length] bytes at the start of a direct buffer that native code reuses.
    private fun submitFrameBuffer(data: java.nio.ByteBuffer, length: Int, pts: Long, frameNumber: Int, idr: Boolean): Boolean {
        synchronized(metrics) {
            if (firstFrameTime == 0L) firstFrameTime = System.nanoTime()
            bytes += length
            val lost = if (previousFrame >= 0) (frameNumber - previousFrame - 1).coerceAtLeast(0) else 0
            previousFrame = frameNumber
            receivedFrames++
            droppedFrames += lost
            hasReceivedFrame = true
        }
        return decoder?.frame(data, length, pts, idr) ?: false
    }
    private fun nativeEvent(kind: Int, newStage: Int, code: Int) {
        when (kind) {
            0 -> {
                stage = newStage
                if (newStage >= 9) { controlReady = true; host.controlEstablished() }
            }
            1 -> if (!decoderFailure && failure == null && !closed.get()) failure = streamFailure(newStage, code)
            2 -> {
                nativeEstablished = true
                if (hasRenderedFrame && !closed.get() && failure == null) mutableState.value = StreamState.Streaming
            }
            3 -> { if (!closed.get() && failure == null && !decoderFailure) failure = streamFailure(stage, code); stop.countDown() }
        }
    }
    private fun waitForStop() {
        while (!stop.await(100, TimeUnit.MILLISECONDS)) {
            if (closed.get() || failure != null || decoderFailure) break
            publish()
        }
        releaseAllInput()
    }
    private fun publish() {
        val n = StreamNative.networkStats()
        synchronized(metrics) {
            val elapsed = if (firstFrameTime == 0L) 0.0 else (System.nanoTime() - firstFrameTime) / 1e9
            mutableStats.update { it.copy(videoEncrypted = n[0] != 0L, audioEncrypted = n[1] != 0L, controlEncrypted = n[2] != 0L,
                rttMs = n[3].takeIf { v -> v >= 0 }?.toInt(), audioPackets = n[4], fecFailureEvents = n[5], idrRequestsSent = n[6],
                receivedFrames = receivedFrames, renderedFrames = renderedFrames, droppedFrames = droppedFrames,
                decodeMeanMs = if (renderedFrames > 0) meanTotal / renderedFrames else 0.0, decodeMaxMs = decodeMaxMs,
                receivedFps = if (elapsed > 0) receivedFrames / elapsed else 0.0,
                renderedFps = if (elapsed > 0) renderedFrames / elapsed else 0.0,
                bitrateKbps = if (elapsed > 0) bytes * 8 / elapsed / 1000 else 0.0) }
        }
    }
    internal fun decoderConfigured(name: String, low: Boolean, hardware: Boolean) {
        mutableStats.update { it.copy(decoderName = name, lowLatency = low, hardwareAccelerated = hardware) }
    }
    internal fun rendered(ms: Double) {
        synchronized(metrics) {
            meanTotal += ms
            renderedFrames++
            decodeMaxMs = maxOf(decodeMaxMs, ms)
            hasRenderedFrame = true
        }
        if (nativeEstablished && !closed.get() && failure == null) mutableState.value = StreamState.Streaming
    }
    internal fun dropped() { synchronized(metrics) { droppedFrames++ } }
    internal fun decoderFailed() { decoderFailure = true; stop.countDown(); interruptOwned() }
    private fun resetMetrics() = synchronized(metrics) {
        firstFrameTime = 0; bytes = 0; meanTotal = 0.0; previousFrame = -1
        receivedFrames = 0; renderedFrames = 0; droppedFrames = 0; decodeMaxMs = 0.0
        hasReceivedFrame = false; hasRenderedFrame = false
        mutableStats.value = StreamStats()
    }
    private fun send(kind: Int, a: Int, b: Int = 0, c: Int = 0, d: Int = 0) {
        synchronized(processLock) { if (active === this && nativeActive) StreamNative.input(kind, a, b, c, d) }
    }
    fun mousePosition(x: Int, y: Int, referenceWidth: Int, referenceHeight: Int) {
        require(referenceWidth in 1..32767 && referenceHeight in 1..32767)
        send(1, x.coerceIn(0, referenceWidth), y.coerceIn(0, referenceHeight), referenceWidth, referenceHeight)
    }
    fun mouseMove(dx: Int, dy: Int) = send(0, dx.coerceIn(-32768, 32767), dy.coerceIn(-32768, 32767))
    fun mouseButton(button: StreamMouseButton, down: Boolean) = synchronized(inputs) {
        if (down) pressedButtons.add(button) else pressedButtons.remove(button)
        send(2, button.wire, if (down) 1 else 0)
    }
    fun scroll(vertical: Int, horizontal: Int) {
        send(3, vertical.coerceIn(-32768, 32767)); send(4, horizontal.coerceIn(-32768, 32767))
    }
    fun key(windowsVirtualKey: Int, down: Boolean, modifiers: Int) = synchronized(inputs) {
        require(windowsVirtualKey in 0..255 && modifiers in 0..31)
        if (down) pressedKeys[windowsVirtualKey] = modifiers else pressedKeys.remove(windowsVirtualKey)
        send(5, windowsVirtualKey, if (down) 1 else 0, modifiers)
    }
    fun releaseAllInput() = synchronized(inputs) {
        pressedKeys.toMap().forEach { (key, mods) -> send(5, key, 0, mods) }; pressedKeys.clear()
        pressedButtons.toList().forEach { send(2, it.wire, 0) }; pressedButtons.clear()
    }
    fun setSurface(surface: Surface?) {
        currentSurface = surface; decoder?.surface(surface)
        requestIdr()
    }
    internal fun requestIdr() {
        synchronized(processLock) { if (active === this && nativeActive) StreamNative.idr() }
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        audio?.close(); releaseAllInput(); stop.countDown(); bridge.close(); udpBridge?.close(); interruptOwned()
        if (!started.get()) { mutableState.value = StreamState.Closed; finished.countDown() }
    }
    /** Wait off the UI thread before starting another candidate. */
    fun awaitStopped(timeoutMillis: Long = 10000): Boolean = finished.await(timeoutMillis, TimeUnit.MILLISECONDS)
    private companion object { val processLock = Any(); var active: StreamSession? = null }
}
