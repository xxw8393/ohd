package ohd.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HelpTextTest {

    @Test
    fun deliveredCapsAreListedOnceAndPlannedBlockIsGone() {
        val help = globalHelpText()
        assertFalse(help.contains("规划中"), "已交付能力不应再出现在规划中")

        val commands = help.lineSequence()
            .map { it.trim() }
            .filter { it.matches(Regex("""[a-z][a-z0-9-]*\s{2,}.*""")) }
            .map { it.substringBefore(' ') }
            .toList()

        assertEquals(commands, commands.distinct(), "能力名重复：${commands.groupingBy { it }.eachCount().filter { it.value > 1 }}")
        // 所有内置能力都必须在 `ohd --help` 里出现，避免新增能力后只能靠猜。
        // env 是 env-dump 的别名、ext 在动态扩展段里单独说明，故不在此列。
        for (name in listOf(
            "doctor", "setup", "config", "selftest", "env-dump",
            "tree", "shot", "video", "mem", "cpu", "log", "watch",
            "tap", "go", "wait", "back", "loop", "input", "replay", "record",
            "map", "devices",
            "diff", "crash", "sym", "install", "ab",
            "bundle", "analyze", "triage", "path", "dmabuf", "report", "repro",
            "soak", "monkey", "monitor", "summary", "salvage",
        )) {
            assertTrue(name in commands, "帮助缺 $name")
        }
    }
}
