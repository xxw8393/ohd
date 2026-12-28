package ohd.core.caps

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ohd.core.Capability
import ohd.core.DeviceOps
import ohd.core.ExitCode
import ohd.core.Faults
import ohd.core.Hdc
import ohd.core.Hdcs
import ohd.core.HilogStream
import ohd.core.DeviceKind
import ohd.core.PlatformCmds
import ohd.core.logCompressOf
import ohd.core.logFileSuffix
import ohd.core.logSink
import ohd.core.OhdError
import ohd.core.ProcessTrees
import ohd.core.RunContext
import ohd.core.Session
import ohd.core.actions.DriftStat
import ohd.core.analysis.CrashIndex
import ohd.core.actions.LayoutDrift
import ohd.core.actions.MonitorDuration
import ohd.core.actions.ScreenOrientation
import ohd.core.isoTime
import ohd.core.parseDurationMs
import ohd.core.parsers.AndroidParser
import ohd.core.parsers.CpuParser
import ohd.core.parsers.DmabufParser
import ohd.core.parsers.MemParser
import ohd.platform.Env
import ohd.platform.fs
import ohd.platform.OhdPath
import ohd.platform.fmt
import ohd.platform.onExitCleanup

/**
 * 旁路观测：只记录，不驱动。
 *
 * 与 `monkey` 的分工：`monkey` 自己产生事件（随机点/滑），所以既能压也能抓；
 * `monitor` 一个事件都不产生——动作由**别的工具**给（另一个窗口的 `ohd tap`、
 * `ohd replay`、`uitest` 脚本、或人手动点）。它只做四件事：
 *
 * 1. 全程 hilog 落盘（tag/关键字过滤可选）；
 * 2. 周期采样 PSS / Graph / GL / CPU / dmabuf；
 * 3. 每 N 轮看一次 faultlog，出现新崩溃就把现场留下来；
 * 4. 每轮 `pidof` 校验进程存活（死了立刻知道，而不是等采样报错）。
 *
 * 为什么不复用 `soak`：`soak` 的采样是「测内存趋势」导向（30s 起步、输出趋势判定），
 * 而监控场景需要更密的采样、日志与崩溃对齐、以及「进程何时消失」这种时间线。
 */
class MonitorCap : Capability {
    override val name = "monitor"
    override val summary = "旁路观测：抓 hilog + 周期采样 PSS/Graph/GL/CPU/DMA + 崩溃检测，不注入任何事件"
    override val usage =
        "ohd monitor (--bundle b | --pid N) [--duration <10m|2h>] [--interval 10s] [--tag a,b] [--check-every 2] [--check-layout] [--layout-drift-pct 10] [--no-hilog] [--no-compress] [--json]"
    /** 时长缺省不写死：由 [MonitorDuration] 按 bundle 上已在跑的自动化命令决定（扣掉已跑时间）。 */
    override val example = "ohd monitor --bundle com.tencent.compose --interval 10s"
    override val accepts: Set<String> =
        setOf(
            "pid", "bundle", "duration", "interval", "tag", "match", "exclude", "full", "max-size",
            "check-every", "check-layout", "layout-drift-pct", "no-hilog", "no-compress", "log-compress",
        )

    private data class Sample(
        val i: Int,
        val ms: Long,
        val pssKb: Long,
        val cpu: Double,
        val dmaBytes: Long,
        val dmaEntries: Int,
        val alive: Boolean,
        /** 本轮采的 pid。崩溃重启会换号，据此区分「进程没了」与「换了新 pid 继续跟」。 */
        val pid: Int = -1,
        /** 与 pss 同源（同一次 hidumper --mem）：Graph 是窗口合成缓冲，GL 是纹理。-1 表示该设备无此项。 */
        val graphKb: Long = -1L,
        val glKb: Long = -1L,
        val nativeHeapKb: Long = -1L,
    )

    private data class FaultEvent(val at: Long, val kind: String, val name: String, val file: String?)

