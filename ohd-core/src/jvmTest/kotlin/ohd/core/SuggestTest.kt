package ohd.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SuggestTest {

    @Test
    fun capabilityTyposAreCorrected() {
        val caps = listOf("doctor", "devices", "shot", "monkey", "tree", "log", "mem", "cpu")
        assertEquals("devices", Suggest.forCapability("device", caps))
        assertEquals("monkey", Suggest.forCapability("monkay", caps))
        assertEquals("shot", Suggest.forCapability("screenshot", caps))
        assertEquals("shot", Suggest.forCapability("screencap", caps))
        assertEquals("log", Suggest.forCapability("logcat", caps))
        assertNull(Suggest.forCapability("totally-unrelated", caps))
    }

    @Test
    fun optionTyposAreCorrected() {
        val options = setOf("grep", "type", "id", "clickable", "bundle", "out")
        assertEquals("grep", Suggest.forOption("text", options))
        assertEquals("grep", Suggest.forOption("txt", options))
        assertEquals("out", Suggest.forOption("output", options))
        assertEquals("bundle", Suggest.forOption("package", options))
        assertNull(Suggest.forOption("no-such-option", options))
    }

    @Test
    fun subcommandSynonymsAndTypos() {
        val subs = listOf("list", "use", "connect", "kill", "disconnect")
        assertEquals("list", Suggest.forSubcommand("ls", subs))
        assertEquals("connect", Suggest.forSubcommand("conect", subs))
        assertNull(Suggest.forSubcommand("totally-unrelated", subs))
    }

    @Test
    fun durationSupportsDayAndWeek() {
        assertEquals(86_400_000L, parseDurationMs("1d"))
        assertEquals(604_800_000L, parseDurationMs("1w"))
        assertEquals(90 * 60_000L, parseDurationMs("90min"))
        assertEquals(3_600_000L, parseDurationMs("1h"))
    }
}
