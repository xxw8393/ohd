package ohd.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.posix.system
import platform.windows.CloseHandle
import platform.windows.OpenProcess
import platform.windows.PROCESS_TERMINATE
import platform.windows.TerminateProcess

private val exitCleanups = mutableListOf<() -> Unit>()

private fun quoteWinArg(arg: String): String {
    if (arg.isEmpty()) return "\"\""
    if (arg.none { it == ' ' || it == '\t' || it == '"' }) return arg
    return "\"" + arg.replace("\"", "\\\"") + "\""
}

private fun buildCmdLine(command: List<String>): String =
    command.joinToString(" ") { quoteWinArg(it) }

actual fun runProcess(spec: ProcSpec): ProcOutcome {
    if (spec.command.isEmpty()) {
        return ProcOutcome(-1, "", "empty command", false, 0L, spawnError = "empty command")
    }
    val start = PlatformEnv.nowMillis()
    val tmpOut = fs.createTempFile("ohd-win-out-", ".tmp")
    val tmpErr = fs.createTempFile("ohd-win-err-", ".tmp")
    return try {
        val cmd = "${buildCmdLine(spec.command)} > ${quoteWinArg(tmpOut.toString())} 2> ${quoteWinArg(tmpErr.toString())}"
        val rc = system(cmd)
        val stdout = runCatching { fs.readString(tmpOut) }.getOrDefault("")
        val stderr = runCatching { fs.readString(tmpErr) }.getOrDefault("")
        val dur = (PlatformEnv.nowMillis() - start).coerceAtLeast(0L)
        ProcOutcome(exitCode = rc, stdout = stdout, stderr = stderr, timedOut = false, durationMillis = dur)
    } catch (t: Throwable) {
        val dur = (PlatformEnv.nowMillis() - start).coerceAtLeast(0L)
        ProcOutcome(-1, "", t.message.orEmpty(), false, dur, spawnError = t.message)
    } finally {
        runCatching { fs.deleteIfExists(tmpOut) }
        runCatching { fs.deleteIfExists(tmpErr) }
    }
}

actual fun spawnDetached(
    command: List<String>,
    env: Map<String, String>?,
    workDir: String?,
): DetachedProcess {
    if (command.isEmpty()) return DetachedProcess(null, "empty command")
    val rc = system("start \"\" /B ${buildCmdLine(command)} >NUL 2>&1")
    return if (rc == 0) DetachedProcess(null, null) else DetachedProcess(null, "start failed: rc=$rc")
}

actual fun spawnStreaming(
    command: List<String>,
    env: Map<String, String>?,
    workDir: String?,
    onLine: (String) -> Unit,
): DetachedProcess {
    val outcome = runProcess(ProcSpec(command = command, env = env, workDir = workDir))
    outcome.stdout.lineSequence().filter { it.isNotEmpty() }.forEach { line ->
        runCatching { onLine(line) }
    }
    return DetachedProcess(null, outcome.spawnError)
}

actual fun exitCodeOf(pid: Long): Int? = null

actual fun isProcessAlive(pid: Long): Boolean {
    if (pid <= 0L) return false
    val out = runProcess(ProcSpec(listOf("tasklist", "/FI", "PID eq $pid", "/NH"), timeoutMillis = 5_000))
    return out.ok && out.stdout.contains(pid.toString())
}

@OptIn(ExperimentalForeignApi::class)
actual fun killProcess(pid: Long): Boolean {
    if (pid <= 0L) return false
    val h = OpenProcess(PROCESS_TERMINATE.toUInt(), 0, pid.toUInt())
    if (h != null) {
        val ok = TerminateProcess(h, 1u) != 0
        CloseHandle(h)
        if (ok) return true
    }
    val out = runProcess(ProcSpec(listOf("taskkill", "/PID", pid.toString(), "/T", "/F"), timeoutMillis = 5_000))
    return out.ok
}

actual fun terminateProcess(pid: Long): Boolean {
    if (pid <= 0L) return false
    val out = runProcess(ProcSpec(listOf("taskkill", "/PID", pid.toString(), "/T"), timeoutMillis = 5_000))
    return out.ok
}

actual fun listDescendantPids(pid: Long): List<Long> = emptyList()

actual fun onExitCleanup(action: () -> Unit) {
    exitCleanups += action
}

actual fun installSignalHandlers() {
    // No-op on minimal Windows native target
}

actual fun runProcessInheritIo(
    command: List<String>,
    env: Map<String, String>?,
    workDir: String?,
    timeoutMillis: Long,
): ProcOutcome {
    val start = PlatformEnv.nowMillis()
    val rc = system(buildCmdLine(command))
    val dur = (PlatformEnv.nowMillis() - start).coerceAtLeast(0L)
    return ProcOutcome(exitCode = rc, stdout = "", stderr = "", timedOut = false, durationMillis = dur)
}

actual fun onInterrupt(block: () -> Unit) {
    exitCleanups += block
}
