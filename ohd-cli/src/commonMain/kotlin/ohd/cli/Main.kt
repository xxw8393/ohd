package ohd.cli

import ohd.core.Capability
import ohd.core.Check
import ohd.core.Self
import ohd.core.Devices
import ohd.core.DeviceKind
import ohd.core.Env
import ohd.core.parseDurationMs
import ohd.core.Hdcs
import ohd.core.ExitCode
import ohd.core.OhdError
import ohd.core.Options
import ohd.core.Out
import ohd.core.RunContext
import ohd.core.Suggest
import ohd.core.caps.AnalyzeCap
import ohd.core.caps.TriageCap
import ohd.core.caps.BundleCap
import ohd.core.caps.ConfigCap
import ohd.core.caps.CpuCap
import ohd.core.caps.DevicesCap
import ohd.core.caps.DmabufCap
import ohd.core.caps.GpuCtxCap
import ohd.core.caps.ReportCap
import ohd.core.caps.ReproCap
import ohd.core.caps.MonkeyCap
import ohd.core.caps.MonitorCap
import ohd.core.caps.PathCap
import ohd.core.caps.SummaryCap
import ohd.core.caps.AbCap
import ohd.core.caps.InstallCap
import ohd.core.caps.SalvageCap
import ohd.core.caps.SoakCap
import ohd.core.caps.SetupCap
import ohd.core.caps.CrashCap
import ohd.core.caps.DiffCap
import ohd.core.caps.DoctorCap
import ohd.core.caps.EnvDumpCap
import ohd.core.caps.ExtCap
import ohd.core.caps.InputCap
import ohd.core.caps.LogCap
import ohd.core.caps.MemCap
import ohd.core.caps.ReplayCap
import ohd.core.caps.RecordCap
import ohd.core.caps.SelftestCap
import ohd.core.caps.ShotCap
import ohd.core.caps.SymCap
import ohd.core.caps.BackCap
import ohd.core.caps.GoCap
import ohd.core.caps.MapCap
import ohd.core.caps.TapCap
import ohd.core.caps.TreeCap
import ohd.core.caps.WaitCap
import ohd.core.caps.VideoCap
import ohd.core.caps.WatchCap
import ohd.core.OhdConfig
import ohd.core.ext.ExtArtifacts
import ohd.core.ext.Extension
import ohd.core.ext.Extensions
import ohd.platform.OhdPath
import ohd.platform.fs
import kotlin.system.exitProcess
import ohd.platform.Stdio
import ohd.platform.fmt
import ohd.platform.spawnStreaming
import ohd.platform.onExitCleanup
import ohd.platform.isProcessAlive
import ohd.platform.killProcess
import ohd.platform.Mutex

private const val VERSION = ohd.core.TOOL_VERSION

/** 布尔开关：这些名字永不吞下一个 token，避免 `--json doctor` 把 doctor 当成值。 */
private val BOOL_FLAGS = setOf(
    "json", "ascii", "no-color", "no-archive", "dry-run", "yes",
    "debug", "help", "version", "require-device", "quiet",
    "redact", "report", "zip", "latest-only", "all", "ext-raw",
    "tcp-only", "process", "unset", "no-compress", "no-system",
    // go 的地图捷径默认开启，故需同时认否定式；两者都必须在这里，
    // 否则 `--map-first --grep x` 会把 `--grep` 当成它的值吞掉。
    "map-first", "no-map-first",
    // 能力级布尔开关也必须登记：否则 `--clickable 设置` 会把「设置」当成 clickable 的值，
    // 结果过滤条件丢失、界面还照常输出。新增布尔开关时同步加到这里。
    "absent", "allow-mismatch", "any", "boxes", "clear", "clickable", "cpufreq", "details",
    "double", "enabled", "force", "fresh", "full", "keep-a11y", "keep-data", "keep-going",
    "hilog", "latest", "list", "long", "no-auto-so", "no-dma", "no-hilog", "no-home-settle",
    "no-keep-a11y", "no-push", "no-sampler", "no-stay-in-app", "no-worldmap",
    "platform-audit", "record", "reverify", "rich", "scroll-find", "show-dmabuf",
)

/**
 * 布尔选项后面可以跟这些字面量：`--json yes` / `--clickable=true` 都按布尔处理。
 *
 * 刻意不含 `1`/`0`：`ohd tap --double 1 2` 里的 1、2 是坐标，
 * 不能因为长得像布尔值就被开关吞掉。
 */
private val BOOLEAN_LITERALS = setOf("true", "false", "yes", "no", "on", "off")

/** 需要值的全局选项：漏写值时必须报错，不能退化成「看起来生效了的开关」。 */
private val GLOBAL_OPTIONS = setOf(
    "json", "hdc", "llvm", "color", "no-color", "ascii", "session-root", "archive", "no-archive",
    "device", "debug", "help", "h", "log-compress", "platform", "adb", "all", "ext-timeout", "ext-mem", "ext-max-lines",
)

/**
 * 所有「必须带值」的选项名（全局 + 各能力）。
 *
 * 解析器无法仅凭 token 判断 `--grep` 是漏了值还是本来就该当开关，
 * 所以这里维护一份取值选项清单：出现在 [Parsed.flags] 里就说明漏了值。
 * 与 [BOOL_FLAGS] 及能力里的布尔开关名**互不重叠**（新增选项时保持这条约定）。
 */
private val VALUED_OPTIONS = setOf(
    // 全局
    "hdc", "llvm", "adb", "platform", "session-root", "log-compress", "color",
    "ext-timeout", "ext-mem", "ext-max-lines", "device",
    // 目标与设备
    "bundle", "pid", "ability", "abi", "a", "b",
    // 时长与节奏
    "duration", "fps", "interval", "step-interval", "count", "check-every", "sample-every",
    "stagnate", "layout-ttl", "layout-drift-pct", "batch", "max-steps", "seed",
    "until-stable", "stable-eps", "metrics", "rounds", "sleep-ms", "event-mask", "weights",
    // 观测范围
    "top", "limit", "since", "tail", "depth", "grep", "type", "id", "display",
    // 截图与对比
    "grid", "cross", "baseline", "current", "threshold", "tile", "allow-ratio", "max-changed",
    // 日志
    "tag", "exclude", "max-size", "file",
    // 动作
    "script", "step-delay", "wait-timeout", "open", "a11y-ping-every", "home-settle", "home-text",
    "avoid-text", "scene", "swipe-dir", "max-swipes", "expect", "settle", "timeout", "index",
    "max-restarts", "drive", "role", "track", "binary", "remote-dir", "back-expect",
    // 崩溃与符号化
    "crash", "hap-dir", "so-dir", "hap", "kind", "steps", "name", "out", "session", "soak", "map", "coords",
    "algo", "to", "max-pages", "min-kb", "max",
)

