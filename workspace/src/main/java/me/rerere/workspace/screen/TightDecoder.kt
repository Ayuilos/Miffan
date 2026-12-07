package me.rerere.workspace.screen

import java.io.DataInputStream
import java.io.IOException
import java.util.zip.Inflater

/** Platform JPEG decoding (BitmapFactory on Android, ImageIO in JVM tests). */
fun interface RfbJpegDecoder {
    /** Decodes [bytes] into [target] rows starting at ([x], [y]) with the framebuffer's stride. */
    fun decode(bytes: ByteArray, length: Int, target: Framebuffer, x: Int, y: Int, w: Int, h: Int)
}

/**
 * Tight encoding for the client pixel [format]: TPIXEL is 3 bytes R, G, B for 24-bit colour and
 * the full little-endian pixel otherwise. Four zlib streams persist across rectangles and may be
 * reset by the server.
 */
internal class TightDecoder(private val jpeg: RfbJpegDecoder?, private val format: RfbPixelFormat) {
    private val tpixelBytes = format.compactBytes
    private val tpixel = ByteArray(4)
    private val streams = Array(4) { Inflater() }
    private var compressed = ByteArray(1 shl 16)
    private var data = ByteArray(1 shl 18)
    private val palette = IntArray(256)
    private var gradPrev = IntArray(0)
    private var gradCur = IntArray(0)

    var decodeNanos = 0L
        private set

    var jpegRects = 0L
        private set

    val supportsJpeg: Boolean get() = jpeg != null

    fun decode(input: DataInputStream, fb: Framebuffer, x: Int, y: Int, w: Int, h: Int) {
        val control = input.readUnsignedByte()
        for (i in 0 until 4) if (control and (1 shl i) != 0) streams[i].reset()
        when (val kind = control shr 4) {
            FILL -> {
                val c = tpixel(input)
                val started = System.nanoTime()
                for (dy in 0 until h) java.util.Arrays.fill(fb.pixels, (y + dy) * fb.width + x, (y + dy) * fb.width + x + w, c)
                decodeNanos += System.nanoTime() - started
            }
            JPEG -> {
                jpegRects++
                val length = compactLength(input)
                ensureCompressed(length)
                input.readFully(compressed, 0, length)
                val started = System.nanoTime()
                requireNotNull(jpeg) { "Server sent JPEG without client support" }
                    .decode(compressed, length, fb, x, y, w, h)
                decodeNanos += System.nanoTime() - started
            }
            in 0..7 -> basic(input, kind, fb, x, y, w, h)
            else -> throw IOException("Invalid Tight control byte $control")
        }
    }

