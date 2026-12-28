package ohd.core.caps

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ohd.core.Capability
import ohd.core.ExitCode
import ohd.core.OhdError
import ohd.core.RunContext
import ohd.core.Suggest
import ohd.core.ext.ExtArtifacts
import ohd.core.ext.Extension
import ohd.core.ext.ExtSpec
import ohd.platform.OhdPath
import ohd.core.ext.Extensions
import ohd.platform.fs
import ohd.platform.Env

/**
 * 扩展管理：列出来、看路径、看实现、显式跑。
 *
 * 扩展本体是外部脚本（sh / py / java / bat），ohd 只负责「发现 + 拉起 + 注入环境」，
 * 不解释脚本参数——参数原样透传，脚本自己决定怎么用。
 */
class ExtCap : Capability {
    override val name = "ext"
    override val summary = "扩展命令：用脚本给 ohd 挂新能力（sh / py / java / bat）"
    override val usage = "ohd ext <list|path|which|docs|check|run> [名称] [参数...]\n" +
        "  check <名称> [产物目录]：检查头部 @ohd-collect / @ohd-ignore 产物声明，并演示目录里的文件会被归到哪类"
    override val example = "ohd ext list"

    /** ext 的参数要原样交给脚本，ohd 不检查。 */
    override val passthrough = true