fun main(args: Array<String>) {
    val code = try {
        dispatch(args.toList())
    } catch (e: OhdError) {
        Stdio.errLine("x ${e.message}")
        e.hint?.let { Stdio.errLine("  -> $it") }
        // 用法错误只回一句「需要 --a」等于让用户去猜；直接把这个能力的用法和最小示例摆出来
        if (e.code == ExitCode.USAGE) printUsageHint(args, e.hint)
        e.code
    } catch (e: Exception) {
        Stdio.errLine("x 未预期异常：${e::class.simpleName}: ${e.message}")
        if (args.contains("--debug")) e.printStackTrace()
        else Stdio.errLine("  -> 加 --debug 看栈")
        ExitCode.ASSERT_FAILED
    } finally {
        // 世界地图改为内存即时更新 + 出口统一落盘：这里不刷就会丢本步学到的内容
        runCatching { ohd.core.actions.WorldMap.flushAll() }
    }
    exitProcess(code)
}

/** `ohd help [capability]`：和 `ohd <capability> --help` 等价。 */
private fun helpCommand(target: String?): Int {
    if (target == null || target == "help") {
        printGlobalHelp()
        return ExitCode.OK
    }
    caps()[target]?.let {
        println(UsageDocs.render(it))
        return ExitCode.OK
    }
    val cwd = OhdPath.of("").toAbsolutePath()
    Extensions.discover(cwd)[target]?.let {
        printExtensionHelp(it)
        return ExitCode.OK
    }
    Stdio.errLine("x 未知能力：$target")
    Suggest.forCapability(target, caps().keys)?.let { Stdio.errLine("  -> 你是不是想用 ohd $it？") }
    Stdio.errLine("  看全部能力：ohd --help")
    return ExitCode.USAGE
}

/** 把单个位置参数一眼能确定的语义翻成对应选项，避免「静默忽略」。 */
private val LANDMARK_CAPS = setOf("go", "wait", "back", "tap", "tree")

/**
 * 只把裸数字当时长的能力：它们没有「数字型位置参数」的语义
 * （`ohd monkey 600` 只可能指 600 秒）。
 */
private val BARE_DURATION_CAPS = setOf("monkey", "soak", "monitor", "watch", "video", "record")

internal fun applyPositionalShortcuts(cap: Capability, parsed: Parsed) {
    // `ohd diff a.png b.png` / `ohd ab a.hap b.hap`：两个位置参数的语义唯一，直接翻成对应选项
    if (parsed.positionals.size == 2 && "a" !in parsed.values && "b" !in parsed.values) {
        val (x, y) = parsed.positionals
        when {
            cap.name == "diff" && looksLikeImage(x) && looksLikeImage(y) &&
                "baseline" !in parsed.values && "current" !in parsed.values -> {
                parsed.values["baseline"] = x
                parsed.values["current"] = y
                parsed.positionals.clear()
                if (!parsed.flags.contains("json")) Stdio.errLine("· 两个位置参数按 --baseline / --current 处理")
                return
            }
            cap.name == "ab" && looksLikeHap(x) && looksLikeHap(y) -> {
                parsed.values["a"] = x
                parsed.values["b"] = y
                parsed.positionals.clear()
                if (!parsed.flags.contains("json")) Stdio.errLine("· 两个位置参数按 --a / --b 处理")
                return
            }
        }
    }
    // `ohd map go 设置` / `ohd map path 设置`：第二个位置参数就是目标页。
    if (cap.name == "map" && parsed.positionals.size == 2 && "to" !in parsed.values) {
        val sub = parsed.positionals[0].lowercase()
        if (sub == "path" || sub == "go") {
            val target = parsed.positionals[1]
            parsed.values["to"] = target
            parsed.positionals.removeAt(1)
            if (!parsed.flags.contains("json")) Stdio.errLine("· 位置参数「$target」按 --to 处理")
            return
        }
    }
    val one = parsed.positionals.singleOrNull() ?: return
    fun take(option: String) {
        if (parsed.values.containsKey(option)) return
        parsed.values[option] = one
        parsed.positionals.clear()
        // JSON 消费方只看 stdout；这条说明放 stderr，不影响解析
        if (!parsed.flags.contains("json")) Stdio.errLine("· 位置参数「$one」按 --$option 处理")
    }
    when {
        // back 的验标参数叫 --expect，不叫 --grep
        cap.name == "back" && "expect" in cap.accepts &&
            one.toIntOrNull() == null && !looksLikePackageName(one) -> take("expect")
        cap.name in LANDMARK_CAPS && "grep" in cap.accepts &&
            one.toIntOrNull() == null && !looksLikePackageName(one) -> take("grep")
        // `ohd monkey 10m` / `ohd video 30s`：带单位的时长语义唯一。
        "duration" in cap.accepts && DURATION_ARG.matches(one) -> take("duration")
        // 这些能力没有数字型位置参数，裸数字只可能是秒数（`ohd monkey 600`）。
        cap.name in BARE_DURATION_CAPS && (one.toLongOrNull() ?: 0) > 0 -> take("duration")
        cap.name == "bundle" && "session" in cap.accepts &&
            (looksLikePath(one) || fs.isDirectory(OhdPath.of(one))) -> take("session")
        looksLikePackageName(one) && "bundle" in cap.accepts -> take("bundle")
        // 只有截图能力的「一张图」明确是输出路径；diff 的 --out 是热力图，别抢它的位置参数
        cap.name == "shot" && looksLikeImage(one) && "out" in cap.accepts -> take("out")
        cap.name == "video" && looksLikeVideoFile(one) && "out" in cap.accepts -> take("out")
    }
}

