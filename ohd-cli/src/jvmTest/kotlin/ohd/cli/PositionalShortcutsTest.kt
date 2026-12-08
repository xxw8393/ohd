package ohd.cli

import ohd.core.Capability
import ohd.core.RunContext
import kotlin.test.Test
import kotlin.test.assertEquals

class PositionalShortcutsTest {

    private fun cap(name: String, accepts: Set<String>) = object : Capability {
        override val name = name
        override val summary = ""
        override val usage = ""
        override val accepts = accepts
        override fun run(ctx: RunContext) = 0
    }

    @Test
    fun singleLandmarkBecomesGrep() {
        val p = parse(listOf("tree", "设置"))
        applyPositionalShortcuts(cap("tree", setOf("grep", "bundle")), p)
        assertEquals("设置", p.values["grep"])
        assertEquals(emptyList(), p.positionals)
    }

    @Test
    fun packageNameBecomesBundle() {
        val p = parse(listOf("mem", "com.tencent.compose"))
        applyPositionalShortcuts(cap("mem", setOf("bundle", "pid")), p)
        assertEquals("com.tencent.compose", p.values["bundle"])
    }

    @Test
    fun imageBecomesOut() {
        val p = parse(listOf("shot", "a.png"))
        applyPositionalShortcuts(cap("shot", setOf("out", "grid")), p)
        assertEquals("a.png", p.values["out"])
    }

    @Test
    fun directoryBecomesSessionForBundle() {
        val p = parse(listOf("bundle", "ohd-evidence/device/x"))
        applyPositionalShortcuts(cap("bundle", setOf("session", "since")), p)
        assertEquals("ohd-evidence/device/x", p.values["session"])
    }

    @Test
    fun twoImagesBecomeBaselineAndCurrent() {
        val p = parse(listOf("diff", "a.png", "b.png"))
        applyPositionalShortcuts(cap("diff", setOf("baseline", "current")), p)
        assertEquals("a.png", p.values["baseline"])
        assertEquals("b.png", p.values["current"])
    }

    @Test
    fun durationWithUnitBecomesDuration() {
        val p = parse(listOf("monkey", "10m"))
        applyPositionalShortcuts(cap("monkey", setOf("duration", "bundle")), p)
        assertEquals("10m", p.values["duration"])
        assertEquals(emptyList(), p.positionals)
    }

    @Test
    fun bareNumberIsNotGuessedAsDurationWhenCapHasNumericPositionals() {
        // 有数字型位置参数语义的能力（如 tap/tree）不能把裸数字猜成时长
        val p = parse(listOf("tree", "600"))
        applyPositionalShortcuts(cap("tree", setOf("duration", "grep")), p)
        assertEquals(null, p.values["duration"])
        assertEquals(listOf("600"), p.positionals)
    }

    @Test
    fun bareSecondsBecomeDurationForDurationOnlyCaps() {
        // monkey/soak/watch/video 没有数字型位置参数，裸数字只可能是秒数
        for (name in listOf("monkey", "soak", "monitor", "watch", "video", "record")) {
            val p = parse(listOf(name, "600"))
            applyPositionalShortcuts(cap(name, setOf("duration")), p)
            assertEquals("600", p.values["duration"], "cap=$name")
            assertEquals(emptyList(), p.positionals, "cap=$name")
        }
    }

    @Test
    fun videoFileBecomesOut() {
        val p = parse(listOf("video", "demo.mp4"))
        applyPositionalShortcuts(cap("video", setOf("duration", "out")), p)
        assertEquals("demo.mp4", p.values["out"])
    }

    @Test
    fun recordReadIsNotTreatedAsDuration() {
        val p = parse(listOf("record", "read"))
        applyPositionalShortcuts(cap("record", setOf("duration", "bundle")), p)
        assertEquals(null, p.values["duration"])
        assertEquals(listOf("read"), p.positionals)
    }

    @Test
    fun backLandmarkBecomesExpect() {
        val p = parse(listOf("back", "返回"))
        applyPositionalShortcuts(cap("back", setOf("expect", "bundle")), p)
        assertEquals("返回", p.values["expect"])
        assertEquals(emptyList(), p.positionals)
    }

    @Test
    fun mapTargetBecomesTo() {
        val p = parse(listOf("map", "go", "GPU Texture"))
        applyPositionalShortcuts(cap("map", setOf("to", "bundle")), p)
        assertEquals("GPU Texture", p.values["to"])
        assertEquals(listOf("go"), p.positionals)
    }

    @Test
    fun numericTapCoordinateIsNotRewritten() {
        val p = parse(listOf("tap", "100"))
        applyPositionalShortcuts(cap("tap", setOf("grep", "bundle")), p)
        assertEquals(listOf("100"), p.positionals)
        assertEquals(null, p.values["grep"])
    }
}