    override fun run(ctx: RunContext): Int {
        val bundle = ctx.options.str("bundle")?.takeIf { it.isNotBlank() }
        val pidRaw = ctx.options.str("pid")?.takeIf { it.isNotBlank() }
        val explicitPid = pidRaw?.let {
            it.toIntOrNull() ?: throw OhdError(ExitCode.USAGE, "参数 --pid 不是整数：$it", "填设备上的十进制 pid，用 ohd ps 查")
        }
        // 没给目标等于不知道在观测谁：直接报错，不要闷头跑满 duration 才给一份无主数据。
        if (bundle == null && explicitPid == null) {
            throw OhdError(
                ExitCode.USAGE,
                "monitor 需要观测目标，但没给 --bundle 也没给 --pid",
                "例：ohd monitor --bundle com.example.app --duration 30m",
            )
        }
        val started = Env.nowMillis()
        val hdc = Hdcs.forDevice(ctx)
        val session = Hdcs.session(ctx, "monitor")
        // 旁路观测不该因为「目标不在」就退出：首探等 3s，之后每轮再探一次。
        // 这样「启动即崩」（进程存活时间短于采样间隔）也能靠 faultlog 抓到。
        var pid: Int? = initialPid(hdc, explicitPid, bundle)

        val intervalMs = parseDurationMs(ctx.options.str("interval") ?: "10s")
        // 时长：显式给就听显式的；否则跟随该 bundle 上已经在跑的自动化命令，都没有才退默认。
        // 驱动可能有两个地方：我们自己起的 ohd soak/monkey（宿主进程表），
        // 或者 DevEco Testing 这类用 hdc shell 起在设备上的工具（设备进程表）——两边都查。
        val explicitDuration = ctx.options.str("duration")
        val durationPlan = MonitorDuration.resolve(
            explicit = explicitDuration,
            bundle = bundle,
            // 显式给了就不必去翻进程表。
            procs = if (explicitDuration.isNullOrBlank()) MonitorDuration.hostProcesses() else null,
            device = if (explicitDuration.isNullOrBlank()) {
                MonitorDuration.deviceProcesses { cmd -> hdc.shell(cmd, timeoutMs = 5_000) }
            } else {
                null
            },
        )
        val durationMs = durationPlan.durationMs
        if (intervalMs < 500) throw OhdError(ExitCode.USAGE, "interval 不能小于 0.5s", "采样太密会自己抢占设备，污染你要观察的数据")
        val checkEvery = (ctx.options.str("check-every") ?: "2").toIntOrNull()?.coerceAtLeast(1) ?: 2
        val checkLayout = ctx.options.bool("check-layout")
        val driftPct = ctx.options.int("layout-drift-pct", 10).coerceIn(0, 100)
        // 基线必须跨进程留存；同名主体共用一个文件，orientation 不符时由 decode 返回 null 触发重落盘。
        val layoutBaseDir = Env.home.resolve(".ohd").resolve("layout-baseline")
        val layoutSubject = (bundle ?: pid?.let { "pid-$it" } ?: "device").replace(Regex("[^A-Za-z0-9._-]"), "_")
        var layoutOrientation: ScreenOrientation? = null
        var layoutStat: DriftStat? = null
        var layoutRounds = 0
        // 同一份漂移签名只在首次出现时报一次，避免长跑刷屏
        var lastDriftSig = ""
        var layoutSkipReported = false

        // ---- 1. hilog：全程落盘（与 monkey 同一套 pump，行为一致）----
        val hilogPath = startHilog(ctx, hdc, session)

        // ---- 2. 起跑前先拍一次 faultlog 基线，避免把历史崩溃算进本轮 ----
        var known = Faults.list(session, hdc)
        val faults = mutableListOf<FaultEvent>()

        if (!ctx.out.jsonMode) {
            ctx.out.kv(
                listOf(
                    "PID" to (pid?.toString() ?: "未出现（每轮重试）"),
                    "应用" to (bundle ?: "-"),
                    "时长" to "${humanDuration(durationMs)}（${durationPlan.source}）",
                    "采样间隔" to humanDuration(intervalMs),
                    "故障巡检" to "每 $checkEvery 轮",
                    "布局巡检" to if (checkLayout) "每 $checkEvery 轮，漂移阈值 $driftPct%" else "关闭",
                    "日志" to (hilogPath?.toAbsolutePath()?.toString() ?: "关闭"),
                    "动作注入" to "无（由外部工具驱动）",
                ),
            )
            println()
        }

        val samples = mutableListOf<Sample>()
        val deadline = Env.nowMillis() + durationMs
        val total = (durationMs / intervalMs).toInt().coerceAtLeast(1)
        var rounds = 0
        val csv = session?.nextPath("monitor", "csv")
        val csvWriter = csv?.let { p ->
            // 新列一律追加在末尾：老分析脚本按位读取时不会错位。
            fs.newWriter(p).also {
                it.write("index,time,pss_kb,cpu_percent,dma_bytes,dma_entries,alive,graph_kb,gl_kb,native_heap_kb\n")
                it.flush()
            }
        }

        try {
            for (i in 1..total) {
                if (Env.nowMillis() >= deadline) break
                val t0 = Env.nowMillis()
                rounds = i

                // 进程死了要能跟上：崩了之后系统会重启应用并换一个新的 pid，
                // 只认第一次解析出来的 pid 会一直采到 0（hidumper 对死 pid 仍返回 exit 0，
                // 只把 "No such process" 写在 stdout 里，所以活着与否不能只看退出码）。
                // 每轮都按 bundle 重新对一次；给了 --pid 就只认那个 pid，不跟换号。
                if (bundle != null && explicitPid == null) {
                    pid = resolvePidOrNull(hdc, null, bundle)
                } else if (pid == null) {
                    pid = resolvePidOrNull(hdc, explicitPid, bundle)
                }
                val cur = pid
                val memR = cur?.let { Hdcs.sh(session, hdc, PlatformCmds.memCommand(hdc.kind, it), 25_000) }
                val memRaw = memR?.takeIf { it.ok && !it.stdout.contains("No such process") }?.stdout
                // 分类表在同一次 hidumper 输出里就有，不额外打设备：Graph/GL 才是 CMP 泄露的主信号，
                // 总 PSS 会被 GC / dalvik 抖动掩盖，单值看不出「是泄露还是正常驻留」。
                var pss = -1L
                var graphKb = -1L
                var glKb = -1L
                var nativeHeapKb = -1L
                if (memRaw != null) {
                    if (hdc.kind == DeviceKind.ANDROID) {
                        pss = AndroidParser.pssKb(memRaw) ?: -1L
                        runCatching {
                            val rep = AndroidParser.memReport(memRaw)
                            graphKb = (rep.row("Graph") ?: rep.row("Graphics"))?.pssKb ?: -1L
                            glKb = rep.row("GL")?.pssKb ?: -1L
                            nativeHeapKb = (rep.row("native heap") ?: rep.row("Native Heap"))?.pssKb ?: -1L
                        }
                    } else {
                        val rep = MemParser.parse(memRaw)
                        pss = rep.pssKb
                        graphKb = (rep.row("Graph") ?: rep.row("Graphics"))?.pssKb ?: -1L
                        glKb = rep.row("GL")?.pssKb ?: -1L
                        nativeHeapKb = (rep.row("native heap") ?: rep.row("Native Heap"))?.pssKb ?: -1L
                    }
                }
                // 「活着」判据：pid 在，且 hidumper 没说 no such process。
                // - 不拿退出码：OHOS 的 hidumper 对已死的 pid 也返回 exit 0。
                // - 不拿内存是否解析成功：解析失败可能只是超时。
                // - memR == null（hdc 超时/通道抖动）不算死，当作本轮采空。
                // 「活着」判据：pid 在，且 hidumper 没说 no such process。
                // - 不拿退出码：OHOS 的 hidumper 对已死的 pid 也返回 exit 0。
                // - 不拿内存是否解析成功：解析失败可能只是超时。
                // - memR == null（hdc 超时/通道抖动）不算死，当作本轮采空。
                val gone = memR != null && memR.ok &&
                    hdc.kind != DeviceKind.ANDROID && memR.stdout.contains("No such process")
                val alive = cur != null && !gone
                val cpu = if (cur != null) runCatching {
                    val raw = Hdcs.sh(session, hdc, PlatformCmds.cpuCommand(hdc.kind, cur), 25_000).stdout
                    if (hdc.kind == DeviceKind.ANDROID) AndroidParser.cpuPercent(raw, cur) ?: 0.0
                    else CpuParser.parse(raw).usage?.total ?: 0.0
                }.getOrDefault(0.0) else 0.0

                var dmaBytes = -1L
                var dmaEntries = 0
                if (cur != null) runCatching {
                    val r = Hdcs.sh(session, hdc, PlatformCmds.dmaCommand(hdc.kind, cur), 20_000)
                    if (r.ok) {
                        val snap = DmabufParser.parse(r.text())
                        dmaBytes = snap.totalBytes
                        dmaEntries = snap.entries.size
                    }
                }

                val smp = Sample(
                    i, Env.nowMillis(), pss, cpu, dmaBytes, dmaEntries, alive,
                    pid = cur ?: -1,
                    graphKb = graphKb,
                    glKb = glKb,
                    nativeHeapKb = nativeHeapKb,
                )
                samples.add(smp)
                csvWriter?.run {
                    write(
                        "${smp.i},${isoTime(smp.ms)},${smp.pssKb},${fmt("%.2f", smp.cpu)},${smp.dmaBytes}," +
                            "${smp.dmaEntries},${if (smp.alive) 1 else 0},${smp.graphKb},${smp.glKb},${smp.nativeHeapKb}\n",
                    )
                    flush()
                }
                if (!ctx.out.jsonMode) {
                    val dmaPart = if (dmaBytes >= 0) " dma=${humanBytes(dmaBytes)}" else ""
                    val pssPart = if (pss >= 0) "pss=${humanBytes(pss * 1024)}" else "pss=-"
                    ctx.out.info(
                        fmt("[%d/%d] %s cpu=%.1f%%%s%s  (%dms)", 
                            i, total, pssPart, cpu, dmaPart,
                            if (alive) "" else "  [进程未响应]",
                            Env.nowMillis() - t0,
                        ),
                    )
                }

                // ---- 3. 故障巡检：差分看有没有新崩溃 ----
                if (i % checkEvery == 0 || i == total) {
                    val latest = Faults.list(session, hdc)
                    val fresh = Faults.diff(known, latest)
                    if (fresh.isNotEmpty()) {
                        known = latest
                        fresh.forEach { c ->
                            val file = captureFault(c, hdc, session, bundle)
                            faults += FaultEvent(Env.nowMillis(), c.kind, c.raw, file)
                            if (!ctx.out.jsonMode) {
                                ctx.out.note("FAULT", "warn", "${c.kind} ${c.module} → ${file ?: "现场留存失败"}")
                            }
                        }
                    }
                }

                // ---- 3b. 布局巡检：先定横竖屏，再比节点内容漂移 ----
                // 横竖屏是两套布局，只跟同方向的基线比；方向由节点树几何反推（dumpLayout 不带旋转字段）。
                if (checkLayout && (i % checkEvery == 0 || i == total)) {
                    val shot = runCatching { DeviceOps.captureLayout(hdc, session, bundle = bundle) }.getOrNull()
                    if (shot == null) {
                        if (!layoutSkipReported) {
                            layoutSkipReported = true
                            ctx.out.note("LAYOUT_SKIP", "info", "dumpLayout 取不到节点树，跳过布局比对")
                        }
                    } else {
                        val keys = LayoutDrift.nodeKeys(shot.roots)
                        val ori = LayoutDrift.orientationOf(shot.roots)
                        val baseFile = layoutBaseDir.resolve("${ori.key}-$layoutSubject.txt")
                        val base = if (keys.isNotEmpty() && ori.comparable && fs.exists(baseFile)) {
                            LayoutDrift.decode(runCatching { fs.readString(baseFile) }.getOrDefault(""), ori)
                        } else {
                            null
                        }
                        when {
                            keys.isEmpty() || !ori.comparable -> {
                                // 方向判不出（节点树没有有效包围盒）就不比，也不落盘，免得污染基线
                                if (!layoutSkipReported) {
                                    layoutSkipReported = true
                                    ctx.out.note("LAYOUT_SKIP", "info", "方向无法判定（${ori.key}），跳过布局比对")
                                }
                            }
                            base == null -> {
                                // 没有同方向基线（首次跑 / 刚从竖屏转横屏）：落盘当基线，不算漂移
                                layoutOrientation = ori
                                runCatching {
                                    fs.createDirectories(layoutBaseDir)
                                    fs.writeString(baseFile, LayoutDrift.encode(ori, keys))
                                }
                            }
                            else -> {
                                layoutOrientation = ori
                                val stat = LayoutDrift.compare(base, keys)
                                layoutStat = stat
                                layoutRounds++
                                val sig = "${stat.changedCount}/${stat.baseCount}/${stat.curCount}"
                                if (stat.pct <= driftPct) {
                                    lastDriftSig = ""  // 回到阈值内，下次再超阈值要重新报
                                } else if (sig != lastDriftSig) {
                                    lastDriftSig = sig
                                    val sample = LayoutDrift.sampleLines(stat)
                                    ctx.out.note(
                                        "LAYOUT_DRIFT",
                                        "warn",
                                        "${ori.key} 布局相对基线有 ${stat.changedCount} 个节点不一致" +
                                            "（${fmt("%.1f", stat.pct)}% > 阈值 $driftPct%，" +
                                            "基线 ${stat.baseCount} / 当前 ${stat.curCount}）" +
                                            (if (sample.isEmpty()) "" else sample.joinToString("；", "：")),
                                    )
                                }
                            }
                        }
                    }
                }

                val remain = intervalMs - (Env.nowMillis() - t0)
                val sleepMs = if (remain > 0) remain else 200L
                if (i < total) Env.sleepMillis(minOf(sleepMs, maxOf(0, deadline - Env.nowMillis())))
            }
        } finally {
            runCatching { csvWriter?.close() }
        }

        if (samples.none { it.alive } && faults.isEmpty()) {
            throw OhdError(
                ExitCode.ASSERT_FAILED,
                "全程未观测到进程：${bundle ?: "pid ${explicitPid ?: "-"}"}",
                "确认 bundle 正确；若应用一启动就崩，看 faultlog（ohd crash list）比采样更有用",
            )
        }

        // ---- 4. 采样表 ----
        if (csv != null) session.register(csv, "monitor-csv")

        val crashed = faults.any { it.kind.equals("cppcrash", true) || it.kind.equals("jscrash", true) }
        // 采到的 pid 换过号 = 应用崩过又被拉起来了（或外部重启），这跟「进程没了」是两件事：
        // 前者的后续轮次有数据，不能算进 died。
        val pidSwitches = (samples.map { it.pid }.filter { it > 0 }.distinct().size - 1).coerceAtLeast(0)
        val died = samples.count { !it.alive }
        session?.verdict = when {
            crashed -> "CRASH"
            died == samples.size -> "PROC_GONE"
            died > 0 -> "PROC_FLAP"
            else -> "OK"
        }

        val live = samples.filter { it.alive }
        val spanSec = (samples.last().ms - samples.first().ms) / 1000.0
        val pssFirst = live.firstOrNull()?.pssKb ?: -1L
        val pssLast = live.lastOrNull()?.pssKb ?: -1L
        val peak = live.maxOfOrNull { it.pssKb } ?: -1L
        val slope = if (live.size >= 2 && spanSec > 0) (pssLast - pssFirst) / 1024.0 / spanSec else 0.0
        val cpuAvg = live.map { it.cpu }.average().let { if (it.isNaN()) 0.0 else it }
        val cpuPeak = live.maxOfOrNull { it.cpu } ?: 0.0
        val graphSeries = live.map { it.graphKb }.filter { it >= 0 }
        val glSeries = live.map { it.glKb }.filter { it >= 0 }
        val graphPeak = graphSeries.maxOrNull() ?: -1L
        val glPeak = glSeries.maxOrNull() ?: -1L
        val graphSlope = if (graphSeries.size >= 2 && spanSec > 0) {
            (graphSeries.last() - graphSeries.first()) / 1024.0 / spanSec
        } else 0.0

        if (ctx.out.jsonMode) {
            val data = buildJsonObject {
                put("schema", "ohd-monitor/1")
                put("pid", pid ?: -1)
                put("pidSwitches", pidSwitches)
                put("samples", samples.size)
                put("spanSec", spanSec)
                put("durationMs", durationMs)
                put("durationSource", durationPlan.source)
                put("pssFirstKb", pssFirst)
                put("pssLastKb", pssLast)
                put("pssPeakKb", peak)
                put("pssSlopeMbPerSec", slope)
                put("cpuAvg", cpuAvg)
                put("cpuPeak", cpuPeak)
                put("graphPeakKb", graphPeak)
                put("graphSlopeMbPerSec", graphSlope)
                put("glPeakKb", glPeak)
                put("aliveRounds", samples.count { it.alive })
                put("deadRounds", died)
                put("verdict", session?.verdict ?: (if (crashed) "CRASH" else if (died > 0) "PROC_GONE" else "OK"))
                put("hilog", hilogPath?.toAbsolutePath()?.toString() ?: "")
                put("layoutCheck", checkLayout)
                put("layoutOrientation", layoutOrientation?.key ?: "unknown")
                put("layoutDriftPct", layoutStat?.pct ?: -1.0)
                put("layoutChanged", layoutStat?.changedCount ?: -1)
                put("csv", csv?.toAbsolutePath()?.toString() ?: "")
                put("faults", buildJsonArray {
                    faults.forEach { f ->
                        add(buildJsonObject {
                            put("at", isoTime(f.at)); put("kind", f.kind); put("name", f.name); put("file", f.file ?: "")
                        })
                    }
                })
                put("series", buildJsonArray {
                    samples.forEach { s ->
                        add(buildJsonObject {
                            put("i", s.i); put("time", isoTime(s.ms)); put("pssKb", s.pssKb)
                            put("cpu", s.cpu); put("dmaBytes", s.dmaBytes); put("alive", s.alive)
                            put("pid", s.pid)
                            put("graphKb", s.graphKb); put("glKb", s.glKb); put("nativeHeapKb", s.nativeHeapKb)
                        })
                    }
                })
            }
            ctx.out.finish("monitor", true, data, Env.nowMillis() - started)
            return if (crashed) ExitCode.ASSERT_FAILED else ExitCode.OK
        }

        println()
        val layoutSummary = layoutStat?.let { st ->
            "${layoutOrientation?.key ?: "unknown"} 不一致 ${st.changedCount} 节点 / " +
                "${fmt("%.1f", st.pct)}%（阈值 $driftPct%，比 $layoutRounds 轮）"
        } ?: if (checkLayout) "无同方向基线（已落盘，下轮起比对）" else "关闭"
        ctx.out.kv(
            listOf(
                "轮次" to "$rounds / ${fmt("%.1f", spanSec)}s",
                "PSS" to if (pssFirst < 0) "未采到（进程存活时间短于采样间隔）"
                        else "${humanBytes(pssFirst * 1024)} → ${humanBytes(pssLast * 1024)}（峰 ${humanBytes(peak * 1024)}）",
                "斜率" to if (live.size >= 2) fmt("%+.3f MB/s", slope) else "样本不足",
                "Graph" to if (graphSeries.isEmpty()) "该设备无此项"
                        else "${humanBytes(graphSeries.first() * 1024)} → ${humanBytes(graphSeries.last() * 1024)}" +
                            "（峰 ${humanBytes(graphPeak * 1024)}，${fmt("%+.3f", graphSlope)} MB/s）",
                "GL" to if (glSeries.isEmpty()) "该设备无此项" else "峰 ${humanBytes(glPeak * 1024)}",
                "CPU" to fmt("均值 %.1f%% / 峰 %.1f%%", cpuAvg, cpuPeak),
                "进程" to when {
                    live.isEmpty() -> "全程未出现"
                    pidSwitches > 0 -> "pid 换过 $pidSwitches 次（崩溃被重启，已自动跟新 pid）"
                    died == 0 -> "全程存活"
                    else -> "$died 轮无响应"
                },
                "崩溃" to if (faults.isEmpty()) "无新增" else "${faults.size} 次",
                "布局" to layoutSummary,
                "日志" to (hilogPath?.toAbsolutePath()?.toString() ?: "-"),
                "采样表" to (csv?.toAbsolutePath()?.toString() ?: "-"),
            ),
        )
        faults.forEach { f -> ctx.out.info("  • ${isoTime(f.at)}  ${f.kind}  ${f.name}") }
        println()
        if (crashed) {
            ctx.out.note("CRASH_DETECTED", "warn", "本轮观测到崩溃；动作不是 ohd 施加的，复现路径请对照外部驱动工具的操作序列")
            return ExitCode.ASSERT_FAILED
        }
        if (died > 0 && died < samples.size) {
            ctx.out.note("PROC_FLAP", "warn", "有 $died 轮采不到目标进程（进入过但中途消失）；先确认外部工具是否主动 kill，再判是否异常")
        } else if (died > 0) {
            ctx.out.note("PROC_GONE", "warn", "目标进程全程采不到；先确认外部工具是否主动 kill，再判是否异常")
        }
        if (pidSwitches > 0) {
            ctx.out.note("PROC_RESPAWN", "warn", "目标进程换过 $pidSwitches 次 pid（崩溃后由系统/外部工具重启）；换号前后数据不可直接连成一条曲线")
        }
        return ExitCode.OK
    }

