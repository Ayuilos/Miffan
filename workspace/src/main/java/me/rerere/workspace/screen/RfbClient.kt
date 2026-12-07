package me.rerere.workspace.screen

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/** Credentials for the remote VNC server. Apple Remote Desktop auth uses the macOS account. */
data class RfbCredentials(val username: String? = null, val password: String? = null) {
    override fun toString(): String = "RfbCredentials(username=$username, password=[redacted])"
}

data class RfbServerInfo(
    val protocolVersion: String,
    val securityTypes: List<Int>,
    val securityType: Int,
    val width: Int,
    val height: Int,
    val name: String,
)

/** A framebuffer region in full-resolution server pixels. */
data class RfbRect(val x: Int, val y: Int, val width: Int, val height: Int)

/**
 * The remote pointer shape in server pixels: ARGB [pixels] (transparent where the server's mask
 * is clear) with its hotspot. A zero-size cursor means the server hides the pointer.
 */
class RfbCursor(val width: Int, val height: Int, val hotspotX: Int, val hotspotY: Int, val pixels: IntArray)

sealed interface RfbEvent {
    /**
     * One update has been applied. [resized] means the framebuffer was reallocated and every
     * pixel must be treated as changed; [rects] then still lists only the regions sent.
     */
    data class FramebufferUpdated(
        val rects: List<RfbRect>,
        val encodings: Set<Int>,
        val resized: Boolean,
        /** Set when this update changed the pointer shape. */
        val cursor: RfbCursor? = null,
        /** Tight used its JPEG subencoding in at least one rectangle. */
        val hasTightJpeg: Boolean = false,
    ) : RfbEvent
    data object ColorMapUpdated : RfbEvent
    data object Bell : RfbEvent
    data class CutText(val text: String) : RfbEvent
}

class RfbAuthenticationException(message: String) : IOException(message)

/** Opaque ARGB framebuffer owned by one [RfbClient]. */
class Framebuffer(width: Int, height: Int) {
    var width: Int = width
        private set
    var height: Int = height
        private set
    var pixels: IntArray = IntArray(width * height)
        private set

    internal fun resize(width: Int, height: Int) {
        this.width = width
        this.height = height
        pixels = IntArray(width * height)
    }
}

/**
 * Minimal RFB 3.3/3.8 client. Not thread-safe for reads; input events may be sent from another
 * thread because writes are serialized on [output].
 */
