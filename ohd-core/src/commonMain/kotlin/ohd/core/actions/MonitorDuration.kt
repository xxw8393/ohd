package ohd.core.actions

import ohd.core.Hdc
import ohd.core.parseDurationMs
import ohd.platform.Env
import ohd.platform.ProcSpec
import ohd.platform.runProcess

/**
 * monitor 的运行时长得有个依据：写死 30m 与真实场景无关。
 *
 * 决策顺序：
 * 1. 显式 `--duration` 优先，不做任何猜测；
 * 2. 否则按 `--bundle` 找宿主进程表里已经在跑的自动化命令（[DRIVERS]），
 *    采用它自己的 `--duration` 并**扣掉已经跑过的时间**——外面还剩多久，这里就盯多久，
 *    不能拿总时长从零开始再等一遍；
 * 3. 都没有（或那个命令已经跑完）才退到 [FALLBACK]。
 *
 * 解析与择优都是纯函数，宿主进程表由调用方喂进来，便于穷尽单测；
 * 唯一的 IO 是 [hostProcesses]，取不到就返回 null，由 [resolve] 退兜底。
 */
object MonitorDuration {

    /** 兜底默认时长，与历史行为保持一致。 */
    const val FALLBACK: String = "30m"

    /** 既带 `--bundle` 又会真的驱动界面的能力；monitor 自己不在其中（它只观测）。 */
    val DRIVERS: List<String> = listOf("soak", "monkey", "watch", "record", "video")

    private val WS = Regex("\\s+")

    /**
     * 设备侧驱动的识别表：可执行文件名 → 时长选项。
     *
     * DevEco Testing 这类工具不在宿主进程里，而是 `hdc shell` 起在设备上，
     * 所以宿主进程表里查不到。它们的时长参数形态也各不相同：
     * - `kingkong exec -T <秒> -b <bundle>`：`-T` 就是总遍历秒数（见其 usage 原文
     *   `setup a total traversal time, in seconds(if it is set, -c will have no effect)`，单位是秒）；
     * - `SP_daemon -N <次数>`：`-N` 是采集次数不是时长，且它只采性能指标不驱动界面，
     *   所以不参与决策——拿次数当秒会得出荒唐的窗口。
     */
    private val DEVICE_DRIVERS: Map<String, String> = mapOf("kingkong" to "-T")

    /** 宿主进程表里的一行：进程号 + 已运行秒数 + 完整 argv（[args] 已按空白切分）。 */
    data class Proc(val pid: Long, val elapsedSec: Long, val args: List<String>)

    /** 决策结果：确定的时长 + 一句话说明它从哪来。 */
    data class Plan(val durationMs: Long, val source: String)

    /** 候选：还能驱动界面多久 + 它叫什么（用于 [Plan.source]）+ 它已经跑了多久。 */
    private data class Candidate(val leftMs: Long, val label: String, val elapsedSec: Long)

    /**
     * 解析 `ps` 的 etime 列。格式为 `[[dd-]hh:]mm:ss`，例如 `05:12`、`1:05:12`、`2-03:04:05`。
     * 解析不出来返回 null。
     */
    fun parseElapsed(etime: String): Long? {
        val t = etime.trim()
        if (t.isEmpty()) return null
        val dash = t.indexOf('-')
        val days = if (dash > 0) t.substring(0, dash).toLongOrNull() ?: return null else 0L
        val rest = if (dash > 0) t.substring(dash + 1) else t
        val parts = rest.split(':').map { it.toLongOrNull() ?: return null }
        val (h, m, s) = when (parts.size) {
            3 -> Triple(parts[0], parts[1], parts[2])
            2 -> Triple(0L, parts[0], parts[1])
            else -> return null
        }
        return days * 86_400 + h * 3_600 + m * 60 + s
    }

