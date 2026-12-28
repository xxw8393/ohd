package ohd.core.symbol

/**
 * 人读版符号化结果：原始崩溃文本逐行保留，在每个已处理的 native 帧下方插一行 `-> 函数 at 文件:行`。
 *
 * 原文不改写，是为了让它仍能和设备上的故障日志逐行对照、被现有工具再次解析；
 * 缺 so 的帧（多为系统库）不标注，否则整屏都是噪声。
 */
object SymbolizedText {

    fun render(raw: String, resolved: List<Symbolizer.Resolved>, header: List<String> = emptyList()): String {
        val sb = StringBuilder()
        header.forEach { sb.append("# ").append(it).append('\n') }
        if (header.isNotEmpty()) sb.append('\n')

        // resolved 与 CrashParser 同序扫描原文得到，按顺序逐个对上即可；
        // 同一帧文本会在不同线程重复出现，不能按内容查表
        var k = 0
        for (line in raw.lines()) {
            sb.append(line).append('\n')
            val r = resolved.getOrNull(k) ?: continue
            if (line.trim() != r.frame.raw) continue
            k += 1
            annotation(r)?.let { text ->
                val indent = line.takeWhile { it == ' ' || it == '\t' }
                sb.append(indent).append("    -> ").append(text).append('\n')
            }
        }
        return sb.toString()
    }

    private fun annotation(r: Symbolizer.Resolved): String? {
        if (r.note == "MISSING_SO") return null
        val fn = r.function ?: return "[${r.note ?: "NO_SYMBOL"}]"
        val sym = if (r.location != null) "$fn at ${r.location}" else fn
        return if (r.note != null) "$sym  [${r.note}，符号可能错位]" else sym
    }
}