    /** 全程 hilog：与 monkey 同参数语义，默认全量原样（compat 只做字段精简，不丢行）。 */
    /** 解析 pid：失败返回 null（旁路观测不该因目标不在而退出）。 */
    private fun resolvePidOrNull(hdc: Hdc, explicit: Int?, bundle: String?): Int? =
        runCatching { DeviceOps.resolvePid(hdc, explicit, bundle) }.getOrNull()

    /** 首探：显式 pid 直接判；否则等最多 3s 给「刚拉起」的应用一点时间。 */
    private fun initialPid(hdc: Hdc, explicit: Int?, bundle: String?): Int? {
        if (explicit != null) return resolvePidOrNull(hdc, explicit, bundle)
        repeat(6) {
            resolvePidOrNull(hdc, null, bundle)?.let { return it }
            Env.sleepMillis(500)
        }
        return null
    }

    private fun startHilog(ctx: RunContext, hdc: Hdc, session: Session?): OhdPath? {
        if (ctx.options.bool("no-hilog")) return null
        val maxBytes = try {
            LogWatchdog.parseSize(ctx.options.str("max-size", "0"))
        } catch (_: IllegalArgumentException) {
            throw OhdError(ExitCode.USAGE, "参数 --max-size 无法解析：${ctx.options.str("max-size")}", "例如 --max-size 2G，0 表示不限")
        }
        val compress = logCompressOf(ctx)
        val f = session?.nextPath("hilog", logFileSuffix(compress)) ?: return null
        val tags = HilogStream.parseTags(ctx.options.str("tag"))
        val match = ctx.options.str("match")?.takeIf { it.isNotBlank() }?.let {
            runCatching { Regex(it) }.getOrElse { throw OhdError(ExitCode.USAGE, "参数 --match 不是合法正则：$it") }
        }
        val exclude = ctx.options.str("exclude")?.takeIf { it.isNotBlank() }?.let {
            runCatching { Regex(it) }.getOrElse { throw OhdError(ExitCode.USAGE, "参数 --exclude 不是合法正则：$it") }
        }
        val compat = !ctx.options.bool("full")
        val proc = runCatching {
            HilogStream.pump(hdc.shellArgv(PlatformCmds.logCommand(hdc.kind, tags)), logSink(f, compress), match, exclude, compat)
        }.getOrNull()
        if (proc == null) {
            ctx.out.note("HILOG_OFF", "warn", "日志流启动失败，仅保留采样与崩溃现场")
            return null
        }
        LogWatchdog.spawn(proc.pid(), f, maxBytes)
        session?.register(f, "hilog")
        onExitCleanup { ProcessTrees.kill(proc.pid()) }
        ctx.out.note(
            "HILOG_ON", "info",
            "全程日志 → $f（${if (tags.isEmpty()) "全部 tag" else "tag: ${tags.joinToString(",")}"}，上限 ${LogWatchdog.format(maxBytes)}）",
        )
        return f
    }

