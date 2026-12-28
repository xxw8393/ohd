package ohd.core.caps

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ohd.core.Capability
import ohd.core.ExitCode
import ohd.core.actions.LibknBackup
import ohd.core.Hdc
import ohd.core.Hdcs
import ohd.core.JsonOut
import ohd.core.OhdConfig
import ohd.core.OhdError
import ohd.core.RunContext
import ohd.core.Session
import ohd.core.analysis.CrashIndex
import ohd.core.parseDurationMs
import ohd.core.parsers.CrashParser
import ohd.core.parsers.CrashReport
import ohd.core.symbol.SymbolizedText
import ohd.core.symbol.Symbolizer
import ohd.platform.Bg
import ohd.platform.fs
import ohd.platform.OhdPath
import ohd.platform.Env
import ohd.platform.TimeFmt
import ohd.platform.fmt

/**
 * 栈符号化。**buildId 不匹配绝不出符号**——错版本的符号比没有符号更有害，
 * 这一条决定了证据包能不能被开发直接采信。
 */
class SymCap : Capability {
    override val name = "sym"
    override val summary = "崩溃栈符号化：llvm-addr2line + buildId 校验"
    override val usage = "ohd sym [<faultlog.txt|设备故障文件名|latest>] [--crash <file>] [--so-dir a:b] [--limit 40] [--allow-mismatch] [--session <会话目录>] [--out <人读版.txt>] [--json]\n" +
        "       ohd sym latest [--kind crash|freeze|other]            # 设备上最新一条（可按类型）\n" +
        "       ohd sym all [--since <30m|2h|1d|2026-12-28 09:30>] [--kind crash,freeze,other] [--out <目录>]\n" +
        "         批量：从设备并发拉匹配的故障日志并逐条符号化（给了 --since 可省略 all）；\n" +
        "         --since 绝对时间按设备本地时间比较文件名时间戳。只解析头部 + 崩溃线程（freeze 为主线程）栈"
    override val example = "ohd sym all --since 2h --kind crash"
    override val accepts: Set<String> = setOf(
        "crash", "latest", "limit", "so-dir", "hap", "no-auto-so", "allow-mismatch", "session", "out", "since", "kind",
    )

    /** 支持 `ohd sym <faultlog>` / `ohd sym latest` / `ohd sym all`（`--all` 是全局「所有设备」，不能复用）。 */
    override val maxPositionals = 1

