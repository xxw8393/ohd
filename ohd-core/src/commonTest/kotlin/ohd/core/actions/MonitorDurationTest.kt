package ohd.core.actions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MonitorDurationTest {

    private fun proc(pid: Long, elapsedSec: Long, vararg args: String) =
        MonitorDuration.Proc(pid, elapsedSec, args.toList())

    // ---- etime 解析 ----

    @Test
    fun parseElapsedHandlesAllPsForms() {
        assertEquals(0L, MonitorDuration.parseElapsed("00:00"))
        assertEquals(312L, MonitorDuration.parseElapsed("05:12"))
        assertEquals(3_912L, MonitorDuration.parseElapsed("1:05:12"))
        assertEquals(2L * 86_400 + 3 * 3_600 + 4 * 60 + 5, MonitorDuration.parseElapsed("2-03:04:05"))
        assertNull(MonitorDuration.parseElapsed(""))
        assertNull(MonitorDuration.parseElapsed("garbage"))
    }

    @Test
    fun parseProcTableSkipsJunkAndKeepsElapsed() {
        val text = """
                1 04-23:08:52 /sbin/launchd
             9920    12:30 /Users/x/.local/bin/ohd soak --bundle com.a --duration 1h
            notapid 00:01 oops
        """.trimIndent()
        val got = MonitorDuration.parseProcTable(text)
        assertEquals(2, got.size)
        assertEquals(1L, got[0].pid)
        assertEquals(listOf("/sbin/launchd"), got[0].args)
        assertEquals(9_920L, got[1].pid)
        assertEquals(750L, got[1].elapsedSec)
        assertEquals("com.a", MonitorDuration.value(got[1], "bundle"))
        assertEquals("1h", MonitorDuration.value(got[1], "duration"))
    }

    // ---- 选项与能力名 ----

    @Test
    fun valueAcceptsBothSpellings() {
        val p = proc(1, 0, "ohd", "soak", "--bundle=com.a", "--duration", "2h")
        assertEquals("com.a", MonitorDuration.value(p, "bundle"))
        assertEquals("2h", MonitorDuration.value(p, "duration"))
        assertNull(MonitorDuration.value(p, "pid"))
    }

    @Test
    fun valueRejectsMissingValue() {
        val p = proc(1, 0, "ohd", "soak", "--bundle", "--duration=1h")
        assertNull(MonitorDuration.value(p, "bundle"))
    }

    @Test
    fun driverOfSkipsExeAndFlagValues() {
        val soak = proc(1, 0, "/usr/local/bin/ohd", "soak", "--bundle", "com.a", "--duration", "1h")
        assertEquals("soak", MonitorDuration.driverOf(soak))
        // 选项值恰好是能力名时不能被误判
        val tag = proc(2, 0, "ohd", "record", "--tag", "soak")
        assertEquals("record", MonitorDuration.driverOf(tag))
        // monitor 只观测，自己不是驱动
        assertNull(MonitorDuration.driverOf(proc(3, 0, "ohd", "monitor", "--bundle", "com.a")))
    }

    // ---- 决策 ----

    @Test
    fun explicitDurationWins() {
        val plan = MonitorDuration.resolve(
            explicit = "5m",
            bundle = "com.a",
            procs = listOf(proc(1, 600, "ohd", "soak", "--bundle", "com.a", "--duration", "1h")),
        )
        assertEquals(300_000L, plan.durationMs)
        assertEquals("显式 --duration", plan.source)
    }

    @Test
    fun inheritsDurationMinusElapsed() {
        val plan = MonitorDuration.resolve(
            explicit = null,
            bundle = "com.a",
            procs = listOf(proc(4242, 900, "ohd", "soak", "--bundle", "com.a", "--duration", "1h")),
        )
        // 1h 已经跑了 900s，只剩 2700s
        assertEquals(2_700_000L, plan.durationMs)
        assertEquals("跟随 soak 命令 pid 4242 的 1h，已跑 900s，剩余 2700s", plan.source)
    }

    @Test
    fun picksLongestRemainingAmongDrivers() {
        val plan = MonitorDuration.resolve(
            explicit = null,
            bundle = "com.a",
            procs = listOf(
                // 总时长更长的那个其实快跑完了：2h 已跑 7100s，只剩 100s
                proc(10, 7_100, "ohd", "soak", "--bundle", "com.a", "--duration", "2h"),
                // 这个才是剩得最久的：30m 已跑 60s，剩 1740s
                proc(11, 60, "ohd", "monkey", "--bundle", "com.a", "--duration", "30m"),
            ),
        )
        assertEquals(1_740_000L, plan.durationMs)
        assertEquals("跟随 monkey 命令 pid 11 的 30m，已跑 60s，剩余 1740s", plan.source)
    }

    @Test
    fun ignoresOtherBundleAndFinishedDrivers() {
        val plan = MonitorDuration.resolve(
            explicit = null,
            bundle = "com.a",
            procs = listOf(
                proc(10, 0, "ohd", "soak", "--bundle", "com.b", "--duration", "2h"),
                // 已经跑过头：剩余为负，不算数
                proc(11, 7_300, "ohd", "monkey", "--bundle", "com.a", "--duration", "2h"),
            ),
            fallback = "30m",
        )
        assertEquals(1_800_000L, plan.durationMs)
        assertEquals("默认 30m（没有仍在跑的同 bundle 自动化命令）", plan.source)
    }

    @Test
    fun fallsBackWhenProcTableUnavailable() {
        val noPs = MonitorDuration.resolve(explicit = null, bundle = "com.a", procs = null)
        assertEquals(1_800_000L, noPs.durationMs)
        assertEquals("默认 30m（读不到进程表）", noPs.source)

        val noBundle = MonitorDuration.resolve(explicit = null, bundle = null, procs = emptyList())
        assertEquals("默认 30m（没给 --bundle）", noBundle.source)
    }

    // ---- 设备侧驱动（DevEco Testing 用 hdc shell 起在设备上） ----

    @Test
    fun deviceSideKingkongDurationIsSecsMinusElapsed() {
        // 真机实测形态：kingkong exec -K 2 -T 96456 -R -i 0 -b com.tencent.compose ...
        val dev = proc(
            61320, 4_712,
            "/data/local/tmp/kingkongDir/kingkong", "exec", "-K", "2", "-T", "96456",
            "-R", "-i", "0", "-b", "com.tencent.compose", "-t", "0.13",
        )
        val plan = MonitorDuration.resolve(
            explicit = null,
            bundle = "com.tencent.compose",
            procs = emptyList(),
            device = listOf(dev),
        )
        assertEquals((96_456L - 4_712) * 1_000, plan.durationMs)
        assertEquals("跟随 设备侧 kingkong -T 命令 pid 61320 的 96456s，已跑 4712s，剩余 91744s", plan.source)
    }

    @Test
    fun deviceSideIgnoresSpDaemonCollectionCount() {
        // SP_daemon -N 是采集次数不是秒，且只采指标不驱动界面：不能参与决策。
        val dev = proc(
            60803, 4_591,
            "/bin/SP_daemon", "-N", "181200", "-PKG", "com.tencent.compose", "-c", "-r", "-p",
        )
        val plan = MonitorDuration.resolve(
            explicit = null,
            bundle = "com.tencent.compose",
            procs = emptyList(),
            device = listOf(dev),
        )
        assertEquals(1_800_000L, plan.durationMs)
        assertEquals("默认 30m（没有仍在跑的同 bundle 自动化命令）", plan.source)
    }

    @Test
    fun deviceSideRequiresMatchingBundleAndPositiveRemaining() {
        val otherBundle = proc(1, 100, "/bin/kingkong", "exec", "-T", "3600", "-b", "com.other")
        assertNull(MonitorDuration.deviceRemainingSec(otherBundle, "com.a"))
        // 已跑过头
        val done = proc(2, 3_700, "/bin/kingkong", "exec", "-T", "3600", "-b", "com.a")
        assertNull(MonitorDuration.deviceRemainingSec(done, "com.a"))
        val live = proc(3, 600, "/bin/kingkong", "exec", "-T", "3600", "-b", "com.a")
        assertEquals(3_000L, MonitorDuration.deviceRemainingSec(live, "com.a"))
    }

    @Test
    fun deviceSideIgnoresShWrapper() {
        // 设备上驱动常被 `sh -c "... kingkong exec ..."` 包一层，那一行 argv[0] 是 sh：
        // 让它参与只会把 pid 报成 sh 的。
        val wrapped = proc(
            61318, 4_920,
            "sh", "-c", "/data/local/tmp/kingkongDir/kingkong", "exec", "-T", "96456",
            "-b", "com.tencent.compose",
        )
        assertNull(MonitorDuration.deviceRemainingSec(wrapped, "com.tencent.compose"))
    }

    @Test
    fun picksLongerSideBetweenHostAndDevice() {
        val host = proc(11, 0, "ohd", "soak", "--bundle", "com.a", "--duration", "10m")
        val dev = proc(22, 0, "/bin/kingkong", "exec", "-T", "3600", "-b", "com.a")
        val plan = MonitorDuration.resolve(
            explicit = null,
            bundle = "com.a",
            procs = listOf(host),
            device = listOf(dev),
        )
        assertEquals(3_600_000L, plan.durationMs)
        assertEquals("跟随 设备侧 kingkong -T 命令 pid 22 的 3600s", plan.source)
    }

    @Test
    fun shortValueHandlesBothSpellings() {
        val p = proc(1, 0, "kingkong", "exec", "-T", "96456", "-b=com.a")
        assertEquals("96456", MonitorDuration.shortValue(p, "-T"))
        assertEquals("com.a", MonitorDuration.shortValue(p, "-b"))
        assertNull(MonitorDuration.shortValue(p, "-K"))
    }
}
