package ohd.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.remove
import platform.posix.rename
import platform.windows.CREATE_NEW
import platform.windows.CreateDirectoryA
import platform.windows.CopyFileA
import platform.windows.DELETE
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FindClose
import platform.windows.FindFirstFileA
import platform.windows.FindNextFileA
import platform.windows.GetFileAttributesA
import platform.windows.GetTempPathA
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExA
import platform.windows.RemoveDirectoryA
import platform.windows.WIN32_FIND_DATAA

@OptIn(ExperimentalForeignApi::class)
private object WindowsFs : Fs {
    private fun attrs(p: OhdPath): UInt = GetFileAttributesA(p.toString())

    override fun exists(p: OhdPath): Boolean = attrs(p) != INVALID_FILE_ATTRIBUTES

    override fun isRegularFile(p: OhdPath): Boolean {
        val a = attrs(p)
        return a != INVALID_FILE_ATTRIBUTES && (a and FILE_ATTRIBUTE_DIRECTORY.toUInt()) == 0u
    }

    override fun isDirectory(p: OhdPath): Boolean {
        val a = attrs(p)
        return a != INVALID_FILE_ATTRIBUTES && (a and FILE_ATTRIBUTE_DIRECTORY.toUInt()) != 0u
    }

    override fun isExecutable(p: OhdPath): Boolean {
        if (!isRegularFile(p)) return false
        val name = p.fileName?.toString().orEmpty().lowercase()
        return name.endsWith(".exe") || name.endsWith(".bat") || name.endsWith(".cmd") || name.endsWith(".com")
    }

    override fun size(p: OhdPath): Long {
        val f = fopen(p.toString(), "rb") ?: return 0L
        try {
            fseek(f, 0, SEEK_END)
            return ftell(f).toLong().coerceAtLeast(0L)
        } finally {
            fclose(f)
        }
    }

    override fun lastModifiedMillis(p: OhdPath): Long = memScoped {
        val fd = alloc<WIN32_FIND_DATAA>()
        val h = FindFirstFileA(p.toString(), fd.ptr)
        if (h == INVALID_HANDLE_VALUE) return@memScoped 0L
        FindClose(h)
        val ft = fd.ftLastWriteTime
        val ticks = ((ft.dwHighDateTime.toULong() shl 32) or ft.dwLowDateTime.toULong())
        if (ticks < 116444736000000000uL) 0L else ((ticks - 116444736000000000uL) / 10_000uL).toLong()
    }

    override fun readBytes(p: OhdPath): ByteArray {
        val f = fopen(p.toString(), "rb") ?: throw IllegalStateException("Cannot open for read: $p")
        try {
            fseek(f, 0, SEEK_END)
            val len = ftell(f).toInt().coerceAtLeast(0)
            fseek(f, 0, SEEK_SET)
            if (len == 0) return ByteArray(0)
            val buf = ByteArray(len)
            buf.usePinned { pinned ->
                var read = 0
                while (read < len) {
                    val n = fread(pinned.addressOf(read), 1u, (len - read).convert(), f).toInt()
                    if (n <= 0) break
                    read += n
                }
                return if (read == len) buf else buf.copyOf(read)
            }
        } finally {
            fclose(f)
        }
    }

    override fun readString(p: OhdPath): String = readBytes(p).decodeToString()

