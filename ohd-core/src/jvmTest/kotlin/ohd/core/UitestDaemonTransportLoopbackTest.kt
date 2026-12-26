package ohd.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ohd.platform.TcpSocket
import ohd.platform.readExact
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 本地回环测试：验证 JVM `TcpSocket` 与 4 字节大端长度头 + JSON 帧协议的端到端往返。
 *
 * 注意：该测试只衡量宿主侧协议/长连接开销，不代表鸿蒙真机 `uitest` 耗时。
 */
class UitestDaemonTransportLoopbackTest {

    @Test
    fun loopbackRoundTripAndLatency() {
        val json = Json { ignoreUnknownKeys = true }
        val server = ServerSocket(0)
        val port = server.localPort

        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    val output = DataOutputStream(client.getOutputStream())
                    while (!client.isClosed) {
                        val len = runCatching { input.readInt() }.getOrNull() ?: break
                        val reqBytes = ByteArray(len)
                        input.readFully(reqBytes)
                        val reqObj = json.parseToJsonElement(reqBytes.decodeToString()).jsonObject
                        val id = reqObj["id"]?.jsonPrimitive?.content ?: "0"
                        val method = reqObj["method"]?.jsonPrimitive?.content ?: ""

                        val respJson = when (method) {
                            "dumpLayout" -> """{"id":$id,"result":"{\"attributes\":{\"type\":\"Root\"},\"children\":[]}"}"""
                            "click", "swipe", "triggerKey" -> """{"id":$id,"result":"ok"}"""
                            else -> """{"id":$id,"error":"unknown method: $method"}"""
                        }
                        val respBytes = respJson.encodeToByteArray()
                        output.writeInt(respBytes.size)
                        output.write(respBytes)
                        output.flush()
                    }
                }
            }
        }

        try {
            val sock = TcpSocket.connect("127.0.0.1", port, connectTimeoutMs = 2_000)
            sock.setReadTimeout(2_000)
            assertTrue(sock.isOpen)

            val iterations = 50
            val startNs = System.nanoTime()
            for (i in 1..iterations) {
                val payload = """{"id":$i,"method":"dumpLayout","params":{}}""".encodeToByteArray()
                val hdr = byteArrayOf(
                    ((payload.size ushr 24) and 0xFF).toByte(),
                    ((payload.size ushr 16) and 0xFF).toByte(),
                    ((payload.size ushr 8) and 0xFF).toByte(),
                    (payload.size and 0xFF).toByte(),
                )
                sock.writeAll(hdr)
                sock.writeAll(payload)

                val rh = sock.readExact(4)
                val rlen = ((rh[0].toInt() and 0xFF) shl 24) or
                    ((rh[1].toInt() and 0xFF) shl 16) or
                    ((rh[2].toInt() and 0xFF) shl 8) or
                    (rh[3].toInt() and 0xFF)
                val resp = sock.readExact(rlen).decodeToString()
                assertNotNull(resp)
                assertTrue(resp.contains("Root"))
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            println("Loopback $iterations dumpLayout frames: %.2f ms total (%.3f ms/op)".format(elapsedMs, elapsedMs / iterations))

            sock.close()
            assertEquals(false, sock.isOpen)
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }
}
