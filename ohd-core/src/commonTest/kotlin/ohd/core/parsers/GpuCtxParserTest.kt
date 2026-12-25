package ohd.core.parsers

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GpuCtxParserTest {
    @Test
    fun parsesGpuMemorySectionAndTypes() {
        val raw = """
            -------------------------------[RenderService]-------------------------------
            GPU Memory:
            hvgr0                 402642
              kmd-ctx_208_VK_Rosen      15600       4624       1353       1353
              kmd-ctx_204_GLCL_UNKNOWN   4624       4624     388317     388317
              kmd-ctx_0          0          0         15         15
            -------------------------------[End]-------------------------------
        """.trimIndent()

        val report = GpuCtxParser.parse(raw)
        assertEquals(402642L, report.totalKb)
        assertEquals(3, report.rows.size)

        assertEquals("kmd-ctx_208_VK_Rosen", report.rows[0].ctx)
        assertEquals("VK_Rosen", report.rows[0].type)
        assertEquals(1353L, report.rows[0].usedKb)
        assertEquals(listOf(15600L, 4624L, 1353L, 1353L), report.rows[0].raw)

        assertEquals("kmd-ctx_204_GLCL_UNKNOWN", report.rows[1].ctx)
        assertEquals("GLCL_UNKNOWN", report.rows[1].type)
        assertEquals(388317L, report.rows[1].usedKb)

        assertEquals("kmd-ctx_0", report.rows[2].ctx)
        assertEquals("(bare)", report.rows[2].type)
        assertEquals(15L, report.rows[2].usedKb)
    }

    @Test
    fun returnsEmptyWhenSectionMissing() {
        val report = GpuCtxParser.parse("no gpu memory here")
        assertEquals(0L, report.totalKb)
        assertTrue(report.rows.isEmpty())
    }
}