    private fun basic(input: DataInputStream, kind: Int, fb: Framebuffer, x: Int, y: Int, w: Int, h: Int) {
        val stream = kind and 0x3
        val filter = if (kind and 0x4 != 0) input.readUnsignedByte() else FILTER_COPY
        var paletteSize = 0
        val rowBytes: Int
        when (filter) {
            FILTER_COPY, FILTER_GRADIENT -> rowBytes = w * tpixelBytes
            FILTER_PALETTE -> {
                paletteSize = input.readUnsignedByte() + 1
                for (i in 0 until paletteSize) palette[i] = tpixel(input)
                rowBytes = if (paletteSize == 2) (w + 7) / 8 else w
            }
            else -> throw IOException("Invalid Tight filter $filter")
        }
        val size = rowBytes * h
        if (data.size < size) data = ByteArray(size)
        if (size < MIN_TO_COMPRESS) {
            input.readFully(data, 0, size)
        } else {
            val length = compactLength(input)
            ensureCompressed(length)
            input.readFully(compressed, 0, length)
            val inflateStarted = System.nanoTime()
            val inflater = streams[stream]
            inflater.setInput(compressed, 0, length)
            var read = 0
            while (read < size) {
                val n = inflater.inflate(data, read, size - read)
                if (n == 0 && (inflater.needsInput() || inflater.finished())) throw IOException("Truncated Tight data")
                read += n
            }
            decodeNanos += System.nanoTime() - inflateStarted
        }
        val started = System.nanoTime()
        val pixels = fb.pixels
        val stride = fb.width
        when (filter) {
            FILTER_COPY -> {
                var p = 0
                when (format) {
                    RfbPixelFormat.RGB888 -> for (dy in 0 until h) {
                        var o = (y + dy) * stride + x
                        for (dx in 0 until w) {
                            pixels[o++] = 0xFF shl 24 or ((data[p].toInt() and 0xFF) shl 16) or
                                ((data[p + 1].toInt() and 0xFF) shl 8) or (data[p + 2].toInt() and 0xFF)
                            p += 3
                        }
                    }
                    RfbPixelFormat.RGB565 -> for (dy in 0 until h) {
                        var o = (y + dy) * stride + x
                        for (dx in 0 until w) {
                            pixels[o++] = RGB565_TO_ARGB[(data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)]
                            p += 2
                        }
                    }
                }
            }
            FILTER_PALETTE -> for (dy in 0 until h) {
                var o = (y + dy) * stride + x
                val row = dy * rowBytes
                if (paletteSize == 2) {
                    for (dx in 0 until w) {
                        val bit = (data[row + dx / 8].toInt() shr (7 - dx % 8)) and 1
                        pixels[o++] = palette[bit]
                    }
                } else {
                    for (dx in 0 until w) pixels[o++] = palette[data[row + dx].toInt() and 0xFF]
                }
            }
            FILTER_GRADIENT -> {
                // Prediction runs per colour component in the format's own ranges.
                val maxR = format.redMax
                val maxG = format.greenMax
                val maxB = format.blueMax
                val rgb888 = format == RfbPixelFormat.RGB888
                val n3 = w * 3
                if (gradPrev.size < n3) { gradPrev = IntArray(n3); gradCur = IntArray(n3) }
                var prev = gradPrev
                var cur = gradCur
                java.util.Arrays.fill(prev, 0, n3, 0)
                var p = 0
                for (dy in 0 until h) {
                    var o = (y + dy) * stride + x
                    var leftR = 0; var leftG = 0; var leftB = 0
                    var upLeftR = 0; var upLeftG = 0; var upLeftB = 0
                    for (dx in 0 until w) {
                        val i = dx * 3
                        val dR: Int; val dG: Int; val dB: Int
                        if (rgb888) {
                            dR = data[p].toInt() and 0xFF
                            dG = data[p + 1].toInt() and 0xFF
                            dB = data[p + 2].toInt() and 0xFF
                        } else {
                            val value = format.readPixel(data, p)
                            dR = format.red(value); dG = format.green(value); dB = format.blue(value)
                        }
                        p += tpixelBytes
                        val upR = prev[i]; val upG = prev[i + 1]; val upB = prev[i + 2]
                        var pr = leftR + upR - upLeftR
                        pr = if (pr < 0) 0 else if (pr > maxR) maxR else pr
                        var pg = leftG + upG - upLeftG
                        pg = if (pg < 0) 0 else if (pg > maxG) maxG else pg
                        var pb = leftB + upB - upLeftB
                        pb = if (pb < 0) 0 else if (pb > maxB) maxB else pb
                        val r = (pr + dR) and maxR
                        val g = (pg + dG) and maxG
                        val b = (pb + dB) and maxB
                        cur[i] = r; cur[i + 1] = g; cur[i + 2] = b
                        upLeftR = upR; upLeftG = upG; upLeftB = upB
                        leftR = r; leftG = g; leftB = b
                        pixels[o++] = if (rgb888) 0xFF shl 24 or (r shl 16) or (g shl 8) or b else format.argb(r, g, b)
                    }
                    val t = prev; prev = cur; cur = t
                }
            }
        }
        decodeNanos += System.nanoTime() - started
    }

    private fun ensureCompressed(length: Int) {
        if (compressed.size < length) compressed = ByteArray(length)
    }

    private fun tpixel(input: DataInputStream): Int {
        input.readFully(tpixel, 0, tpixelBytes)
        return format.readTightCompact(tpixel, 0)
    }

    private fun compactLength(input: DataInputStream): Int {
        var b = input.readUnsignedByte()
        var length = b and 0x7F
        if (b and 0x80 != 0) {
            b = input.readUnsignedByte()
            length = length or ((b and 0x7F) shl 7)
            if (b and 0x80 != 0) length = length or (input.readUnsignedByte() shl 14)
        }
        return length
    }

    private companion object {
        const val FILL = 0x8
        const val JPEG = 0x9
        const val FILTER_COPY = 0
        const val FILTER_PALETTE = 1
        const val FILTER_GRADIENT = 2
        const val MIN_TO_COMPRESS = 12
    }
}
