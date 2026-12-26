package ohd.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.windows.CRITICAL_SECTION
import platform.windows.EnterCriticalSection
import platform.windows.InitializeCriticalSection
import platform.windows.LeaveCriticalSection

@OptIn(ExperimentalForeignApi::class)
actual class Mutex actual constructor() {
    @PublishedApi
    internal val cs: CRITICAL_SECTION = nativeHeap.alloc<CRITICAL_SECTION>()

    init {
        InitializeCriticalSection(cs.ptr)
    }

    actual inline fun <T> withLock(block: () -> T): T {
        EnterCriticalSection(cs.ptr)
        try {
            return block()
        } finally {
            LeaveCriticalSection(cs.ptr)
        }
    }
}
