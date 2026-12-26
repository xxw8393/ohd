package ohd.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ohd.platform.Mutex
import ohd.platform.TcpSocket
import ohd.platform.readExact

/**
 * 基于 `hdc fport` + [TcpSocket] 的鸿蒙 `uitest start-daemon singleness` 长连接实现。
 *
 * 特点：
 * - 零额外推包依赖，复用系统自带的 `uitest` daemon。
 * - `ohd-core` 纯 KMP 实现，通过 [TcpSocket] 同时支持 **JVM** 与 **Native（macOS arm64 / Linux x64）**。
 * - 帧协议：4 字节大端长度前缀 + UTF-8 JSON 载荷；任意异常/超时会标记断连，由调用方自动回退 `hdc` 子进程。
 *
 * 端口约定：
 * - 默认设备侧端口 `8012`（HarmonyOS `uitest` daemon 常用 RPC 端口），可通过环境变量或参数覆盖。
 */
class UitestDaemonTransport internal constructor(
    override val name: String,
    private val socket: TcpSocket,
    private val host: String,
    private val localPort: Int,
) : OhosAgentTransport {

    private val lock = Mutex()
    private var closed = false
    private var seq = 1L

    override val isAlive: Boolean
        get() = !closed && socket.isOpen

    private fun nextId(): Long = seq++

    /**
     * 发送一条 JSON 请求并读取对应响应。
     * 帧格式：`[uint32_be length][UTF-8 JSON bytes]`。
     */
    private fun call(method: String, params: JsonObject, timeoutMs: Long): JsonObject? {
        if (!isAlive) return null
        return lock.withLock {
            if (!isAlive) return@withLock null
            try {
                socket.setReadTimeout(timeoutMs)
                val req = buildJsonObject {
                    put("id", nextId())
                    put("method", method)
                    put("params", params)
                }.toString().encodeToByteArray()

                val header = ByteArray(4)
                header[0] = ((req.size ushr 24) and 0xFF).toByte()
                header[1] = ((req.size ushr 16) and 0xFF).toByte()
                header[2] = ((req.size ushr 8) and 0xFF).toByte()
                header[3] = (req.size and 0xFF).toByte()

                socket.writeAll(header)
                socket.writeAll(req)

                val respHeader = socket.readExact(4)
                val respLen = ((respHeader[0].toInt() and 0xFF) shl 24) or
                    ((respHeader[1].toInt() and 0xFF) shl 16) or
                    ((respHeader[2].toInt() and 0xFF) shl 8) or
                    (respHeader[3].toInt() and 0xFF)
                if (respLen <= 0 || respLen > MAX_FRAME_BYTES) {
                    closeLocked()
                    return@withLock null
                }

                val respBytes = socket.readExact(respLen)
                val text = respBytes.decodeToString()
                val elem: JsonElement = json.parseToJsonElement(text)
                elem.jsonObject
            } catch (_: Throwable) {
                closeLocked()
                null
            }
        }
    }

    override fun dumpLayout(bundle: String?, displayId: Int?, timeoutMs: Long): String? {
        val params = buildJsonObject {
            if (!bundle.isNullOrBlank()) put("bundleName", bundle)
            if (displayId != null) put("displayId", displayId)
        }
        val resp = call("dumpLayout", params, timeoutMs) ?: return null
        val result = resp["result"] ?: return null
        return when {
            result is JsonNull -> null
            result is JsonPrimitive && result.isString -> result.contentOrNull
            else -> result.toString()
        }
    }

    override fun tap(x: Int, y: Int, timeoutMs: Long): Boolean {
        val params = buildJsonObject {
            put("x", x)
            put("y", y)
        }
        val resp = call("click", params, timeoutMs) ?: return false
        return resp["error"] == null
    }

    override fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        velocity: Int,
        timeoutMs: Long,
    ): Boolean {
        val params = buildJsonObject {
            put("fromX", x1)
            put("fromY", y1)
            put("toX", x2)
            put("toY", y2)
            put("speed", velocity)
        }
        val resp = call("swipe", params, timeoutMs) ?: return false
        return resp["error"] == null
    }

    override fun key(keyCode: String, timeoutMs: Long): Boolean {
        val params = buildJsonObject {
            put("keyCode", keyCode)
        }
        val resp = call("triggerKey", params, timeoutMs) ?: return false
        return resp["error"] == null
    }

    override fun screenshotPng(displayId: Int?, timeoutMs: Long): ByteArray? {
        val params = buildJsonObject {
            if (displayId != null) put("displayId", displayId)
            put("format", "png")
        }
        val resp = call("screenCap", params, timeoutMs) ?: return null
        val result = resp["result"] ?: return null
        if (result !is JsonPrimitive || !result.isString) return null
        val b64 = result.contentOrNull ?: return null
        return decodeBase64OrNull(b64)
    }

    private fun closeLocked() {
        if (!closed) {
            closed = true
            socket.close()
        }
    }

    override fun close() {
        lock.withLock { closeLocked() }
    }

    companion object {
        const val DEFAULT_DEVICE_PORT = 8012
        const val DEFAULT_LOCAL_PORT = 18012
        private const val LOCAL_PORT_RANGE_START = 18000
        private const val LOCAL_PORT_RANGE_SIZE = 10_000
        private const val MAX_FRAME_BYTES = 32 * 1024 * 1024

        private val json = Json { ignoreUnknownKeys = true }

        /** 按设备 [connectKey] 稳定映射到 `18000..27999`，避免多设备并发时共用 `18012` 冲突。 */
        internal fun localPortFor(connectKey: String?): Int {
            val key = connectKey?.trim().orEmpty()
            if (key.isEmpty()) return DEFAULT_LOCAL_PORT
            var h = 2166136261L
            for (ch in key) {
                h = (h xor ch.code.toLong()) * 16777619L
            }
            val positive = (h and 0x7FFF_FFFFL)
            return LOCAL_PORT_RANGE_START + (positive % LOCAL_PORT_RANGE_SIZE).toInt()
        }

        /**
         * 尝试通过 `hdc fport tcp:<localPort> tcp:<devicePort>` 建立并注册长连接。
         * 未显式指定 [localPort] 时，按设备 [Hdc.connectKey] 分配端口，避免多设备冲突。
         * 失败时静默返回 `null`，调用方继续使用原有 `hdc` 子进程通道。
         */
        fun connectViaFport(
            hdc: Hdc,
            localPort: Int = localPortFor(hdc.connectKey),
            devicePort: Int = DEFAULT_DEVICE_PORT,
            host: String = "127.0.0.1",
            connectTimeoutMs: Long = 2_000,
        ): UitestDaemonTransport? {
            if (hdc.kind != DeviceKind.OHOS) return null
            val fport = runCatching {
                hdc.run(listOf("fport", "tcp:$localPort", "tcp:$devicePort"), 5_000)
            }.getOrNull() ?: return null
            if (!fport.ok) return null

            val sock = runCatching {
                TcpSocket.connect(host, localPort, connectTimeoutMs)
            }.getOrNull() ?: return null

            val transport = UitestDaemonTransport(
                name = "uitest-daemon",
                socket = sock,
                host = host,
                localPort = localPort,
            )
            OhosAgentTransports.register(hdc, transport)
            return transport
        }

        /** 轻量 Base64 解码，避免引入平台依赖。 */
        internal fun decodeBase64OrNull(input: String): ByteArray? {
            val clean = input.filter { !it.isWhitespace() }
            if (clean.isEmpty()) return ByteArray(0)
            val table = IntArray(128) { -1 }
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".forEachIndexed { idx, c ->
                table[c.code] = idx
            }
            val out = ByteArray((clean.length * 3) / 4)
            var outLen = 0
            var buf = 0
            var bits = 0
            for (ch in clean) {
                if (ch == '=') break
                val code = ch.code
                val v = if (code < 128) table[code] else -1
                if (v < 0) return null
                buf = (buf shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    if (outLen >= out.size) return null
                    out[outLen++] = ((buf shr bits) and 0xFF).toByte()
                }
            }
            return if (outLen == out.size) out else out.copyOf(outLen)
        }
    }
}