    override fun writeBytes(p: OhdPath, bytes: ByteArray) {
        p.parent?.let { createDirectories(it) }
        val f = fopen(p.toString(), "wb") ?: throw IllegalStateException("Cannot open for write: $p")
        try {
            if (bytes.isNotEmpty()) {
                bytes.usePinned { pinned ->
                    fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), f)
                }
            }
        } finally {
            fclose(f)
        }
    }

    override fun writeString(p: OhdPath, text: String) = writeBytes(p, text.encodeToByteArray())

    override fun appendString(p: OhdPath, text: String) {
        p.parent?.let { createDirectories(it) }
        val f = fopen(p.toString(), "ab") ?: throw IllegalStateException("Cannot open for append: $p")
        try {
            val bytes = text.encodeToByteArray()
            if (bytes.isNotEmpty()) {
                bytes.usePinned { pinned ->
                    fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), f)
                }
            }
        } finally {
            fclose(f)
        }
    }

    override fun createDirectories(p: OhdPath) {
        val abs = p.toAbsolutePath().toString().replace('/', '\\')
        if (abs.isEmpty() || exists(p)) return
        val parts = abs.split('\\')
        var cur = ""
        for (part in parts) {
            if (part.isEmpty()) continue
            cur = if (cur.isEmpty()) part else "$cur\\$part"
            if (cur.length == 2 && cur[1] == ':') continue
            CreateDirectoryA(cur, null)
        }
    }

    private fun tempDir(): OhdPath = memScoped {
        val buf = ByteArray(1024)
        buf.usePinned { pinned ->
            GetTempPathA(buf.size.toUInt(), pinned.addressOf(0).reinterpret())
        }
        val s = buf.takeWhile { it != 0.toByte() }.toByteArray().decodeToString().trimEnd('\\', '/')
        OhdPath.of(s.ifEmpty { "." })
    }

    private var tempSeq = 0L

    override fun createTempFile(prefix: String, suffix: String): OhdPath {
        val dir = tempDir()
        val p = dir.resolve("$prefix${PlatformEnv.nowMillis()}-${tempSeq++}$suffix")
        writeBytes(p, ByteArray(0))
        return p
    }

    override fun createTempDirectory(prefix: String): OhdPath {
        val dir = tempDir().resolve("$prefix${PlatformEnv.nowMillis()}-${tempSeq++}")
        createDirectories(dir)
        return dir
    }

    override fun deleteIfExists(p: OhdPath): Boolean {
        if (!exists(p)) return false
        return if (isDirectory(p)) RemoveDirectoryA(p.toString()) != 0
        else remove(p.toString()) == 0
    }

    override fun deleteRecursively(p: OhdPath) {
        if (!exists(p)) return
        if (isDirectory(p)) {
            list(p).use { seq -> seq.forEach { deleteRecursively(it) } }
            RemoveDirectoryA(p.toString())
        } else {
            remove(p.toString())
        }
    }

    override fun copy(src: OhdPath, dst: OhdPath, replaceExisting: Boolean) {
        dst.parent?.let { createDirectories(it) }
        CopyFileA(src.toString(), dst.toString(), if (replaceExisting) 0 else 1)
    }

    override fun move(src: OhdPath, dst: OhdPath, replaceExisting: Boolean, atomic: Boolean) {
        dst.parent?.let { createDirectories(it) }
        val flags = if (replaceExisting) MOVEFILE_REPLACE_EXISTING.toUInt() else 0u
        if (MoveFileExA(src.toString(), dst.toString(), flags) == 0) {
            rename(src.toString(), dst.toString())
        }
    }

    private fun listEntries(dir: OhdPath): List<OhdPath> = memScoped {
        val out = mutableListOf<OhdPath>()
        val pattern = dir.toString().trimEnd('\\', '/') + "\\*"
        val fd = alloc<WIN32_FIND_DATAA>()
        val h = FindFirstFileA(pattern, fd.ptr)
        if (h == INVALID_HANDLE_VALUE) return@memScoped out
        try {
            do {
                val name = fd.cFileName.toKString()
                if (name != "." && name != "..") {
                    out += dir.resolve(name)
                }
            } while (FindNextFileA(h, fd.ptr) != 0)
        } finally {
            FindClose(h)
        }
        out
    }

    override fun list(p: OhdPath): CloseableSequence<OhdPath> = ListCloseableSequence(listEntries(p))

    override fun walk(p: OhdPath): CloseableSequence<OhdPath> {
        val out = mutableListOf<OhdPath>()
        fun visit(cur: OhdPath) {
            if (!exists(cur)) return
            out += cur
            if (isDirectory(cur)) {
                listEntries(cur).forEach { visit(it) }
            }
        }
        visit(p)
        return ListCloseableSequence(out)
    }

    override fun forEachLine(p: OhdPath, action: (String) -> Unit) {
        readString(p).lineSequence().forEach(action)
    }

    override fun headLines(p: OhdPath, maxLines: Int, stopAt: ((String) -> Boolean)?): List<String> {
        if (maxLines <= 0) return emptyList()
        val out = mutableListOf<String>()
        for (line in readString(p).lineSequence()) {
            out += line
            if (stopAt?.invoke(line) == true || out.size >= maxLines) break
        }
        return out
    }

    override fun readAllLines(p: OhdPath): List<String> = readString(p).lines()

    override fun newWriter(p: OhdPath, append: Boolean): LineWriter {
        p.parent?.let { createDirectories(it) }
        val mode = if (append) "ab" else "wb"
        val f = fopen(p.toString(), mode) ?: throw IllegalStateException("Cannot open writer: $p")
        return object : LineWriter {
            override fun write(text: String) {
                val b = text.encodeToByteArray()
                if (b.isNotEmpty()) b.usePinned { fwrite(it.addressOf(0), 1u, b.size.convert(), f) }
            }
            override fun writeLine(line: String) = write(line + "\n")
            override fun flush() { platform.posix.fflush(f) }
            override fun close() { fclose(f) }
        }
    }

    override fun newDirectoryStream(p: OhdPath): CloseableSequence<OhdPath> = list(p)

    override fun tailLines(p: OhdPath, maxLines: Int): List<String> {
        if (maxLines <= 0) return emptyList()
        val all = readAllLines(p)
        return if (all.size <= maxLines) all else all.takeLast(maxLines)
    }

    override fun zip(entries: List<Pair<String, OhdPath>>, dst: OhdPath) {
        throw UnsupportedOperationException("zip is not yet implemented on mingwX64")
    }

    override fun unzip(src: OhdPath, dstDir: OhdPath): List<OhdPath> {
        throw UnsupportedOperationException("unzip is not yet implemented on mingwX64")
    }

    override fun zipEntryNames(src: OhdPath): List<String> = emptyList()

    override fun zipEntryBytes(src: OhdPath, entry: String): ByteArray? = null

    override fun md5Hex(bytes: ByteArray): String = ""
    override fun sha1Hex(bytes: ByteArray): String = ""
    override fun sha256Hex(bytes: ByteArray): String = ""
    override fun sha256HexFile(p: OhdPath): String? = null
    override fun realPath(p: OhdPath): OhdPath? = if (exists(p)) p.toAbsolutePath() else null

    override fun countLines(p: OhdPath): Long = readAllLines(p).size.toLong()

    override fun readBytesRange(p: OhdPath, offset: Long, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val all = readBytes(p)
        val start = offset.toInt().coerceIn(0, all.size)
        val end = (start + length).coerceAtMost(all.size)
        return all.copyOfRange(start, end)
    }

    override fun gzipCompress(src: OhdPath, dst: OhdPath) {
        throw UnsupportedOperationException("gzipCompress is not yet implemented on mingwX64")
    }

    override fun gzipDecompress(src: OhdPath, dst: OhdPath) {
        throw UnsupportedOperationException("gzipDecompress is not yet implemented on mingwX64")
    }

    override fun inflateRaw(data: ByteArray): ByteArray? = null
    override fun deflateRaw(data: ByteArray): ByteArray? = null

    override fun gzipAppendMember(p: OhdPath, text: String) {
        appendString(p, text)
    }

    override fun forEachLineAuto(p: OhdPath, action: (String) -> Unit) = forEachLine(p, action)
}

private class ListCloseableSequence<T>(private val items: List<T>) : CloseableSequence<T> {
    override fun iterator(): Iterator<T> = items.iterator()
    override fun close() {}
}

actual val fs: Fs = WindowsFs
