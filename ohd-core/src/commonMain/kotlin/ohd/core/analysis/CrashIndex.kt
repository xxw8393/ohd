package ohd.core.analysis

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ohd.core.parsers.CrashParser

/**
 * 证据包里的崩溃清单。
 *
 * 包内 `crash/` 平铺，同一次崩溃的三份文件共用「设备故障文件名」作前缀：
 * `<名>.log`（原文）、`<名>.symbols.json`、`<名>.symbolized.txt`——按名配对，
 * 不会出现「符号结果属于另一次崩溃」。`crash/index.json` 列出全部并标出主崩溃。
 */
object CrashIndex {

    const val FILE = "crash/index.json"

    data class Entry(
        val key: String,
        val kind: String,
        val time: String,
        val reason: String,
        val module: String,
        val raw: String?,
        val symbols: String?,
        val symbolized: String?,
        val resolved: Int,
        val processed: Int,
    )

    /** 设备故障文件名：cppcrash-com.x-20020249-20261226095422 这类。 */
    private val FAULT_NAME = Regex("""[a-z]+-[A-Za-z0-9._]+-\d+-\d{14}""")
    private val SESSION_PREFIX = Regex("""^\d{3}-(?:faultlog|symbols|symbolized)-?""")

    /** 从会话/包内文件名还原故障名：`012-symbolized-<名>.txt`、`<名>.symbols.json` 都认；认不出返回 null。 */
    fun keyFromFileName(fileName: String): String? {
        var n = fileName.substringAfterLast('/').replace(SESSION_PREFIX, "")
        for (ext in listOf(".txt", ".log", ".json", ".symbols", ".symbolized")) n = n.removeSuffix(ext)
        return n.takeIf { FAULT_NAME.matches(it) }
    }

    /**
     * 老会话的原文叫 `001-faultlog.txt`，名字只能从正文拼：`<类型>-<模块>-<uid>-<yyyyMMddHHmmss>`，
     * 与设备文件名同构，才能和带名的新产物去重。拼不齐返回 null。
     */
    fun keyFromContent(text: String): String? {
        val head = text.lineSequence().take(200).joinToString("\n")
        val r = CrashParser.parse(head)
        if (r.kind == "unknown") return null
        val module = r.module.ifEmpty { r.fields["Process name"] ?: "" }
        val uid = r.fields["Uid"] ?: r.fields["UID"] ?: return null
        val stamp = (r.fields["Timestamp"] ?: r.fields["TIMESTAMP"] ?: return null).filter { it.isDigit() }.take(14)
        if (module.isEmpty() || stamp.length != 14) return null
        return "${r.kind}-$module-$uid-$stamp".takeIf { FAULT_NAME.matches(it) }
    }

    /** 会话内原文的文件名主干：能认出设备故障名就带上，bundle 据此去重配对。 */
    fun faultlogStem(deviceName: String): String =
        keyFromFileName(deviceName.trim())?.let { "faultlog-$it" } ?: "faultlog"

    fun stampOf(key: String): String = Regex("""-(\d{14})$""").find(key)?.groupValues?.get(1) ?: ""

    fun showTime(stamp: String): String =
        if (stamp.length == 14) "${stamp.substring(4, 6)}-${stamp.substring(6, 8)} ${stamp.substring(8, 10)}:${stamp.substring(10, 12)}:${stamp.substring(12)}"
        else "-"

    fun toJson(entries: List<Entry>, main: String?): JsonObject = buildJsonObject {
        put("schema", "ohd-crash-index/1")
        put("main", main ?: "")
        put("crashes", buildJsonArray {
            entries.forEach { e ->
                add(buildJsonObject {
                    put("key", e.key)
                    put("kind", e.kind)
                    put("time", e.time)
                    put("reason", e.reason)
                    put("module", e.module)
                    put("raw", e.raw ?: "")
                    put("symbols", e.symbols ?: "")
                    put("symbolized", e.symbolized ?: "")
                    put("resolved", e.resolved)
                    put("processed", e.processed)
                })
            }
        })
    }

    fun fromJson(o: JsonObject?): Pair<List<Entry>, String?> {
        val arr = o?.get("crashes") as? JsonArray ?: return emptyList<Entry>() to null
        fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
        val list = arr.mapNotNull { el ->
            val e = el as? JsonObject ?: return@mapNotNull null
            Entry(
                key = e.s("key") ?: return@mapNotNull null,
                kind = e.s("kind") ?: "",
                time = e.s("time") ?: "",
                reason = e.s("reason") ?: "",
                module = e.s("module") ?: "",
                raw = e.s("raw"),
                symbols = e.s("symbols"),
                symbolized = e.s("symbolized"),
                resolved = e["resolved"]?.jsonPrimitive?.intOrNull ?: 0,
                processed = e["processed"]?.jsonPrimitive?.intOrNull ?: 0,
            )
        }
        return list to o["main"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
    }
}
