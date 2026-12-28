package ohd.core.symbol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ohd.core.parsers.NativeFrame
import ohd.platform.fs
import ohd.platform.OhdPath
import ohd.platform.ProcSpec
import ohd.platform.runProcess
import ohd.platform.fmt

/**
 * 符号化：日志里的 pc + so 名 → 函数名 + 行号。
 *
 * 三条硬规则（证据可信度全靠它们）：
 * 1. **buildId 必须校验**：本地 .so 与日志 buildId 不一致 → 标 BUILD_ID_MISMATCH，不给符号（错版本符号化比不符号化更有害）。
 * 2. `llvm-addr2line` 需与设备 abi 匹配（arm64 二进制用 DevEco 的 llvm，不是系统 llvm）。
 * 3. 找不到 so 时保留 pc 和 so 名，标注 MISSING_SO，绝不猜。
 *
 * 性能：so 目录只遍历一次建索引；同名多份时按 buildId 挑对的那份；
 * 缺 so / buildId 不符的帧不起任何子进程；同一 so 的地址合并成一次 addr2line，结果跨日志缓存。
 */
class Symbolizer(
    private val addr2line: OhdPath,
    private val readelf: OhdPath?,
    private val soDirs: List<OhdPath>,
    /** true 时 buildId 不匹配也照常出符号，只保留备注；默认 false 拒绝 */
    private val allowMismatch: Boolean = false,
) {
    data class Resolved(
        val frame: NativeFrame,
        val soFile: OhdPath?,
        val buildIdLocal: String?,
        val buildIdMatch: Boolean,
        val function: String?,
        val location: String?,
        val note: String?,
    )

    /** 为某个 (so 名, 日志 buildId) 选中的本地文件；[note] 非空且不可放行时不再调用 addr2line。 */
    private data class Pick(val so: OhdPath?, val buildIdLocal: String?, val matched: Boolean, val note: String?)

    private data class SymOut(val function: String?, val location: String?, val note: String?)

    private val index: Map<String, List<OhdPath>> by lazy { buildIndex() }
    private val buildIdCache = mutableMapOf<OhdPath, String?>()
    private val elfCache = mutableMapOf<OhdPath, Boolean>()
    private val pickCache = mutableMapOf<Pair<String, String?>, Pick>()
    private val symCache = mutableMapOf<Pair<OhdPath, Long>, SymOut>()

    private fun buildIndex(): Map<String, List<OhdPath>> {
        val out = linkedMapOf<String, MutableList<OhdPath>>()
        for (dir in soDirs) {
            if (!fs.isDirectory(dir)) continue
            // macOS 的 /tmp、/var 是符号链接，walk 默认不跟随 → 先解析成真实路径
            val real = fs.realPath(dir) ?: dir
            runCatching {
                fs.walk(real, 8).use { s ->
                    s.forEach { p ->
                        val name = p.fileName?.toString() ?: return@forEach
                        // 也收 libfoo.so.15 这类带版本后缀的
                        if (".so" in name && fs.isRegularFile(p)) out.getOrPut(name) { mutableListOf() } += p
                    }
                }
            }
        }
        return out
    }

    fun findSo(name: String): OhdPath? = index[name]?.firstOrNull()

    fun readBuildId(so: OhdPath): String? = buildIdCache.getOrPut(so) {
        val elf = readelf ?: return@getOrPut null
        val r = run(listOf(elf.toString(), "-n", so.toString()), 15_000) ?: return@getOrPut null
        Regex("""Build ID:\s*([0-9a-fA-F]+)""").find(r)?.groupValues?.get(1)
    }

    private fun pick(soName: String, buildId: String?): Pick = pickCache.getOrPut(soName to buildId) {
        val candidates = index[soName] ?: return@getOrPut Pick(null, null, false, "MISSING_SO")
        // SDK 的 libc++.so 可能是 linker script（ASCII）而非 ELF；喂给 addr2line 会把报错当函数名
        val elfs = candidates.filter { isElf(it) }
        if (elfs.isEmpty()) return@getOrPut Pick(candidates.first(), null, false, "LOCAL_SO_NOT_ELF")
        if (buildId == null || readelf == null) return@getOrPut Pick(elfs.first(), null, false, null)
        val ids = elfs.map { it to readBuildId(it) }
        ids.firstOrNull { (_, id) -> id != null && idMatches(id, buildId) }
            ?.let { (p, id) -> return@getOrPut Pick(p, id, true, null) }
        val withId = ids.firstOrNull { it.second != null }
            ?: return@getOrPut Pick(elfs.first(), null, false, null)
        Pick(withId.first, withId.second, false, "BUILD_ID_MISMATCH")
    }

    private fun idMatches(local: String, log: String) = local.lowercase().startsWith(log.lowercase().take(16))

    private fun usable(p: Pick) = p.so != null && (p.note == null || (p.note == "BUILD_ID_MISMATCH" && allowMismatch))

    fun resolveFrame(frame: NativeFrame): Resolved = resolveAll(listOf(frame), 1).first()

    fun resolveAll(frames: List<NativeFrame>, limit: Int = 200): List<Resolved> {
        val todo = frames.take(limit)
        val picks = todo.map { pick(it.soName, it.buildId) }

        val need = linkedMapOf<OhdPath, MutableSet<Long>>()
        todo.zip(picks).forEach { (f, p) ->
            if (usable(p) && (p.so!! to f.pc) !in symCache) need.getOrPut(p.so) { linkedSetOf() } += f.pc
        }
        need.forEach { (so, pcs) -> symbolize(so, pcs.toList()) }

        return todo.zip(picks).map { (f, p) ->
            if (!usable(p)) return@map Resolved(f, p.so, p.buildIdLocal, p.matched, null, null, p.note)
            val s = symCache[p.so!! to f.pc] ?: SymOut(null, null, "ADDR2LINE_FAILED")
            // 放行的 buildId 不符：有符号也要带着备注
            Resolved(f, p.so, p.buildIdLocal, p.matched, s.function, s.location, s.note ?: p.note)
        }
    }

    /** 一个 so 的全部地址一次交给 addr2line（JSON 输出，逐地址可靠对齐）；不支持 JSON 时逐帧回退。 */
    private fun symbolize(so: OhdPath, pcs: List<Long>) {
        for (chunk in pcs.chunked(256)) {
            val cmd = listOf(addr2line.toString(), "-e", so.toString(), "-f", "-C", "-i", "--output-style=JSON") +
                chunk.map { fmt("0x%x", it) }
            val parsed = run(cmd, 60_000, stdoutOnly = true)?.let { parseJson(it) }
            if (parsed != null && parsed.size == chunk.size) {
                chunk.forEachIndexed { i, pc -> symCache[so to pc] = parsed[i] }
            } else {
                chunk.forEach { pc -> symCache[so to pc] = symbolizeText(so, pc) }
            }
        }
    }

    private fun parseJson(out: String): List<SymOut>? = runCatching {
        val start = out.indexOf('[')
        if (start < 0) return@runCatching null
        Json.parseToJsonElement(out.substring(start)).jsonArray.map { el ->
            val o = el.jsonObject
            if (o["Error"] != null) return@map SymOut(null, null, "ADDR2LINE_FAILED")
            val sym = (o["Symbol"] as? JsonArray)?.firstOrNull() as? JsonObject
                ?: return@map SymOut(null, null, "NO_SYMBOL")
            val fn = sym["FunctionName"]?.jsonPrimitive?.contentOrNull
            if (fn.isNullOrBlank() || fn == "??") return@map SymOut(null, null, "NO_SYMBOL")
            val file = sym["FileName"]?.jsonPrimitive?.contentOrNull
            val line = sym["Line"]?.jsonPrimitive?.intOrNull ?: 0
            SymOut(fn, file?.takeIf { it.isNotBlank() && it != "??" }?.let { "$it:$line" }, null)
        }
    }.getOrNull()

    private fun symbolizeText(so: OhdPath, pc: Long): SymOut {
        val out = run(listOf(addr2line.toString(), "-e", so.toString(), "-f", "-C", "-i", fmt("0x%x", pc)), 20_000)
            ?: return SymOut(null, null, "ADDR2LINE_FAILED")
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // 兜底：任何符号化工具的报错输出都不能当符号用
        if (lines.any { it.contains("LLVMSymbolizer:") || it.contains("not recognized as a valid object file") || it.contains("error reading file") }) {
            return SymOut(null, null, "LOCAL_SO_NOT_ELF")
        }
        if (lines.isEmpty() || lines.first().contains("??")) return SymOut(null, null, "NO_SYMBOL")
        return SymOut(lines[0], lines.getOrNull(1)?.takeIf { it.contains(":") }, null)
    }

    private fun isElf(p: OhdPath): Boolean = elfCache.getOrPut(p) {
        runCatching {
            val b = fs.readBytesRange(p, 0L, 4)
            b.size == 4 &&
                b[0] == 0x7F.toByte() && b[1] == 'E'.code.toByte() &&
                b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte()
        }.getOrDefault(false)
    }

    private fun run(cmd: List<String>, timeoutMs: Long, stdoutOnly: Boolean = false): String? = try {
        val r = runProcess(ProcSpec(command = cmd, timeoutMillis = timeoutMs))
        if (r.spawnError != null || r.timedOut) null else if (stdoutOnly) r.stdout else r.stdout + r.stderr
    } catch (e: Exception) {
        null
    }
}
