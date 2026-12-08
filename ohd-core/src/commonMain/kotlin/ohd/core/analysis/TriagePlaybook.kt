package ohd.core.analysis


import ohd.platform.fmt
/**
 * 把 automation REPORT / anomalies 标签映射到调查赛道。
 *
 * 纪律（与 analyze 一致）：这里给的是**可执行调查方向与 ohd 命令**，不是根因判决。
 * 映射来源：cmp-core skills（xcomponent-release / dma-image / native-heap / short-run-verify / automation-report）。
 */
object TriagePlaybook {

    enum class Track(val id: String, val skill: String, val recipe: String, val title: String) {
        PIXELMAP("pixelmap", "cmp-core-ohos-dma-image", "R1", "图 DMA / pixelMap 阶梯"),
        XCOMPONENT("xcomponent", "cmp-core-ohos-xcomponent-release", "R2", "XComponent BQ / DestroyCB"),
        NATIVE_HEAP("native-heap", "cmp-core-ohos-native-heap", "R4", "jemalloc / Heap Alloc"),
        REGISTRY("registry", "cmp-core-ohos-lifecycle-symmetry", "R5", "注册表对称 / keeping_egl"),
        HIDE_RECLAIM("hide", "cmp-core-ohos-memory-reclaim", "R3", "hide 深回收"),
        SHORT_WINDOW("short-window", "cmp-core-ohos-automation-report", "-", "短跑规则窗不足"),
    }

    data class Finding(
        val track: Track,
        val severity: String,
        val tag: String,
        val detail: String,
        val investigate: List<String>,
        val reverifyHint: String,
    )

    data class Plan(
        val tracks: List<Track>,
        val findings: List<Finding>,
        val notes: List<String>,
    )

