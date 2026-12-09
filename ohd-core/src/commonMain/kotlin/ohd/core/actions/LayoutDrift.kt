package ohd.core.actions

import ohd.core.parsers.LayoutNode
import kotlin.math.abs

/**
 * 布局漂移判定：把「节点树变了」这件事量化成百分比，并先按横竖屏分桶。
 *
 * 横竖屏的布局本来就不一样（控件换行、列表改列数），拿竖屏基线去比横屏必然 100% 不一致，
 * 所以基线必须按方向分别存、分别比；方向只能从几何推断——dumpLayout 的 JSON 里没有
 * rotation 字段，全屏包围盒的长宽比是唯一信号。
 *
 * 比较的是「节点内容」而不是坐标：坐标在小幅滚动、状态栏高度变化时本来就会飘，
 * 拿坐标当身份会让每次检查都报全变。见 [nodeKeys]。
 */
enum class ScreenOrientation(val key: String) {
    PORTRAIT("portrait"),
    LANDSCAPE("landscape"),

    /** 接近正方形（折叠屏展开、小窗）：单独一桶，不与横/竖屏互相比较。 */
    SQUARE("square"),

    /** 一个带有效包围盒的节点都没有：不比较，也不落基线。 */
    UNKNOWN("unknown"),
    ;

    val comparable: Boolean get() = this != UNKNOWN
}

/** 一次基线比较的结果。[pct] 是「不一致节点数 / 两侧较大节点数」的百分比。 */
data class DriftStat(
    val baseCount: Int,
    val curCount: Int,
    val changedCount: Int,
    val pct: Double,
    val onlyBase: List<String>,
    val onlyCur: List<String>,
) {
    val same: Boolean get() = changedCount == 0
}

object LayoutDrift {
    /** 长宽比落在 1±[ASPECT_TOL] 内视为正方形。 */
    const val ASPECT_TOL = 0.08

    /** 节点 key 里各字段的截断长度：够区分，又不至于让基线文件膨胀。 */
    private const val FIELD_MAX = 40

    private val PUNCT = Regex("[\\s\\u00A0]+")

    /** 从节点树几何推断屏幕方向。全屏包围盒 = 所有节点包围盒的并集。 */
    fun orientationOf(roots: List<LayoutNode>): ScreenOrientation {
        var maxRight = Int.MIN_VALUE
        var maxBottom = Int.MIN_VALUE
        for (n in roots.flatAll()) {
            val b = n.bounds ?: continue
            if (b.right > maxRight) maxRight = b.right
            if (b.bottom > maxBottom) maxBottom = b.bottom
        }
        if (maxRight <= 0 || maxBottom <= 0) return ScreenOrientation.UNKNOWN
        val w = maxRight.toDouble()
        val h = maxBottom.toDouble()
        if (w <= 0 || h <= 0) return ScreenOrientation.UNKNOWN
        val ratio = w / h
        return when {
            abs(ratio - 1.0) <= ASPECT_TOL -> ScreenOrientation.SQUARE
            ratio > 1.0 -> ScreenOrientation.LANDSCAPE
            else -> ScreenOrientation.PORTRAIT
        }
    }

    /**
     * 参与比较的节点身份列表（多重集，顺序无关，重复保留）。
     *
     * 只取可见节点；key 由深度 + 类型 + id + 文本 + 描述组成，不含坐标。
     * 纯数字与空白做归一（时间、计数每轮都变，不能算漂移）。
     */
    fun nodeKeys(roots: List<LayoutNode>): List<String> = buildList {
        for (n in roots.flatAll()) {
            if (!n.visible) continue
            add(keyOf(n))
        }
    }

    fun keyOf(n: LayoutNode): String {
        val type = norm(n.type)
        val id = norm(n.id)
        val text = norm(n.text)
        val desc = norm(n.description)
        return "${n.depth}|$type|$id|$text|$desc"
    }

    /** 多重集差分：两侧各自多出来的节点都算「不一致」，[DriftStat.pct] 以较大一侧为分母。 */
    fun compare(base: List<String>, cur: List<String>): DriftStat {
        if (base.isEmpty() && cur.isEmpty()) return DriftStat(0, 0, 0, 0.0, emptyList(), emptyList())
        val bc = base.groupingBy { it }.eachCount()
        val cc = cur.groupingBy { it }.eachCount()
        var changed = 0
        val onlyBase = mutableListOf<String>()
        val onlyCur = mutableListOf<String>()
        for ((k, n) in bc) {
            val m = cc[k] ?: 0
            if (n > m) {
                changed += n - m
                onlyBase += k
            }
        }
        for ((k, n) in cc) {
            val m = bc[k] ?: 0
            if (n > m) {
                changed += n - m
                onlyCur += k
            }
        }
        val denom = maxOf(base.size, cur.size).coerceAtLeast(1)
        return DriftStat(
            baseCount = base.size,
            curCount = cur.size,
            changedCount = changed,
            pct = changed * 100.0 / denom,
            onlyBase = onlyBase,
            onlyCur = onlyCur,
        )
    }

    /** 基线文件的行格式：首行 `#orientation=... nodes=N`，其后一行一个节点 key。 */
    fun encode(orientation: ScreenOrientation, keys: List<String>): String = buildString {
        append("#orientation=").append(orientation.key).append(" nodes=").append(keys.size).append('\n')
        for (k in keys) append(k).append('\n')
    }

    /** 解码基线；方向不符时返回 null（调用方据此当作「没有基线」重新落盘）。 */
    fun decode(text: String, expect: ScreenOrientation): List<String>? {
        val lines = text.lineSequence().toList()
        val head = lines.firstOrNull()?.takeIf { it.startsWith("#orientation=") } ?: return null
        val stored = head.removePrefix("#orientation=").substringBefore(' ').trim()
        if (stored != expect.key) return null
        return lines.drop(1).filter { it.isNotBlank() }
    }

    /** 报告里只展示少量样本，避免刷屏；多的用 count 概括。 */
    fun sampleLines(stat: DriftStat, limit: Int = 4): List<String> {
        val out = mutableListOf<String>()
        for (k in stat.onlyCur) {
            if (out.size >= limit) return out
            out += "+ " + readable(k)
        }
        for (k in stat.onlyBase) {
            if (out.size >= limit) return out
            out += "- " + readable(k)
        }
        return out
    }

    private fun readable(key: String): String {
        val parts = key.split('|')
        if (parts.size < 5) return key
        val depth = parts[0]
        val type = parts[1]
        val id = parts[2]
        val text = parts[3]
        val desc = parts[4]
        val label = when {
            id.isNotEmpty() -> id
            text.isNotEmpty() -> text
            desc.isNotEmpty() -> desc
            else -> ""
        }
        val tail = if (label.isEmpty()) type else "$type[$label]"
        return "d$depth $tail"
    }

    private fun norm(s: String?): String {
        if (s.isNullOrBlank()) return ""
        val t = PUNCT.replace(s.trim(), " ")
        if (t.isEmpty()) return ""
        if (t.all { it.isDigit() || it == ':' || it == ',' || it == '.' }) return "#"
        val cut = if (t.length > FIELD_MAX) t.substring(0, FIELD_MAX) else t
        return cut.replace('|', '/')
    }

    private fun List<LayoutNode>.flatAll(): List<LayoutNode> = buildList {
        for (r in this@flatAll) addAll(r.flatten())
    }
}
