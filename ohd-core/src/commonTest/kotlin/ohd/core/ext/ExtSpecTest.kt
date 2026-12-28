package ohd.core.ext

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtSpecTest {
    private val header = listOf(
        "#!/usr/bin/env python3",
        "# @ohd 场景内存采集",
        "# @ohd-collect report REPORT.md",
        "# @ohd-collect metrics *_samples.csv dmabuf_series.csv",
        "// @ohd-collect log **/hilog*.log",
        "rem @ohd-collect crash faultlog/*",
        "# @ohd-ignore capture.pid *.tmp",
        "# @ohd-collect bogus x.txt",
    )

    @Test
    fun parsesRulesIgnoresAndReportsUnknownCategory() {
        val (spec, errors) = ExtSpec.parse(header)
        assertEquals(listOf("report", "metrics", "log", "crash"), spec.rules.map { it.category })
        assertEquals(listOf("*_samples.csv", "dmabuf_series.csv"), spec.rules[1].globs)
        assertEquals(listOf("capture.pid", "*.tmp"), spec.ignore)
        assertEquals(1, errors.size)
        assertTrue(errors.single().contains("第 8 行") && errors.single().contains("bogus"), errors.single())
        assertTrue(spec.declared)
        assertFalse(ExtSpec.parse(listOf("# @ohd 只有说明")).first.declared)
    }

    @Test
    fun classifiesByFirstMatchingRule() {
        val spec = ExtSpec.parse(header).first
        assertEquals("report", spec.categoryOf("REPORT.md"))
        assertEquals("report", spec.categoryOf("20261228-030000/report.md"), "不含 / 的 glob 匹配任意层文件名，且不分大小写")
        assertEquals("metrics", spec.categoryOf("memory_samples.csv"))
        assertEquals("log", spec.categoryOf("hilog_filtered.log"), "**/ 可匹配零层目录")
        assertEquals("log", spec.categoryOf("a/b/hilog.log"))
        assertEquals("crash", spec.categoryOf("faultlog/cppcrash-x.log"))
        assertEquals(ExtSpec.OTHER, spec.categoryOf("faultlog/sub/x.log"), "* 不跨目录")
        assertEquals(ExtSpec.OTHER, spec.categoryOf("notes.txt"))
        assertNull(spec.categoryOf("capture.pid"))
        assertNull(spec.categoryOf("x/y.tmp"))
    }

    @Test
    fun jsonRoundTrip() {
        val spec = ExtSpec.parse(header).first
        assertEquals(spec, ExtSpec.fromJson(spec.toJson()))
        assertNull(ExtSpec.fromJson(null))
    }
}
