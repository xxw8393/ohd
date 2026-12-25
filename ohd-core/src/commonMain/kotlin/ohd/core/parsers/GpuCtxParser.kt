package ohd.core.parsers

/**
 * `hidumper -s RenderService -a dumpGpuMem` 的 GPU Memory 段解析（实测 API 27.x 格式）：
 *
 *   GPU Memory:
 *   hvgr0                 402642
 *     kmd-ctx_208_VK_Rosen      15600       4624       1353       1353
 *     kmd-ctx_204_GLCL_UNKNOWN   4624       4624     388317     388317
 *     kmd-ctx_0          0          0         15         15
 *
 * 4 列数值仅第 3 列口径已标定：各 ctx 第 3 列求和精确等于 hvgr0 总值 → 该列 = 实际占用。
 * 其余 3 列口径未定（华为闭源 GPU 驱动），以 raw 保留、勿臆断。
 * ctx 名后缀 = 上下文类型：VK_Rosen / VK_UNKNOWN / GLCL_UNKNOWN（GLES client）。
 */
data class GpuCtxRow(
    val ctx: String,     // kmd-ctx_N_TYPE
    val type: String,    // VK_Rosen / VK_UNKNOWN / GLCL_UNKNOWN / (bare)
    val usedKb: Long,    // 第 3 列，求和 = hvgr0
    val raw: List<Long>, // 完整 4 列原值（口径未定项保留）
)

data class GpuCtxReport(val totalKb: Long, val rows: List<GpuCtxRow>)

object GpuCtxParser {
    private val TYPE_RE = Regex("""kmd-ctx_\d+_(.+)""")

    fun parse(raw: String): GpuCtxReport {
        val lines = raw.lines()
        val memIdx = lines.indexOfFirst { it.trim() == "GPU Memory:" }
        if (memIdx < 0) return GpuCtxReport(0, emptyList())
        val rows = mutableListOf<GpuCtxRow>()
        var totalKb = 0L
        for (i in memIdx + 1 until lines.size) {
            val t = lines[i].trim()
            if (t.isEmpty()) continue
            if (t.startsWith("-") || t.startsWith("[")) break
            val tokens = t.split(Regex("\\s+"))
            if (tokens[0] == "hvgr0" && tokens.size >= 2) {
                totalKb = tokens[1].toLongOrNull() ?: 0L
            } else if (tokens[0].startsWith("kmd-ctx") && tokens.size >= 5) {
                val vals = tokens.drop(1).take(4).map { it.toLongOrNull() ?: 0L }
                val type = TYPE_RE.find(tokens[0])?.groupValues?.get(1) ?: "(bare)"
                rows += GpuCtxRow(tokens[0], type, vals[2], vals)
            }
        }
        return GpuCtxReport(totalKb, rows)
    }
}