    override fun run(ctx: RunContext): Int {
        val started = Env.nowMillis()
        val pos = ctx.options.positionals
        val sub = pos.firstOrNull() ?: "list"
        val cwd = ctx.cwd
        val found = Extensions.discover(cwd)

        return when (sub) {
            "list", "ls" -> {
                if (ctx.out.jsonMode) {
                    ctx.out.finish("ext", true, buildJsonObject {
                        put("count", found.size)
                        put("extensions", buildJsonArray {
                            found.values.forEach { e ->
                                add(buildJsonObject {
                                    put("name", e.name)
                                    put("kind", e.kind.label)
                                    put("path", e.file.toString())
                                    put("summary", e.summary)
                                    put("spec", e.spec.toJson())
                                    put("specErrors", buildJsonArray { e.specErrors.forEach { add(it) } })
                                })
                            }
                        })
                        put("roots", buildJsonArray {
                            Extensions.roots(cwd).forEach { add(it.toString()) }
                        })
                    }, Env.nowMillis() - started)
                } else if (found.isEmpty()) {
                    ctx.out.info("（没有扩展）")
                    ctx.out.info("")
                    ctx.out.info("放一个脚本进下列任一目录即可新增命令：")
                    Extensions.roots(cwd).forEach { ctx.out.info("  $it") }
                    ctx.out.info("")
                    ctx.out.info("脚本头部写 `# @ohd 一行说明` 会显示在帮助里。示例：")
                    ctx.out.info("  .ohd/extensions/uitest.sh  →  ohd uitest ...")
                } else {
                    ctx.out.table(
                        listOf("命令", "类型", "说明", "产物声明", "文件"),
                        found.values.map { listOf("ohd ${it.name}", it.kind.label, it.summary, specLabel(it), it.file.toString()) },
                    )
                    ctx.out.info("")
                    if (found.values.any { !it.spec.declared || it.specErrors.isNotEmpty() }) {
                        ctx.out.info("未声明产物的扩展，bundle 只能把文件原样收进 ext/，不计入完备性；写法见 ohd ext check <名称>")
                        ctx.out.info("")
                    }
                    // 内置能力优先，同名扩展不会执行——不提示的话用户会以为脚本没跑
                    // 内置能力优先，同名扩展不会执行；名单由 CLI 注入，避免硬编码过期
                    val shadowed = found.values.filter { it.name in ctx.builtinNames }
                    if (shadowed.isNotEmpty()) {
                        ctx.out.warn(
                            "以下扩展与内置能力同名，不会被执行（内置优先）：" +
                                shadowed.joinToString("，") { it.name } +
                                "；请改名，例如 ${shadowed.first().name}2",
                        )
                        ctx.out.info("")
                    }
                    ctx.out.info("直接执行：ohd <命令> [参数...]    看实现：ohd ext docs <命令>")
                }
                ExitCode.OK
            }

            "path" -> {
                if (ctx.out.jsonMode) {
                    ctx.out.finish("ext", true, buildJsonObject {
                        put("roots", buildJsonArray {
                            Extensions.roots(cwd).forEach { add(it.toString()) }
                        })
                    }, Env.nowMillis() - started)
                } else {
                    Extensions.roots(cwd).forEach { r ->
                        val mark = if (fs.isDirectory(r)) "存在" else "不存在"
                        ctx.out.info("$mark  $r")
                    }
                }
                ExitCode.OK
            }

            "which" -> {
                val n = pos.getOrNull(1) ?: throw OhdError(ExitCode.USAGE, "需要扩展名", "示例：ohd ext which uitest")
                val e = found[n] ?: throw OhdError(
                    ExitCode.USAGE,
                    "未找到扩展：$n",
                    "ohd ext list 看有哪些；或把脚本放进 " + Extensions.roots(cwd).joinToString(" / "),
                )
                if (ctx.out.jsonMode) {
                    ctx.out.finish("ext", true, buildJsonObject {
                        put("name", e.name); put("kind", e.kind.label); put("path", e.file.toString())
                    }, Env.nowMillis() - started)
                } else {
                    ctx.out.kv(listOf("命令" to "ohd ${e.name}", "类型" to e.kind.label, "文件" to e.file.toString()))
                }
                ExitCode.OK
            }

            "check" -> {
                val n = pos.getOrNull(1) ?: throw OhdError(ExitCode.USAGE, "需要扩展名", "示例：ohd ext check uitest [产物目录]")
                val e = found[n] ?: throw OhdError(ExitCode.USAGE, "未找到扩展：$n", "ohd ext list")
                check(ctx, e, pos.getOrNull(2)?.let { OhdPath.of(it).toAbsolutePath() })
            }

            "docs" -> {
                val n = pos.getOrNull(1) ?: throw OhdError(ExitCode.USAGE, "需要扩展名", "示例：ohd ext docs uitest")
                val e = found[n] ?: throw OhdError(ExitCode.USAGE, "未找到扩展：$n", "ohd ext list")
                ctx.out.info("# ${e.file}")
                // headLines 只读前 60 行，不再把整个脚本读进内存（原实现是懒取 60 行）。
                fs.headLines(e.file, 60).forEach { ctx.out.info(it) }
                ExitCode.OK
            }

            "run" -> {
                // 用原始参数而非 positionals：脚本的 `--count 5` 这类选项 ohd 不认识，
                // 但必须原样到达脚本，所以按 argv 切片，不重组。
                val raw = ctx.rawArgs
                val n = raw.getOrNull(1) ?: throw OhdError(ExitCode.USAGE, "需要扩展名", "示例：ohd ext run uitest --count 5")
                val e = found[n] ?: throw OhdError(ExitCode.USAGE, "未找到扩展：$n", "ohd ext list")
                execArchived(ctx, e, raw.drop(2))
            }

            else -> {
                // `ohd ext <扩展名> [参数...]` 是自然写法，等价于 `ohd ext run <扩展名>`。
                // rawArgs 从子命令开始（不含 ext），故这里是 drop(1)。
                found[sub]?.let { e -> return execArchived(ctx, e, ctx.rawArgs.drop(1)) }
                val subs = listOf("list", "path", "which", "docs", "check", "run")
                val help = "ohd ext list | path | which <名称> | docs <名称> | check <名称> [产物目录] | run <名称> [参数...]"
                throw OhdError(
                    ExitCode.USAGE,
                    "未知子命令：$sub",
                    Suggest.forSubcommand(sub, subs)?.let { "你是不是想用 $it？\n$help" } ?: help,
                )
            }
        }
    }

    private fun specLabel(e: Extension): String = when {
        e.specErrors.isNotEmpty() -> "有误 ${e.specErrors.size} 处"
        !e.spec.declared -> "未声明"
        else -> e.spec.rules.joinToString(" ") { it.category }.ifEmpty { "仅忽略" }
    }

    private val CHECK_ROWS = 30

