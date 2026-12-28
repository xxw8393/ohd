package ohd.core.ext

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import ohd.core.ExitCode
import ohd.core.Session
import ohd.platform.OhdPath
import ohd.platform.fs

/**
 * 扩展的会话约定（产物「在哪」）；「是什么」由脚本头部声明，见 [ExtSpec]。
 *
 * ohd 拉起扩展前在证据根下建会话目录，经 `OHD_SESSION_DIR` 交给脚本。脚本二选一：
 * - 直接把产物写进该目录（推荐）；
 * - 产物写在自己的目录（如 `--out-dir`），在会话目录放 `external.json`：`{"dirs": ["/abs/dir"]}`。
 */
object ExtArtifacts {
    const val EXTERNAL_FILE = "external.json"
    const val ENV_SESSION_DIR = "OHD_SESSION_DIR"

    /** 会话产物：[rel] 是包内 `ext/<会话名>/` 下的位置，[match] 是给 glob 匹配的相对路径。 */
    data class Ref(val file: OhdPath, val rel: String, val match: String)

    /** 类别 → 会话 manifest / bundle 用的 kind。crash 直接用 faultlog，与其它会话的崩溃一起去重。 */
    fun kindFor(category: String): String = if (category == "crash") "faultlog" else "ext-$category"

    fun externalDirs(sessionDir: OhdPath): List<OhdPath> {
        val f = sessionDir.resolve(EXTERNAL_FILE)
        if (!fs.isRegularFile(f)) return emptyList()
        val o = runCatching { Json.parseToJsonElement(fs.readString(f)).jsonObject }.getOrNull() ?: return emptyList()
        return (o["dirs"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.content?.let { p -> OhdPath.of(p) } }
            .filter { fs.isDirectory(it) }
    }

    /** 会话内（除 manifest/external.json）与外链目录下的全部文件。 */
    fun files(sessionDir: OhdPath): List<Ref> {
        val out = mutableListOf<Ref>()
        fun collect(root: OhdPath, prefix: String, local: Boolean) {
            fs.walk(root).use { s ->
                s.filter { fs.isRegularFile(it) }.forEach { f ->
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    if (local && (rel == "manifest.json" || rel == EXTERNAL_FILE)) return@forEach
                    out += Ref(f, if (prefix.isEmpty()) rel else "$prefix/$rel", rel)
                }
            }
        }
        collect(sessionDir, "", true)
        val ext = externalDirs(sessionDir)
        ext.forEach { d -> collect(d, if (ext.size == 1) "" else d.fileName?.toString() ?: "external", false) }
        return out
    }

    /** 最近一次写入时刻：长跑扩展的产物在外链目录里持续更新，只看会话目录会误判为早已结束。 */
    fun lastActivity(sessionDir: OhdPath): Long? {
        fun top(d: OhdPath): List<OhdPath> = runCatching { fs.list(d).use { it.toList() } }.getOrDefault(emptyList())
        fun mtime(p: OhdPath): Long? = runCatching { fs.lastModifiedMillis(p) }.getOrNull()
        val local = top(sessionDir).mapNotNull(::mtime)
        // 外链目录多看一层：多设备时按序列号分子目录
        val external = externalDirs(sessionDir).flatMap { d ->
            top(d).flatMap { c -> listOf(c) + if (fs.isDirectory(c)) top(c) else emptyList() }
        }.mapNotNull(::mtime)
        return (local + external + listOfNotNull(mtime(sessionDir))).maxOrNull()
    }

    /**
     * 带会话跑扩展：[archive] 为假（--no-archive）时原样执行。
     * 开工先把收集声明写进占位 manifest（被强杀也能按声明收）；
     * 退出后按声明登记产物；什么都没留下就删掉空会话，免得污染会话列表。
     */
    fun runInSession(
        ext: Extension,
        env: Map<String, String>,
        archive: Boolean,
        sessionRoot: OhdPath?,
        device: String?,
        run: (Map<String, String>) -> Int,
    ): Int {
        if (!archive) return run(env)
        val s = runCatching { Session.create(ext.name, sessionRoot, label = device) }.getOrNull() ?: return run(env)
        val meta = mapOf("extension" to ext.name, "extensionFile" to ext.file.toString())
        runCatching { s.writeManifest(null, meta, running = true, spec = ext.spec) }
        var exit = ExitCode.UNSUPPORTED
        try {
            exit = run(env + (ENV_SESSION_DIR to s.dir.toAbsolutePath().toString()))
            return exit
        } finally {
            runCatching {
                val local = files(s.dir).filter { it.file.startsWith(s.dir) }
                if (local.isEmpty() && externalDirs(s.dir).isEmpty()) {
                    fs.deleteRecursively(s.dir)
                } else {
                    local.forEach { r -> ext.spec.categoryOf(r.match)?.let { s.register(r.file, kindFor(it)) } }
                    s.writeManifest(null, meta + ("exit" to exit.toString()), spec = ext.spec)
                }
            }
        }
    }

    fun externalJson(dirs: List<OhdPath>): String = buildJsonObject {
        put("schema", "ohd-external/1")
        put("dirs", buildJsonArray { dirs.forEach { add(JsonPrimitive(it.toAbsolutePath().toString())) } })
    }.toString()

    /** manifest 里记录的声明；老会话/非 ohd 目录没有时返回空声明。 */
    fun specOf(manifest: JsonObject): ExtSpec = ExtSpec.fromJson(manifest["extensionSpec"]) ?: ExtSpec.EMPTY
}
