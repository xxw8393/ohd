package ohd.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.PATH_MAX
import platform.posix.getcwd

/**
 * K/N 侧运行时信息。
 *
 * classpath / javaHome 在原生可执行里没有对应概念，返回 null——
 * 调用方（`Self`、`LogWatchdog`、`Extensions`）据此走降级路径，
 * 而不是拿着空串去拼一个不存在的路径。
 */
@OptIn(ExperimentalForeignApi::class)
internal actual object PlatformRuntime {
    actual val isJvm: Boolean = false

    actual val classpath: String? = null

    actual val javaHome: String? = null

    actual val version: String = "native"

    actual fun executablePath(): OhdPath? {
        // 原生可执行拿自身路径有两个可用来源，按可靠性排序：
        // 1. Linux 的 /proc/self/exe —— 内核提供，总是绝对路径，读它即可。
        // 2. macOS 的 `_` 环境变量 —— 由调用它的 shell 填入（`./ohd ...` 时就是 `./ohd`）。
        //    不是内核保证的，但配合下面的 realpath 归一化成绝对路径后可用。
        //    不用 _NSGetExecutablePath 是因为它在 K/N 里没有现成的 cinterop 声明，
        //    为这一个符号引 cinterop 不划算。
        // 注意：不能靠 argv[0]，K/N 的 main(args) 拿不到程序名。
        val procSelfExe = "/proc/self/exe"
        if (fs.exists(OhdPath.of(procSelfExe))) {
            fs.realPath(OhdPath.of(procSelfExe))?.let { return it }
        }
        val shellSelf = platform.posix.getenv("_")?.toKString()
        if (!shellSelf.isNullOrBlank() && shellSelf != "/usr/bin/env") {
            fs.realPath(OhdPath.of(shellSelf))?.let { return it }
        }
        // 两条路都拿不到时返回 null，让调用方走降级路径（而不是拿空串拼一个不存在的路径）。
        return null
    }

    actual fun isStdoutTty(): Boolean =
        // isatty(1)：标准输出的 fd 是否连着终端
        platform.posix.isatty(1) == 1

    actual fun writeStdout(text: String) = writeFd(1, text)

    actual fun writeStderr(text: String) = writeFd(2, text)

    /** 直接写 fd：K/N 侧没有 System.out 的缓冲层，一次性把整段写出去。 */
    private fun writeFd(fd: Int, text: String) {
        if (text.isEmpty()) return
        val bytes = text.encodeToByteArray()
        bytes.usePinned { pinned ->
            var off = 0
            while (off < bytes.size) {
                // write 可能短写（尤其管道），循环到写完
                val n = platform.posix.write(
                    fd,
                    pinned.addressOf(off),
                    (bytes.size - off).convert(),
                ).toInt()
                if (n <= 0) break
                off += n
            }
        }
    }
}