    /** 声明体检：列规则与错误；给了产物目录就逐个文件演示会被归到哪类。 */
    private fun check(ctx: RunContext, e: Extension, dir: OhdPath?): Int {
        val classified = dir?.let { d ->
            if (!fs.isDirectory(d)) throw OhdError(ExitCode.USAGE, "不是目录：$d")
            fs.walk(d).use { s ->
                s.filter { fs.isRegularFile(it) }.map { f ->
                    val rel = d.relativize(f).toString().replace('\\', '/')
                    rel to (e.spec.categoryOf(rel) ?: "（忽略）")
                }.toList()
            }
        }
        if (ctx.out.jsonMode) {
            ctx.out.finish("ext", e.specErrors.isEmpty(), buildJsonObject {
                put("name", e.name)
                put("spec", e.spec.toJson())
                put("errors", buildJsonArray { e.specErrors.forEach { add(it) } })
                classified?.let { c ->
                    put("files", buildJsonArray { c.forEach { (f, cat) -> add(buildJsonObject { put("path", f); put("category", cat) }) } })
                }
            }, 0)
            return if (e.specErrors.isEmpty()) ExitCode.OK else ExitCode.USAGE
        }
        ctx.out.kv(listOf("扩展" to "ohd ${e.name}", "文件" to e.file.toString()))
        println()
        if (e.spec.declared) {
            ctx.out.table(
                listOf("类别", "glob", "作用"),
                e.spec.rules.map { listOf(it.category, it.globs.joinToString(" "), ExtSpec.CATEGORIES[it.category] ?: "") } +
                    (if (e.spec.ignore.isEmpty()) emptyList() else listOf(listOf("（忽略）", e.spec.ignore.joinToString(" "), "不收"))),
            )
        } else {
            ctx.out.warn("未声明产物：bundle 只能原样收进 ext/，不计入完备性")
        }
        e.specErrors.forEach { ctx.out.note("SPEC_ERROR", "error", it) }
        classified?.let { c ->
            println()
            // 命中声明的排前面；目录里杂物多时只列前若干行，其余按类别计数
            val sorted = c.sortedWith(compareBy({ it.second == ExtSpec.OTHER }, { it.second }, { it.first }))
            val shown = sorted.take(CHECK_ROWS)
            ctx.out.table(listOf("文件", "类别"), shown.map { listOf(it.first, it.second) })
            val rest = sorted.drop(CHECK_ROWS).groupingBy { it.second }.eachCount()
            if (rest.isNotEmpty()) {
                ctx.out.info("另有 ${rest.values.sum()} 个文件未列出：${rest.entries.joinToString("，") { "${it.key} ${it.value}" }}（--json 看全部）")
            }
        }
        println()
        ctx.out.info("声明写在脚本前 40 行的注释里（与 @ohd 说明同处）：")
        ctx.out.info("  # @ohd-collect <类别> <glob>...   类别：${ExtSpec.CATEGORIES.keys.joinToString(" / ")}")
        ctx.out.info("  # @ohd-ignore <glob>...")
        ctx.out.info("产物写进 \$${ExtArtifacts.ENV_SESSION_DIR}；写在别处就在该目录放 ${ExtArtifacts.EXTERNAL_FILE}：{\"dirs\": [\"/abs/dir\"]}")
        return if (e.specErrors.isEmpty()) ExitCode.OK else ExitCode.USAGE
    }

    private fun execArchived(ctx: RunContext, e: Extension, args: List<String>): Int =
        ExtArtifacts.runInSession(e, env(ctx), ctx.archive, ctx.sessionRoot, ctx.options.str("device")) { env ->
            Extensions.exec(e, args, env)
        }

    private fun env(ctx: RunContext): Map<String, String> = Extensions.envOf(
        hdc = ctx.env.hdc.argv0().takeIf { it.isNotBlank() },
        llvm = ctx.env.llvmAddr2line.argv0().takeIf { it.isNotBlank() },
        device = ctx.options.str("device"),
        sessionRoot = ctx.sessionRoot,
        json = ctx.out.jsonMode,
        ascii = ctx.out.ascii,
    )
}