/** 单横长选项（`-grep`）的统一报错：给出正确写法和最接近的选项名。 */
private fun reportMalformedOption(bad: String) {
    Stdio.errLine("x 选项写法不对：$bad")
    val allOptions = caps().values.flatMap { it.accepts } + GLOBAL_OPTIONS
    Suggest.forOption(bad.substring(1), allOptions)?.let {
        Stdio.errLine("  -> 你是不是想用 --$it？")
    }
    Stdio.errLine("  长选项要写两个短横：--${bad.substring(1)}")
}

/** 多余位置参数时给一句「该用哪个选项」，比只列用法更快回到正轨。 */
private fun positionalHint(cap: Capability): String? = when {
    cap.name == "tap" -> "坐标只要两个：ohd tap <x> <y>；按地标点击用 ohd go --grep <地标>"
    cap.name == "diff" -> "两张图用 --baseline <a> --current <b>"
    cap.name == "ab" -> "两个包用 --a <旧.hap> --b <新.hap>"
    cap.name == "video" -> "输出文件用 --out <x.mp4|gif|webp>；时长用 --duration"
    cap.name == "monkey" ->
        "时长用 --duration <600|10m>；事件间隔用 --step-interval <800ms>；文本过滤用 --grep <RE>"
    // 带 --duration 的能力里，裸数字/时长最可能是时长，不是 grep
    "duration" in cap.accepts -> "时长用 --duration <600|10m|2h>；采样间隔用 --interval"
    "grep" in cap.accepts -> "要按文本/地标过滤？用 --grep <文本>"
    "expect" in cap.accepts -> "返回后要验的地标用 --expect <地标>"
    "bundle" in cap.accepts -> "给包名请用 --bundle <包名>"
    "session" in cap.accepts -> "指定会话目录请用 --session <dir>"
    "to" in cap.accepts -> "目标页/地标用 --to <名称>（例：ohd map go --to \"GPU Texture\"）"
    "crash" in cap.accepts -> "指定故障文件请用 --crash <file>"
    "out" in cap.accepts -> "指定输出路径请用 --out <path>"
    else -> null
}

/** 带单位的时长（`10m` / `500ms` / `2h`），用于把裸位置参数认成 --duration。 */
private val DURATION_ARG = Regex("""^\d+(?:\.\d+)?(?:ms|s|m|min|h|hr|d|w)$""")

