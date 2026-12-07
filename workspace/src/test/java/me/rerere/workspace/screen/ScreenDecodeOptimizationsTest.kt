package me.rerere.workspace.screen

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Random
import java.util.zip.Deflater
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** The decoders' hot loops against straightforward versions of the same arithmetic. */
class ScreenDecodeOptimizationsTest {
    // ---- RGB565 table ----

    @Test fun rgb565TableMatchesTheFormulaForEveryPixel() {
        val format = RfbPixelFormat.RGB565
        for (v in 0..0xFFFF) {
            val expected = format.argb(v shr 11 and 31, v shr 5 and 63, v and 31)
            assertEquals("pixel $v", expected, RGB565_TO_ARGB[v])
            assertEquals("pixel $v", expected, format.toArgb(v))
        }
        // Components are scaled with rounding, not truncated: full scale is exactly 255.
        assertEquals(0xFFFFFFFF.toInt(), RGB565_TO_ARGB[0xFFFF])
        assertEquals(0xFF000000.toInt(), RGB565_TO_ARGB[0])
    }

    // ---- Tight ----

    private class TightEncoder {
        private val deflater = Deflater()

        fun compact(out: DataOutputStream, length: Int) {
            when {
                length < 128 -> out.writeByte(length)
                length < 16384 -> { out.writeByte(length and 0x7F or 0x80); out.writeByte(length shr 7) }
                else -> { out.writeByte(length and 0x7F or 0x80); out.writeByte(length shr 7 and 0x7F or 0x80); out.writeByte(length shr 14) }
            }
        }

