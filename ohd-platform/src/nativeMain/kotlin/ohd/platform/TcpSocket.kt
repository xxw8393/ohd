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
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.IPPROTO_TCP
import platform.posix.O_NONBLOCK
import platform.posix.POLLOUT
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.SO_RCVTIMEO
import platform.posix.TCP_NODELAY
import platform.posix.close as posixClose
import platform.posix.connect as posixConnect
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.getsockopt
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socklen_tVar
import platform.posix.socket as posixSocket
import platform.posix.timeval

@OptIn(ExperimentalForeignApi::class)
actual class TcpSocket private constructor(
    private var fd: Int,
) {
    actual val isOpen: Boolean
        get() = fd >= 0

    actual fun setReadTimeout(timeoutMs: Long) {
        if (fd < 0) return
        memScoped {
            val tv = alloc<timeval>()
            if (timeoutMs > 0) {
                tv.tv_sec = (timeoutMs / 1000L).convert()
                tv.tv_usec = ((timeoutMs % 1000L) * 1000L).convert()
            } else {
                tv.tv_sec = 0.convert()
                tv.tv_usec = 0.convert()
            }
            setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, tv.ptr, sizeOf<timeval>().convert())
        }
    }

    actual fun writeAll(data: ByteArray, offset: Int, length: Int) {
        if (fd < 0) throw IllegalStateException("TcpSocket is closed")
        var sent = 0
        data.usePinned { pinned ->
            while (sent < length) {
                val n = send(fd, pinned.addressOf(offset + sent), (length - sent).convert(), 0)
                if (n < 0) {
                    if (errno == EINTR) continue
                    throw IllegalStateException("TcpSocket send failed: errno=$errno")
                }
                if (n == 0L) throw IllegalStateException("TcpSocket closed during send")
                sent += n.toInt()
            }
        }
    }

    actual fun readSome(buffer: ByteArray, offset: Int, length: Int): Int {
        if (fd < 0) return -1
        return buffer.usePinned { pinned ->
            while (true) {
                val n = recv(fd, pinned.addressOf(offset), length.convert(), 0)
                if (n < 0) {
                    if (errno == EINTR) continue
                    if (errno == EAGAIN || errno == EWOULDBLOCK) {
                        throw IllegalStateException("TcpSocket read timeout")
                    }
                    throw IllegalStateException("TcpSocket recv failed: errno=$errno")
                }
                return@usePinned n.toInt().let { if (it == 0) -1 else it }
            }
            @Suppress("UNREACHABLE_CODE") -1
        }
    }

    actual fun close() {
        val current = fd
        if (current >= 0) {
            fd = -1
            posixClose(current)
        }
    }

    actual companion object {
        actual fun connect(host: String, port: Int, connectTimeoutMs: Long): TcpSocket {
            val sock = posixSocket(AF_INET, SOCK_STREAM, 0)
            if (sock < 0) throw IllegalStateException("posix socket() failed: errno=$errno")

            try {
                memScoped {
                    // Disable Nagle for low-latency RPC frames
                    val one = alloc<kotlinx.cinterop.IntVar>()
                    one.value = 1
                    setsockopt(sock, IPPROTO_TCP, TCP_NODELAY, one.ptr, sizeOf<kotlinx.cinterop.IntVar>().convert())

                    val addr = alloc<sockaddr_in>()
                    addr.sin_family = AF_INET.convert()
                    // Network byte order (big-endian) for port
                    val portHi = (port shr 8) and 0xFF
                    val portLo = port and 0xFF
                    addr.sin_port = ((portLo shl 8) or portHi).toUShort()

                    val targetHost = if (host == "localhost") "127.0.0.1" else host
                    val parts = targetHost.split('.')
                    if (parts.size != 4) {
                        throw IllegalArgumentException("Invalid IPv4 host for native TcpSocket: $host")
                    }
                    val o0 = parts[0].toIntOrNull()?.takeIf { it in 0..255 }
                    val o1 = parts[1].toIntOrNull()?.takeIf { it in 0..255 }
                    val o2 = parts[2].toIntOrNull()?.takeIf { it in 0..255 }
                    val o3 = parts[3].toIntOrNull()?.takeIf { it in 0..255 }
                    if (o0 == null || o1 == null || o2 == null || o3 == null) {
                        throw IllegalArgumentException("Invalid IPv4 host for native TcpSocket: $host")
                    }
                    // Network byte order on little-endian hosts (x86_64 / arm64)
                    addr.sin_addr.s_addr = (o0 or (o1 shl 8) or (o2 shl 16) or (o3 shl 24)).toUInt()

                    // Non-blocking connect with poll timeout
                    val flags = fcntl(sock, F_GETFL, 0)
                    fcntl(sock, F_SETFL, flags or O_NONBLOCK)

                    val rc = posixConnect(sock, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert())
                    if (rc != 0) {
                        if (errno != platform.posix.EINPROGRESS) {
                            throw IllegalStateException("connect($host:$port) failed: errno=$errno")
                        }
                        val pfd = alloc<pollfd>()
                        pfd.fd = sock
                        pfd.events = POLLOUT.convert()
                        val pollTimeout = if (connectTimeoutMs <= 0) -1 else connectTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        val prc = poll(pfd.ptr, 1.convert(), pollTimeout)
                        if (prc <= 0) {
                            throw IllegalStateException("connect($host:$port) timed out")
                        }
                        val err = alloc<kotlinx.cinterop.IntVar>()
                        val len = alloc<socklen_tVar>()
                        len.value = sizeOf<kotlinx.cinterop.IntVar>().convert()
                        getsockopt(sock, SOL_SOCKET, SO_ERROR, err.ptr, len.ptr)
                        if (err.value != 0) {
                            throw IllegalStateException("connect($host:$port) failed: SO_ERROR=${err.value}")
                        }
                    }

                    // Restore blocking mode
                    fcntl(sock, F_SETFL, flags)
                }
                return TcpSocket(sock)
            } catch (t: Throwable) {
                posixClose(sock)
                throw t
            }
        }
    }
}
