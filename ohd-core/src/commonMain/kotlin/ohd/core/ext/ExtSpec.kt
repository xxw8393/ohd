package ohd.core.ext

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 扩展的产物收集声明，写在脚本头部注释里（与 `@ohd 一行说明` 同一处）：
 *
 * ```
 * # @ohd-collect <类别> <glob> [<glob>...]
 * # @ohd-ignore <glob> [<glob>...]
 * ```
 *
 * 类别决定 bundle 怎么用它：见 [CATEGORIES]。glob 相对产物目录；不含 `/` 时匹配任意层的文件名；
 * `*` 不跨目录，`**` 跨目录，`?` 单字符。同一文件命中多条时取先声明的。
 * 没声明的文件按 `other` 原样收进 `ext/<会话名>/`，不计入完备性。
 */
data class ExtSpec(val rules: List<Rule>, val ignore: List<String>) {
    data class Rule(val category: String, val globs: List<String>)

    val declared: Boolean get() = rules.isNotEmpty() || ignore.isNotEmpty()

    /** null = 声明为忽略。 */
    fun categoryOf(relPath: String): String? {
        if (ignore.any { matches(it, relPath) }) return null
        return rules.firstOrNull { r -> r.globs.any { matches(it, relPath) } }?.category ?: OTHER
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("collect", buildJsonArray {
            rules.forEach { r ->
                add(buildJsonObject {
                    put("category", r.category)
                    put("globs", buildJsonArray { r.globs.forEach { add(JsonPrimitive(it)) } })
                })
            }
        })
        put("ignore", buildJsonArray { ignore.forEach { add(JsonPrimitive(it)) } })
    }

    companion object {
        const val OTHER = "other"

        /** 类别 → 在证据包里的作用。 */
        val CATEGORIES: Map<String, String> = linkedMapOf(
            "log" to "应用日志：计入完备性「应用日志窗口」",
            "metrics" to "指标时间序列：计入完备性「指标时间序列」",
            "crash" to "崩溃原文：与其它会话的崩溃按故障名去重，收进 crash/",
            "frames" to "截图：计入完备性「界面截图帧」",
            "report" to "扩展自己的分析报告：在 README / report.md 里列出",
            OTHER to "其它：原样收进 ext/<会话名>/",
        )

        val EMPTY = ExtSpec(emptyList(), emptyList())

        private val COLLECT_RE = Regex("""^\s*(?:#|//|rem\b|--)\s*@ohd-collect\s+(\S+)\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val IGNORE_RE = Regex("""^\s*(?:#|//|rem\b|--)\s*@ohd-ignore\s+(.+)$""", RegexOption.IGNORE_CASE)

        /** 解析头部注释；未知类别收集为错误，交给 `ohd ext check` 报，不影响执行。 */
        fun parse(headLines: List<String>): Pair<ExtSpec, List<String>> {
            val rules = mutableListOf<Rule>()
            val ignore = mutableListOf<String>()
            val errors = mutableListOf<String>()
            headLines.forEachIndexed { i, line ->
                COLLECT_RE.find(line)?.let { m ->
                    val cat = m.groupValues[1].lowercase()
                    val globs = m.groupValues[2].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    if (cat !in CATEGORIES) {
                        errors += "第 ${i + 1} 行：未知类别 $cat（可用：${CATEGORIES.keys.joinToString("/")}）"
                    } else {
                        rules += Rule(cat, globs)
                    }
                    return@forEachIndexed
                }
                IGNORE_RE.find(line)?.let { m ->
                    ignore += m.groupValues[1].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                }
            }
            return ExtSpec(rules, ignore) to errors
        }

        fun fromJson(o: JsonElement?): ExtSpec? {
            val obj = o as? JsonObject ?: return null
            fun strs(e: JsonElement?) = (e as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            val rules = (obj["collect"] as? JsonArray).orEmpty().mapNotNull { r ->
                val ro = r as? JsonObject ?: return@mapNotNull null
                val cat = (ro["category"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                Rule(cat, strs(ro["globs"]))
            }
            return ExtSpec(rules, strs(obj["ignore"]))
        }

        fun matches(glob: String, relPath: String): Boolean {
            val path = relPath.replace('\\', '/')
            val target = if ('/' in glob) path else path.substringAfterLast('/')
            return globRegex(glob).matches(target)
        }

        private fun globRegex(glob: String): Regex {
            val sb = StringBuilder()
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when {
                    c == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> {
                        // `**/` 可匹配零层目录
                        if (i + 2 < glob.length && glob[i + 2] == '/') { sb.append("(?:.*/)?"); i += 2 } else { sb.append(".*"); i++ }
                    }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    else -> sb.append(Regex.escape(c.toString()))
                }
                i++
            }
            return Regex(sb.toString(), RegexOption.IGNORE_CASE)
        }
    }
}
