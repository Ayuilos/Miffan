package me.rerere.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.write

/**
 * Decodes a stream's frames onto a Surface. Frames go in and decoded pictures come out at the same
 * time (both under the read side of [rwLock]); anything that replaces or reconfigures the codec takes
 * the write side. The output thread blocks in `dequeueOutputBuffer` instead of polling, so a picture is
 * released the moment the codec has it.
 */
internal class StreamDecoder(private val session: StreamSession) : Closeable {
    private val rwLock = ReentrantReadWriteLock()
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val codecReady = java.lang.Object()
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var surface: Surface? = null
    private var mime = ""
    private var width = 0
    private var height = 0
    private val closed = AtomicBoolean()
    private val submitted = ConcurrentHashMap<Long, Long>()
    private val failures = AtomicInteger()
    @Volatile private var lastOutput = System.nanoTime()
    private var stallRecoveries = 0
    @Volatile private var waitingIdr = true
    private val drain = Thread({
        val info = MediaCodec.BufferInfo()
        while (!closed.get()) {
            try {
                val c = codec
                if (c == null) {
                    synchronized(codecReady) { if (!closed.get() && codec == null) codecReady.wait(50) }
                    continue
                }
                var stalled = false
                rwLock.readLock().lock()
                try {
                    if (codec === c) {
                        var index = c.dequeueOutputBuffer(info, 10_000)
                        while (index >= 0) {
                            val now = System.nanoTime(); lastOutput = now; stallRecoveries = 0
                            val start = submitted.remove(info.presentationTimeUs)
                            c.releaseOutputBuffer(index, surface != null)
                            if (start != null && info.size >= 0) session.rendered((now - start) / 1e6)
                            index = c.dequeueOutputBuffer(info, 0)
                        }
                        // Bound stalled codecs; fallback must not wait forever for output.
                        val checkTime = now()
                        // A new frame after a network gap must get its own decode budget.
                        // Only pending inputs that actually waited 3s indicate a codec stall.
                        stalled = checkTime - lastOutput > 3_000_000_000L && submitted.values.any { checkTime - it > 3_000_000_000L }
                    }
                } finally { rwLock.readLock().unlock() }
                if (stalled) {
                    // Flushing changes the codec: the write side, taken only after the read side was given up.
                    rwLock.writeLock().lock()
                    try {
                        if (codec === c) {
                            // Lost references may leave a valid codec waiting for an IDR.
                            // Flush and retry before treating repeated stalls as decoder failure.
                            if (++stallRecoveries >= 3) session.decoderFailed()
                            else { c.flush(); waitingIdr = true; session.requestIdr() }
                            lastOutput = now(); submitted.clear()
                        }
                    } finally { rwLock.writeLock().unlock() }
                }
            } catch (_: Exception) {
                if (failures.incrementAndGet() >= 3) session.decoderFailed()
                // A codec in a bad state throws at once every time; do not spin on it.
                try { Thread.sleep(2) } catch (_: InterruptedException) { }
            }
        }
    }, "StreamCodecOutput").apply { isDaemon = true; start() }
    private fun now() = System.nanoTime()
    private fun wake() = synchronized(codecReady) { codecReady.notifyAll() }