        /** A basic rectangle on zlib stream 0; [filter] null is the copy filter without a filter byte. */
        fun basic(filter: Int?, payload: ByteArray): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).apply {
                writeByte(if (filter == null) 0x00 else 0x40)
                if (filter != null) writeByte(filter)
                if (payload.size < 12) write(payload) else {
                    deflater.setInput(payload)
                    val buffer = ByteArray(payload.size + 1024)
                    val n = deflater.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
                    compact(this, n)
                    write(buffer, 0, n)
                }
            }
            return bytes.toByteArray()
        }
    }

    private fun tpixel(format: RfbPixelFormat, random: Random): ByteArray =
        if (format == RfbPixelFormat.RGB888) ByteArray(3).also(random::nextBytes) else ByteArray(2).also(random::nextBytes)

    private fun referenceCopy(format: RfbPixelFormat, data: ByteArray, w: Int, h: Int): IntArray {
        val bytes = format.compactBytes
        return IntArray(w * h) { i ->
            val p = i * bytes
            if (format == RfbPixelFormat.RGB888) 0xFF shl 24 or ((data[p].toInt() and 0xFF) shl 16) or
                ((data[p + 1].toInt() and 0xFF) shl 8) or (data[p + 2].toInt() and 0xFF)
            else format.toArgb(format.readPixel(data, p))
        }
    }

    private fun referenceGradient(format: RfbPixelFormat, data: ByteArray, w: Int, h: Int): IntArray {
        val bytes = format.compactBytes
        val max = intArrayOf(format.redMax, format.greenMax, format.blueMax)
        val prev = IntArray(w * 3)
        val cur = IntArray(w * 3)
        val out = IntArray(w * h)
        var p = 0
        for (dy in 0 until h) {
            for (dx in 0 until w) {
                val diff = IntArray(3)
                if (format == RfbPixelFormat.RGB888) for (c in 0..2) diff[c] = data[p + c].toInt() and 0xFF
                else {
                    val v = format.readPixel(data, p)
                    diff[0] = format.red(v); diff[1] = format.green(v); diff[2] = format.blue(v)
                }
                p += bytes
                for (c in 0..2) {
                    val left = if (dx > 0) cur[(dx - 1) * 3 + c] else 0
                    val up = prev[dx * 3 + c]
                    val upLeft = if (dx > 0) prev[(dx - 1) * 3 + c] else 0
                    cur[dx * 3 + c] = ((left + up - upLeft).coerceIn(0, max[c]) + diff[c]) and max[c]
                }
                out[dy * w + dx] = if (format == RfbPixelFormat.RGB888)
                    0xFF shl 24 or (cur[dx * 3] shl 16) or (cur[dx * 3 + 1] shl 8) or cur[dx * 3 + 2]
                else format.argb(cur[dx * 3], cur[dx * 3 + 1], cur[dx * 3 + 2])
            }
            cur.copyInto(prev)
        }
        return out
    }

    private fun tightCheck(format: RfbPixelFormat, filter: Int?) {
        val random = Random(7L + format.ordinal * 31 + (filter ?: 9))
        val encoder = TightEncoder()
        val decoder = TightDecoder(null, format)
        val fb = Framebuffer(40, 30)
        // Widths and heights that grow, shrink and grow again, so the decoder's scratch buffers are reused and resized.
        for ((w, h) in listOf(7 to 5, 3 to 4, 12 to 2, 5 to 6, 2 to 1, 20 to 9, 1 to 3, 33 to 3)) {
            val x = random.nextInt(40 - w + 1)
            val y = random.nextInt(30 - h + 1)
            val payload = ByteArray(w * h * format.compactBytes).also(random::nextBytes)
            val expected = if (filter == null) referenceCopy(format, payload, w, h) else referenceGradient(format, payload, w, h)
            decoder.decode(DataInputStream(ByteArrayInputStream(encoder.basic(filter, payload))), fb, x, y, w, h)
            val actual = IntArray(w * h) { fb.pixels[(y + it / w) * fb.width + x + it % w] }
            assertArrayEquals("$format filter=$filter ${w}x$h", expected, actual)
        }
    }

    @Test fun tightCopyFilterMatchesTheReferenceInBothFormats() {
        tightCheck(RfbPixelFormat.RGB888, null)
        tightCheck(RfbPixelFormat.RGB565, null)
    }

    @Test fun tightGradientFilterMatchesTheReferenceInBothFormats() {
        tightCheck(RfbPixelFormat.RGB888, 2)
        tightCheck(RfbPixelFormat.RGB565, 2)
    }

    // ---- ZRLE ----

    private class ZrleEncoder(val format: RfbPixelFormat) {
        private val deflater = Deflater()

        fun cpixel(code: Int): ByteArray = if (format == RfbPixelFormat.RGB888)
            byteArrayOf(code.toByte(), (code shr 8).toByte(), (code shr 16).toByte())
        else byteArrayOf(code.toByte(), (code shr 8).toByte())

        fun argb(code: Int): Int = if (format == RfbPixelFormat.RGB888) 0xFF shl 24 or (code and 0xFFFFFF)
            else format.argb(code shr 11 and 31, code shr 5 and 63, code and 31)

        fun run(out: ByteArrayOutputStream, length: Int) {
            var left = length - 1
            while (left >= 255) { out.write(255); left -= 255 }
            out.write(left)
        }

        fun rectangle(tiles: ByteArray): ByteArray {
            deflater.setInput(tiles)
            val buffer = ByteArray(tiles.size + 1024)
            val n = deflater.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).apply { writeInt(n); write(buffer, 0, n) }
            return bytes.toByteArray()
        }
    }

    private fun zrleCheck(format: RfbPixelFormat) {
        val random = Random(11L + format.ordinal)
        val enc = ZrleEncoder(format)
        val decoder = ZrleDecoder(format)
        val w = 150; val h = 70 // 3x2 tiles; the last column and row are partial
        val fb = Framebuffer(w + 5, h + 5)
        val expected = IntArray(fb.pixels.size)
        val stream = ByteArrayOutputStream()
        val codes = IntArray(5) { if (format == RfbPixelFormat.RGB888) random.nextInt(0xFFFFFF) else random.nextInt(0x10000) }
        var mode = 0
        var ty = 0
        while (ty < h) {
            val th = minOf(64, h - ty)
            var tx = 0
            while (tx < w) {
                val tw = minOf(64, w - tx)
                val total = tw * th
                // Long runs of a few colours, so runs cross row ends.
                val tile = IntArray(total)
                var i = 0
                while (i < total) {
                    val code = codes[random.nextInt(codes.size)]
                    val run = minOf(total - i, 1 + random.nextInt(140))
                    for (k in 0 until run) tile[i + k] = code
                    i += run
                }
                when (mode++ % 4) {
                    0 -> { // raw
                        stream.write(0); tile.forEach { stream.write(enc.cpixel(it)) }
                    }
                    1 -> { // solid
                        for (k in 0 until total) tile[k] = tile[0]
                        stream.write(1); stream.write(enc.cpixel(tile[0]))
                    }
                    2 -> { // plain RLE
                        stream.write(128)
                        var k = 0
                        while (k < total) {
                            var run = 1
                            while (k + run < total && tile[k + run] == tile[k]) run++
                            stream.write(enc.cpixel(tile[k])); enc.run(stream, run)
                            k += run
                        }
                    }
                    else -> { // palette RLE
                        val palette = tile.distinct()
                        if (palette.size > 127) throw IllegalStateException("palette")
                        stream.write(128 + palette.size)
                        palette.forEach { stream.write(enc.cpixel(it)) }
                        var k = 0
                        while (k < total) {
                            var run = 1
                            while (k + run < total && tile[k + run] == tile[k]) run++
                            val index = palette.indexOf(tile[k])
                            if (run == 1) stream.write(index) else { stream.write(index or 0x80); enc.run(stream, run) }
                            k += run
                        }
                    }
                }
                for (k in 0 until total) expected[(ty + k / tw) * fb.width + tx + k % tw] = enc.argb(tile[k])
                tx += 64
            }
            ty += 64
        }
        decoder.decode(DataInputStream(ByteArrayInputStream(enc.rectangle(stream.toByteArray()))), fb, 0, 0, w, h)
        assertArrayEquals("$format", expected, fb.pixels)
    }

    @Test fun zrleRunsAcrossTileRowsMatchTheExpectedPicture() {
        zrleCheck(RfbPixelFormat.RGB888)
        zrleCheck(RfbPixelFormat.RGB565)
    }

    // ---- CopyRect ----

    private fun serverInit(width: Int, height: Int, body: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            write("RFB 003.008\n".toByteArray())
            writeByte(1); writeByte(RfbClient.SECURITY_NONE)
            writeInt(0)
            writeShort(width); writeShort(height)
            write(ByteArray(16))
            writeInt(4); write("test".toByteArray())
            body()
        }
        return bytes.toByteArray()
    }

    @Test fun copyRectGivesTheSameResultAsCopyingThroughATemporary() {
        val width = 12; val height = 10
        val picture = IntArray(width * height) { 0xFF000000.toInt() or (it * 2654435761L.toInt() and 0xFFFFFF) }
        // (source x, y) -> (destination x, y), w x h: every direction of overlap, within a row and across rows.
        val moves = listOf(
            intArrayOf(0, 0, 3, 0, 8, 4), intArrayOf(3, 0, 0, 0, 8, 4),   // same rows, right then left
            intArrayOf(0, 0, 0, 2, 6, 7), intArrayOf(0, 2, 0, 0, 6, 7),   // same columns, down then up
            intArrayOf(1, 1, 3, 4, 7, 5), intArrayOf(4, 4, 1, 1, 7, 5),   // diagonal both ways
            intArrayOf(2, 3, 2, 3, 5, 5),                                 // onto itself
        )
        val server = serverInit(width, height) {
            writeByte(0); writeByte(0); writeShort(1)
            writeShort(0); writeShort(0); writeShort(width); writeShort(height); writeInt(RfbClient.ENCODING_RAW)
            picture.forEach { writeByte(it and 0xFF); writeByte(it shr 8 and 0xFF); writeByte(it shr 16 and 0xFF); writeByte(0) }
            for (m in moves) {
                writeByte(0); writeByte(0); writeShort(1)
                writeShort(m[2]); writeShort(m[3]); writeShort(m[4]); writeShort(m[5]); writeInt(RfbClient.ENCODING_COPY_RECT)
                writeShort(m[0]); writeShort(m[1])
            }
        }
        val client = RfbClient(ByteArrayInputStream(server), ByteArrayOutputStream(), null, null, RfbPixelFormat.RGB888)
        client.handshake()
        val expected = picture.copyOf()
        client.readMessage()
        assertArrayEquals(expected, client.framebuffer.pixels)
        for ((index, m) in moves.withIndex()) {
            val sx = m[0]; val sy = m[1]; val x = m[2]; val y = m[3]; val w = m[4]; val h = m[5]
            val temp = IntArray(w * h) { expected[(sy + it / w) * width + sx + it % w] }
            for (k in 0 until w * h) expected[(y + k / w) * width + x + k % w] = temp[k]
            client.readMessage()
            assertArrayEquals("move $index", expected, client.framebuffer.pixels)
        }
    }

    // ---- 2x downscale ----

    private fun referenceAverage(fb: Framebuffer, out: RfbRect): IntArray {
        val maxX = fb.width - 1
        val maxY = fb.height - 1
        val dst = IntArray(out.width * out.height)
        var i = 0
        for (row in 0 until out.height) {
            val y0 = minOf((out.y + row) * 2, maxY)
            val y1 = minOf(y0 + 1, maxY)
            for (col in 0 until out.width) {
                val x0 = minOf((out.x + col) * 2, maxX)
                val x1 = minOf(x0 + 1, maxX)
                val px = intArrayOf(fb.pixels[y0 * fb.width + x0], fb.pixels[y0 * fb.width + x1], fb.pixels[y1 * fb.width + x0], fb.pixels[y1 * fb.width + x1])
                fun channel(shift: Int) = (px.sumOf { it shr shift and 0xFF } + 2) shr 2
                dst[i++] = 0xFF shl 24 or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
            }
        }
        return dst
    }

    @Test fun halfScaleAveragingIsExactOnEvenAndOddFramebuffers() {
        val random = Random(3)
        for ((w, h) in listOf(16 to 10, 17 to 11, 1 to 1, 2 to 3, 9 to 2, 31 to 30)) {
            val fb = Framebuffer(w, h)
            for (i in fb.pixels.indices) fb.pixels[i] = random.nextInt() or 0xFF000000.toInt()
            val (outW, outH) = ScreenScaler.outputSize(w, h, 2)
            // The whole output, and rectangles touching each edge.
            val rects = listOf(RfbRect(0, 0, outW, outH), RfbRect(outW / 2, 0, outW - outW / 2, outH),
                RfbRect(0, outH / 2, outW, outH - outH / 2), RfbRect(outW - 1, outH - 1, 1, 1))
            for (rect in rects) {
                val actual = IntArray(rect.width * rect.height)
                ScreenScaler.copy(fb, 2, rect, actual)
                assertArrayEquals("${w}x$h $rect", referenceAverage(fb, rect), actual)
            }
        }
    }
}
