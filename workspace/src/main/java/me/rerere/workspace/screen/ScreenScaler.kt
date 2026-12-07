package me.rerere.workspace.screen

/**
 * Maps full-resolution framebuffer regions to the output resolution shown on the phone. With
 * [scale] 2 each output pixel averages a 2×2 block, which halves Retina frames to point size.
 */
internal object ScreenScaler {
    /** Very large framebuffers (Retina Macs) are kept at half resolution on the phone. */
    fun scaleFor(width: Int, height: Int): Int = if (width.toLong() * height > 5_000_000L) 2 else 1

    fun outputSize(width: Int, height: Int, scale: Int): Pair<Int, Int> =
        ((width + scale - 1) / scale) to ((height + scale - 1) / scale)

    /** The smallest output rectangle covering [rect]. */
    fun outputRect(rect: RfbRect, scale: Int, width: Int, height: Int): RfbRect {
        val (outW, outH) = outputSize(width, height, scale)
        val left = rect.x / scale
        val top = rect.y / scale
        val right = minOf(outW, (rect.x + rect.width + scale - 1) / scale)
        val bottom = minOf(outH, (rect.y + rect.height + scale - 1) / scale)
        return RfbRect(left, top, maxOf(0, right - left), maxOf(0, bottom - top))
    }

    /** Writes the output pixels of [out] (output coordinates) into [dst] row-major. */
    fun copy(fb: Framebuffer, scale: Int, out: RfbRect, dst: IntArray) {
        val src = fb.pixels
        val stride = fb.width
        if (scale == 1) {
            for (row in 0 until out.height) {
                System.arraycopy(src, (out.y + row) * stride + out.x, dst, row * out.width, out.width)
            }
            return
        }
        val maxX = fb.width - 1
        val maxY = fb.height - 1
        // Output columns whose whole 2x2 block lies inside the framebuffer need no clamping.
        val interior = if (maxX >= 1) minOf(out.width, maxOf(0, (maxX - 1) / 2 - out.x + 1)) else 0
        var i = 0
        for (row in 0 until out.height) {
            val y0 = minOf((out.y + row) * 2, maxY)
            val y1 = minOf(y0 + 1, maxY)
            val row0 = y0 * stride
            val row1 = y1 * stride
            var x0 = out.x * 2
            for (col in 0 until interior) {
                dst[i++] = average(src[row0 + x0], src[row0 + x0 + 1], src[row1 + x0], src[row1 + x0 + 1])
                x0 += 2
            }
            for (col in interior until out.width) {
                val cx0 = minOf((out.x + col) * 2, maxX)
                val cx1 = minOf(cx0 + 1, maxX)
                dst[i++] = average(src[row0 + cx0], src[row0 + cx1], src[row1 + cx0], src[row1 + cx1])
            }
        }
    }

    /** Per-channel (a + b + c + d + 2) / 4 of opaque pixels: red and blue together, in two 16-bit lanes. */
    private fun average(a: Int, b: Int, c: Int, d: Int): Int {
        val rb = (((a and 0x00FF00FF) + (b and 0x00FF00FF) + (c and 0x00FF00FF) + (d and 0x00FF00FF) + 0x00020002) ushr 2) and 0x00FF00FF
        val g = ((((a ushr 8) and 0xFF) + ((b ushr 8) and 0xFF) + ((c ushr 8) and 0xFF) + ((d ushr 8) and 0xFF) + 2) ushr 2) shl 8
        return 0xFF shl 24 or rb or g
    }

    /** Few large uploads beat many tiny ones; fall back to the bounding box past [limit] rects. */
    fun merge(rects: List<RfbRect>, limit: Int = 16): List<RfbRect> {
        val nonEmpty = rects.filter { it.width > 0 && it.height > 0 }
        if (nonEmpty.size <= limit) return nonEmpty
        val left = nonEmpty.minOf { it.x }
        val top = nonEmpty.minOf { it.y }
        val right = nonEmpty.maxOf { it.x + it.width }
        val bottom = nonEmpty.maxOf { it.y + it.height }
        return listOf(RfbRect(left, top, right - left, bottom - top))
    }
}
