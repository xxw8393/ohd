package ohd.core.analysis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TriagePlaybookTest {
    @Test
    fun stickyGraphZeroRoutesToNativeHeap() {
        val lines = listOf(
            "2026-11-04 09:14:58\twarn\tsticky_after_reclaim\treason=destroyRender after 90s: Total=496.9 (base=275.9 Δ=+221.1) Graph=63.5 (base=63.5 Δ=+0.0)",
            "2026-11-04 09:18:02\twarn\tnative_alloc_growth\theap_alloc=268.9MB (+88.5MB)",
        )
        val s = TriagePlaybook.summarizeAnomalies(lines)
        assertTrue(s.stickyGraphDeltaZero)
        assertTrue(s.stickyTotalGrowth)
        val plan = TriagePlaybook.plan(
            tags = s.counts,
            stickyGraphDeltaZero = s.stickyGraphDeltaZero,
            stickyTotalGrowth = s.stickyTotalGrowth,
            pixelMapLadder = false,
            xcomponentSticky = false,
            durationMin = 8.0,
            crit = 0,
            endRegistryAligned = true,
            memOwnedLines = 10,
            gpuResSamples = 10,
        )
        assertTrue(plan.tracks.contains(TriagePlaybook.Track.NATIVE_HEAP))
        assertTrue(plan.tracks.contains(TriagePlaybook.Track.SHORT_WINDOW).not() || plan.findings.any { it.track == TriagePlaybook.Track.SHORT_WINDOW })
        assertTrue(plan.findings.any { it.track == TriagePlaybook.Track.NATIVE_HEAP })
        assertTrue(plan.findings.any { it.track == TriagePlaybook.Track.SHORT_WINDOW })
    }

    @Test
    fun registryAlignedIsInfo() {
        val lines = listOf(
            "t\twarn\tregistry_skew\tnative remaining=2 > kotlin count=1",
            "t\twarn\tkeeping_egl_orphan\t2 renders",
        )
        val s = TriagePlaybook.summarizeAnomalies(lines)
        val plan = TriagePlaybook.plan(
            tags = s.counts,
            stickyGraphDeltaZero = false,
            stickyTotalGrowth = false,
            pixelMapLadder = false,
            xcomponentSticky = false,
            durationMin = 60.0,
            crit = 0,
            endRegistryAligned = true,
            memOwnedLines = 10,
            gpuResSamples = 10,
        )
        val reg = plan.findings.first { it.track == TriagePlaybook.Track.REGISTRY }
        assertEquals("info", reg.severity)
    }

    @Test
    fun missingAttributionIsReportedNotSilent() {
        // 复现本轮 2.5h 采集：数值表一切正常，但 MEM_OWNED / gpuRes 全 0（编译期 DCE 关掉了探针）。
        val plan = TriagePlaybook.plan(
            tags = emptyMap(),
            stickyGraphDeltaZero = false,
            stickyTotalGrowth = false,
            pixelMapLadder = false,
            xcomponentSticky = false,
            durationMin = 150.0,
            crit = 0,
            endRegistryAligned = true,
            memOwnedLines = 0,
            gpuResSamples = 0,
            memProbeLines = 20532,
        )
        val f = plan.findings.first { it.tag == "attribution_missing" }
        assertEquals("warn", f.severity)
        assertTrue(f.investigate.any { it.contains("cmp.sh") })
        // 标签在、归因块被裁：必须点名，否则会被误读成「模块没跑」。
        assertTrue(f.detail.contains("DCE"))
    }

    @Test
    fun skiaBreakdownNamesTheGrowingClass() {
        // Graph 阶梯 191MB 但只报「Graph 涨了」无法动手；分账要说出是 cache 还是 texture。
        val plan = TriagePlaybook.plan(
            tags = emptyMap(),
            stickyGraphDeltaZero = false,
            stickyTotalGrowth = false,
            pixelMapLadder = false,
            xcomponentSticky = false,
            durationMin = 150.0,
            crit = 0,
            endRegistryAligned = true,
            memOwnedLines = 120,
            gpuResSamples = 90,
            skiaSamples = 40,
            skiaCacheDeltaMb = 51.1,
            skiaTextureDeltaMb = 2.0,
            skiaRenderbufferDeltaMb = 0.4,
        )
        val f = plan.findings.first { it.tag == "skia_breakdown_growth" }
        assertEquals("warn", f.severity)
        assertTrue(f.detail.contains("cache"))
        assertTrue(plan.notes.any { it.contains("Skia 分账") })
    }

    @Test
    fun leakSliceIsCrit() {
        val plan = TriagePlaybook.plan(
            tags = emptyMap(),
            stickyGraphDeltaZero = false,
            stickyTotalGrowth = false,
            pixelMapLadder = false,
            xcomponentSticky = false,
            durationMin = 150.0,
            crit = 0,
            endRegistryAligned = true,
            memOwnedLines = 120,
            gpuResSamples = 90,
            leakSliceLines = 3,
        )
        val f = plan.findings.first { it.tag == "leak_slice" }
        assertEquals("crit", f.severity)
    }

    @Test
    fun ownedBucketGrowthNamesTheBucket() {
        // 「在哪泄漏」的答案只能在桶级出现：总量说涨了、账本合计说涨了，都指不到具体归属。
        val plan = TriagePlaybook.plan(
            tags = emptyMap(),
            stickyGraphDeltaZero = false,
            stickyTotalGrowth = false,
            pixelMapLadder = false,
            xcomponentSticky = false,
            durationMin = 150.0,
            crit = 0,
            endRegistryAligned = true,
            ownedSamples = 30,
            ownedNativeDeltaMb = 18.5,
            ownedUnaccountedMb = 4.0,
            ownedTopGrowthBucket = "txt.paragraph_cache",
            ownedTopGrowthDeltaMb = 12.3,
        )
        val f = plan.findings.first { it.tag == "owned_bucket_growth" }
        assertEquals("warn", f.severity)
        assertTrue(f.detail.contains("txt.paragraph_cache"))
        assertTrue(plan.notes.any { it.contains("主涨桶") })
    }

    @Test
    fun hugeUnaccountedGapMeansWholePathsMissTheLedger() {
        // 账本 24MB 而 malloc 已发出 90MB：差额不是碎片而是没接进账本的分配路径。
        val plan = TriagePlaybook.plan(
            tags = emptyMap(),
            stickyGraphDeltaZero = false,
            stickyTotalGrowth = false,
            pixelMapLadder = false,
            xcomponentSticky = false,
            durationMin = 150.0,
            crit = 0,
            endRegistryAligned = true,
            ownedSamples = 30,
            ownedNativeDeltaMb = 2.0,
            ownedUnaccountedMb = 66.0,
            ownedTopGrowthBucket = "txt.sk_strike",
            ownedTopGrowthDeltaMb = 1.0,
        )
        val f = plan.findings.first { it.tag == "owned_unaccounted" }
        assertEquals("warn", f.severity)
        assertTrue(f.detail.contains("未被账本登记"))
    }

    @Test
    fun missingMallocProbeIsNotReportedAsZeroGap() {
        // null 表示「没拿到」，不能当 0 —— 否则旧产物会伪装成「账本完全覆盖」。
        val plan = TriagePlaybook.plan(
            tags = emptyMap(),
            stickyGraphDeltaZero = false,
            stickyTotalGrowth = false,
            pixelMapLadder = false,
            xcomponentSticky = false,
            durationMin = 150.0,
            crit = 0,
            endRegistryAligned = true,
            ownedSamples = 30,
            ownedNativeDeltaMb = 2.0,
            ownedUnaccountedMb = null,
        )
        assertTrue(plan.findings.none { it.tag == "owned_unaccounted" })
        assertTrue(plan.notes.any { it.contains("未拿到") })
    }
}