class RfbClient(
    input: InputStream,
    output: OutputStream,
    private val credentials: RfbCredentials?,
    jpeg: RfbJpegDecoder? = null,
    /** Fixed for the connection so an update already in flight never changes format. */
    private val pixelFormat: RfbPixelFormat = RfbPixelFormat.RGB888,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val network = TimedInputStream(input, nanoTime)
    private val counter = CountingInputStream(BufferedInputStream(network, 1 shl 16))
    private val input = DataInputStream(counter)
    private val output = DataOutputStream(BufferedOutputStream(output))
    private val zrle = ZrleDecoder(pixelFormat)
    private val tight = TightDecoder(jpeg, pixelFormat)
    lateinit var framebuffer: Framebuffer
        private set

    /** Protocol bytes consumed, including skipped padding; used for exact per-update sizes. */
    val bytesRead: Long get() = counter.count

    /** Bytes actually received by the transport, including buffered data. */
    val bytesReceived: Long get() = network.bytesReceived

    /** Client-side inflate + decode time so far, excluding network reads. */
    var decodeNanos: Long = 0
        private set

    /** Time in actual transport reads (buffer hits are not timed). */
    val readNanos: Long get() = network.readNanos

    internal data class MessageHeader(val type: Int, val receivedNanos: Long, val bytesBefore: Long, val readBefore: Long)

    internal fun readMessageHeader(): MessageHeader {
        val bytes = bytesRead
        val reads = readNanos
        val type = input.readUnsignedByte()
        return MessageHeader(type, network.lastReadNanos, bytes, reads)
    }

    fun handshake(preferredEncodings: IntArray = defaultEncodings(jpegQuality = if (tight.supportsJpeg) 6 else null)): RfbServerInfo {
        val versionBytes = ByteArray(12).also(input::readFully)
        val serverVersion = String(versionBytes, StandardCharsets.US_ASCII)
        require(serverVersion.startsWith("RFB ")) { "Not an RFB server" }
        val minor = serverVersion.substring(8, 11).toInt()
        val major = serverVersion.substring(4, 7).toInt()
        val use38 = major > 3 || minor >= 7
        output.write((if (use38) "RFB 003.008\n" else "RFB 003.003\n").toByteArray(StandardCharsets.US_ASCII))
        output.flush()

        val offered: List<Int>
        val chosen: Int
        if (use38) {
            val count = input.readUnsignedByte()
            if (count == 0) throw RfbAuthenticationException(readReason())
            offered = List(count) { input.readUnsignedByte() }
            chosen = chooseSecurity(offered)
            output.writeByte(chosen)
            output.flush()
        } else {
            chosen = input.readInt()
            if (chosen == 0) throw RfbAuthenticationException(readReason())
            offered = listOf(chosen)
        }
        when (chosen) {
            SECURITY_NONE -> Unit
            SECURITY_VNC -> RfbAuth.vnc(input, output, requireNotNull(credentials?.password) { "VNC password required" })
            SECURITY_ARD -> RfbAuth.ard(
                input, output,
                requireNotNull(credentials?.username) { "Username required" },
                requireNotNull(credentials?.password) { "Password required" },
            )
            else -> throw RfbAuthenticationException("Unsupported security type $chosen")
        }
        if (use38 || chosen != SECURITY_NONE) {
            if (input.readInt() != 0) {
                throw RfbAuthenticationException(if (use38) readReason() else "Authentication failed")
            }
        }

        output.writeByte(1) // shared session: keep other viewers connected
        output.flush()
        val width = input.readUnsignedShort()
        val height = input.readUnsignedShort()
        input.skipBytes(16) // server pixel format; we always override it below
        val name = String(ByteArray(input.readInt()).also(input::readFully), StandardCharsets.UTF_8)
        framebuffer = Framebuffer(width, height)

        // One write for both, so the server gets them in a single packet.
        synchronized(output) {
            writePixelFormat()
            writeEncodings(preferredEncodings)
            output.flush()
        }
        return RfbServerInfo(serverVersion.trim(), offered, chosen, width, height, name)
    }

    fun requestUpdate(incremental: Boolean) = synchronized(output) {
        output.writeByte(3)
        output.writeByte(if (incremental) 1 else 0)
        output.writeShort(0)
        output.writeShort(0)
        output.writeShort(framebuffer.width)
        output.writeShort(framebuffer.height)
        output.flush()
    }

    fun pointer(x: Int, y: Int, buttonMask: Int) = synchronized(output) {
        output.writeByte(5)
        output.writeByte(buttonMask)
        output.writeShort(x.coerceIn(0, framebuffer.width - 1))
        output.writeShort(y.coerceIn(0, framebuffer.height - 1))
        output.flush()
    }

    fun key(keysym: Int, down: Boolean) = synchronized(output) {
        output.writeByte(4)
        output.writeByte(if (down) 1 else 0)
        output.writeShort(0)
        output.writeInt(keysym)
        output.flush()
    }

    /** Standard RFB clipboard is ISO-8859-1; characters outside it cannot be sent this way. */
    fun clientCutText(text: String) = synchronized(output) {
        val bytes = text.toByteArray(StandardCharsets.ISO_8859_1)
        output.writeByte(6)
        output.write(ByteArray(3))
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    /** Blocks until one server message has been applied to [framebuffer]. */
    fun readMessage(): RfbEvent {
        while (true) {
            val event = readMessage(readMessageHeader())
            if (event != RfbEvent.ColorMapUpdated) return event
        }
    }

    internal fun readMessage(header: MessageHeader): RfbEvent {
        return when (val type = header.type) {
            0 -> readFramebufferUpdate()
            1 -> {
                input.skipBytes(1)
                input.readUnsignedShort()
                input.skipBytes(input.readUnsignedShort() * 6)
                RfbEvent.ColorMapUpdated
            }
            2 -> RfbEvent.Bell
            3 -> {
                input.skipBytes(3)
                val length = input.readInt()
                if (length !in 0..MAX_CUT_TEXT) throw IOException("Clipboard text of $length bytes")
                RfbEvent.CutText(decodeCutText(ByteArray(length).also(input::readFully)))
            }
            else -> throw IOException("Unknown server message $type")
        }
    }

    private fun readFramebufferUpdate(): RfbEvent {
        input.skipBytes(1)
        val count = input.readUnsignedShort()
        val encodings = mutableSetOf<Int>()
        val rects = ArrayList<RfbRect>(count)
        var resized = false
        var cursor: RfbCursor? = null
        var hasTightJpeg = false
        repeat(count) {
            val x = input.readUnsignedShort()
            val y = input.readUnsignedShort()
            val w = input.readUnsignedShort()
            val h = input.readUnsignedShort()
            val encoding = input.readInt()
            encodings += encoding
            if (encoding != ENCODING_DESKTOP_SIZE && encoding != ENCODING_CURSOR) rects += RfbRect(x, y, w, h)
            val started = nanoTime()
            val readsBefore = readNanos
            when (encoding) {
                ENCODING_RAW -> readRaw(x, y, w, h)
                ENCODING_COPY_RECT -> copyRect(input.readUnsignedShort(), input.readUnsignedShort(), x, y, w, h)
                ENCODING_ZRLE -> zrle.decode(input, framebuffer, x, y, w, h)
                ENCODING_TIGHT -> {
                    val jpegsBefore = tight.jpegRects
                    tight.decode(input, framebuffer, x, y, w, h)
                    if (tight.jpegRects != jpegsBefore) hasTightJpeg = true
                }
                ENCODING_CURSOR -> cursor = readCursor(x, y, w, h)
                ENCODING_DESKTOP_SIZE -> {
                    framebuffer.resize(w, h)
                    resized = true
                }
                else -> throw IOException("Server sent unrequested encoding $encoding")
            }
            decodeNanos += (nanoTime() - started - (readNanos - readsBefore)).coerceAtLeast(0)
        }
        return RfbEvent.FramebufferUpdated(rects, encodings, resized, cursor, hasTightJpeg)
    }

    private var rawRow = ByteArray(0)

    private fun readRaw(x: Int, y: Int, w: Int, h: Int) {
        val bpp = pixelFormat.bytesPerPixel
        val size = w * bpp
        if (rawRow.size < size) rawRow = ByteArray(size)
        val row = rawRow
        val fb = framebuffer
        val pixels = fb.pixels
        for (dy in 0 until h) {
            input.readFully(row, 0, size)
            var offset = (y + dy) * fb.width + x
            var i = 0
            if (pixelFormat == RfbPixelFormat.RGB888) {
                while (i < size) {
                    pixels[offset++] = 0xFF shl 24 or ((row[i + 2].toInt() and 0xFF) shl 16) or
                        ((row[i + 1].toInt() and 0xFF) shl 8) or (row[i].toInt() and 0xFF)
                    i += 4
                }
            } else {
                while (i < size) {
                    pixels[offset++] = RGB565_TO_ARGB[(row[i].toInt() and 0xFF) or ((row[i + 1].toInt() and 0xFF) shl 8)]
                    i += 2
                }
            }
        }
    }

    /** Cursor pseudo-encoding: pixels in the client format, then a 1-bit MSB-first mask. */
    private fun readCursor(hotX: Int, hotY: Int, w: Int, h: Int): RfbCursor {
        val bpp = pixelFormat.bytesPerPixel
        val data = ByteArray(w * h * bpp).also(input::readFully)
        val rowMask = (w + 7) / 8
        val mask = ByteArray(rowMask * h).also(input::readFully)
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val visible = (mask[y * rowMask + x / 8].toInt() shr (7 - x % 8)) and 1 == 1
            if (visible) pixels[y * w + x] = pixelFormat.toArgb(pixelFormat.readPixel(data, (y * w + x) * bpp))
        }
        return RfbCursor(w, h, hotX, hotY, pixels)
    }

    private fun copyRect(sx: Int, sy: Int, x: Int, y: Int, w: Int, h: Int) {
        val fb = framebuffer
        val pixels = fb.pixels
        val stride = fb.width
        // Rows go in the direction that never overwrites a source row still to be read; a copy within
        // one row is safe because System.arraycopy handles overlap.
        if (y <= sy) {
            for (dy in 0 until h) System.arraycopy(pixels, (sy + dy) * stride + sx, pixels, (y + dy) * stride + x, w)
        } else {
            for (dy in h - 1 downTo 0) System.arraycopy(pixels, (sy + dy) * stride + sx, pixels, (y + dy) * stride + x, w)
        }
    }

    private fun chooseSecurity(offered: List<Int>): Int {
        val hasUser = credentials?.username != null
        val hasPassword = credentials?.password != null
        return when {
            SECURITY_NONE in offered -> SECURITY_NONE
            hasUser && hasPassword && SECURITY_ARD in offered -> SECURITY_ARD
            hasPassword && SECURITY_VNC in offered -> SECURITY_VNC
            else -> throw RfbAuthenticationException("No supported security type in $offered")
        }
    }

    private fun writePixelFormat() {
        output.writeByte(0)
        output.write(ByteArray(3))
        output.writeByte(pixelFormat.bitsPerPixel)
        output.writeByte(pixelFormat.depth)
        output.writeByte(0) // little endian
        output.writeByte(1) // true colour
        output.writeShort(pixelFormat.redMax)
        output.writeShort(pixelFormat.greenMax)
        output.writeShort(pixelFormat.blueMax)
        output.writeByte(pixelFormat.redShift)
        output.writeByte(pixelFormat.greenShift)
        output.writeByte(pixelFormat.blueShift)
        output.write(ByteArray(3))
    }

    private fun writeEncodings(encodings: IntArray) {
        output.writeByte(2)
        output.writeByte(0)
        output.writeShort(encodings.size)
        encodings.forEach(output::writeInt)
    }

    private fun readReason(): String =
        String(ByteArray(input.readInt()).also(input::readFully), StandardCharsets.UTF_8)

    companion object {
        const val SECURITY_NONE = 1
        const val SECURITY_VNC = 2
        const val SECURITY_ARD = 30

        const val ENCODING_RAW = 0
        const val ENCODING_COPY_RECT = 1
        /** Statistics marker only; never advertised on the wire. */
        internal const val ENCODING_TIGHT_JPEG = Int.MIN_VALUE
        const val ENCODING_TIGHT = 7
        const val ENCODING_ZRLE = 16
        const val ENCODING_DESKTOP_SIZE = -223
        const val ENCODING_CURSOR = -239
        private const val ENCODING_COMPRESS_LEVEL_0 = -256
        private const val ENCODING_QUALITY_LEVEL_0 = -32

        /** Tight first when JPEG is available; [jpegQuality] 0..9 also enables lossy Tight. */
        fun defaultEncodings(jpegQuality: Int?, compressLevel: Int = 6): IntArray = buildList {
            if (jpegQuality != null) add(ENCODING_TIGHT)
            add(ENCODING_ZRLE)
            if (jpegQuality == null) add(ENCODING_TIGHT)
            add(ENCODING_COPY_RECT)
            add(ENCODING_RAW)
            add(ENCODING_DESKTOP_SIZE)
            add(ENCODING_CURSOR)
            add(ENCODING_COMPRESS_LEVEL_0 + compressLevel)
            if (jpegQuality != null) add(ENCODING_QUALITY_LEVEL_0 + jpegQuality)
        }.toIntArray()
    }
}