    override fun run(ctx: RunContext): Int {
        val started = Env.nowMillis()
        val addr2line = ctx.env.llvmAddr2line
        if (!addr2line.found || addr2line.path == null) {
            throw OhdError(
                ExitCode.UNSUPPORTED,
                "未找到 llvm-addr2line（来源 ${addr2line.source}）",
                "装 DevEco Studio，或 --llvm 指向 native/llvm/bin/llvm-addr2line",
            )
        }
        val readelf = ctx.env.llvmReadelf.path
        if (readelf == null) {
            ctx.out.note("NO_READELF", "warn", "未找到 llvm-readelf，无法校验 buildId，符号结果仅作参考")
        }

        val explicitDirs = (ctx.options.str("so-dir") ?: OhdConfig.sysenv()("OHD_SO_DIR"))
            ?.split(Env.pathSeparator[0], ',')
            ?.filter { it.isNotBlank() }
            ?.map { OhdPath.of(it) }
            ?: emptyList()
        // 默认开启自动发现：测试与开发通常在同一仓库，debug .so 就在 build/ 下，
        // 不该反过来要求开发交文件。--no-auto-so 可关掉。
        // --hap：测试侧通常手里就有安装包，so 在 libs/<abi>/ 下，不必再找开发要文件。
        val hapDirs = ctx.options.str("hap")
            ?.split(Env.pathSeparator[0], ',')
            ?.filter { it.isNotBlank() }
            ?.mapNotNull { extractSosFromHap(it) }
            ?: emptyList()
        val autoSo = !ctx.options.bool("no-auto-so")
        val discovered = if (autoSo) discoverSoDirs(ctx.cwd) else emptyList()
        val soDirs = (explicitDirs + hapDirs + discovered + listOf(LibknBackup.cacheDir())).distinct()
        if (soDirs.isEmpty()) {
            ctx.out.note(
                "NO_SO_DIR",
                "warn",
                "没有 --so-dir 且未在 build/ 下发现 .so，只能显示 pc 与 so 名；" +
                    "带符号的 .so 一般是 build/default/intermediates/libs/<abi>/ 或 debug 构建产物",
            )
        } else if (explicitDirs.isEmpty() && discovered.isNotEmpty()) {
            ctx.out.info("自动发现 ${discovered.size} 个 .so 目录（--no-auto-so 可关闭）")
        }

        // --session 指回崩溃所在会话：符号结果要落进那个目录，bundle 才认得到
        val session = ctx.options.str("session")?.let { dir ->
            val p = OhdPath.of(dir).toAbsolutePath().normalize()
            if (!fs.isDirectory(p)) {
                ctx.out.note("NO_SESSION", "error", "会话目录不存在：$p")
                return ExitCode.USAGE
            }
            Session(p, p.fileName.toString().substringAfterLast('-'))
        } ?: Hdcs.session(ctx, "sym")

        val allowMismatch = ctx.options.bool("allow-mismatch")
        val sym = Symbolizer(addr2line.path, readelf, soDirs, allowMismatch)
        val limit = ctx.options.int("limit", 40)
        val kinds = FaultNames.parseKinds(ctx.options.str("kind"))
        val since = ctx.options.str("since")?.let { FaultNames.parseSinceStamp(it) }
        val batch = ctx.options.positionals.firstOrNull().equals("all", ignoreCase = true)
        if (batch || since != null) {
            return runBatch(ctx, session, sym, since, kinds, limit, allowMismatch, started)
        }

        val (raw, sourceName, saved) = loadCrash(ctx, session, kinds)
        val text = CrashParser.stackPart(raw)
        val report = CrashParser.parse(text, sourceName)
        if (report.nativeFrames.isEmpty()) {
            ctx.out.note("NO_NATIVE_FRAME", "warn", "该日志没有 native 栈帧（纯 JS 崩溃只能看 Stacktrace / JS 栈）")
            if (report.jsStack.isNotEmpty() && !ctx.out.jsonMode) {
                println()
                ctx.out.info("JS 栈：")
                report.jsStack.forEach { println("  $it") }
            }
            return ExitCode.UNSUPPORTED
        }

        val resolved = sym.resolveAll(report.nativeFrames, limit)

        val okCount = resolved.count { it.note == null }
        val mismatched = resolved.count { it.note == "BUILD_ID_MISMATCH" }
        val missing = resolved.count { it.note == "MISSING_SO" }
        val noSymbol = resolved.count { it.note == "NO_SYMBOL" }

        if (mismatched > 0) {
            if (allowMismatch) {
                ctx.out.note(
                    "BUILD_ID_MISMATCH",
                    "warn",
                    "$mismatched 帧的本地 .so 与日志 buildId 不一致；已按 --allow-mismatch 输出，函数名可能错位",
                )
            } else {
                ctx.out.note(
                    "BUILD_ID_MISMATCH",
                    "error",
                    "$mismatched 帧的本地 .so 与日志 buildId 不一致，已拒绝出符号（换对应版本 debug .so 再跑，或加 --allow-mismatch）",
                )
            }
        }
        if (missing > 0) {
            ctx.out.note("MISSING_SO", "warn", "$missing 帧的 .so 未在 --so-dir 下找到")
        }

        val tag = CrashIndex.keyFromFileName(sourceName)?.let { "-$it" } ?: ""
        val symbolsFile = session?.let { s -> writeSymbols(s, s.nextPath("symbols$tag", "json"), sourceName, report, resolved) }
        val symbolizedFile = (ctx.options.str("out")?.let { OhdPath.of(it) } ?: session?.nextPath("symbolized$tag", "txt"))
            ?.let { p -> writeSymbolized(session, p, text, sourceName, report, resolved, saved) }

        if (ctx.out.jsonMode) {
            val data = buildJsonObject {
                put("source", sourceName)
                put("crashKind", report.kind)
                put("crashReason", report.reason)
                put("buildInfo", report.buildInfo)
                put("frames", buildJsonArray {
                    resolved.forEach { r ->
                        add(buildJsonObject {
                            put("index", r.frame.index)
                            put("pc", fmt("0x%x", r.frame.pc))
                            put("so", r.frame.soName)
                            put("buildIdLog", r.frame.buildId ?: "")
                            put("buildIdLocal", r.buildIdLocal ?: "")
                            put("buildIdMatch", r.buildIdMatch)
                            put("function", r.function ?: "")
                            put("location", r.location ?: "")
                            put("note", r.note ?: "")
                        })
                    }
                })
                put("resolved", okCount)
                put("buildIdMismatch", mismatched)
                put("missingSo", missing)
                put("noSymbol", noSymbol)
                put("savedLog", saved?.toString() ?: "")
                put("symbolsFile", symbolsFile?.toString() ?: "")
                put("symbolizedFile", symbolizedFile?.toString() ?: "")
            }
            ctx.out.finish("sym", mismatched == 0, data, Env.nowMillis() - started)
        } else {
            ctx.out.kv(
                listOf(
                    "日志" to sourceName,
                    "类型" to report.kind,
                    "原因" to report.reason,
                    "构建" to report.buildInfo,
                    "帧数" to "${resolved.size} / ${report.nativeFrames.size}",
                    "已符号化" to okCount.toString(),
                    "buildId 不匹配" to mismatched.toString(),
                    "缺 so" to missing.toString(),
                    "无符号" to noSymbol.toString(),
                    "人读版" to (symbolizedFile?.toString() ?: "-（--no-archive 时用 --out 指定）"),
                ),
            )
            println()
            ctx.out.table(
                listOf("#", "pc", "so", "函数", "位置", "状态"),
                resolved.map { r ->
                    listOf(
                        r.frame.index.toString(),
                        fmt("0x%x", r.frame.pc),
                        r.frame.soName,
                        (r.function ?: r.frame.inlineSymbol ?: "-").take(48),
                        (r.location ?: "-").take(40),
                        r.note ?: "OK",
                    )
                },
            )
        }
        // 没有这一步，symbols 产物就进不了证据包（目录会留空，bundle 报「会话缺 manifest.json」）
        // 复用已有会话时不覆盖它的 manifest：否则会把 monkey 的现场信息洗成只剩 symbols
        if (ctx.options.str("session") == null) session?.writeManifest(null, mapOf("source" to sourceName))
        return if (mismatched > 0 && okCount == 0 && !allowMismatch) ExitCode.MISMATCH else ExitCode.OK
    }

