package ohd.image

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ohd.platform.OhdPath
import ohd.platform.PngEncode
import ohd.platform.fs

class ImageOpsNativeTest {
    @Test
    fun testAnnotateGifTranscodeAndFallbackDecode() {
        val src = OhdPath.of("/tmp/ohd_native_test_src.png")
        val ann = OhdPath.of("/tmp/ohd_native_test_ann.png")
        val gif = OhdPath.of("/tmp/ohd_native_test_out.gif")
        val jpg = OhdPath.of("/tmp/ohd_native_test_out.jpg")

        val rgba = ByteArray(16 * 16 * 4) { idx -> if (idx % 4 == 3) 0xFF.toByte() else 0x80.toByte() }
        val pngBytes = PngEncode.encodeRgba(16, 16, rgba) ?: error("encodeRgba failed")
        fs.writeBytes(src, pngBytes)

        assertTrue(ImageAnnotate.annotate(src, ann, gridStep = 4, crossX = 8, crossY = 8, boxes = listOf(Box(2, 2, 12, 12)), labelStep = 8))
        assertTrue(fs.exists(ann))

        assertTrue(GifWriter.write(listOf(src, ann), gif, delayMs = 100, maxWidth = 16, maxFrames = 4))
        val gifBytes = fs.readBytes(gif)
        assertTrue(gifBytes.size > 20)
        assertEquals('G'.code.toByte(), gifBytes[0])
        assertEquals('I'.code.toByte(), gifBytes[1])
        assertEquals('F'.code.toByte(), gifBytes[2])

        assertTrue(ImageTranscode.to(src, jpg, "jpg"))
        val gray = defaultImageEngine().load(jpg)
        assertEquals(16, gray.width)
        assertEquals(16, gray.height)
    }
}
