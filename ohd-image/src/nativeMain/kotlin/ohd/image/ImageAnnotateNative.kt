package ohd.image

import ohd.platform.OhdPath
import ohd.platform.PngDecode
import ohd.platform.PngEncode
import ohd.platform.fs

/**
 * 纯 Kotlin Native 图像标注实现：网格、十字准星、矩形框与 5x7 点阵数字标签。
 */
internal object ImageAnnotateNative {
    fun annotate(
        src: OhdPath,
        dst: OhdPath,
        gridStep: Int,
        crossX: Int?,
        crossY: Int?,
        boxes: List<Box>,
        labelStep: Int,
    ): Boolean {
        val bytes = runCatching { fs.readBytes(src) }.getOrNull() ?: return false
        val img = PngDecode.decode(bytes) ?: return false
        val w = img.width
        val h = img.height
        val rgba = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            val argb = img.pixelAt(i)
            val p = i * 4
            rgba[p] = ((argb ushr 16) and 0xFF).toByte()
            rgba[p + 1] = ((argb ushr 8) and 0xFF).toByte()
            rgba[p + 2] = (argb and 0xFF).toByte()
            rgba[p + 3] = ((argb ushr 24) and 0xFF).toByte()
        }

        if (gridStep > 0) {
            for (x in 0 until w step gridStep) {
                drawVLine(rgba, w, h, x, 0, h - 1, 0xFF, 0xFF, 0xFF, 90)
                if (labelStep > 0 && x % labelStep == 0) {
                    drawText(rgba, w, h, x + 2, 2, x.toString(), 0xFF, 0xEE, 0x00)
                }
            }
            for (y in 0 until h step gridStep) {
                drawHLine(rgba, w, h, 0, w - 1, y, 0xFF, 0xFF, 0xFF, 90)
                if (labelStep > 0 && y % labelStep == 0) {
                    drawText(rgba, w, h, 2, y + 2, y.toString(), 0xFF, 0xEE, 0x00)
                }
            }
        }

        if (crossX != null && crossY != null) {
            drawHLine(rgba, w, h, 0, w - 1, crossY, 0xFF, 0x33, 0x33, 220)
            drawVLine(rgba, w, h, crossX, 0, h - 1, 0xFF, 0x33, 0x33, 220)
        }

        for (b in boxes) {
            val x1 = b.left.coerceIn(0, w - 1)
            val y1 = b.top.coerceIn(0, h - 1)
            val x2 = b.right.coerceIn(0, w - 1)
            val y2 = b.bottom.coerceIn(0, h - 1)
            drawHLine(rgba, w, h, x1, x2, y1, 0x00, 0xE6, 0x76, 230)
            drawHLine(rgba, w, h, x1, x2, y2, 0x00, 0xE6, 0x76, 230)
            drawVLine(rgba, w, h, x1, y1, y2, 0x00, 0xE6, 0x76, 230)
            drawVLine(rgba, w, h, x2, y1, y2, 0x00, 0xE6, 0x76, 230)
        }

        val outBytes = PngEncode.encodeRgba(w, h, rgba) ?: return false
        fs.writeBytes(dst, outBytes)
        return true
    }

    private fun blend(rgba: ByteArray, idx: Int, r: Int, g: Int, b: Int, a: Int) {
        val inv = 255 - a
        rgba[idx] = (((rgba[idx].toInt() and 0xFF) * inv + r * a) / 255).toByte()
        rgba[idx + 1] = (((rgba[idx + 1].toInt() and 0xFF) * inv + g * a) / 255).toByte()
        rgba[idx + 2] = (((rgba[idx + 2].toInt() and 0xFF) * inv + b * a) / 255).toByte()
        rgba[idx + 3] = 0xFF.toByte()
    }

    private fun drawHLine(rgba: ByteArray, w: Int, h: Int, x1: Int, x2: Int, y: Int, r: Int, g: Int, b: Int, a: Int) {
        if (y !in 0 until h) return
        val sx = x1.coerceIn(0, w - 1)
        val ex = x2.coerceIn(0, w - 1)
        for (x in sx..ex) blend(rgba, (y * w + x) * 4, r, g, b, a)
    }

    private fun drawVLine(rgba: ByteArray, w: Int, h: Int, x: Int, y1: Int, y2: Int, r: Int, g: Int, b: Int, a: Int) {
        if (x !in 0 until w) return
        val sy = y1.coerceIn(0, h - 1)
        val ey = y2.coerceIn(0, h - 1)
        for (y in sy..ey) blend(rgba, (y * w + x) * 4, r, g, b, a)
    }

    private fun drawText(rgba: ByteArray, w: Int, h: Int, x: Int, y: Int, text: String, r: Int, g: Int, b: Int) {
        var cx = x
        for (ch in text) {
            val glyph = DIGITS_3X5[ch]
            if (glyph != null) {
                for (row in 0 until 5) {
                    val bits = glyph[row]
                    for (col in 0 until 3) {
                        if ((bits shr (2 - col)) and 1 == 1) {
                            val px = cx + col
                            val py = y + row
                            if (px in 0 until w && py in 0 until h) {
                                blend(rgba, (py * w + px) * 4, r, g, b, 240)
                            }
                        }
                    }
                }
            }
            cx += 4
        }
    }

    private val DIGITS_3X5 = mapOf(
        '0' to intArrayOf(0b111, 0b101, 0b101, 0b101, 0b111),
        '1' to intArrayOf(0b010, 0b110, 0b010, 0b010, 0b111),
        '2' to intArrayOf(0b111, 0b001, 0b111, 0b100, 0b111),
        '3' to intArrayOf(0b111, 0b001, 0b111, 0b001, 0b111),
        '4' to intArrayOf(0b101, 0b101, 0b111, 0b001, 0b001),
        '5' to intArrayOf(0b111, 0b100, 0b111, 0b001, 0b111),
        '6' to intArrayOf(0b111, 0b100, 0b111, 0b101, 0b111),
        '7' to intArrayOf(0b111, 0b001, 0b001, 0b010, 0b010),
        '8' to intArrayOf(0b111, 0b101, 0b111, 0b101, 0b111),
        '9' to intArrayOf(0b111, 0b101, 0b111, 0b001, 0b111),
        '-' to intArrayOf(0b000, 0b000, 0b111, 0b000, 0b000),
        ',' to intArrayOf(0b000, 0b000, 0b000, 0b010, 0b100),
        ':' to intArrayOf(0b000, 0b010, 0b000, 0b010, 0b000),
    )
}