    /** 解析 `ps -eo pid=,etime=,args=` 的输出；空行与解析不出 pid 的行直接跳过。 */
    fun parseProcTable(text: String): List<Proc> =
        text.lineSequence().mapNotNull { line ->
            val t = line.trim()
            val pidEnd = t.indexOfFirst { it.isWhitespace() }
            if (pidEnd <= 0) return@mapNotNull null
            val pid = t.substring(0, pidEnd).toLongOrNull() ?: return@mapNotNull null
            val afterPid = t.substring(pidEnd).trimStart()
            val etimeEnd = afterPid.indexOfFirst { it.isWhitespace() }
            // etime 列只在真的解析得出来时才当它存在（裸 ps 的第一列就是命令本身）。
            val elapsed = if (etimeEnd > 0) parseElapsed(afterPid.substring(0, etimeEnd)) else null
            val argv = if (elapsed != null) afterPid.substring(etimeEnd).trim() else afterPid
            Proc(pid, elapsed ?: 0L, argv.split(WS).filter { it.isNotEmpty() })
        }.toList()

    /** 取选项值：`--name=v` 与 `--name v` 两种写法都认；裸 `--name` 后跟别的选项时视为没值。 */
    fun value(proc: Proc, name: String): String? {
        val key = "--$name"
        proc.args.forEachIndexed { i, a ->
            if (a == key) return proc.args.getOrNull(i + 1)?.takeIf { !it.startsWith("--") }
            if (a.startsWith("$key=")) return a.substring(key.length + 1).takeIf { it.isNotEmpty() }
        }
        return null
    }

    /** 取单横线选项值（设备侧工具的写法）：`-T 96456` 与 `-T=96456` 都认。 */
    fun shortValue(proc: Proc, flag: String): String? {
        proc.args.forEachIndexed { i, a ->
            if (a == flag) return proc.args.getOrNull(i + 1)?.takeIf { !it.startsWith("-") }
            if (a.startsWith("$flag=")) return a.substring(flag.length + 1).takeIf { it.isNotEmpty() }
        }
        return null
    }

    /**
     * 设备侧驱动：argv 里出现 [DEVICE_DRIVERS] 的可执行名时，按它的时长选项算出剩余秒数。
     * `kingkong` 用 `-b <bundle>` 指定目标包名，与宿主侧 `--bundle` 语义一致。
     * 不是设备侧驱动、包名不匹配、时长缺失或已跑完都返回 null。
     */
    fun deviceRemainingSec(proc: Proc, bundle: String): Long? {
        // 只认 argv[0] 就是驱动本体的行。设备侧常被 `sh -c "... kingkong exec ..."` 包一层，
        // 那一行的 argv[0] 是 sh、etime 也代表 sh——让它参与只会把 pid 报错。
        val exe = proc.args.firstOrNull()?.substringAfterLast('/') ?: return null
        val flag = DEVICE_DRIVERS[exe] ?: return null
        if (shortValue(proc, "-b") != bundle) return null
        val total = shortValue(proc, flag)?.toLongOrNull() ?: return null
        val left = total - proc.elapsedSec
        return left.takeIf { it > 0 }
    }

    /**
     * 该进程跑的是哪个驱动能力。argv 形如 `/path/ohd soak --bundle x --duration 1h`：
     * 跳过带值的选项后，第一个命中 [drivers] 的位置参数就是能力名。
     * 不假设可执行文件一定是 argv[0]（`env` 之类的包装会让它后移）。
     */
    fun driverOf(proc: Proc, drivers: List<String> = DRIVERS): String? {
        var i = 0
        while (i < proc.args.size) {
            val a = proc.args[i]
            if (a.startsWith("--")) {
                // `--k=v` 自带值；光 `--k` 后面那个 token 是它的值，不能被当成能力名。
                i += if (a.contains('=')) 1 else 2
                continue
            }
            if (a in drivers) return a
            i++
        }
        return null
    }