    fun plan(
        tags: Map<String, Int>,
        stickyGraphDeltaZero: Boolean,
        stickyTotalGrowth: Boolean,
        pixelMapLadder: Boolean,
        xcomponentSticky: Boolean,
        durationMin: Double?,
        crit: Int,
        endRegistryAligned: Boolean?,
        memOwnedLines: Int = 0,
        gpuResSamples: Int = 0,
        leakSliceLines: Int = 0,
        memProbeLines: Int = 0,
        skiaSamples: Int = 0,
        skiaCacheDeltaMb: Double = 0.0,
        skiaTextureDeltaMb: Double = 0.0,
        skiaRenderbufferDeltaMb: Double = 0.0,
        ownedSamples: Int = 0,
        ownedNativeDeltaMb: Double = 0.0,
        ownedUnaccountedMb: Double? = null,
        ownedTopGrowthBucket: String? = null,
        ownedTopGrowthDeltaMb: Double = 0.0,
    ): Plan {
        val findings = mutableListOf<Finding>()
        val notes = mutableListOf<String>()

        if (durationMin != null && durationMin < 15.0) {
            findings += Finding(
                track = Track.SHORT_WINDOW,
                severity = "info",
                tag = "short_run",
                detail = "时长约 ${fmt("%.1f", durationMin)}min，ladder_* 常打不出；crit=$crit 不能单独证明比过夜更健康",
                investigate = listOf("ohd triage <capture> --json  # 看主赛道", "对照 overnight REPORT 再下水位结论"),
                reverifyHint = "短跑只证「已知缺陷窗」；要谷底阶梯请加长采集",
            )
        }

        if (pixelMapLadder || (tags.keys.any { it.contains("pixel", ignoreCase = true) })) {
            findings += Finding(
                track = Track.PIXELMAP,
                severity = if (pixelMapLadder) "crit" else "warn",
                tag = "pixelMap",
                detail = if (pixelMapLadder) "dmabuf 序列见 pixelMap 尺寸单调增" else "报告含 pixelMap 相关标签",
                investigate = listOf(
                    "ohd dmabuf snap --bundle <pkg>",
                    "进大图页 → Back/Hide → ohd dmabuf snap  # 期望 pixelMap:* 回落",
                    "hilog 对拍 Unreference|pinDisplay|dmaDrain",
                ),
                reverifyHint = "R1 image-dog：退出后 pixelMap 块≈0",
            )
        }

        if (xcomponentSticky || tags.containsKey("ladder_graph") ||
            (stickyTotalGrowth && !stickyGraphDeltaZero && tags.containsKey("sticky_after_reclaim"))
        ) {
            findings += Finding(
                track = Track.XCOMPONENT,
                severity = if (tags.containsKey("ladder_graph")) "crit" else "warn",
                tag = "xcomponent",
                detail = "Graph/xcomponent 粘滞或 ladder_graph；对拍 DestroyCB 与残留 id",
                investigate = listOf(
                    "ohd dmabuf snap --bundle <pkg>",
                    "MultiInstance 进退 3 轮 → 每次 snap  # 块数勿线性 +1",
                    "hilog: OnSurfaceDestroyedCB|destroyRender|AceXcomponent onDestroy",
                ),
                reverifyHint = "R2：回首页 xcomponent≈2（或池化常数）",
            )
        }

        if (tags.containsKey("native_alloc_growth") ||
            (stickyGraphDeltaZero && stickyTotalGrowth) ||
            tags.keys.any { it.startsWith("ladder_total") }
        ) {
            findings += Finding(
                track = Track.NATIVE_HEAP,
                severity = if (tags.containsKey("ladder_total")) "crit" else "warn",
                tag = "native_heap",
                detail = when {
                    stickyGraphDeltaZero && stickyTotalGrowth ->
                        "sticky_after_reclaim 且 GraphΔ≈0 → Total/PSS 粘，主查 jemalloc Heap Alloc"
                    else -> "native_alloc_growth / ladder_total → Heap Alloc 趋势"
                },
                investigate = listOf(
                    "ohd mem --bundle <pkg> --top 20 --show-dmabuf",
                    "hidumper --mem <pid> | grep 'native heap'  # 只看 Heap Alloc，不看 Swap",
                    "ohd dmabuf snap  # 先排除 Graph 主导",
                    "大图/多实例往返 ≥5 轮记 Alloc",
                ),
                reverifyHint = "R4：往返后 Alloc 应回基线 ±数 MB",
            )
        }

        val skew = (tags["registry_skew"] ?: 0) + (tags["keeping_egl_orphan"] ?: 0)
        if (skew > 0) {
            val fp = endRegistryAligned == true
            findings += Finding(
                track = Track.REGISTRY,
                severity = if (fp) "info" else "warn",
                tag = "registry_skew",
                detail = if (fp)
                    "registry_skew×$skew 但末态 kotlin≈native 对齐 → 常为瞬态/误报；仍须 dmabuf 无已销毁 id"
                else
                    "registry_skew/keeping_egl×$skew；末态未对齐或未知 → 对拍 Unregister↔destroyRender",
                investigate = listOf(
                    "hilog | grep -E 'Unregister|destroyRender|N renders|alive='",
                    "ohd dmabuf snap  # 已销毁 Compose_* 标签应消失",
                ),
                reverifyHint = "R5：回首页仅 1 活实例且无残留 xcomponent id",
            )
        }

        if (tags.containsKey("abandon_without_purge") || tags.containsKey("partial_teardown_dma_sticky")) {
            findings += Finding(
                track = Track.HIDE_RECLAIM,
                severity = "warn",
                tag = "partial_teardown",
                detail = "GPU 部分 teardown / dmaDrain 失败信号",
                investigate = listOf(
                    "进重页 → hide≥2s → hilog: purgeUnlocked|EglBindForGpuTeardown|dmaDrain",
                    "ohd dmabuf snap / ohd mem 前后对拍",
                ),
                reverifyHint = "R3：hide 期间须见 purge/drain，无 AppFreeze",
            )
        }

        // 归因可用性优先于任何赛道结论：探针缺席时下面每条 finding 都只是「看不见」而非「没有」。
        if (memOwnedLines == 0 && gpuResSamples == 0) {
            val why = if (memProbeLines > 0) {
                "MEMPROBE 标签有 $memProbeLines 行但归因子块 0 行 —— 模块在跑、代码块被 DCE 裁掉"
            } else {
                "连 MEMPROBE 标签都没有"
            }
            findings += Finding(
                track = Track.NATIVE_HEAP,
                severity = "warn",
                tag = "attribution_missing",
                detail = "本轮无归因数据（MEM_OWNED=0 且 gpuRes=0）：$why；" +
                    "artifacts 未带 -Pandroidx.ohosMemoryOwnedDiag / " +
                    "-Pandroidx.ohosMemAttributionProbe（编译期 DCE）",
                investigate = listOf(
                    "COMPOSE_MEM_PROBE=1 COMPOSE_MEM_OWNED_DIAG=1 ./cmp.sh",
                    "确认 hilog 出现 MEM_OWNED / MEMPROBE gpuRes 再重跑采集",
                    "grep -c MEM_OWNED hilog_filtered.log  # 期望 >0",
                ),
                reverifyHint = "归因可用后再判泄漏：MEM_OWNED>0 且 gpuRes>0",
            )
        } else {
            if (gpuResSamples == 0) {
                notes += "gpuRes=0：Skia 分账缺席，Graph/GL 只能看总量，无法落到资源类"
            }
            if (memOwnedLines == 0) {
                notes += "MEM_OWNED=0：账本缺席，native 增长无法落到 tag"
            }
            if (leakSliceLines > 0) {
                findings += Finding(
                    track = Track.NATIVE_HEAP,
                    severity = "crit",
                    tag = "leak_slice",
                    detail = "MEM_OWNED_LEAK_SLICE×$leakSliceLines：账本自证销毁后仍有残差（analyze_mem_owned.py 判 FAIL）",
                    investigate = listOf(
                        "python3 ~/.agents/skills/cmp-core-ohos-native-heap/references/analyze_mem_owned.py <capture_dir>",
                        "hilog | grep MEM_OWNED_LEAK_SLICE",
                    ),
                    reverifyHint = "LEAK_SLICE=0",
                )
            }
        }

        // 账本分账：这是唯一能回答「泄漏在哪个桶」的数据。
        //
        // 与 Skia 分账的分工：Skia 分账看 GPU 资源类别（cache/texture/renderbuffer），本段看
        // native 归属账本（txt.* / img.* / konan.*）。两者都在 native 侧，但归属不同，不能互替。
        if (ownedSamples >= 3) {
            val top = ownedTopGrowthBucket
            if (top != null && ownedTopGrowthDeltaMb > 4.0) {
                findings += Finding(
                    track = Track.NATIVE_HEAP,
                    severity = "warn",
                    tag = "owned_bucket_growth",
                    detail = "MEM_OWNED 分账（$ownedSamples 样本）：桶 $top 涨了 " +
                        "${fmt("%.1f", ownedTopGrowthDeltaMb)}MB，账本合计" +
                        "${if (ownedNativeDeltaMb >= 0) "+" else ""}${fmt("%.1f", ownedNativeDeltaMb)}MB",
                    investigate = listOf(
                        "grep MEM_OWNED hilog_filtered.log | grep 'top='",
                        "open owned_samples.csv，按 top 列追踪 $top 的字节变化",
                    ),
                    reverifyHint = "$top 增量 < 4MB",
                )
            }
            if (top != null) {
                notes += "账本分账（$ownedSamples 样本）：主涨桶 $top " +
                    "+${fmt("%.1f", ownedTopGrowthDeltaMb)}MB"
            }
            // 未登记量：malloc 已发出的字节里，账本解释不了的那部分。
            // 这是判断「账本漏了整个分配路径」还是「只是分配器留了空闲页」的唯一依据。
            val un = ownedUnaccountedMb
            if (un != null) {
                notes += "未登记量（malloc - 账本）=${fmt("%.1f", un)}MB"
                if (un > 32.0) {
                    findings += Finding(
                        track = Track.NATIVE_HEAP,
                        severity = "warn",
                        tag = "owned_unaccounted",
                        detail = "malloc 已分配 ${fmt("%.1f", un)}MB 未被账本登记，说明整类分配路径没接到 " +
                            "MEM_OWNED，泄漏会逃过桶级归因",
                        investigate = listOf(
                            "grep 'MEM_OWNED' hilog_filtered.log | tail -5  # 看 native_live 与 malloc_alloc 差值",
                            "hiprofiler nativehook 抓分配栈，反查未登记路径",
                        ),
                        reverifyHint = "未登记量 < 32MB",
                    )
                }
            } else {
                notes += "未登记量：本轮未拿到 malloc_alloc_MB（旧产物或分配器不支持）"
            }
        }

        // Graph 阶梯落到资源类：总量说「涨了」，分账才说「是谁涨的」。
        if (skiaSamples >= 3) {
            val parts = listOf(
                "cache" to skiaCacheDeltaMb,
                "texture" to skiaTextureDeltaMb,
                "renderbuffer" to skiaRenderbufferDeltaMb,
            ).filter { it.second > 1.0 }.sortedByDescending { it.second }
            if (parts.isNotEmpty()) {
                val top = parts.first()
                notes += "Skia 分账（$skiaSamples 样本）：" +
                    parts.joinToString(" / ") { "${it.first}+${fmt("%.1f", it.second)}MB" } +
                    "；主项 ${top.first}"
                if (top.second > 8.0) {
                    findings += Finding(
                        track = Track.NATIVE_HEAP,
                        severity = "warn",
                        tag = "skia_breakdown_growth",
                        detail = "Skia ${top.first} 分账 +${fmt("%.1f", top.second)}MB" +
                            "（首值→末值，$skiaSamples 样本）：Graph 增长已落到具体资源类",
                        investigate = listOf(
                            "skia_samples.csv 看 ${top.first}_b 列斜率与 purgeable_b",
                            "对照 OhosSkiaMemoryTrim 的 purge 时机是否覆盖该类",
                        ),
                        reverifyHint = "同类分账斜率回落到 <1MB/轮",
                    )
                }
            }
        } else if (gpuResSamples > 0) {
            notes += "skia_samples=$skiaSamples（<3 样本，分账斜率不足以下结论）"
        }

        if (findings.isEmpty()) {
            notes += "未命中已知赛道：人工读 anomalies.log；或 ohd mem + ohd dmabuf 做基线"
        }
        notes += "根因由开发/AI 基于证据判断；本计划只派发调查与短跑复验命令"
        notes += "skill 菜谱：cmp-core-ohos-short-run-verify/references/recipes.md"

        val tracks = findings.map { it.track }.distinct()
            .filter { it != Track.SHORT_WINDOW }
            .ifEmpty { findings.map { it.track }.distinct() }

        return Plan(tracks = tracks, findings = findings, notes = notes)
    }