    private data class Loaded(val text: String, val name: String, val saved: OhdPath?)

    /**
     * 在仓库里找可能存放 .so 的目录。
     *
     * 只认「目录名是 arm64/arm64-v8a/aarch64 且下面真有 .so」的目录，避免把整棵树当候选。
     * 深度限制 8 层，够到 build/default/intermediates/libs/arm64 这种典型路径。
     */
    /**
     * 从 hap 解出 .so。hap 就是 zip，native 库在 libs/<abi>/ 下。
     *
     * 解出的 so 若是 strip 过的，addr2line 仍然给不出行号——但 buildId 校验仍有效，
     * 至少能确认「这个版本的 so 与崩溃现场是否一致」，比完全无符号多一层约束。
     */
    private fun extractSosFromHap(path: String): OhdPath? = runCatching {
        val src = OhdPath.of(path)
        if (!fs.isRegularFile(src)) return@runCatching null
        val dir = fs.createTempDirectory("ohd-so-")
        // 走 fs 的 zip 条目接口（两端实现），不再依赖 java.util.zip.ZipFile
        for (entry in fs.zipEntryNames(src)) {
            if (!entry.endsWith(".so", ignoreCase = true)) continue
            val name = entry.substringAfterLast('/')
            if (name.isBlank()) continue
            val bytes = fs.zipEntryBytes(src, entry) ?: continue
            fs.writeBytes(dir.resolve(name), bytes)
        }
        if (fs.list(dir).use { it.count() } == 0) null else dir
    }.getOrNull()

