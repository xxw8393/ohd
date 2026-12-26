package ohd.platform

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.getenv as posixGetenv
import platform.posix.time
import platform.windows.FILETIME
import platform.windows.GetCurrentDirectoryA
import platform.windows.GetSystemTimeAsFileTime
import platform.windows.LARGE_INTEGER
import platform.windows.QueryPerformanceCounter
import platform.windows.QueryPerformanceFrequency
import platform.windows.Sleep
import platform.windows.TIME_ZONE_INFORMATION
import platform.windows.GetTimeZoneInformation
import platform.windows.TIME_ZONE_ID_DAYLIGHT

@OptIn(ExperimentalForeignApi::class)
internal actual object PlatformEnv {
    actual fun getenv(name: String): String? = posixGetenv(name)?.toKString()

    actual fun home(): OhdPath =
        OhdPath.of(getenv("USERPROFILE") ?: getenv("HOMEDRIVE")?.let { d -> d + (getenv("HOMEPATH") ?: "\\") } ?: ".")

    actual fun cwdPath(): OhdPath = memScoped {
        val buf = allocArray<ByteVar>(4096)
        val n = GetCurrentDirectoryA(4096u, buf)
        if (n > 0u) OhdPath.of(buf.toKString()) else OhdPath.of(".")
    }

    actual val pathSeparator: String = ";"

    actual fun nowMillis(): Long = memScoped {
        val ft = alloc<FILETIME>()
        GetSystemTimeAsFileTime(ft.ptr)
        val ticks = ((ft.dwHighDateTime.toULong() shl 32) or ft.dwLowDateTime.toULong())
        // FILETIME epoch is 1601-01-01 in 100ns units; Unix epoch offset is 116444736000000000
        val unixTicks = ticks - 116444736000000000uL
        (unixTicks / 10_000uL).toLong()
    }

    actual fun monotonicNanos(): Long = memScoped {
        val freq = alloc<LARGE_INTEGER>()
        val counter = alloc<LARGE_INTEGER>()
        QueryPerformanceFrequency(freq.ptr)
        QueryPerformanceCounter(counter.ptr)
        val f = freq.QuadPart
        if (f <= 0L) time(null) * 1_000_000_000L
        else (counter.QuadPart * 1_000_000_000L) / f
    }

    actual fun osName(): String = "Windows"

    actual fun arch(): String = getenv("PROCESSOR_ARCHITECTURE") ?: "amd64"

    actual fun timezoneOffsetSeconds(): Int = memScoped {
        val tzi = alloc<TIME_ZONE_INFORMATION>()
        val id = GetTimeZoneInformation(tzi.ptr)
        val biasMin = if (id == TIME_ZONE_ID_DAYLIGHT.toUInt()) tzi.Bias + tzi.DaylightBias else tzi.Bias
        -biasMin * 60
    }

    actual fun killPid(pid: Long): Boolean {
        if (pid <= 0L) return false
        return killProcess(pid)
    }

    actual fun pauseNanos(nanos: Long) {
        if (nanos > 0L) Sleep(0u)
    }

    actual fun sleepMillis(millis: Long) {
        if (millis <= 0L) return
        Sleep(millis.coerceAtMost(Int.MAX_VALUE.toLong()).convert())
    }
}
