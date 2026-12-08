package ohd.core

/**
 * 命令行拼写纠错：编辑距离 + 少量同义词。
 *
 * 只用于**提示**，从不自动改写用户输入——猜错时静默替换比报错更难排查。
 * 目标是让「不看 usage 盲敲」的人第一次敲错后能立刻看到正确写法。
 */
object Suggest {

    /** 能力名同义词：左边是常见误写/口语，右边是真实能力名。 */
    private val capSynonyms = mapOf(
        "screenshot" to "shot",
        "screencap" to "shot",
        "screen" to "shot",
        "capture" to "shot",
        "pic" to "shot",
        "image" to "shot",
        "device" to "devices",
        "dev" to "devices",
        "logcat" to "log",
        "logs" to "log",
        "ui" to "tree",
        "nodes" to "tree",
        "crashlog" to "crash",
        "symbolize" to "sym",
        "symbol" to "sym",
        "monkeytest" to "monkey",
        "random" to "monkey",
        "memory" to "mem",
        "performance" to "cpu",
    )

    /** 选项同义词：左边是常见误写，右边是真实选项名。 */
    private val optionSynonyms = mapOf(
        "text" to "grep",
        "txt" to "grep",
        "keyword" to "grep",
        "query" to "grep",
        "search" to "grep",
        "label" to "grep",
        "pattern" to "grep",
        "regex" to "grep",
        "re" to "grep",
        "match" to "grep",
        "filter" to "grep",
        "app" to "bundle",
        "application" to "bundle",
        "pkg" to "bundle",
        "package" to "bundle",
        "output" to "out",
        "output-file" to "out",
        "path" to "out",
        "filepath" to "out",
        "timeout-ms" to "timeout",
        "wait" to "timeout",
    )

    /** 给未知能力名找最可能的候选；找不到就返回 null。 */
    fun forCapability(input: String, candidates: Collection<String>): String? =
        closest(input, candidates, capSynonyms)

    /** 给未知选项名找最可能的候选（input 不带前导 `--`）。 */
    fun forOption(input: String, candidates: Collection<String>): String? =
        closest(input, candidates, optionSynonyms)

    /** 子命令同义词：短名字（ls）编辑距离容不下，只能靠同义词表。 */
    private val subSynonyms = mapOf(
        "ls" to "list",
        "lst" to "list",
        "rm" to "clear",
        "del" to "clear",
        "delete" to "clear",
        "exec" to "run",
    )

    /** 给未知子命令找最可能的候选。 */
    fun forSubcommand(input: String, candidates: Collection<String>): String? =
        closest(input, candidates, subSynonyms)

    private fun closest(
        input: String,
        candidates: Collection<String>,
        synonyms: Map<String, String>,
    ): String? {
        val needle = input.trim().lowercase()
        if (needle.isEmpty()) return null
        synonyms[needle]?.let { syn -> if (syn in candidates) return syn }

        var best: String? = null
        var bestDistance = Int.MAX_VALUE
        for (candidate in candidates) {
            val d = levenshtein(needle, candidate.lowercase())
            if (d < bestDistance) {
                bestDistance = d
                best = candidate
            }
        }
        // 短名字只容 1 个字符误差，否则 "ls" 会被建议成任何两字命令
        val tolerance = when {
            needle.length <= 3 -> 1
            needle.length <= 6 -> 2
            else -> 3
        }
        return best?.takeIf { bestDistance <= tolerance }
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }
}
