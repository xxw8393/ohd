package ohd.core.analysis

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import ohd.platform.fs
import ohd.platform.OhdPath
import ohd.platform.TimeFmt

/**
 * 读取 automation-captures 目录（REPORT.md / meta.json / anomalies.log / dmabuf_series.csv）。
 * 也接受仅含 anomalies.log 的目录。
 */
object CaptureReport {

    private val json = Json { ignoreUnknownKeys = true }

    /** meta.json `started_at` / 报告表格「开始/结束」两处都是这个形状。 */
    private const val TS_SECONDS = "yyyy-MM-dd HH:mm:ss"

    data class Snapshot(
        val dir: OhdPath,
        val bundle: String?,
        val durationMin: Double?,
        val info: Int,
        val warn: Int,
        val crit: Int,
        val peakTotalMb: Double?,
        val peakGraphMb: Double?,
        val kotlinCount: Int?,
        val nativeRemaining: Int?,
        val anomalyLines: List<String>,
        val pixelMapLadder: Boolean,
        val xcomponentFalling: Boolean,
        val xcomponentRising: Boolean,
        /**
         * MEM_OWNED 行数（`hilog_filtered.log`）。
         *
         * 归因开关是编译期 DCE：artifacts 没带 `-Pandroidx.ohosMemoryOwnedDiag=true` 时这里恒为 0，
         * 而峰值/斜率表看起来完全正常 —— 与「真的没泄漏」无法区分，必须单独暴露。
         */
        val memOwnedLines: Int = 0,
        /** MEMPROBE `gpuRes` 分账样本数；同上，0 表示探针被裁掉或未开。 */
        val gpuResSamples: Int = 0,
        /** MEM_OWNED_LEAK_SLICE 行数；>0 表示账本自证失衡。 */
        val leakSliceLines: Int = 0,
        /** MEMPROBE 标签行数；不受 DCE 控制，>0 说明模块在跑但归因子块可能被裁掉。 */
        val memProbeLines: Int = 0,
        /** `skia_samples.csv` 的非零样本数（MEMPROBE 分账）。 */
        val skiaSamples: Int = 0,
        /** Skia cache 字节分账首值→末值（MB）。 */
        val skiaCacheDeltaMb: Double = 0.0,
        val skiaTextureDeltaMb: Double = 0.0,
        val skiaRenderbufferDeltaMb: Double = 0.0,
        /** `owned_samples.csv` 非零样本数（MEM_OWNED 桶级明细分账）。 */
        val ownedSamples: Int = 0,
        /** 账本 `native_live_MB` 首值→末值（MB）。 */
        val ownedNativeDeltaMb: Double = 0.0,
        /**
         * `malloc_alloc_MB - native_live_MB` 末值（MB）：malloc 已发出但账本没登记的字节上限。
         *
         * 为 null 表示本次没拿到 `malloc_alloc_MB`（旧产物 / 分配器不支持），不能当成 0。
         */
        val ownedUnaccountedMb: Double? = null,
        /** 增长最多的桶名与增量（MB）；null 表示不可判定。 */
        val ownedTopGrowthBucket: String? = null,
        val ownedTopGrowthDeltaMb: Double = 0.0,
    ) {
        val endRegistryAligned: Boolean?
            get() {
                val k = kotlinCount ?: return null
                val n = nativeRemaining ?: return null
                return k == n
            }
    }

