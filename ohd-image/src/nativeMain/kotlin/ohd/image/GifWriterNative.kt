package ohd.image

import ohd.platform.OhdPath
import ohd.platform.PngDecode
import ohd.platform.fs

/**
 * 纯 Kotlin Native GIF89a 合成器：6x6x6 216 色全局调色板 + LZW 压缩，零外部依赖。
 */
internal object GifWriterNative {
    fun write(
        frames: List<OhdPath>,
        out: OhdPath,
        delayMs: Int,
        maxWidth: Int,
        maxFrames: Int,
    ): Boolean {
        if (frames.isEmpty()) return false
        val sampled = if (frames.size > maxFrames && maxFrames > 0) {
            val step = frames.size.toDouble() / maxFrames
            List(maxFrames) { i -> frames[(i * step).toInt().coerceAtMost(frames.lastIndex)] }
        } else {
            frames
        }

        val decoded = sampled.mapNotNull { path ->
            val bytes = runCatching { fs.readBytes(path) }.getOrNull() ?: return@mapNotNull null
            PngDecode.decode(bytes)
        }
        if (decoded.isEmpty()) return false

        val srcW = decoded[0].width
        val srcH = decoded[0].height
        val targetW = if (maxWidth in 1 until srcW) maxWidth else srcW
        val targetH = ((srcH.toLong() * targetW) / srcW).toInt().coerceAtLeast(1)
        val delayCs = (delayMs / 10).coerceAtLeast(2)

        val buf = ByteBuf()
        // Header: GIF89a
        buf.writeAscii("GIF89a")
        // Logical Screen Descriptor
        buf.writeU16(targetW)
        buf.writeU16(targetH)
        buf.writeByte(0xF7) // Global Color Table Flag=1, ColorRes=7, Size=7 (256 colors)
        buf.writeByte(0)    // Background Color Index
        buf.writeByte(0)    // Pixel Aspect Ratio

        // Global Color Table: 216 web-safe colors + 40 padding
        for (r in 0 until 6) {
            for (g in 0 until 6) {
                for (b in 0 until 6) {
                    buf.writeByte(r * 51)
                    buf.writeByte(g * 51)
                    buf.writeByte(b * 51)
                }
            }
        }
        repeat(256 - 216) {
            buf.writeByte(0)
            buf.writeByte(0)
            buf.writeByte(0)
        }

        // Netscape 2.0 Application Extension for infinite loop
        buf.writeByte(0x21)
        buf.writeByte(0xFF)
        buf.writeByte(11)
        buf.writeAscii("NETSCAPE2.0")
        buf.writeByte(3)
        buf.writeByte(1)
        buf.writeU16(0)
        buf.writeByte(0)

        for (frame in decoded) {
            // Graphic Control Extension
            buf.writeByte(0x21)
            buf.writeByte(0xF9)
            buf.writeByte(4)
            buf.writeByte(0x04) // disposal=1 (do not dispose)
            buf.writeU16(delayCs)
            buf.writeByte(0)
            buf.writeByte(0)

            // Image Descriptor
            buf.writeByte(0x2C)
            buf.writeU16(0)
            buf.writeU16(0)
            buf.writeU16(targetW)
            buf.writeU16(targetH)
            buf.writeByte(0)

            val indices = ByteArray(targetW * targetH)
            val fw = frame.width
            val fh = frame.height
            for (y in 0 until targetH) {
                val sy = (y * fh) / targetH
                for (x in 0 until targetW) {
                    val sx = (x * fw) / targetW
                    val argb = frame.pixelAt(sy * fw + sx)
                    val r = (((argb ushr 16) and 0xFF) + 25) / 51
                    val g = (((argb ushr 8) and 0xFF) + 25) / 51
                    val b = ((argb and 0xFF) + 25) / 51
                    indices[y * targetW + x] = (r * 36 + g * 6 + b).toByte()
                }
            }
            writeLzw(buf, indices)
        }

        buf.writeByte(0x3B) // Trailer
        fs.writeBytes(out, buf.toByteArray())
        return true
    }

    private fun writeLzw(out: ByteBuf, pixels: ByteArray) {
        val minCodeSize = 8
        out.writeByte(minCodeSize)
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1

        val subBlock = ByteArray(255)
        var subLen = 0
        var bitBuf = 0
        var bitCount = 0

        fun emitBits(code: Int, bits: Int) {
            bitBuf = bitBuf or (code shl bitCount)
            bitCount += bits
            while (bitCount >= 8) {
                subBlock[subLen++] = (bitBuf and 0xFF).toByte()
                bitBuf = bitBuf ushr 8
                bitCount -= 8
                if (subLen == 255) {
                    out.writeByte(255)
                    out.writeBytes(subBlock, 255)
                    subLen = 0
                }
            }
        }

        // 每次输出 clearCode 重置字典，避免大字典查表，保持实现极简且 100% 合法 GIF89a
        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        emitBits(clearCode, codeSize)
        for (p in pixels) {
            emitBits(p.toInt() and 0xFF, codeSize)
            nextCode++
            if (nextCode == (1 shl codeSize)) {
                if (codeSize < 12) {
                    codeSize++
                } else {
                    emitBits(clearCode, codeSize)
                    codeSize = minCodeSize + 1
                    nextCode = eoiCode + 1
                }
            }
        }
        emitBits(eoiCode, codeSize)
        if (bitCount > 0) {
            subBlock[subLen++] = (bitBuf and 0xFF).toByte()
        }
        if (subLen > 0) {
            out.writeByte(subLen)
            out.writeBytes(subBlock, subLen)
        }
        out.writeByte(0)
    }

    private class ByteBuf {
        private var data = ByteArray(4096)
        private var size = 0

        private fun ensure(extra: Int) {
            if (size + extra <= data.size) return
            data = data.copyOf(maxOf(data.size * 2, size + extra))
        }

        fun writeByte(b: Int) {
            ensure(1)
            data[size++] = b.toByte()
        }

        fun writeU16(v: Int) {
            ensure(2)
            data[size++] = (v and 0xFF).toByte()
            data[size++] = ((v ushr 8) and 0xFF).toByte()
        }

        fun writeAscii(s: String) {
            ensure(s.length)
            for (c in s) data[size++] = c.code.toByte()
        }

        fun writeBytes(src: ByteArray, len: Int) {
            ensure(len)
            src.copyInto(data, size, 0, len)
            size += len
        }

        fun toByteArray(): ByteArray = data.copyOf(size)
    }
}
