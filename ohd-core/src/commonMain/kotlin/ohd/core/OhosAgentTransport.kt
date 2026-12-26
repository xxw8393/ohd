package ohd.core

import ohd.platform.Mutex

/**
 * 鸿蒙设备侧常驻通道抽象（长连接 / daemon / agent）。
 *
 * 设计目的：
 * - 高频操作（`dumpLayout`、`tap`、`swipe`、`key`、`screenshot`）优先走复用长连接，
 *   消除每次 `hdc` 进程冷启动、设备端 `uitest` 进程启停与落盘 `file recv` 的固定开销。
 * - 低频操作（`hilog`、`aa dump`、`hidumper`、`install` 等）仍走 [Hdc] 子进程。
 * - 任一调用失败或返回 `null` 时，调用方自动回退到现有 [Hdc] 子进程路径。
 *
 * 后端可替换：
 * 1. 系统自带 `uitest start-daemon singleness`（零额外推包依赖）；
 * 2. `uitest-sdk` / `agent.so`（支持端侧节点裁剪、H.264 投流等更低延迟能力）。
 */
interface OhosAgentTransport {
    /** 后端名称，用于日志与诊断输出（如 `"uitest-daemon"` / `"uitest-sdk"`）。 */
    val name: String

    /** 当前长连接是否可用。 */
    val isAlive: Boolean

    /**
     * 获取当前 UI 布局树 JSON 字符串。
     * 返回 `null` 表示本次不支持或失败，调用方应回退到 `hdc shell uitest dumpLayout`。
     */
    fun dumpLayout(
        bundle: String? = null,
        displayId: Int? = null,
        timeoutMs: Long = 10_000,
    ): String?

    /** 点击坐标 `(x, y)`。返回 `true` 表示已由常驻通道完成。 */
    fun tap(x: Int, y: Int, timeoutMs: Long = 5_000): Boolean = false

    /** 从 `(x1, y1)` 滑动到 `(x2, y2)`。返回 `true` 表示已由常驻通道完成。 */
    fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        velocity: Int = 600,
        timeoutMs: Long = 5_000,
    ): Boolean = false

    /** 发送按键事件。返回 `true` 表示已由常驻通道完成。 */
    fun key(keyCode: String, timeoutMs: Long = 5_000): Boolean = false

    /** 抓取当前屏幕 PNG 字节。返回 `null` 表示不支持或失败，调用方应回退。 */
    fun screenshotPng(displayId: Int? = null, timeoutMs: Long = 10_000): ByteArray? = null

    /** 关闭并释放长连接资源。 */
    fun close() {}
}

/**
 * 按设备 [Hdc.connectKey] 维护的 [OhosAgentTransport] 注册表。
 * 保持线程安全，不主动建立连接；由上层（如 `ensureOhosA11yClient` 或扩展）注册/注销。
 */
object OhosAgentTransports {
    private val lock = Mutex()
    private val byKey = mutableMapOf<String, OhosAgentTransport>()

    private fun keyOf(hdc: Hdc): String = hdc.connectKey?.trim().orEmpty()

    fun get(hdc: Hdc): OhosAgentTransport? {
        if (hdc.kind != DeviceKind.OHOS) return null
        val key = keyOf(hdc)
        return lock.withLock {
            val t = byKey[key]
            if (t != null && !t.isAlive) {
                byKey.remove(key)
                null
            } else {
                t
            }
        }
    }

    fun register(hdc: Hdc, transport: OhosAgentTransport) {
        if (hdc.kind != DeviceKind.OHOS) return
        val key = keyOf(hdc)
        val prev = lock.withLock { byKey.put(key, transport) }
        if (prev != null && prev !== transport) {
            runCatching { prev.close() }
        }
    }

    fun unregister(hdc: Hdc) {
        val key = keyOf(hdc)
        val prev = lock.withLock { byKey.remove(key) }
        if (prev != null) {
            runCatching { prev.close() }
        }
    }

    fun closeAll() {
        val all = lock.withLock {
            val copy = byKey.values.toList()
            byKey.clear()
            copy
        }
        all.forEach { runCatching { it.close() } }
    }
}