    fun setup(format: Int, w: Int, h: Int, target: Surface?): Boolean {
        val ok = rwLock.write {
            mime = if (format and 0x100 != 0) "video/hevc" else "video/avc"; width = w; height = h; surface = target
            runCatching { recreate() }.isSuccess
        }
        wake()
        return ok
    }
    private fun recreate() {
        codec?.let { runCatching { it.stop() }; it.release() }; codec = null
        submitted.clear(); waitingIdr = true; stallRecoveries = 0; lastOutput = now()
        val target = surface ?: return
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            !it.isEncoder && it.supportedTypes.any { t -> t == mime } &&
                it.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(width, height) == true
        }.sortedByDescending { if (Build.VERSION.SDK_INT >= 29) it.isHardwareAccelerated else !it.name.startsWith("OMX.google.") }
        var last: Throwable? = null
        for (candidate in candidates) {
            val hardware = if (Build.VERSION.SDK_INT >= 29) candidate.isHardwareAccelerated else !candidate.name.startsWith("OMX.google.")
            // Emulator software codecs are allowed only with an explicit test configuration.
            if (!hardware && !session.allowSoftwareDecoder) continue
            var c: MediaCodec? = null
            try {
                c = MediaCodec.createByCodecName(candidate.name)
                val caps = candidate.getCapabilitiesForType(mime)
                var low = Build.VERSION.SDK_INT >= 30 && caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                val f = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (low) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (Build.VERSION.SDK_INT >= 31) {
                    for ((key, value) in listOf("vendor.qti-ext-dec-low-latency.enable" to 1, "vendor.qti-ext-dec-picture-order.enable" to 0)) {
                        if (key in c.supportedVendorParameters && c.getParameterDescriptor(key)?.type == MediaFormat.TYPE_INTEGER) {
                            f.setInteger(key, value); if (key.contains("low-latency")) low = true
                        }
                    }
                }
                c.configure(f, target, null, 0); c.start(); codec = c
                session.decoderConfigured(candidate.name, low, hardware); return
            } catch (e: Throwable) { last = e; c?.let { runCatching { it.release() } } }
        }
        throw IllegalStateException("No usable decoder", last)
    }
    fun surface(target: Surface?) {
        rwLock.write {
            surface = target
            if (mime.isNotEmpty()) {
                val c = codec
                // A running codec can move to the new Surface without being rebuilt (API 23). Detaching
                // (null) still rebuilds, which releases the old Surface for the caller to close.
                if (Build.VERSION.SDK_INT >= 23 && c != null && target != null) {
                    try { c.setOutputSurface(target); return@write } catch (_: Exception) { /* rebuild below */ }
                }
                try { recreate() } catch (_: Exception) { session.decoderFailed() }
            }
        }
        wake()
    }
    fun frame(bytes: ByteArray, pts: Long, idr: Boolean): Boolean {
        rwLock.readLock().lock()
        try {
            val c = codec ?: return true // Keep receiving and maintaining the encrypted session without a Surface.
            if (waitingIdr && !idr) return false
            try {
                val index = c.dequeueInputBuffer(1000)
                if (index < 0) { session.dropped(); return false }
                val buffer = c.getInputBuffer(index)!!
                if (bytes.size > buffer.capacity()) { c.queueInputBuffer(index, 0, 0, pts, 0); session.dropped(); return false }
                buffer.clear(); buffer.put(bytes)
                val time = now()
                submitted[pts] = time
                c.queueInputBuffer(index, 0, bytes.size, pts, 0)
                waitingIdr = false; failures.set(0)
                return true
            } catch (_: Exception) { if (failures.incrementAndGet() >= 3) session.decoderFailed(); return false }
        } finally { rwLock.readLock().unlock() }
    }
    /** [frame] for a frame held in a direct buffer ([length] bytes from its start): no array is made. */
    fun frame(data: java.nio.ByteBuffer, length: Int, pts: Long, idr: Boolean): Boolean {
        rwLock.readLock().lock()
        try {
            val c = codec ?: return true // Keep receiving and maintaining the encrypted session without a Surface.
            if (waitingIdr && !idr) return false
            try {
                val index = c.dequeueInputBuffer(1000)
                if (index < 0) { session.dropped(); return false }
                val buffer = c.getInputBuffer(index)!!
                if (length > buffer.capacity()) { c.queueInputBuffer(index, 0, 0, pts, 0); session.dropped(); return false }
                buffer.clear()
                data.clear(); data.limit(length)
                buffer.put(data)
                submitted[pts] = now()
                c.queueInputBuffer(index, 0, length, pts, 0)
                waitingIdr = false; failures.set(0)
                return true
            } catch (_: Exception) { if (failures.incrementAndGet() >= 3) session.decoderFailed(); return false }
        } finally { rwLock.readLock().unlock() }
    }
    override fun close() {
        closed.set(true)
        rwLock.write { codec?.let { runCatching { it.stop() }; runCatching { it.release() } }; codec = null; submitted.clear() }
        wake()
        if (Thread.currentThread() !== drain) drain.join(2000)
    }
}
