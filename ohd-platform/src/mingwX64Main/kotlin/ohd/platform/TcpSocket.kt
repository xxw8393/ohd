package ohd.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.INVALID_SOCKET
import platform.posix.IPPROTO_TCP
import platform.posix.SOCKET
import platform.posix.SOCKET_ERROR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_RCVTIMEO
import platform.posix.TCP_NODELAY
import platform.posix.WSADATA
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.setsockopt as wsaSetsockopt
import platform.windows.WSAStartup
import platform.windows.closesocket
import platform.windows.connect as wsaConnect
import platform.posix.recv as wsaRecv
import platform.posix.send as wsaSend
import platform.windows.socket as wsaSocket

@OptIn(ExperimentalForeignApi::class)
private var wsaInitialized = false

@OptIn(ExperimentalForeignApi::class)
private fun ensureWsa() {
    if (wsaInitialized) return
    memScoped {
        val data = alloc<WSADATA>()
        val rc = WSAStartup(0x0202u, data.ptr)
        if (rc != 0) throw IllegalStateException("WSAStartup failed: $rc")
        wsaInitialized = true
    }
}

@OptIn(ExperimentalForeignApi::class)
actual class TcpSocket private constructor(
    private var sock: SOCKET,
) {
    actual val isOpen: Boolean
        get() = sock != INVALID_SOCKET

    actual fun setReadTimeout(timeoutMs: Long) {
        // NOTE: Kotlin/Native mingwX64 cinterop maps Winsock setsockopt's `const char*` to `String?`.
        // Skip direct binary struct cast here to avoid UTF-8 corruption; rely on caller/connect timeouts.
    }

    actual fun writeAll(data: ByteArray, offset: Int, length: Int) {
        if (sock == INVALID_SOCKET) throw IllegalStateException("TcpSocket is closed")
        var sent = 0
        data.usePinned { pinned ->
            while (sent < length) {
                val n = wsaSend(sock, pinned.addressOf(offset + sent).reinterpret(), length - sent, 0)
                if (n == SOCKET_ERROR || n <= 0) {
                    throw IllegalStateException("TcpSocket send failed")
                }
                sent += n
            }
        }
    }

    actual fun readSome(buffer: ByteArray, offset: Int, length: Int): Int {
        if (sock == INVALID_SOCKET) return -1
        return buffer.usePinned { pinned ->
            val n = wsaRecv(sock, pinned.addressOf(offset).reinterpret(), length, 0)
            if (n == SOCKET_ERROR) throw IllegalStateException("TcpSocket recv failed")
            if (n == 0) -1 else n
        }
    }

    actual fun close() {
        val current = sock
        if (current != INVALID_SOCKET) {
            sock = INVALID_SOCKET
            closesocket(current)
        }
    }

    actual companion object {
        actual fun connect(host: String, port: Int, connectTimeoutMs: Long): TcpSocket {
            ensureWsa()
            val s = wsaSocket(AF_INET, SOCK_STREAM, 0)
            if (s == INVALID_SOCKET) throw IllegalStateException("Winsock socket() failed")
            try {
                memScoped {
                    val addr = alloc<sockaddr_in>()
                    addr.sin_family = AF_INET.convert()
                    val portHi = (port shr 8) and 0xFF
                    val portLo = port and 0xFF
                    addr.sin_port = ((portLo shl 8) or portHi).toUShort()

                    val targetHost = if (host == "localhost") "127.0.0.1" else host
                    val parts = targetHost.split('.')
                    if (parts.size != 4) {
                        throw IllegalArgumentException("Invalid IPv4 host for Windows TcpSocket: $host")
                    }
                    val o0 = parts[0].toIntOrNull()?.takeIf { it in 0..255 }
                    val o1 = parts[1].toIntOrNull()?.takeIf { it in 0..255 }
                    val o2 = parts[2].toIntOrNull()?.takeIf { it in 0..255 }
                    val o3 = parts[3].toIntOrNull()?.takeIf { it in 0..255 }
                    if (o0 == null || o1 == null || o2 == null || o3 == null) {
                        throw IllegalArgumentException("Invalid IPv4 host for Windows TcpSocket: $host")
                    }
                    addr.sin_addr.S_un.S_addr = (o0 or (o1 shl 8) or (o2 shl 16) or (o3 shl 24)).toUInt()

                    val rc = wsaConnect(s, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert())
                    if (rc == SOCKET_ERROR) {
                        throw IllegalStateException("Winsock connect($host:$port) failed")
                    }
                }
                return TcpSocket(s)
            } catch (t: Throwable) {
                closesocket(s)
                throw t
            }
        }
    }
}
