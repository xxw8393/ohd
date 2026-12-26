package ohd.platform

internal actual object PlatformFs {
    actual val sep: String = "\\"

    actual fun cwd(): String = PlatformEnv.cwdPath().toString()

    actual fun isAbsoluteString(s: String): Boolean {
        if (s.startsWith("\\") || s.startsWith("/")) return true
        return s.length >= 3 && s[1] == ':' && (s[2] == '\\' || s[2] == '/')
    }

    actual fun normalizeString(s: String): String {
        val unified = s.replace('/', '\\')
        val hasDrive = unified.length >= 2 && unified[1] == ':'
        val prefix = if (hasDrive) unified.substring(0, 2) else ""
        val rest = if (hasDrive) unified.substring(2) else unified
        val leadingSlash = rest.startsWith("\\")
        val parts = ArrayDeque<String>()
        for (p in rest.split('\\')) {
            when (p) {
                "", "." -> {}
                ".." -> {
                    if (parts.isNotEmpty() && parts.last() != "..") parts.removeLast()
                    else if (!leadingSlash) parts.addLast(p)
                }
                else -> parts.addLast(p)
            }
        }
        val body = parts.joinToString("\\")
        return when {
            prefix.isNotEmpty() && leadingSlash -> "$prefix\\$body"
            prefix.isNotEmpty() -> "$prefix$body"
            leadingSlash -> "\\$body"
            body.isEmpty() -> "."
            else -> body
        }
    }
}
