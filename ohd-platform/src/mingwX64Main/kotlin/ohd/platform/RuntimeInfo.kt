package ohd.platform

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.fflush
import platform.posix.fprintf
import platform.posix.isatty
import platform.posix.stderr
import platform.posix.stdout
import platform.windows.GetModuleFileNameA

@OptIn(ExperimentalForeignApi::class)
internal actual object PlatformRuntime {
    actual val isJvm: Boolean = false
    actual val classpath: String? = null
    actual val javaHome: String? = null
    actual val version: String = "native-windows"

    actual fun executablePath(): OhdPath? = memScoped {
        val buf = allocArray<ByteVar>(4096)
        val n = GetModuleFileNameA(null, buf, 4096u)
        if (n > 0u) OhdPath.of(buf.toKString()) else null
    }

    actual fun isStdoutTty(): Boolean = isatty(1) != 0

    actual fun writeStdout(text: String) {
        fprintf(stdout, "%s", text)
        fflush(stdout)
    }

    actual fun writeStderr(text: String) {
        fprintf(stderr, "%s", text)
        fflush(stderr)
    }
}