    private fun discoverSoDirs(root: OhdPath): List<OhdPath> = runCatching {
        fs.walk(root, 8).use { st ->
            st.filter { p ->
                fs.isDirectory(p) && p.fileName?.toString()?.matches(Regex("arm64|arm64-v8a|aarch64")) == true
            }.filter { d ->
                runCatching {
                    fs.list(d).use { inner -> inner.any { it.fileName?.toString()?.endsWith(".so") == true } }
                }.getOrDefault(false)
            }.toList()
        }
    }.getOrDefault(emptyList())

    private fun loadCrash(ctx: RunContext, session: Session?, kinds: Set<String>?): Loaded {
        val explicit = ctx.options.str("crash")
        if (explicit != null) {
            val p = OhdPath.of(explicit)
            if (!fs.isRegularFile(p)) throw OhdError(ExitCode.USAGE, "崩溃日志不存在：$p")
            return Loaded(fs.readString(p), p.fileName.toString(), p)
        }

        // `ohd sym <faultlog>` 是自然写法：先当本地文件；不是文件但长得像设备故障文件名，
        // 就按名从设备取回。`latest` / 不写位置参数走默认的「取最新一条」。
        val pos = ctx.options.positionals.firstOrNull()
            ?.takeIf { !it.equals("latest", ignoreCase = true) }
        if (pos != null) {
            val p = OhdPath.of(pos)
            if (fs.isRegularFile(p)) return Loaded(fs.readString(p), p.fileName.toString(), p)
        }

        val hdc = Hdcs.forDevice(ctx)
        if (pos != null) {
            if (!FAULTLOG_NAME.matches(pos)) {
                throw OhdError(
                    ExitCode.USAGE,
                    "崩溃日志不存在：$pos",
                    "本地文件用 ohd sym --crash <文件>；设备故障文件用 ohd crash --list 里的名字，或 ohd sym latest",
                )
            }
            return fetchByName(ctx, hdc, session, pos)
        }

        val name = listFaults(session, hdc)
            .filter { kinds == null || FaultNames.kindOf(it) in kinds }
            .maxByOrNull { FaultNames.stampOf(it) ?: "" }
            ?: throw OhdError(
                ExitCode.ASSERT_FAILED,
                if (kinds == null) "设备上没有故障日志" else "设备上没有 ${kinds.joinToString("/")} 类故障日志",
                "用 --crash 指定本地日志文件，或 ohd crash list 看设备上有哪些",
            )
        return fetchByName(ctx, hdc, session, name)
    }

    private fun listFaults(session: Session?, hdc: Hdc): List<String> {
        val list = Hdcs.sh(session, hdc, "hidumper -s 1201 -a '-p Faultlogger -l'", 30_000)
        return list.stdout.lines()
            .map { it.trim().substringBefore(' ') }
            .filter { FAULTLOG_NAME.matches(it) }
            .distinct()
    }

    private fun fetchByName(ctx: RunContext, hdc: Hdc, session: Session?, name: String): Loaded {
        val r = Hdcs.sh(session, hdc, "hidumper -s 1201 -a '-p Faultlogger -f $name'", 60_000)
        Hdcs.requireOk(r, "读取故障文件 $name")
        val saved = session?.let { s ->
            val p = s.nextPath("faultlog-${FaultNames.safeFileName(name)}", "txt")
            Session.writeText(p, r.stdout)
            s.register(p, "faultlog")
            p
        }
        return Loaded(r.stdout, name, saved)
    }