    /** 从 anomalies 行提取 tag 计数；sticky 行解析 GraphΔ。 */
    fun summarizeAnomalies(lines: List<String>): AnomalySummary {
        val counts = mutableMapOf<String, Int>()
        var stickyGraphZero = false
        var stickyTotalGrowth = false
        for (raw in lines) {
            val parts = raw.split('\t')
            if (parts.size < 3) continue
            val sev = parts[1].trim()
            val tag = parts[2].trim()
            if (sev !in setOf("warn", "crit", "info")) continue
            if (tag == "hilog") continue
            counts[tag] = (counts[tag] ?: 0) + 1
            if (tag == "sticky_after_reclaim" || tag == "sticky_after_spike") {
                val msg = parts.getOrNull(3).orEmpty()
                if (Regex("""Graph=[\d.]+ \(base=[\d.]+ Δ=\+?0(?:\.0)?\)""").containsMatchIn(msg) ||
                    msg.contains("Δ=+0.0") && msg.contains("Graph=")
                ) {
                    stickyGraphZero = true
                }
                val m = Regex("""Total=[\d.]+ \(base=[\d.]+ Δ=([+-][\d.]+)\)""").find(msg)
                val d = m?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                if (d != null && d >= 50.0) stickyTotalGrowth = true
                if (tag == "sticky_after_spike" && msg.contains("not recovered")) stickyTotalGrowth = true
            }
        }
        return AnomalySummary(counts, stickyGraphZero, stickyTotalGrowth)
    }

    data class AnomalySummary(
        val counts: Map<String, Int>,
        val stickyGraphDeltaZero: Boolean,
        val stickyTotalGrowth: Boolean,
    )
}
