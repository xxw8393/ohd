package ohd.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ohd.platform.TcpSocket
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [UitestDaemonTransport] 单元与异常路径测试（JVM 本地回环 mock server）。
 */
class UitestDaemonTransportTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun withMockServer(
        handler: (method: String, id: String, out: DataOutputStream) -> Unit,
        block: (UitestDaemonTransport) -> Unit,
    ) {
        val server = ServerSocket(0)
        val port = server.localPort
        val th = thread(isDaemon = true) {
            runCatching {
                server.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    val output = DataOutputStream(client.getOutputStream())
                    while (!client.isClosed) {
                        val len = runCatching { input.readInt() }.getOrNull() ?: break
                        val reqBytes = ByteArray(len)
                        input.readFully(reqBytes)
                        val obj = json.parseToJsonElement(reqBytes.decodeToString()).jsonObject
                        val id = obj["id"]?.jsonPrimitive?.content ?: "0"
                        val method = obj["method"]?.jsonPrimitive?.content ?: ""
                        handler(method, id, output)
                    }
                }
            }
        }
        try {
            val sock = TcpSocket.connect("127.0.0.1", port, connectTimeoutMs = 2_000)
            val transport = UitestDaemonTransport("mock-uitest", sock, "127.0.0.1", port)
            block(transport)
            transport.close()
        } finally {
            runCatching { server.close() }
            th.join(1_000)
        }
    }

    private fun sendJson(out: DataOutputStream, text: String) {
        val bytes = text.encodeToByteArray()
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    @Test
    fun allOperationsHappyPath() {
        val pngBytes = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        val b64 = java.util.Base64.getEncoder().encodeToString(pngBytes)

        withMockServer(handler = { method, id, out ->
            when (method) {
                "dumpLayout" -> sendJson(out, """{"id":$id,"result":{"attributes":{"type":"Root"}}}""")
                "click", "swipe", "triggerKey" -> sendJson(out, """{"id":$id,"result":"ok"}""")
                "screenCap" -> sendJson(out, """{"id":$id,"result":"$b64"}""")
                else -> sendJson(out, """{"id":$id,"error":"unknown"}""")
            }
        }) { t ->
            assertTrue(t.isAlive)
            val layout = t.dumpLayout(bundle = "com.example.app")
            assertNotNull(layout)
            assertTrue(layout.contains("Root"))

            assertTrue(t.tap(100, 200))
            assertTrue(t.swipe(10, 20, 300, 400, 800))
            assertTrue(t.key("Back"))

            val shot = t.screenshotPng()
            assertNotNull(shot)
            assertContentEquals(pngBytes, shot)
        }
    }

    @Test
    fun errorFieldReturnsFalse() {
        withMockServer(handler = { _, id, out ->
            sendJson(out, """{"id":$id,"error":"device busy"}""")
        }) { t ->
            assertFalse(t.tap(1, 2))
            assertFalse(t.swipe(1, 2, 3, 4))
            assertFalse(t.key("Home"))
            assertNull(t.dumpLayout())
            assertNull(t.screenshotPng())
            assertTrue(t.isAlive)
        }
    }

    @Test
    fun invalidFrameLengthClosesTransport() {
        withMockServer(handler = { _, _, out ->
            out.writeInt(-1)
            out.flush()
        }) { t ->
            assertNull(t.dumpLayout())
            assertFalse(t.isAlive)
        }
    }

    @Test
    fun invalidJsonClosesTransport() {
        withMockServer(handler = { _, _, out ->
            sendJson(out, "{not-valid-json")
        }) { t ->
            assertNull(t.dumpLayout())
            assertFalse(t.isAlive)
        }
    }

    @Test
    fun decodeBase64EdgeCases() {
        val raw = "ohd-test!".encodeToByteArray()
        val encoded = java.util.Base64.getEncoder().encodeToString(raw)
        assertContentEquals(raw, UitestDaemonTransport.decodeBase64OrNull(encoded))
        assertContentEquals(raw, UitestDaemonTransport.decodeBase64OrNull("  $encoded\n "))
        assertContentEquals(ByteArray(0), UitestDaemonTransport.decodeBase64OrNull(""))
        assertNull(UitestDaemonTransport.decodeBase64OrNull("@@@invalid@@@"))
    }
}