    private class BatchRow(
        val name: String,
        val category: String,
        val stamp: String,
        val report: CrashReport?,
        val resolved: List<Symbolizer.Resolved>,
        val symbolized: OhdPath?,
        val error: String?,
    ) {
        val ok get() = resolved.count { it.note == null }
        val mismatched get() = resolved.count { it.note == "BUILD_ID_MISMATCH" }
        val missing get() = resolved.count { it.note == "MISSING_SO" }
    }

    /**
     * `all` / `--since`：一个会话里批量拉取 + 符号化，so 索引与地址结果跨文件复用。
     *
     * 拉取是大头：hidumper 只能整份吐（接管道/重定向只剩头部，无法在设备侧截断），
     * 单份约 1MB、2~3 秒，且瓶颈在单次请求延迟而非带宽，所以按批并发拉。
     */
    private fun runBatch(
        ctx: RunContext,
        session: Session?,
        sym: Symbolizer,
        since: String?,
        kinds: Set<String>?,
        limit: Int,
        allowMismatch: Boolean,
        started: Long,
    ): Int {
        val hdc = Hdcs.forDevice(ctx)
        val all = listFaults(session, hdc)
        val picked = all
            .filter { since == null || (FaultNames.stampOf(it) ?: "") >= since }
            .filter { kinds == null || FaultNames.kindOf(it) in kinds }
            .sortedByDescending { FaultNames.stampOf(it) ?: "" }
        val outDir = ctx.options.str("out")?.let { OhdPath.of(it) }
        if (outDir != null) fs.createDirectories(outDir)

        // 分批：一批并发拉完就处理掉，避免几十份 1MB 原文同时压在内存里
        val rows = picked.chunked(FETCH_BATCH).flatMap { group ->
            val fetched = Bg.parallelMap(group, FETCH_CONCURRENCY) { name ->
                hdc.shell("hidumper -s 1201 -a '-p Faultlogger -f $name'", 60_000)
            }
            group.zip(fetched).map { (name, r) ->
                // Session 非线程安全：命令记录放回主线程按序写
                Hdcs.record(session, r)
                val category = FaultNames.kindOf(name)
                val stamp = FaultNames.stampOf(name) ?: ""
                if (!r.ok || r.stdout.isBlank()) {
                    return@map BatchRow(name, category, stamp, null, emptyList(), null, r.text().take(120).ifBlank { "读取失败" })
                }
                val safe = FaultNames.safeFileName(name)
                val rawFile = session?.let { s ->
                    val p = s.nextPath("faultlog-$safe", "txt")
                    Session.writeText(p, r.stdout)
                    s.register(p, "faultlog")
                }
                val text = CrashParser.stackPart(r.stdout)
                val report = CrashParser.parse(text, name)
                val resolved = sym.resolveAll(report.nativeFrames, limit)
                session?.let { s -> writeSymbols(s, s.nextPath("symbols-$safe", "json"), name, report, resolved) }
                val target = outDir?.resolve("$safe.symbolized.txt") ?: session?.nextPath("symbolized-$safe", "txt")
                val symbolized = target?.let { writeSymbolized(session, it, text, name, report, resolved, rawFile) }
                BatchRow(name, category, stamp, report, resolved, symbolized, null)
            }
        }

        val totalOk = rows.sumOf { it.ok }
        val totalMismatch = rows.sumOf { it.mismatched }
        val failed = rows.count { it.error != null }
        val filterDesc = listOfNotNull(
            since?.let { "since $it" },
            kinds?.let { "kind ${it.joinToString(",")}" },
        ).joinToString("，").ifEmpty { "全部" }

        if (picked.isEmpty()) {
            ctx.out.note("NO_MATCH", "warn", "设备共 ${all.size} 条故障日志，按条件（$filterDesc）没有匹配")
        }
        if (totalMismatch > 0) {
            ctx.out.note(
                "BUILD_ID_MISMATCH",
                if (allowMismatch) "warn" else "error",
                "共 $totalMismatch 帧本地 .so 与日志 buildId 不一致" +
                    if (allowMismatch) "；已按 --allow-mismatch 输出，函数名可能错位" else "，已拒绝出符号（换对应版本 debug .so，或加 --allow-mismatch）",
            )
        }
        if (failed > 0) ctx.out.note("FETCH_FAILED", "warn", "$failed 条故障日志读取失败")

        if (ctx.out.jsonMode) {
            val data = buildJsonObject {
                put("filter", filterDesc)
                put("deviceTotal", all.size)
                put("matched", picked.size)
                put("files", buildJsonArray {
                    rows.forEach { row ->
                        add(buildJsonObject {
                            put("name", row.name)
                            put("category", row.category)
                            put("time", row.stamp)
                            put("crashKind", row.report?.kind ?: "")
                            put("reason", row.report?.reason ?: "")
                            put("nativeFrames", row.report?.nativeFrames?.size ?: 0)
                            put("processed", row.resolved.size)
                            put("resolved", row.ok)
                            put("buildIdMismatch", row.mismatched)
                            put("missingSo", row.missing)
                            put("symbolizedFile", row.symbolized?.toString() ?: "")
                            put("error", row.error ?: "")
                        })
                    }
                })
                put("session", session?.dir?.toString() ?: "")
            }
            ctx.out.finish("sym.batch", failed == 0 && (totalMismatch == 0 || allowMismatch), data, Env.nowMillis() - started)
        } else {
            ctx.out.kv(
                listOf(
                    "条件" to filterDesc,
                    "匹配" to "${picked.size} / 设备共 ${all.size}",
                    "输出目录" to (outDir?.toString() ?: session?.dir?.toString() ?: "-（--no-archive 时用 --out 指定目录）"),
                ),
            )
            if (rows.isNotEmpty()) {
                println()
                ctx.out.table(
                    listOf("时间", "类型", "故障文件", "原因", "符号化", "人读版"),
                    rows.map { row ->
                        listOf(
                            FaultNames.showStamp(row.stamp),
                            row.category,
                            row.name.take(48),
                            (row.error ?: row.report?.reason ?: "-").take(36),
                            if (row.report?.nativeFrames.isNullOrEmpty()) "无 native 帧"
                            else "${row.ok}/${row.resolved.size}/${row.report!!.nativeFrames.size}",
                            row.symbolized?.fileName?.toString() ?: "-",
                        )
                    },
                )
                ctx.out.info("符号化列 = 已符号化 / 已处理（--limit） / 总 native 帧")
            }
        }
        if (ctx.options.str("session") == null) {
            session?.writeManifest(null, mapOf("source" to "batch: $filterDesc (${picked.size})"))
        }
        return when {
            picked.isNotEmpty() && failed == picked.size -> ExitCode.ASSERT_FAILED
            totalMismatch > 0 && totalOk == 0 && !allowMismatch -> ExitCode.MISMATCH
            else -> ExitCode.OK
        }
    }

