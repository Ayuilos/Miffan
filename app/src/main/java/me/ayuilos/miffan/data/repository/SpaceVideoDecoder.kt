package me.ayuilos.miffan.data.repository

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.write
import me.rerere.cuaspace.SpaceMediaEvent

/**
 * Decodes a Space's H.264 frames onto a Surface. Without a Surface nothing is decoded; a new codec epoch
 * or a new frame size starts over at the next keyframe ([needKeyframe] asks for one). A new Surface
 * moves to a running codec as it is (API 23), and starts over only where that is not possible.
 * [rendered] gets each frame's sequence once the codec has drawn it.
 *
 * Frames go in and pictures come out at the same time (the read side of [rwLock]); starting over takes
 * the write side. The output thread blocks in `dequeueOutputBuffer` instead of polling. The callbacks
 * run outside the lock.
 */
internal class SpaceVideoDecoder(
    private val needKeyframe: () -> Unit,
    private val rendered: (Long) -> Unit,
) : Closeable {
    private val rwLock = ReentrantReadWriteLock()
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val codecReady = java.lang.Object()
    private val closed = AtomicBoolean()
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var surface: Surface? = null
    @Volatile private var epoch = -1L
    @Volatile private var width = 0
    @Volatile private var height = 0
    @Volatile private var waitingKeyframe = true
    private val failures = AtomicInteger()
    private val drain = Thread({
        val info = MediaCodec.BufferInfo()
        val drawn = LongArray(32)
        while (!closed.get()) {
            val c = codec
            if (c == null) {
                synchronized(codecReady) { if (!closed.get() && codec == null) codecReady.wait(50) }
                continue
            }
            var count = 0
            var broken = false
            rwLock.readLock().lock()
            try {
                if (codec === c) {
                    try {
                        var index = c.dequeueOutputBuffer(info, 10_000)
                        while (index >= 0) {
                            c.releaseOutputBuffer(index, true)
                            if (count < drawn.size) drawn[count++] = info.presentationTimeUs
                            index = if (count < drawn.size) c.dequeueOutputBuffer(info, 0) else -1
                        }
                    } catch (_: Exception) {
                        broken = true
                    }
                }
            } finally {
                rwLock.readLock().unlock()
            }
            for (i in 0 until count) rendered(drawn[i])
            if (broken) {
                rwLock.write { if (codec === c) reset() }
                // A codec in a bad state throws at once every time; do not spin on it.
                try { Thread.sleep(2) } catch (_: InterruptedException) { }
            }
        }
    }, "SpaceVideoOutput").apply { isDaemon = true; start() }

    private fun wake() = synchronized(codecReady) { codecReady.notifyAll() }

    fun setSurface(target: Surface?) {
        rwLock.write {
            surface = target
            val c = codec
            if (Build.VERSION.SDK_INT >= 23 && c != null && target != null) {
                try { c.setOutputSurface(target); return@write } catch (_: Exception) { /* start over below */ }
            }
            reset()
        }
        wake()
    }

    /** Queues one frame; frames before the next keyframe are dropped after any reset. */
    fun frame(frame: SpaceMediaEvent.Frame) {
        if (surface == null) return
        if (frame.codecEpoch != epoch || frame.width != width || frame.height != height) {
            rwLock.write {
                if (frame.codecEpoch != epoch || frame.width != width || frame.height != height) {
                    reset()
                    epoch = frame.codecEpoch
                    width = frame.width
                    height = frame.height
                }
            }
        }
        if (waitingKeyframe) {
            if (!frame.keyframe) { needKeyframe(); return }
            val ready = rwLock.write {
                if (waitingKeyframe) {
                    if (codec == null && !create()) return@write false
                    waitingKeyframe = false
                }
                true
            }
            wake()
            if (!ready) return
        }
        var startOver = false
        var notifyKeyframe = false
        var failedCodec: MediaCodec? = null
        rwLock.readLock().lock()
        try {
            val c = codec ?: return
            try {
                val index = c.dequeueInputBuffer(10_000)
                if (index < 0) return
                val buffer = c.getInputBuffer(index) ?: return
                if (frame.data.size > buffer.capacity()) {
                    c.queueInputBuffer(index, 0, 0, frame.sequence, 0)
                    failedCodec = c
                    startOver = true
                    return
                }
                buffer.clear()
                buffer.put(frame.data)
                // The sequence rides as the timestamp, so the output side knows which frame it drew.
                c.queueInputBuffer(index, 0, frame.data.size, frame.sequence,
                    if (frame.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                failures.set(0)
            } catch (_: Exception) {
                notifyKeyframe = true
                failedCodec = c
                if (failures.incrementAndGet() >= 3) startOver = true
            }
        } finally {
            rwLock.readLock().unlock()
            if (startOver) {
                rwLock.write { if (codec === failedCodec) reset() }
            }
            if (notifyKeyframe || startOver) {
                needKeyframe()
            }
        }
    }

    /** Needs the write lock. */
    private fun create(): Boolean {
        val target = surface ?: return false
        if (width <= 0 || height <= 0) return false
        return try {
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                configure(format, target, null, 0)
                start()
            }
            true
        } catch (_: Exception) {
            codec?.let { runCatching { it.release() } }
            codec = null
            false
        }
    }

    /** Drops the codec; the next keyframe builds a new one. Needs the write lock. */
    private fun reset() {
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        waitingKeyframe = true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        rwLock.write { reset() }
        wake()
        if (Thread.currentThread() !== drain) drain.join(2_000)
    }
}
