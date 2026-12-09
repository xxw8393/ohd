package ohd.core.actions

import ohd.core.parsers.LayoutNode
import ohd.core.parsers.Rect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LayoutDriftTest {

    private fun node(
        text: String? = null,
        id: String? = null,
        type: String? = "Text",
        description: String? = null,
        bounds: Rect? = Rect(0, 0, 100, 50),
        visible: Boolean = true,
        depth: Int = 1,
        children: List<LayoutNode> = emptyList(),
    ) = LayoutNode(
        text = text,
        id = id,
        type = type,
        description = description,
        bounds = bounds,
        clickable = false,
        enabled = true,
        visible = visible,
        bundleName = "com.example.app",
        depth = depth,
        children = children,
    )

    private val portraitRoot = node(bounds = Rect(0, 0, 1280, 2832), depth = 0)
    private val landscapeRoot = node(bounds = Rect(0, 0, 2832, 1280), depth = 0)
    private val squareRoot = node(bounds = Rect(0, 0, 1000, 1000), depth = 0)

    @Test
    fun orientationFromUnionBounds() {
        assertEquals(ScreenOrientation.PORTRAIT, LayoutDrift.orientationOf(listOf(portraitRoot)))
        assertEquals(ScreenOrientation.LANDSCAPE, LayoutDrift.orientationOf(listOf(landscapeRoot)))
        assertEquals(ScreenOrientation.SQUARE, LayoutDrift.orientationOf(listOf(squareRoot)))
    }

    @Test
    fun orientationUsesDeepestBoundsUnion() {
        // 根容器尺寸横跨全屏，横竖屏判定必须看整棵树的最大包围盒，而不是第一个节点的
        val child = node(bounds = Rect(0, 0, 2832, 1280), depth = 1)
        val root = node(bounds = null, depth = 0, children = listOf(child))
        assertEquals(ScreenOrientation.LANDSCAPE, LayoutDrift.orientationOf(listOf(root)))
    }

    @Test
    fun orientationUnknownWithoutBounds() {
        val root = node(bounds = null, depth = 0)
        assertEquals(ScreenOrientation.UNKNOWN, LayoutDrift.orientationOf(listOf(root)))
        assertTrue(!ScreenOrientation.UNKNOWN.comparable)
        assertTrue(ScreenOrientation.PORTRAIT.comparable)
    }

    @Test
    fun nodeKeysSkipInvisibleAndIgnoreBounds() {
        val nodes = listOf(
            node(text = "登录", bounds = Rect(0, 0, 100, 50), depth = 1),
            node(text = "隐藏", bounds = Rect(0, 60, 100, 110), visible = false, depth = 1),
        )
        val keys = LayoutDrift.nodeKeys(listOf(node(bounds = portraitRoot.bounds, depth = 0, children = nodes)))
        // 根 + 可见子节点；不可见节点不参与
        assertEquals(2, keys.size)
        // 坐标不同但内容相同 → key 相同（否则轻微滚动会报全变）
        val moved = LayoutDrift.keyOf(node(text = "登录", bounds = Rect(0, 500, 100, 550), depth = 1))
        assertTrue(keys.contains(moved))
    }

    @Test
    fun numericTextNormalized() {
        val a = LayoutDrift.keyOf(node(text = "12:30", depth = 2))
        val b = LayoutDrift.keyOf(node(text = "12:31", depth = 2))
        assertEquals(a, b)
    }

    @Test
    fun compareCountsBothSides() {
        val base = listOf("a", "b", "b", "c")
        val cur = listOf("a", "b", "d")
        val st = LayoutDrift.compare(base, cur)
        assertEquals(4, st.baseCount)
        assertEquals(3, st.curCount)
        // 基线多一个 b 和一个 c，当前多一个 d → 3 个不一致，分母取较大侧 4
        assertEquals(3, st.changedCount)
        assertEquals(75.0, st.pct)
        assertEquals(listOf("b", "c"), st.onlyBase)
        assertEquals(listOf("d"), st.onlyCur)
        assertTrue(!st.same)
    }

    @Test
    fun compareIdenticalIsSame() {
        val keys = listOf("a", "b", "c")
        val st = LayoutDrift.compare(keys, keys)
        assertEquals(0, st.changedCount)
        assertEquals(0.0, st.pct)
        assertTrue(st.same)
    }

    @Test
    fun compareEmptyBoth() {
        val st = LayoutDrift.compare(emptyList(), emptyList())
        assertEquals(0, st.changedCount)
        assertEquals(0.0, st.pct)
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val keys = listOf("1|Text||登录|", "2|Button|ok||确定")
        val text = LayoutDrift.encode(ScreenOrientation.PORTRAIT, keys)
        assertEquals(keys, LayoutDrift.decode(text, ScreenOrientation.PORTRAIT))
    }

    @Test
    fun decodeRejectsOtherOrientation() {
        val text = LayoutDrift.encode(ScreenOrientation.PORTRAIT, listOf("1|Text||登录|"))
        // 横竖屏是两套布局，方向不符就当没有基线
        assertNull(LayoutDrift.decode(text, ScreenOrientation.LANDSCAPE))
        assertNull(LayoutDrift.decode("1|Text||登录|", ScreenOrientation.PORTRAIT))
    }

    @Test
    fun sampleLinesCappedAndPrefixed() {
        val st = LayoutDrift.compare(listOf("1|Text||a|"), listOf("1|Text||b|", "1|Text||c|"))
        val lines = LayoutDrift.sampleLines(st, limit = 1)
        assertEquals(1, lines.size)
        assertTrue(lines[0].startsWith("+ ") || lines[0].startsWith("- "))
    }
}