private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
    @Volatile var count = 0L
        private set

    override fun skip(n: Long): Long = `in`.skip(n).also { count += it }

    override fun read(): Int = `in`.read().also { if (it >= 0) count++ }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        `in`.read(b, off, len).also { if (it > 0) count += it }
}

private const val MAX_CUT_TEXT = 4 * 1024 * 1024

/**
 * RFB says clipboard text is ISO-8859-1, but wayvnc, x11vnc and macOS send UTF-8. Bytes that
 * form valid UTF-8 are read as such; anything else falls back to the standard.
 */
internal fun decodeCutText(bytes: ByteArray): String {
    val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    return try {
        decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        String(bytes, StandardCharsets.ISO_8859_1)
    }
}

/** Below buffering: one pair of clock reads per actual transport read, never per pixel. */
internal class TimedInputStream(input: InputStream, private val nanoTime: () -> Long) : FilterInputStream(input) {
    @Volatile var readNanos: Long = 0
        private set
    @Volatile var bytesReceived: Long = 0
        private set
    var lastReadNanos: Long = 0
        private set

    override fun read(): Int {
        val started = nanoTime()
        return try { `in`.read().also { if (it >= 0) bytesReceived++ } } finally { finish(started) }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val started = nanoTime()
        return try { `in`.read(b, off, len).also { if (it > 0) bytesReceived += it } } finally { finish(started) }
    }

    // Force skips through reads so all received bytes and blocking I/O remain observable.
    override fun skip(n: Long): Long {
        var remaining = n.coerceAtLeast(0)
        val scratch = ByteArray(minOf(remaining, 2048L).toInt())
        while (remaining > 0) {
            val read = read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (read <= 0) break
            remaining -= read
        }
        return n.coerceAtLeast(0) - remaining
    }

    private fun finish(started: Long) {
        lastReadNanos = nanoTime()
        readNanos += lastReadNanos - started
    }
}