    fun load(dir: OhdPath): Snapshot {
        if (!fs.isDirectory(dir)) {
            throw IllegalArgumentException("目录不存在：$dir")
        }
        val meta = dir.resolve("meta.json").takeIf { fs.isRegularFile(it) }
            ?.let { runCatching { json.parseToJsonElement(fs.readString(it)) as? JsonObject }.getOrNull() }
        val anomalies = dir.resolve("anomalies.log").takeIf { fs.isRegularFile(it) }
            ?.let { fs.readAllLines(it) }
            .orEmpty()

        val bundle = meta?.get("bundle")?.jsonPrimitive?.contentOrNull
        val info = meta?.get("info_count")?.jsonPrimitive?.intOrNull ?: 0
        val warn = meta?.get("warn_count")?.jsonPrimitive?.intOrNull ?: countSev(anomalies, "warn")
        val crit = meta?.get("crit_count")?.jsonPrimitive?.intOrNull ?: countSev(anomalies, "crit")
        val peakTotal = meta?.get("peak_total_mb")?.jsonPrimitive?.doubleOrNull
        val peakGraph = meta?.get("peak_graph_mb")?.jsonPrimitive?.doubleOrNull
        val kotlin = meta?.get("kotlin_count")?.jsonPrimitive?.intOrNull
        val native = meta?.get("native_remaining")?.jsonPrimitive?.intOrNull

        val duration = durationMin(meta, dir.resolve("REPORT.md"))
        val series = parseDmabufSeries(dir.resolve("dmabuf_series.csv"))
        val skia = parseSkiaSeries(dir.resolve("skia_samples.csv"))
        val owned = parseOwnedSeries(dir.resolve("owned_samples.csv"))
        // 流式扫：实测 hilog_filtered.log 10MB / 56k 行，为了三个计数整读进 List 是纯浪费。
        var memOwnedLines = 0
        var leakSliceLines = 0
        var gpuResSamples = 0
        var memProbeLines = 0
        dir.resolve("hilog_filtered.log").takeIf { fs.isRegularFile(it) }?.let { f ->
            runCatching {
                fs.forEachLine(f) { line ->
                    // 只做子串判定：这些标签是本仓库自造的，不会误撞别的日志文本。
                    if ("MEM_OWNED_LEAK_SLICE" in line) {
                        leakSliceLines++
                    } else if ("MEM_OWNED" in line) {
                        memOwnedLines++
                    }
                    // 排除 `gpuResourceBytes probe unavailable` 告警：它含 `gpuRes` 子串但不是样本。
                    if ("MEMPROBE" in line) {
                        memProbeLines++
                        // 标签不受 DCE 控制，只有 gpuRes 这些归因子块受控；两者要分开记。
                        if ("gpuRes" in line && "dumpUnavailable" !in line) gpuResSamples++
                    }
                }
            }
        }

        return Snapshot(
            dir = dir,
            bundle = bundle,
            durationMin = duration,
            info = info,
            warn = warn,
            crit = crit,
            peakTotalMb = peakTotal,
            peakGraphMb = peakGraph,
            kotlinCount = kotlin,
            nativeRemaining = native,
            anomalyLines = anomalies,
            pixelMapLadder = series.pixelMapRising,
            xcomponentFalling = series.xcomponentDeltaMb < -1.0,
            xcomponentRising = series.xcomponentDeltaMb > 5.0,
            memOwnedLines = memOwnedLines,
            gpuResSamples = gpuResSamples,
            leakSliceLines = leakSliceLines,
            memProbeLines = memProbeLines,
            skiaSamples = skia.samples,
            skiaCacheDeltaMb = skia.cacheDeltaMb,
            skiaTextureDeltaMb = skia.textureDeltaMb,
            skiaRenderbufferDeltaMb = skia.renderbufferDeltaMb,
            ownedSamples = owned.samples,
            ownedNativeDeltaMb = owned.nativeDeltaMb,
            ownedUnaccountedMb = owned.unaccountedMb,
            ownedTopGrowthBucket = owned.topGrowthBucket,
            ownedTopGrowthDeltaMb = owned.topGrowthDeltaMb,
        )
    }

    private fun countSev(lines: List<String>, sev: String): Int =
        lines.count { it.split('\t').getOrNull(1)?.trim() == sev }

    private fun durationMin(meta: JsonObject?, report: OhdPath): Double? {
        val started = meta?.get("started_at")?.jsonPrimitive?.contentOrNull
        val ended = meta?.get("ended_at")?.jsonPrimitive?.contentOrNull
        if (started != null && ended != null) {
            // 原来走 LocalDateTime.parse + ChronoUnit；两端都是「本地时间串」，
            // 差分只关心相对量，TimeFmt 按同一时区解出 epoch 毫秒再做差，结果一致。
            // 解析失败时旧版是 `return runCatching{...}.getOrNull()` —— 直接返回 null、
            // **不**落到下面的 REPORT.md 分支，这里保持同一条兜底边界。
            val a = TimeFmt.parse(started, TS_SECONDS)
            val b = TimeFmt.parse(ended, TS_SECONDS)
            if (a == null || b == null) return null
            return TimeFmt.minutesBetween(a, b)
        }
        if (fs.isRegularFile(report)) {
            val text = fs.readString(report)
            val s = Regex("""\| 开始 \| ([^|]+) \|""").find(text)?.groupValues?.get(1)?.trim()
            val e = Regex("""\| 结束 \| ([^|]+) \|""").find(text)?.groupValues?.get(1)?.trim()
            if (s != null && e != null) {
                return runCatching {
                    // 解析失败语义同旧版：任一端解析不出来就整体兜底成 null
                    val a = TimeFmt.parse(s, TS_SECONDS) ?: return@runCatching null
                    val b = TimeFmt.parse(e, TS_SECONDS) ?: return@runCatching null
                    TimeFmt.minutesBetween(a, b)
                }.getOrNull()
            }
        }
        return null
    }