private fun looksLikePackageName(s: String): Boolean =
    s.matches(Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$"""))

private fun looksLikeImage(s: String): Boolean {
    val lower = s.lowercase()
    return lower.endsWith(".png") || lower.endsWith(".jpg") ||
        lower.endsWith(".jpeg") || lower.endsWith(".webp")
}

private fun looksLikeVideoFile(s: String): Boolean {
    val lower = s.lowercase()
    return lower.endsWith(".mp4") || lower.endsWith(".gif") ||
        lower.endsWith(".webp") || lower.endsWith(".mkv") || lower.endsWith(".mov")
}

private fun looksLikeHap(s: String): Boolean {
    val lower = s.lowercase()
    return lower.endsWith(".hap") || lower.endsWith(".app") || lower.endsWith(".apk") || lower.endsWith(".ipa")
}

private fun looksLikePath(s: String): Boolean = s.contains('/') || s.contains('\\')

/** 用法错误后的兜底说明：hint 已经写了用法/示例就不再重复，只补「完整帮助」入口。 */
private fun printUsageHint(args: Array<String>, hint: String?) {
    val cap = parse(args.toList()).capability?.let { caps()[it] } ?: return
    val selfDocumented = hint != null && (hint.contains("用法") || hint.contains("示例"))
    if (!selfDocumented) {
        Stdio.errLine("")
        Stdio.errLine("用法")
        UsageDocs.usageLines(cap).forEach { Stdio.errLine("  $it") }
        val sample = UsageDocs.sampleOf(cap).take(2)
        if (sample.isNotEmpty()) {
            Stdio.errLine("示例")
            for ((cmd, why) in sample) {
                Stdio.errLine("  $cmd" + if (why.isNotBlank()) "    # $why" else "")
            }
        }
    }
    Stdio.errLine("完整说明：ohd ${cap.name} --help")
}

private fun caps(): Map<String, Capability> = linkedMapOf(
    "doctor" to DoctorCap(),
    "selftest" to SelftestCap(listOf(::cdsCheck, ::imageEngineCheck)),
    "setup" to SetupCap(),
    "env" to EnvDumpCap(),
    "env-dump" to EnvDumpCap(),
    "tree" to TreeCap(),
    "shot" to ShotCap(),
    "video" to VideoCap(),
    "mem" to MemCap(),
    "cpu" to CpuCap(),
    "log" to LogCap(),
    "watch" to WatchCap(),
    "diff" to DiffCap(),
    "tap" to TapCap(),
    "go" to GoCap(),
    "wait" to WaitCap(),
    "back" to BackCap(),
    "loop" to ohd.core.caps.LoopCap(),
    "map" to MapCap(),
    "input" to InputCap(),
    "replay" to ReplayCap(),
    "record" to RecordCap(),
    "crash" to CrashCap(),
    "sym" to SymCap(),
    "bundle" to BundleCap(),
    "analyze" to AnalyzeCap(),
    "triage" to TriageCap(),
    "path" to PathCap(),
    "dmabuf" to DmabufCap(),
    "gpuctx" to GpuCtxCap(),
    "report" to ReportCap(),
    "repro" to ReproCap(),
    "soak" to SoakCap(),
    "monkey" to MonkeyCap(),
    "monitor" to MonitorCap(),
    "summary" to SummaryCap(),
    "salvage" to SalvageCap(),
    "install" to InstallCap(),
    "ab" to AbCap(),
    "config" to ConfigCap(),
    "devices" to DevicesCap(),
    "ext" to ExtCap(),
)

private fun dispatch(argv: List<String>): Int {
    val parsed = parse(argv)

    // `-v` / `-V` 是盲用最常见的版本写法，和 `--version` 等价
    if (parsed.flags.contains("version") || parsed.flags.contains("v") || parsed.flags.contains("V") ||
        parsed.capability == "version"
    ) {
        println("ohd $VERSION")
        return ExitCode.OK
    }

    val capName = parsed.capability
    if (capName == null) {
        // 没有能力名时也要拦住 `ohd --device` / `ohd -grep`：以前会直接打帮助并 exit 0，
        // 用户以为参数生效了。
        val bad = parsed.malformed.firstOrNull()
        if (bad != null) {
            reportMalformedOption(bad)
            return ExitCode.USAGE
        }
        val missing = parsed.flags.filter { it in VALUED_OPTIONS && it in GLOBAL_OPTIONS }
        if (missing.isNotEmpty()) {
            Stdio.errLine("x 选项 --${missing.first()} 缺少值")
            Stdio.errLine("  例：--${missing.first()} <值>")
            Stdio.errLine("  看全部能力：ohd --help")
            return ExitCode.USAGE
        }
        printGlobalHelp()
        return ExitCode.OK
    }

    // `ohd help [cap]` 与 `ohd <cap> help` 是最常见的手滑写法：
    // 前者以前被当成未知能力，后者会把 help 当位置参数静默跑一遍真实命令。
    // 必须在设备分发之前处理，否则配了多台设备会把帮助打印 N 遍。
    val earlyCap = caps()[capName]
    if (capName == "help") return helpCommand(parsed.positionals.firstOrNull())
    // ext 虽是透传能力，`ohd ext help` 仍应给 ext 自己的帮助，而不是「未知子命令 help」。
    if (earlyCap != null && (capName == "ext" || !earlyCap.passthrough) &&
        parsed.positionals.firstOrNull() == "help"
    ) {
        println(UsageDocs.render(earlyCap))
        return ExitCode.OK
    }

    // 多设备并行：每台设备一个独立子进程，互不影响。
    // `devices` 自带 --all 语义（一次处理全部设备），不能被分发成「每台各跑一遍」。
    if (parsed.flags.contains("all") && capName !in SELF_ALL_CAPS) {
        return runOnAllDevices(argv, parsed, capName)
    }
    // 配置里的默认设备集合（OHD_DEVICES）：--all / --device 都没给时生效；多台就并行跑这几台。
    // 不碰设备的能力（config/summary/analyze...）不参与分发，否则配了两台就会把输出打两遍。
    if (parsed.values["device"] == null && capName !in DEVICE_FREE_CAPS) {
        val configured = configuredDevices()
        if (configured.size > 1) return runOnAllDevices(argv, parsed, capName, configured)
    }

    val cap = earlyCap
    if (cap == null) {
        // 内置能力优先；没命中再看扩展目录里有没有同名脚本
        val cwd = OhdPath.of("").toAbsolutePath()
        val ext = Extensions.discover(cwd)[capName]
        if (ext == null) {
            // `ohd -grep 设置`：单横选项会先把后面的词顶成「能力名」，这里要优先报写法错误。
            val bad = parsed.malformed.firstOrNull()
            if (bad != null) {
                reportMalformedOption(bad)
                return ExitCode.USAGE
            }
            Stdio.errLine("x 未知能力：$capName")
            Suggest.forCapability(capName, caps().keys)?.let {
                Stdio.errLine("  -> 你是不是想用 ohd $it？")
            }
            Stdio.errLine("  看全部能力：ohd --help")
            return ExitCode.USAGE
        }
        if (parsed.flags.contains("help") || parsed.flags.contains("h")) {
            printExtensionHelp(ext)
            return ExitCode.OK
        }
        // 业务参数原样透传（脚本的选项空间 ohd 不认识，不替它校验）；
        // 但 ohd 自己的全局选项要剥掉——它们已通过 OHD_* 环境变量交付，
        // 透传只会让脚本收到自己没定义的 --device/--json 而报错
        val extEnv = Env(explicitHdc = parsed.values["hdc"], explicitLlvm = parsed.values["llvm"], explicitAdb = parsed.values["adb"], sysenv = OhdConfig.sysenv())
        val sessionRoot = parsed.values["session-root"]?.let { OhdPath.of(it) }
        val baseEnv = Extensions.envOf(
            hdc = extEnv.hdc.argv0().takeIf { it.isNotBlank() },
            llvm = extEnv.llvmAddr2line.argv0().takeIf { it.isNotBlank() },
            device = parsed.values["device"],
            sessionRoot = sessionRoot,
            json = parsed.flags.contains("json"),
            ascii = parsed.flags.contains("ascii"),
        )
        return ExtArtifacts.runInSession(
            ext = ext,
            env = baseEnv,
            archive = !parsed.flags.contains("no-archive"),
            sessionRoot = sessionRoot,
            device = parsed.values["device"],
        ) { env ->
            Extensions.exec(
                ext = ext,
                args = stripOhdOptions(argv.drop(parsed.capabilityIndex + 1)),
                env = env,
                timeoutMs = extTimeoutOf(parsed),
                memLimitMb = extMemOf(parsed),
                maxLines = parsed.values["ext-max-lines"]?.toIntOrNull()
                    ?: Extensions.DEFAULT_MAX_LINES,
                raw = parsed.flags.contains("ext-raw"),
            )
        }
    }
    if (parsed.flags.contains("help") || parsed.flags.contains("h")) {
        println(UsageDocs.render(cap))
        return ExitCode.OK
    }

    // 单横长选项（-grep）会被解析成同名开关，后面的值被静默丢掉；直接拦住并教正确写法。
    if (parsed.malformed.isNotEmpty() && !cap.passthrough) {
        reportMalformedOption(parsed.malformed.first())
        return ExitCode.USAGE
    }

    // 常见手滑：把值直接当位置参数（ohd mem com.x / ohd tree 设置 / ohd shot a.png）。
    // 只在一眼能确定语义时才自动改写，并明确告知，避免「悄悄用了另一个参数」。
    applyPositionalShortcuts(cap, parsed)

    // 拼错的参数必须报错：静默忽略会让人以为参数生效了
    val unknown = if (cap.passthrough) emptySet() else (parsed.values.keys + parsed.flags) - GLOBAL_OPTIONS - cap.accepts
    if (unknown.isNotEmpty()) {
        val listed = unknown.sorted().joinToString(" ") { "--$it" }
        val supported = if (cap.accepts.isEmpty()) "（该能力不接收选项）"
        else cap.accepts.sorted().joinToString(" ") { "--$it" }
        Stdio.errLine("x 未知参数：$listed")
        Suggest.forOption(unknown.sorted().first(), cap.accepts + GLOBAL_OPTIONS)?.let {
            Stdio.errLine("  -> 你是不是想用 --$it？")
        }
        Stdio.errLine("  该能力支持：$supported")
        Stdio.errLine("  用法：${cap.usage}")
        return ExitCode.USAGE
    }

    // `--grep` 写在行尾会被解析成开关：能力照样跑，过滤条件却丢了。必须报错。
    if (!cap.passthrough) {
        val missing = parsed.flags.filter { it in VALUED_OPTIONS && (it in cap.accepts || it in GLOBAL_OPTIONS) }
        if (missing.isNotEmpty()) {
            val name = missing.first()
            Stdio.errLine("x 选项 --$name 缺少值")
            Stdio.errLine("  例：--$name <值>")
            Stdio.errLine("  用法：${cap.usage}")
            return ExitCode.USAGE
        }
    }

    // 多余位置参数：以前被静默忽略（ohd bundle <目录> / ohd tap x y z 都「看起来成功」）。
    if (!cap.passthrough && parsed.positionals.size > cap.maxPositionals) {
        val extra = parsed.positionals.drop(cap.maxPositionals)
        Stdio.errLine("x 多余的位置参数：${extra.joinToString(" ")}")
        positionalHint(cap)?.let { Stdio.errLine("  -> $it") }
        Stdio.errLine("  用法：${cap.usage}")
        return ExitCode.USAGE
    }

    val color = when (parsed.values["color"] ?: "auto") {
        "always" -> true
        "never" -> false
        else -> ohd.platform.Env.getRaw("NO_COLOR") == null && Stdio.isInteractive()
    }
    val out = Out(
        jsonMode = parsed.flags.contains("json"),
        color = color && !parsed.flags.contains("no-color"),
        ascii = parsed.flags.contains("ascii"),
    )
    // 重复选项：Map 语义只保留最后一个值。静默丢值比报错危险（--session a --session b 就只剩 b）。
    if (parsed.duplicated.isNotEmpty()) {
        val names = parsed.duplicated.joinToString("、") { "--$it" }
        Stdio.errLine("! 选项重复出现：$names（只采用最后一个值）")
        if ("session" in parsed.duplicated) {
            Stdio.errLine("  需要多个会话请用逗号：--session a,b,c")
        }
    }
    val env = Env(explicitHdc = parsed.values["hdc"], explicitLlvm = parsed.values["llvm"], explicitAdb = parsed.values["adb"], sysenv = OhdConfig.sysenv())
    val cwd = OhdPath.of("").toAbsolutePath()
    val sessionRoot = parsed.values["session-root"]?.let { OhdPath.of(it) }

    val ctx = RunContext(
        env = env,
        out = out,
        options = Options(effectiveValues(parsed), parsed.flags.toSet(), parsed.positionals.toList()),
        cwd = cwd,
        sessionRoot = sessionRoot,
        archive = !parsed.flags.contains("no-archive"),
        rawArgs = argv.drop(parsed.capabilityIndex + 1),
        capability = capName,
        builtinNames = caps().keys,
    )
    try {
        return cap.run(ctx)
    } finally {
        // 统一落 manifest：任何能力只要创建了会话，就必须留下产物元数据（bundle 靠它归类）；
        // 能力中途抛异常也要落，否则已抓到的产物只剩开工占位
        if (ctx.sessions.isNotEmpty()) {
            val dev = Hdcs.deviceInfoOrNull(ctx)
            ctx.sessions.forEach { s ->
                runCatching { s.writeManifest(dev, s.verdict?.let { mapOf("verdict" to it) } ?: emptyMap()) }
            }
        }
    }
}

internal class Parsed(
    var capability: String? = null,
    /** 能力名在 argv 中的下标：扩展要原样透传后面的参数，得知道从哪切。 */
    var capabilityIndex: Int = -1,
    val values: MutableMap<String, String> = linkedMapOf(),
    val flags: MutableSet<String> = linkedSetOf(),
    val positionals: MutableList<String> = mutableListOf(),
    /** 重复出现的选项名：Map 语义只会留最后一个，静默丢值比报错更危险。 */
    val duplicated: MutableSet<String> = linkedSetOf(),
    /** 写成 `-grep` 这类单横长选项：旧实现会把它当成 `--grep` 开关，静默吞掉后面的值。 */
    val malformed: MutableList<String> = mutableListOf(),
)

internal fun parse(argv: List<String>): Parsed {
    val p = Parsed()
    var i = 0
    var endOfOptions = false
    while (i < argv.size) {
        val a = argv[i]
        when {
            endOfOptions -> p.positionals += a
            a == "--" -> endOfOptions = true
            a.startsWith("--") -> {
                val body = a.substring(2)
                val eq = body.indexOf('=')
                when {
                    eq > 0 -> {
                        val k = body.substring(0, eq)
                        if (k in p.values) p.duplicated += k
                        p.values[k] = body.substring(eq + 1)
                    }
                    body in BOOL_FLAGS -> {
                        val next = argv.getOrNull(i + 1)
                        if (next != null && next.lowercase() in BOOLEAN_LITERALS) {
                            p.values[body] = next
                            i++
                        } else {
                            p.flags += body
                        }
                    }
                    i + 1 < argv.size && !argv[i + 1].startsWith("-") -> {
                        if (body in p.values) p.duplicated += body
                        p.values[body] = argv[i + 1]
                        i++
                    }
                    else -> p.flags += body
                }
            }
            a.length > 1 && a.startsWith("-") -> {
                val body = a.substring(1)
                // 单横多字符（-grep / -json）不是合法短选项：不报错会被当成同名开关，
                // 后面的值沦为位置参数而被静默忽略。数字（-1）保留旧行为。
                if (body.length > 1 && body.toIntOrNull() == null) p.malformed += a
                else p.flags += body
            }
            else -> if (p.capability == null) {
                p.capability = a
                p.capabilityIndex = i
            } else {
                p.positionals += a
            }
        }
        i++
    }
    // `--json=true` / `--no-archive=1` 这类布尔选项写法：归一到 flags。
    // 否则值会躺在 values 里、jsonMode 仍为 false，看起来「加了 --json 却没输出 JSON」。
    for (k in p.values.keys.toList()) {
        if (k !in BOOL_FLAGS) continue
        when (p.values[k]?.trim()?.lowercase()) {
            // `--json=` 这种空值按开启处理：写了 = 通常是手滑，不该静默变成关闭
            "", "true", "1", "yes", "on" -> {
                p.flags += k
                p.values.remove(k)
            }
            "false", "0", "no", "off" -> p.values.remove(k)
        }
    }
    return p
}

/**
 * 平台自检项：AppCDS 归档校验。
 *
 * CDS 是 JVM 专有的启动加速（把类元数据预索引成 `ohd.jsa`），原生可执行没有这个概念。
 * JVM 侧做真实校验，K/N 侧直接跳过。
 */
internal expect fun cdsCheck(): Check

/**
 * 平台自检项：图像引擎解码/差分。两端都能做（PNG 解码已跨平台）。
 */
internal expect fun imageEngineCheck(): Check

internal fun globalHelpText(extBlock: String = ""): String = """
        ohd $VERSION — OHOS 真机能力工具箱（Kotlin/JVM，跨 mac / Windows / Linux）

        用法: ohd <capability> [选项]
        单个能力的参数与示例: ohd help <capability> 或 ohd <capability> --help（例：ohd monkey --help）
        写错选项会给出「你是不是想用 --xxx」；漏写值会直接报错，不会静默按默认值跑

        环境与自检
          doctor      环境自检：hdc / 设备 / uitest / faultlog / llvm / 磁盘
          setup       首次配置：固化 hdc / llvm / python / JAVA_HOME / hap·so 目录 / 默认设备
          config      用户配置：持久化 hdc / llvm / JAVA_HOME 等路径（ohd config list）
          selftest    离线自检：解析器 / 会话 / argv / 编码 / 图像引擎（不碰设备）
          env-dump    采集设备指纹（型号 / API / 版本 / ABI / 内存 / 存储 / 时区）

        观测（M1）
          tree        节点树查询：按文本/类型/id 找节点，给 bounds 与点击中心点
          shot        截图 + 坐标标注：--grid 目视取坐标，--cross 确认点击点，--boxes 画节点框
          video       录屏/抓帧：产物格式由 --out 后缀决定（mp4 / gif / webp）
          mem         进程内存：Pss / SwapPss / GL / Graph / native heap 分类明细
          cpu         CPU：总占用 / 进程 Top N / --cpufreq 逐核频率
          log         日志流：start / stop / snap / count / save（默认 2G 截断，退出回收子进程）
          watch       持续跟踪：CSV + 斜率 + 阶梯 + 平台期（只给事实，不下泄漏结论）

        动作（M2）
          tap         点击坐标：单击 / 双击 / 长按
          go          按文本地标认路点击，可选 --expect 验下一屏（多页缓存 + 世界地图）
          wait        轮询直到地标出现/消失（当前页缓存优先，最多 2 次 dump）
          back        系统 Back，可选 --expect 验标（弹栈 + 世界地图）
          loop        单进程内循环 go + back（复用地图与缓存）
          input       输入文本 / 滑动 / 拖拽 / 按键
          replay      回放 .ohd 动作脚本（每步记录结果，脚本随证据存档）
          record      录制真机操作：uiRecord 转成 .ohd，回放前冷启动应用入口

        地图与设备
          map         世界地图：页图 + item 滑次 + 存档问路（show / path / go / export）
          devices     设备清单与连接管理：list / use / connect / kill / disconnect

        对比与崩溃（M2）
          diff        截图对比：差异指标 + 热力图，超阈值 exit 7
          crash       抓崩溃：列故障 / 取最新 / 解析 reason 与栈
          sym         栈符号化：llvm-addr2line + buildId 校验（不匹配拒绝出符号）

        验证收益
          install     安装/替换 hap：覆盖安装，可保留应用数据
          ab          A/B 对比：同设备同 seed 同时长，只报 PSS/DMA/崩溃数值差

        交付（M3）
          bundle      会话 → ohd-case/1（默认 --since 2h；--report/--zip/--latest-only；缺件 exit 4）
          analyze     证据包 → 事实清单（崩溃/栈/指标/完备性 + 下一步方向）
          triage      automation REPORT → 调查赛道；--reverify 调 dmabuf/mem 短跑复验
          path        hilog 页面事件 → .ohd 路径骨架（--algo stack|first；需 --coords）
          dmabuf      DMA buffer 快照与增量（按标签分组、ino 去重）
          report      证据包 → 缺陷单 report.md（可直接提交）
          repro       按证据包步骤重放，判断缺陷是否复现（看新增同类故障）
          soak        长稳值守：PSS/CPU/DMA 周期采样 + 可选操作驱动
          monkey      随机事件注入：崩溃时自动生成可回放脚本 + 现场（--max-steps 0 不限）
          monitor     旁路观测：抓 hilog + 采样内存/CPU/DMA + 崩溃检测，自身不注入事件
          summary     收网：历次会话一张表（哪轮崩了、内存怎么走、证据齐不齐）
          salvage     从残留会话反推运行画像（只报可确认项）
        @@EXT@@
        全局选项
          --json              输出结构化 JSON（agent 消费）
          --device <key>      指定设备（多台在线时必填；按序列号精确匹配；默认值可用 ohd config devices 固定）
          --platform <p>      指定平台 ohos|android|ios|ios-device（默认自动探测）
          --all               对当前所有在线设备并行执行同一命令（互不影响）
          --ext-timeout <d>   扩展运行上限，如 30m；0 表示不限（默认 0）
          --ext-mem <s>       扩展内存上限，如 2g/512m；0 表示不限（默认 2g）
          --ext-max-lines <n> 扩展输出行数上限（默认 100000）
          --ext-raw           扩展输出直通终端（交互式扩展用）
          --adb <path>        指定 adb（Android 用；也可 ohd config set OHD_ADB）
          --hdc <path>        指定 hdc 可执行文件
          --llvm <path>       指定 llvm-addr2line
          --session-root <d>  产物根目录（默认 <cwd>/ohd-evidence/device）
          --no-archive        不落盘
          --log-compress <f>  日志落盘格式：gzip（默认，多成员可追加）| none（明文 .txt）
          --no-color          关闭颜色     --ascii   ASCII 表格（Windows conhost）
          --debug             异常打印栈     --version / -v / --help

        入门流程（从零到一份能交出去的证据包）
          1) ohd setup && ohd doctor                        首次配置 + 证明能连设备
          2) ohd install app-signed.hap --keep-data          装待测包，保留应用数据
          3) ohd log start --tag Konan_main                  开始抓日志（默认 2G 截断）
          4) ohd monkey --bundle com.example.app --duration 30m --keep-going
                                                            半小时随机压测，崩了继续
          5) ohd mem --bundle com.example.app                中途看内存；cpu 同理
          6) ohd log stop                                    收尾（务必成对，否则流会僵死）
          7) ohd bundle --redact --report --zip              打证据包 + 缺陷单
          8) ohd analyze                                     复核包里到底有什么、缺什么
          9) ohd triage <automation-captures/…> --reverify   REPORT 分流并短跑复验水位

        常见组合
          ohd tree --grep 设置 --clickable        ① 找节点，拿到点击中心点
          ohd shot --grid 100                     ② 目视读坐标（不放心时叠网格）
          ohd tap 640 1200                        ③ 点它
          ohd watch --bundle x --duration 120s    看内存走势（斜率 / 阶梯 / 平台期）
          ohd crash --details --limit 20          看崩了什么
          ohd sym --latest --so-dir /path/libs    出可读栈（buildId 不匹配会拒绝）
          ohd summary --since 24h                 当天所有会话一张表
        """.trimIndent().replace("@@EXT@@", extBlock)

private fun printGlobalHelp() {
    Stdio.outLine(globalHelpText(extensionBlock()))
}

/**
 * 全局帮助里的扩展段：直接读目录，所以在仓库里放一个脚本，`ohd --help` 立刻能看见。
 * 内置能力名不会出现在这里（调用方已按内置优先过滤）。
 */
private fun extensionBlock(): String {
    val cwd = OhdPath.of("").toAbsolutePath()
    val found = Extensions.discover(cwd)
    val sb = StringBuilder("        扩展命令\n")
    if (found.isEmpty()) {
        sb.append("          （无）把 .sh/.py/.java/.bat 放进下列任一目录即新增命令：\n")
        Extensions.roots(cwd).forEach { sb.append("            $it\n") }
        sb.append("          说明：脚本首行写 `# @ohd 一行说明` 会显示在这里\n")
        return sb.toString()
    }
    found.values.forEach { e ->
        sb.append("          ").append(e.name.padEnd(12)).append(' ').append(e.summary).append('\n')
    }
    sb.append("          管理：ohd ext list | ohd ext docs <命令>\n")
    return sb.append('\n').toString()
}

/**
 * 多设备并行执行同一个能力。
 *
 * 用**子进程**而不是线程：monkey 这类任务是分钟级长跑，进程内共享输出、会话目录与配置缓存；
 * 一台设备卡死/OOM 会拖垮线程模型里的全部设备。子进程各自持有完整的 ohd 状态，
 * 会话目录与 log-state 通过 `--device` 后缀隔离（见 Hdcs.session / defaultStateFile）。
 *
 * Ctrl-C 时统一终止所有子进程（shutdown hook）。
 */
/** 扩展运行时长的上限；`--ext-timeout 0` 表示不限。 */
private fun extTimeoutOf(parsed: Parsed): Long {
    val raw = parsed.values["ext-timeout"] ?: return Extensions.DEFAULT_TIMEOUT_MS
    return runCatching { parseDurationMs(raw) }.getOrElse {
        throw OhdError(ExitCode.USAGE, "无法解析 --ext-timeout：$raw", "例：--ext-timeout 10m / 90s / 0")
    }
}

/** 扩展内存上限（MB）；`--ext-mem 0` 表示不限。 */
private fun extMemOf(parsed: Parsed): Long {
    val raw = parsed.values["ext-mem"] ?: return Extensions.DEFAULT_MEM_LIMIT_MB
    val t = raw.trim().lowercase()
    val mb = when {
        t == "0" || t == "off" -> return 0L
        t.endsWith("g") -> t.dropLast(1).toLongOrNull()?.times(1024)
        t.endsWith("m") -> t.dropLast(1).toLongOrNull()
        else -> t.toLongOrNull()
    }
    return mb ?: throw OhdError(ExitCode.USAGE, "无法解析 --ext-mem：$raw", "例：--ext-mem 2g / 512m / 0")
}

/** 剥掉已由 ohd 消费、并通过环境变量交付的全局选项。 */
private fun stripOhdOptions(args: List<String>): List<String> {
    val valued = setOf("device", "hdc", "llvm", "adb", "platform", "session-root", "log-compress", "color")
    val out = mutableListOf<String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.startsWith("-") && a.length > 1) {
            val body = a.trimStart('-').substringBefore('=')
            if (a.contains('=') && body in valued) { i++; continue }
            if (body in BOOL_FLAGS) { i++; continue }
            if (body in valued) { i += 2; continue }
        }
        out += a
        i++
    }
    return out
}

/** 完全不碰设备的能力：不参与 OHD_DEVICES 的并行分发（否则配几台就把输出打几遍）。 */
private val DEVICE_FREE_CAPS = setOf(
    "config", "selftest", "analyze", "triage", "report", "summary", "salvage", "path", "ext", "devices",
)

/** 自带 `--all` 语义的能力：自己处理「全部设备」，不参与 CLI 的并行分发。 */
private val SELF_ALL_CAPS = setOf("devices")

/** 配置里的默认设备（OHD_DEVICES 优先，其次 OHD_DEVICE）；逗号/分号/空格分隔，允许中文逗号。 */
internal fun configuredDevices(): List<String> {
    val sysenv = OhdConfig.sysenv()
    val many = sysenv("OHD_DEVICES")
        ?.split(',', '，', ';', ' ')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    if (many.isNotEmpty()) return many
    return sysenv("OHD_DEVICE")?.trim()?.takeIf { it.isNotEmpty() }?.let { listOf(it) }.orEmpty()
}

/** CLI 显式 --device 优先；否则回退配置里的第一台（多台的情形已在 dispatch 里并行分流）。 */
private fun effectiveValues(parsed: Parsed): Map<String, String> {
    if (parsed.values["device"] != null) return parsed.values
    val fallback = configuredDevices().firstOrNull() ?: return parsed.values
    return parsed.values + ("device" to fallback)
}

private fun runOnAllDevices(
    argv: List<String>,
    parsed: Parsed,
    capName: String,
    /** 配置里指定的设备子集（OHD_DEVICES）；null 表示「所有在线设备」，即 --all 的原语义。 */
    only: List<String>? = null,
): Int {
    if (parsed.values["device"] != null) {
        Stdio.errLine("x --all 与 --device 不能同时使用（--all 就是「每台都跑」）")
        return ExitCode.USAGE
    }
    val launch = Self.launchArgv()
    if (launch == null) {
        Stdio.errLine("x 无法定位 ohd 自身入口；请用发行包 ./ohd 运行，或设置 OHD_SELF")
        return ExitCode.UNSUPPORTED
    }

    val env = Env(
        explicitHdc = parsed.values["hdc"],
        explicitLlvm = parsed.values["llvm"],
        explicitAdb = parsed.values["adb"],
        sysenv = OhdConfig.sysenv(),
    )
    val want = DeviceKind.of(parsed.values["platform"])
    val online = Devices.all(env).filter { want == null || it.kind == want }
    // 配置集合按用户给的顺序排，不在线的点名提示（不静默跳过，否则会以为跑了）
    val cands = if (only == null) online else only.mapNotNull { key -> online.firstOrNull { it.key == key } }
    if (only != null) {
        val missing = only.filter { key -> online.none { it.key == key } }
        if (missing.isNotEmpty()) {
            Stdio.errLine("! 配置里的设备不在线，已跳过：${missing.joinToString("，")}")
        }
    }
    if (cands.isEmpty()) {
        Stdio.errLine("x 没有可并行的设备" + (want?.let { "（平台 ${it.label}）" } ?: ""))
        return ExitCode.NO_DEVICE
    }

    // 子进程参数：能力名之后的原始参数，去掉 --all 本身，其余（--platform 等）原样保留
    val rest = argv.drop(parsed.capabilityIndex + 1).filterNot { it == "--all" || it == "-all" }
    val width = cands.maxOf { it.key.length }

    Stdio.outLine("并行执行  ${cands.size} 台设备  ${cands.joinToString("，") { "${it.key}(${it.kind.label})" }}")
    Stdio.outLine("")

    // 用平台进程抽象 + 协程（K/N 没有 Process/Thread）：
    // 每台设备一个 spawnStreaming，输出按行加前缀打到同一终端。
    data class Child(
        val cand: Devices.Candidate,
        val pid: Long,
        val startedAt: Long,
    )

    val printLock = Mutex()
    val children = cands.mapNotNull { c ->
        val cmd = launch + capName + listOf("--device", c.key) + rest
        val d = spawnStreaming(
            command = cmd,
            onLine = { line ->
                printLock.withLock { Stdio.outLine("${c.key.padEnd(width)} │ $line") }
            },
        )
        val pid = d.pid
        if (pid == null) {
            Stdio.errLine("! ${c.key} 启动失败：${d.spawnError}")
            null
        } else {
            Child(c, pid, ohd.platform.Env.nowMillis())
        }
    }

    // 退出时回收所有子进程（替代 addShutdownHook(Thread{})）
    onExitCleanup { children.forEach { runCatching { killProcess(it.pid) } } }

    // 等全部退出
    val codes = children.map { ch ->
        while (isProcessAlive(ch.pid)) ohd.platform.Env.sleepMillis(50)
        ohd.platform.exitCodeOf(ch.pid)
    }
    val elapsed = children.map { ohd.platform.Env.nowMillis() - it.startedAt }

    Stdio.outLine("")
    Stdio.outLine("── 汇总 ──")
    children.forEachIndexed { i, ch ->
        val code = codes[i]
        val mark = if (code == null || code == 0) "✓" else "✗"
        Stdio.outLine(
            "$mark ${ch.cand.key.padEnd(width)}  ${ch.cand.kind.label.padEnd(7)}  " +
                fmt("%6.1fs", elapsed[i] / 1000.0) + "  退出码 ${code ?: "?"}",
        )
    }
    Stdio.outLine("")
    return codes.filterNotNull().firstOrNull { it != 0 } ?: ExitCode.OK
}

private fun printExtensionHelp(ext: Extension) {
    Stdio.outLine("ohd ${ext.name} — ${ext.summary}")
    Stdio.outLine("")
    Stdio.outLine("类型：${ext.kind.label}    文件：${ext.file}")
    Stdio.outLine("参数原样透传给脚本（ohd 不解析扩展选项）。看实现：ohd ext docs ${ext.name}")
    Stdio.outLine("注入变量：OHD_SELF OHD_HDC OHD_DEVICE OHD_EVIDENCE_ROOT OHD_SESSION_ROOT OHD_SESSION_DIR OHD_JSON OHD_EXT")
    Stdio.outLine("产物声明：ohd ext check ${ext.name}")
}
