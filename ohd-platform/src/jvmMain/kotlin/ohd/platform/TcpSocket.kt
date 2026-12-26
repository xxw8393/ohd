package ohd.platform

import java.net.InetSocketAddress
import java.net.Socket

actual class TcpSocket private constructor(
    private val socket: Socket,
) {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    actual val isOpen: Boolean
        get() = !socket.isClosed && socket.isConnected

    actual fun setReadTimeout(timeoutMs: Long) {
        socket.soTimeout = if (timeoutMs <= 0) 0 else timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    actual fun writeAll(data: ByteArray, offset: Int, length: Int) {
        output.write(data, offset, length)
        output.flush()
    }

    actual fun readSome(buffer: ByteArray, offset: Int, length: Int): Int {
        return input.read(buffer, offset, length)
    }

    actual fun close() {
        runCatching { socket.close() }
    }

    actual companion object {
        actual fun connect(host: String, port: Int, connectTimeoutMs: Long): TcpSocket {
            val s = Socket()
            s.tcpNoDelay = true
            val timeout = if (connectTimeoutMs <= 0) 0 else connectTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            s.connect(InetSocketAddress(host, port), timeout)
            return TcpSocket(s)
        }
    }
}