    private data class SeriesFlags(val pixelMapRising: Boolean, val xcomponentDeltaMb: Double)

    /**
     * `skia_samples.csv`（采集脚本的 MEMPROBE 分账）首值→末值。
     *
     * Graph/GL 总量只能说明「涨了」，落到资源类才知道是纹理、renderbuffer 还是 cache 记账本身。
     * 字段名以采集脚本 `SKIA_CSV_FIELDS` 为准，两边必须同步。
     */
    private data class OwnedFlags(
        val samples: Int,
        val nativeDeltaMb: Double,
        val unaccountedMb: Double?,
        val topGrowthBucket: String?,
        val topGrowthDeltaMb: Double,
    )

    /**
     * 解析 `owned_samples.csv`（MEM_OWNED 桶级明细分账）。
     *
     * 三件事必须分开答，混在一起就失去意义：
     * 1. 账本自己涨了多少（native_live 首→末）；
     * 2. 有多少字节是 malloc 发出了但账本没登记的（unaccounted）；
     * 3. 上涨集中在哪个桶 —— 这才是「在哪里泄漏」。
     *
     * 只统计带字节的桶：`top` 里 `nb=`/`c=` 形式的桶结构上就没有字节来源，把它们当 0 参与
     * 排序会让真正在涨的桶被掩盖。
     */
    private fun parseOwnedSeries(csv: OhdPath): OwnedFlags {
        val empty = OwnedFlags(0, 0.0, null, null, 0.0)
        if (!fs.isRegularFile(csv)) return empty
        var nativeIdx = -1
        var mallocIdx = -1
        var topIdx = -1
        var samples = 0
        var firstNative: Double? = null
        var lastNative = 0.0
        var lastUnaccounted: Double? = null
        val firstBucket = mutableMapOf<String, Double>()
        val lastBucket = mutableMapOf<String, Double>()
        fs.forEachLine(csv) { line ->
            if (line.isBlank()) return@forEachLine
            val p = line.split(',')
            if (nativeIdx < 0) {
                nativeIdx = p.indexOf("native_live_mb")
                mallocIdx = p.indexOf("malloc_alloc_mb")
                topIdx = p.indexOf("top")
                if (nativeIdx < 0) return@forEachLine
                return@forEachLine
            }
            // cellAt 给 Long（0 表示空/不可解析）；native_live 是 MB 小数字符串，直接解析更安全。
            val natRaw = if (nativeIdx < p.size) p[nativeIdx].trim() else ""
            val nat = natRaw.toDoubleOrNull() ?: return@forEachLine
            if (nat <= 0.0) return@forEachLine
            if (samples == 0) firstNative = nat
            lastNative = nat
            // 'na' = 分配器不支持；只在真拿到数字时更新，否则保留上一个有效值，
            // 免得最后一条恰好是 'na' 就把整轮结论清零。
            val malRaw = if (mallocIdx >= 0 && mallocIdx < p.size) p[mallocIdx].trim() else ""
            malRaw.toDoubleOrNull()?.let { lastUnaccounted = it - nat }
            val topRaw = if (topIdx >= 0 && topIdx < p.size) p[topIdx].trim() else ""
            parseOwnedTop(topRaw)
                .forEach { (name, bytes) ->
                    if (samples == 0) firstBucket[name] = bytes
                    lastBucket[name] = bytes
                }
            samples++
        }
        if (samples < 2) return OwnedFlags(samples, 0.0, lastUnaccounted, null, 0.0)
        var bestName: String? = null
        var bestDelta = 0.0
        lastBucket.forEach { (name, last) ->
            val first = firstBucket[name] ?: return@forEach
            val d = last - first
            if (d > bestDelta) {
                bestDelta = d
                bestName = name
            }
        }
        return OwnedFlags(
            samples = samples,
            nativeDeltaMb = lastNative - (firstNative ?: return empty),
            unaccountedMb = lastUnaccounted,
            topGrowthBucket = bestName,
            topGrowthDeltaMb = bestDelta,
        )
    }