    private fun writeSymbols(
        s: Session,
        p: OhdPath,
        sourceName: String,
        report: CrashReport,
        resolved: List<Symbolizer.Resolved>,
    ): OhdPath {
        val payload = buildJsonObject {
            put("schema", "ohd-symbols/1")
            put("source", sourceName)
            put("crashKind", report.kind)
            put("reason", report.reason)
            put("module", report.module)
            put("buildInfo", report.buildInfo)
            put("frames", buildJsonArray {
                resolved.forEach { r ->
                    add(buildJsonObject {
                        put("index", r.frame.index)
                        put("pc", fmt("0x%x", r.frame.pc))
                        put("so", r.frame.soName)
                        put("buildIdLog", r.frame.buildId ?: "")
                        put("buildIdLocal", r.buildIdLocal ?: "")
                        put("function", r.function ?: "")
                        put("logSymbol", r.frame.inlineSymbol ?: "")
                        put("location", r.location ?: "")
                        put("note", r.note ?: "")
                    })
                }
            })
        }
        Session.writeText(p, JsonOut.encode.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), payload))
        s.register(p, "symbols")
        return p
    }

    private fun writeSymbolized(
        session: Session?,
        p: OhdPath,
        text: String,
        sourceName: String,
        report: CrashReport,
        resolved: List<Symbolizer.Resolved>,
        rawFile: OhdPath?,
    ): OhdPath {
        val header = listOf(
            "ohd sym 符号化结果（native 帧下方 \"->\" 行为 llvm-addr2line 输出；缺 so 的帧不标注）",
            "仅含头部信息 + 崩溃线程（freeze 为主线程）栈；完整原文: ${rawFile ?: "-"}",
            "来源: $sourceName",
            "已符号化 ${resolved.count { it.note == null }} / 已处理 ${resolved.size} / 总 native 帧 ${report.nativeFrames.size}；" +
                "buildId 不匹配 ${resolved.count { it.note == "BUILD_ID_MISMATCH" }}，" +
                "缺 so ${resolved.count { it.note == "MISSING_SO" }}，无符号 ${resolved.count { it.note == "NO_SYMBOL" }}",
        )
        Session.writeText(p, SymbolizedText.render(text, resolved, header))
        session?.register(p, "symbolized")
        return p
    }

    private companion object {
        /** 设备故障文件名：appfreeze-com.x-20020245-20261120140554 这类。 */
        val FAULTLOG_NAME = Regex("""[a-z]+-[A-Za-z0-9._]+-\d+-\d{14}.*""")

        /** 实测 4 路并发拉取 ≈ 4 倍提速、内容逐字节一致；再高收益递减且加重设备 hiview 负担。 */
        const val FETCH_CONCURRENCY = 4
        const val FETCH_BATCH = 8
    }
}

