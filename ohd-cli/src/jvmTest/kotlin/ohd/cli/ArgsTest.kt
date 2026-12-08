package ohd.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ArgsTest {

    @Test
    fun singleDashLongOptionIsMarkedMalformed() {
        // -grep 以前会被当成 --grep 开关，后面的「设置」沦为位置参数被静默忽略
        val p = parse(listOf("tree", "-grep", "设置"))
        assertEquals(listOf("-grep"), p.malformed)
        assertTrue("grep" !in p.flags)
    }

    @Test
    fun shortFlagsAndNegativeNumbersStillWork() {
        assertTrue("h" in parse(listOf("tree", "-h")).flags)
        assertEquals(emptyList(), parse(listOf("tap", "-1", "2")).malformed)
    }

    @Test
    fun shortVersionFlagsAreParsed() {
        // 盲用常写 -v / -V；必须和 --version 一样命中版本分支
        assertTrue("v" in parse(listOf("-v")).flags)
        assertTrue("V" in parse(listOf("-V")).flags)
    }

    @Test
    fun trailingValuedOptionBecomesFlag() {
        // 解析层只能先记成 flag；CLI 层会据此报「缺少值」，不能再静默跑全量
        val p = parse(listOf("tree", "--grep"))
        assertEquals(emptySet(), p.values.keys)
        assertTrue("grep" in p.flags)
    }

    @Test
    fun equalsFormKeepsValue() {
        val p = parse(listOf("tree", "--grep=设置"))
        assertEquals("设置", p.values["grep"])
    }

    @Test
    fun boolFlagDoesNotSwallowCapability() {
        val p = parse(listOf("--json", "doctor"))
        assertEquals("doctor", p.capability)
        assertTrue("json" in p.flags)
    }

    @Test
    fun equalsFormOfBooleanFlagIsNormalized() {
        assertTrue("json" in parse(listOf("tree", "--json=true")).flags)
        assertTrue("json" !in parse(listOf("tree", "--json=false")).flags)
    }

    @Test
    fun booleanFlagDoesNotSwallowFollowingLandmark() {
        // --clickable 是开关；后面的「设置」必须留作位置参数（随后会被识别为 --grep）
        val p = parse(listOf("tree", "--clickable", "设置"))
        assertTrue("clickable" in p.flags)
        assertEquals(listOf("设置"), p.positionals)
    }

    @Test
    fun booleanLiteralAfterFlagIsConsumed() {
        val p = parse(listOf("tree", "--json", "yes"))
        assertTrue("json" in p.flags)
        assertEquals(emptyList(), p.positionals)
    }
}