    /** 崩溃现场：只抓 faultlog（崩溃瞬间界面通常已白屏，截图价值低）。 */
    private fun captureFault(c: Faults.Entry, hdc: Hdc, session: Session?, bundle: String?): String? {
        var path: String? = null
        runCatching {
            // Android 的 crash buffer 本身就是全文，无二次拉取：直接取尾部 500 行
            val detailCmd = PlatformCmds.crashDetailCommand(hdc.kind, c.raw)
            val r = if (detailCmd != null) Hdcs.sh(session, hdc, detailCmd, 60_000)
                    else Hdcs.sh(session, hdc, "logcat -b crash -d -t 500", 60_000)
            if (r.ok && r.stdout.isNotBlank()) {
                session?.let { sx ->
                    val p = sx.nextPath(CrashIndex.faultlogStem(c.raw), "txt")
                    Session.writeText(p, r.stdout)
                    sx.register(p, "faultlog")
                    path = p.toAbsolutePath().toString()
                }
            }
        }
        // 再补一段崩溃前后的 hilog：动作由外部工具给，没有日志就还原不出它点了什么
        if (path != null && bundle != null) {
            runCatching {
                val r = Hdcs.sh(session, hdc, "hilog -x | grep '$bundle' | tail -n 500", 60_000)
                if (r.ok && r.stdout.isNotBlank()) {
                    session?.let { sx ->
                        val p = sx.nextPath("hilog-crash", "txt")
                        Session.writeText(p, r.stdout)
                        sx.register(p, "hilog")
                    }
                }
            }
        }
        return path
    }

    private fun humanDuration(ms: Long): String = when {
        ms >= 3_600_000 -> fmt("%.1fh", ms / 3_600_000.0)
        ms >= 60_000 -> fmt("%.1fm", ms / 60_000.0)
        ms >= 1000 -> fmt("%.0fs", ms / 1000.0)
        else -> "${ms}ms"
    }

    private fun humanBytes(b: Long): String = when {
        b >= 1024L * 1024 * 1024 -> fmt("%.2f GB", b / 1024.0 / 1024 / 1024)
        b >= 1024 * 1024 -> fmt("%.1f MB", b / 1024.0 / 1024)
        b >= 1024 -> fmt("%.1f kB", b / 1024.0)
        else -> "$b B"
    }
}