/** 设备故障文件名的分类与时间过滤。文件名里的时间是设备本地时间 yyyyMMddHHmmss。 */
internal object FaultNames {
    val KINDS = setOf("crash", "freeze", "other")

    /** 按文件名前缀归类：cppcrash/jscrash → crash，appfreeze/sysfreeze → freeze，其余 other。 */
    fun kindOf(name: String): String {
        val prefix = name.substringBefore('-').lowercase()
        return when {
            "crash" in prefix -> "crash"
            "freeze" in prefix -> "freeze"
            else -> "other"
        }
    }

    fun stampOf(name: String): String? = Regex("""-(\d{14})""").findAll(name).lastOrNull()?.groupValues?.get(1)

    fun parseKinds(raw: String?): Set<String>? {
        if (raw.isNullOrBlank()) return null
        val set = raw.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val bad = set - KINDS
        if (bad.isNotEmpty()) {
            throw OhdError(ExitCode.USAGE, "未知 --kind：${bad.joinToString(",")}", "可选 crash / freeze / other，逗号分隔可多选")
        }
        return set
    }

    /**
     * `--since` → 14 位时间串，直接与文件名时间按字符串比较。
     * 绝对时间原样规整（不做时区换算，写的就是设备上的时间）；相对量按本机当前时间倒推。
     */
    fun parseSinceStamp(raw: String, nowMs: Long = Env.nowMillis()): String {
        val t = raw.trim()
        if (t == "0") return "0".repeat(14)
        if (Regex("""^\d{12}(\d{2})?$""").matches(t)) return t.padEnd(14, '0')
        if (Regex("""^\d{4}-\d{2}-\d{2}([ T]\d{2}:\d{2}(:\d{2})?)?$""").matches(t)) {
            return t.filter { it.isDigit() }.padEnd(14, '0')
        }
        if (!Regex("""^\d+(\.\d+)?\s*(m|min|h|hr|d|w)$""").matches(t.lowercase())) {
            throw OhdError(
                ExitCode.USAGE,
                "无法解析 --since：$raw",
                "相对：30m / 2h / 1d；绝对：2026-12-28 09:30 / 20261228093000；0 = 全部",
            )
        }
        return TimeFmt.format(nowMs - parseDurationMs(t), "yyyyMMddHHmmss")
    }

    fun showStamp(stamp: String): String = CrashIndex.showTime(stamp)

    fun safeFileName(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
}