    /**
     * 定下时长。
     *
     * [procs] 传 null 表示读不到宿主进程表（Windows、ps 被沙箱挡、超时），
     * 此时只有显式值可用，其余走兜底并在 [Plan.source] 里写清原因。
     * [device] 是设备侧进程表（DevEco Testing 这类用 `hdc shell` 起的驱动），同样可为 null。
     */
    fun resolve(
        explicit: String?,
        bundle: String?,
        procs: List<Proc>?,
        device: List<Proc>? = null,
        fallback: String = FALLBACK,
    ): Plan {
        explicit?.trim()?.takeIf { it.isNotEmpty() }?.let {
            return Plan(parseDurationMs(it), "显式 --duration")
        }
        val want = bundle?.trim()?.takeIf { it.isNotEmpty() }
        // 宿主侧与设备侧的候选一起比：两边都可能在驱动同一个 bundle。
        val hostHit = if (want != null && procs != null) {
            // 同 bundle 上可能同时挂着多个驱动（比如 soak + record），取**剩余最长**的那个：
            // 观测窗口宁可比驱动长，也不要驱动还在跑、这边先收尾。
            procs.mapNotNull { p ->
                val name = driverOf(p) ?: return@mapNotNull null
                if (value(p, "bundle") != want) return@mapNotNull null
                val d = value(p, "duration")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val total = parseDurationMs(d)
                val left = total - p.elapsedSec * 1_000
                // 已经跑完（或剩余不到一秒）的命令不算数：它不会再驱动界面多久了。
                if (left <= 0) return@mapNotNull null
                Candidate(left, "$name 命令 pid ${p.pid} 的 $d", p.elapsedSec)
            }.maxByOrNull { it.leftMs }
        } else {
            null
        }
        val deviceHit = if (want != null && device != null) {
            device.mapNotNull { p ->
                val left = deviceRemainingSec(p, want) ?: return@mapNotNull null
                val exe = p.args.first().substringAfterLast('/')
                val flag = DEVICE_DRIVERS.getValue(exe)
                val total = shortValue(p, flag)
                Candidate(left * 1_000, "设备侧 $exe $flag 命令 pid ${p.pid} 的 ${total}s", p.elapsedSec)
            }.maxByOrNull { it.leftMs }
        } else {
            null
        }
        val best = listOfNotNull(hostHit, deviceHit).maxByOrNull { it.leftMs }
        if (best != null) {
            val why = if (best.elapsedSec > 0) {
                "跟随 ${best.label}，已跑 ${best.elapsedSec}s，剩余 ${(best.leftMs + 999) / 1_000}s"
            } else {
                "跟随 ${best.label}"
            }
            return Plan(best.leftMs, why)
        }
        val why = when {
            want == null -> "没给 --bundle"
            procs == null && device == null -> "读不到进程表"
            else -> "没有仍在跑的同 bundle 自动化命令"
        }
        return Plan(parseDurationMs(fallback), "默认 $fallback（$why）")
    }

    /**
     * 宿主进程表快照。取不到返回 null——这只是个锦上添花的探测，
     * 任何失败都不该让 monitor 起不来。
     */
    fun hostProcesses(): List<Proc>? {
        if (Env.isWindows) return null
        val out = runCatching {
            // 与 ohd.platform 的 listDescendantPids 一致：直连 /bin/ps，不猜 PATH。
            // etime 是已运行时长，扣它才不会拿总时长从零再等一遍。
            runProcess(
                ProcSpec(command = listOf("/bin/ps", "-eo", "pid=,etime=,args="), timeoutMillis = 2_000),
            )
        }.getOrNull() ?: return null
        if (!out.ok) return null
        return parseProcTable(out.stdout)
    }

    /**
     * 设备进程表快照。DevEco Testing 这类工具用 `hdc shell` 起在设备上，
     * 宿主进程表里查不到，只能问设备。同样：取不到就返回 null，不阻塞 monitor。
     *
     * OHOS 的 `ps -A -o pid,etime,args` 列序与宿主一致（已核实输出为 `PID ELAPSED ARGS`），
     * 所以复用同一套解析。
     */
    fun deviceProcesses(shell: (String) -> Hdc.Result): List<Proc>? {
        val out = runCatching { shell("ps -A -o pid,etime,args") }.getOrNull() ?: return null
        if (!out.ok) return null
        return parseProcTable(out.stdout)
    }
}
