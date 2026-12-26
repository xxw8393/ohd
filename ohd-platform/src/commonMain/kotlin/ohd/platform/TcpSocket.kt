package ohd.platform

/**
 * 极简跨平台阻塞 TCP Socket，用于对接设备侧常驻 daemon / `fport` 转发端口。
 *
 * 约定：
 * - 不引入协程或第三方网络库，保持 `ohd-platform` 零额外依赖。
 * - 所有读写方法按阻塞语义工作，支持读超时（`soTimeoutMs`）。
 * - 平台实现：`jvmMain` 用 `java.net.Socket`；`nativeMain` 用 POSIX socket。
 */
expect class TcpSocket {
    /** 当前连接是否处于打开状态。 */
    val isOpen: Boolean

    /** 设置后续读取操作的超时时间（毫秒，`<= 0` 表示不超时）。 */
    fun setReadTimeout(timeoutMs: Long)

    /** 写入 [data] 的全部字节（含 `[offset, offset + length)`）。 */
    fun writeAll(data: ByteArray, offset: Int = 0, length: Int = data.size)

    /**
     * 读取最多 [length] 字节到 [buffer]（从 [offset] 开始）。
     * 返回实际读取的字节数；返回 `-1` 表示对端已关闭（EOF）。
     */
    fun readSome(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size): Int

    /** 关闭连接；可重复调用。 */
    fun close()

    companion object {
        /** 连接到 `host:port`，超时 [connectTimeoutMs] 毫秒。 */
        fun connect(host: String, port: Int, connectTimeoutMs: Long = 5_000): TcpSocket
    }
}

/** 从 [TcpSocket] 读取恰好 [length] 字节；遇到 EOF 提前抛出异常。 */
fun TcpSocket.readExact(length: Int): ByteArray {
    val out = ByteArray(length)
    var read = 0
    while (read < length) {
        val n = readSome(out, read, length - read)
        if (n <= 0) throw IllegalStateException("TcpSocket EOF after $read/$length bytes")
        read += n
    }
    return out
}