    /**
     * `name:12.3MB/4` → name→12.3；`name:nb=4` / `name:c=4` 直接丢弃（结构上没有字节）。
     *
     * 与采集侧 [parse_owned_buckets] 同口径，但这里只保留可比较的字节桶。
     */
    private fun parseOwnedTop(blob: String): Map<String, Double> {
        if (blob.isBlank()) return emptyMap()
        val out = mutableMapOf<String, Double>()
        blob.split(';').forEach { item ->
            val s = item.trim()
            if (s.isEmpty()) return@forEach
            val cut = s.lastIndexOf(':')
            if (cut <= 0) return@forEach
            val name = s.substring(0, cut)
            val value = s.substring(cut + 1)
            if (!value.endsWith("MB") && !value.contains("MB/")) return@forEach
            val num = value.substringBefore("MB").toDoubleOrNull() ?: return@forEach
            out[name] = num
        }
        return out
    }

    private data class SkiaFlags(
        val samples: Int,
        val cacheDeltaMb: Double,
        val textureDeltaMb: Double,
        val renderbufferDeltaMb: Double,
    )

    private fun cellAt(cols: List<String>, i: Int): Long =
        if (i >= 0 && i < cols.size) cols[i].trim().toLongOrNull() ?: 0L else 0L

    private fun parseSkiaSeries(csv: OhdPath): SkiaFlags {
        val empty = SkiaFlags(0, 0.0, 0.0, 0.0)
        if (!fs.isRegularFile(csv)) return empty
        var n = 0
        var firstCache = 0L
        var lastCache = 0L
        var firstTex = 0L
        var lastTex = 0L
        var firstRb = 0L
        var lastRb = 0L
        var cacheIdx = -1
        var texIdx = -1
        var rbIdx = -1
        fs.forEachLine(csv) { line ->
            if (line.isBlank()) return@forEachLine
            val p = line.split(',')
            if (cacheIdx < 0) {
                // 表头：按名字取列，避免列顺序变化导致错位。
                cacheIdx = p.indexOf("cache_b")
                texIdx = p.indexOf("texture_b")
                rbIdx = p.indexOf("renderbuffer_b")
                if (cacheIdx < 0) return@forEachLine
                return@forEachLine
            }
            val c = cellAt(p, cacheIdx)
            val t = cellAt(p, texIdx)
            val r = cellAt(p, rbIdx)
            // 跳过全 0 行：探针未就绪/未启用的样本不该参与斜率。
            if (c == 0L && t == 0L && r == 0L) return@forEachLine
            if (n == 0) {
                firstCache = c; firstTex = t; firstRb = r
            }
            lastCache = c; lastTex = t; lastRb = r
            n++
        }
        if (n < 2) return SkiaFlags(n, 0.0, 0.0, 0.0)
        fun mb(d: Long): Double = d / 1048576.0
        return SkiaFlags(
            samples = n,
            cacheDeltaMb = mb(lastCache - firstCache),
            textureDeltaMb = mb(lastTex - firstTex),
            renderbufferDeltaMb = mb(lastRb - firstRb),
        )
    }

    private fun parseDmabufSeries(csv: OhdPath): SeriesFlags {
        if (!fs.isRegularFile(csv)) return SeriesFlags(false, 0.0)
        // ts,pid,label,cnt,mb,total_mb
        val counts = mutableMapOf<String, MutableList<Int>>()
        val mbs = mutableMapOf<String, MutableList<Double>>()
        fs.readAllLines(csv).drop(1).forEach { line ->
            val p = line.split(',')
            if (p.size < 5) return@forEach
            val label = p[2].trim().trim('"')
            val cnt = p[3].toIntOrNull() ?: return@forEach
            val mb = p[4].toDoubleOrNull() ?: return@forEach
            counts.getOrPut(label) { mutableListOf() }.add(cnt)
            mbs.getOrPut(label) { mutableListOf() }.add(mb)
        }
        var pixelRising = false
        for ((label, seq) in counts) {
            if (!label.startsWith("pixelMap") && !label.startsWith("srcImage") &&
                !label.startsWith("pixelmap")
            ) {
                continue
            }
            if (seq.size < 3) continue
            val first = seq.first()
            val last = seq.last()
            if (last >= first + 3 && last > (seq.minOrNull() ?: last)) pixelRising = true
        }
        val xc = mbs["xcomponent"] ?: mbs.entries.firstOrNull { it.key.contains("xcomponent") }?.value
        val delta = if (xc != null && xc.size >= 2) xc.last() - xc.first() else 0.0
        return SeriesFlags(pixelRising, delta)
    }
}
