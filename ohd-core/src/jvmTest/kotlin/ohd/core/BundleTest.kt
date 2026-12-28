package ohd.core

import ohd.core.caps.BundleCap
import ohd.core.ext.ExtArtifacts
import ohd.core.ext.ExtKind
import ohd.core.ext.ExtSpec
import ohd.core.ext.Extension
import ohd.platform.OhdPath
import ohd.platform.fs
import ohd.platform.toJavaPath
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * bundle 会话选择 / report / zip / 缺件 exit 4 —— 全离线，不碰设备。
 */
class BundleTest {
    private val tsFmt = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    @BeforeTest
    fun isolateEvidenceRoot() {
        // 证据根换成每个用例独占的空目录，别的单测建的会话不能混进来
        Session.overrideRoot = fs.createTempDirectory("ohd-bundle-root")
    }

    @AfterTest
    fun restoreEvidenceRoot() {
        Session.overrideRoot = null
    }

    @Test
    fun defaultSincePacksOnlyRecentSessions() {
        val cwd = fs.createTempDirectory("ohd-bundle-since")
        val device = Session.defaultRoot()
        fs.createDirectories(device)
        val old = writeSession(device, "shot", LocalDateTime.now().minusHours(5))
        touchAll(old, System.currentTimeMillis() - 5 * 3_600_000L)
        val recent = writeSession(device, "shot", LocalDateTime.now().minusMinutes(30))

        val code = runBundle(cwd, Options(flags = emptySet()))
        assertEquals(ExitCode.ASSERT_FAILED, code, "缺必备件应得 4")

        val pkg = newestCase()
        val context = fs.readString(pkg.resolve("context.json"))
        assertTrue(context.contains(recent.fileName?.toString().orEmpty()), "应含近窗会话")
        assertFalse(context.contains(old.fileName?.toString().orEmpty()), "不应含 5h 前会话")
    }

    @Test
    fun latestOnlyPacksNewestSession() {
        val cwd = fs.createTempDirectory("ohd-bundle-latest")
        val device = Session.defaultRoot()
        fs.createDirectories(device)
        val a = writeSession(device, "shot-a", LocalDateTime.now().minusMinutes(20))
        val b = writeSession(device, "shot-b", LocalDateTime.now().minusMinutes(10))
        // fs 只有 lastModifiedMillis 读接口、没有设置入口：这里显式走 JVM 桥，
        // 保住「新旧会话 mtime 差 60s」这个原始构造条件，不改测试意图。
        Files.setLastModifiedTime(a.toJavaPath(), FileTime.fromMillis(System.currentTimeMillis() - 60_000))
        Files.setLastModifiedTime(b.toJavaPath(), FileTime.fromMillis(System.currentTimeMillis()))

        val code = runBundle(cwd, Options(flags = setOf("latest-only")))
        assertEquals(ExitCode.ASSERT_FAILED, code)

        val context = fs.readString(newestCase().resolve("context.json"))
        assertTrue(context.contains(b.fileName?.toString().orEmpty()))
        assertFalse(context.contains(a.fileName?.toString().orEmpty()))
    }

    @Test
    fun reportWritesMarkdownInsideCase() {
        val cwd = fs.createTempDirectory("ohd-bundle-report")
        val device = Session.defaultRoot()
        fs.createDirectories(device)
        writeSession(device, "shot", LocalDateTime.now())

        val code = runBundle(cwd, Options(flags = setOf("latest-only", "report")))
        assertEquals(ExitCode.ASSERT_FAILED, code)
        assertTrue(fs.isRegularFile(newestCase().resolve("report.md")))
    }

    @Test
    fun zipContainsCompletenessBesideCase() {
        val cwd = fs.createTempDirectory("ohd-bundle-zip")
        val device = Session.defaultRoot()
        fs.createDirectories(device)
        writeSession(device, "shot", LocalDateTime.now())

        val code = runBundle(cwd, Options(flags = setOf("latest-only", "zip")))
        assertEquals(ExitCode.ASSERT_FAILED, code)

        val pkg = newestCase()
        val zip = pkg.resolveSibling("${pkg.fileName?.toString().orEmpty()}.zip")
        assertTrue(fs.isRegularFile(zip), "zip 应在 case 旁：$zip")
        ZipFile(zip.toJavaPath().toFile()).use { z ->
            assertTrue(z.getEntry("COMPLETENESS.json") != null)
        }
    }

    @Test
    fun incompletePackageStillWrittenWithExit4() {
        val cwd = fs.createTempDirectory("ohd-bundle-exit4")
        val device = Session.defaultRoot()
        fs.createDirectories(device)
        writeSession(device, "shot", LocalDateTime.now())

        val code = runBundle(cwd, Options(flags = setOf("latest-only")))
        assertEquals(ExitCode.ASSERT_FAILED, code)
        val pkg = newestCase()
        assertTrue(fs.isRegularFile(pkg.resolve("COMPLETENESS.json")))
        assertTrue(fs.isRegularFile(pkg.resolve("README.md")))
    }

    @Test
    fun crashesDedupedAndPairedByFaultName() {
        val cwd = fs.createTempDirectory("ohd-bundle-crashes")
        val device = Session.defaultRoot()
        fs.createDirectories(device)
        val x = "cppcrash-com.x-1001-20261228100000"
        val y = "appfreeze-com.x-1001-20261228110000"
        val rawX = """
            Module name:com.x
            Timestamp:2026-12-28 10:00:00.123
            Pid:200
            Uid:1001
            Reason:Signal:SIGSEGV(SEGV_MAPERR)
            Fault thread info:
            Tid:200, Name:main
            #00 pc 0000000000001234 /data/storage/el1/bundle/libs/arm64/libkn.so(aaaaaaaaaaaaaaaa)
        """.trimIndent()
        val rawY = """
            Module name:com.x
            Pid:200
            Uid:1001
            Reason:THREAD_BLOCK_6S
            TIMESTAMP:2026/12/28-11:00:00:000
            Tid:200, Name:main
            #00 pc 0000000000005678 /system/lib64/libace.z.so(bbbbbbbbbbbbbbbb)
        """.trimIndent()
        fun symbols(source: String, reason: String) =
            """{"schema":"ohd-symbols/1","source":"$source","reason":"$reason","module":"com.x",""" +
                """"frames":[{"index":0,"pc":"0x1234","so":"libkn.so","function":"foo","location":"A.kt:1","note":""}]}"""

        // 老会话：crash 能力产出的原文不带故障名，只能从正文拼名
        writeSession(
            device, "crash", LocalDateTime.now().minusMinutes(20),
            mapOf("001-faultlog.txt" to (rawX to "faultlog")),
        )
        // 批量 sym：同一条 X（应去重）+ 一条 appfreeze Y
        writeSession(
            device, "sym", LocalDateTime.now().minusMinutes(10),
            mapOf(
                "001-faultlog-$x.txt" to (rawX to "faultlog"),
                "002-symbols-$x.json" to (symbols(x, "Signal:SIGSEGV(SEGV_MAPERR)") to "symbols"),
                "003-symbolized-$x.txt" to ("# 来源: $x\n\n$rawX" to "symbolized"),
                "004-faultlog-$y.txt" to (rawY to "faultlog"),
                "005-symbols-$y.json" to (symbols(y, "THREAD_BLOCK_6S") to "symbols"),
            ),
        )

        runBundle(cwd, Options(flags = setOf("report")))
        val pkg = newestCase()
        val crashDir = pkg.resolve("crash")
        val names = fs.list(crashDir).use { s -> s.map { it.fileName.toString() }.toList() }.sorted()
        assertEquals(
            listOf("$y.log", "$y.symbols.json", "$x.log", "$x.symbols.json", "$x.symbolized.txt", "index.json").sorted(),
            names,
            "同一崩溃只收一份，三份文件共用故障名前缀",
        )
        val index = fs.readString(crashDir.resolve("index.json"))
        assertTrue(index.contains("\"main\": \"$x\"") || index.contains("\"main\":\"$x\""), "cppcrash 优先于更晚的 appfreeze：$index")
        val completeness = fs.readString(pkg.resolve("COMPLETENESS.json"))
        assertFalse(completeness.contains("SYMBOLS") || completeness.contains("不是同一次现场"), completeness)
        val report = fs.readString(pkg.resolve("report.md"))
        assertTrue(report.contains("去重后 2 条") && report.contains(y), report)
    }

    @Test
    fun longRunInGlobalRootAndLegacyCwdSessionsCollected() {
        val deviceRoot = Session.defaultRoot()
        fs.createDirectories(deviceRoot)
        // 3h 前开跑、刚刚还在写：默认 2h 窗口也必须收
        val monkey = writeSession(deviceRoot, "monkey", LocalDateTime.now().minusHours(3))
        val stale = writeSession(deviceRoot, "shot", LocalDateTime.now().minusHours(4))
        touchAll(stale, System.currentTimeMillis() - 4 * 3_600_000L)
        // 旧版本按执行目录落盘的会话：在那个目录下打包时仍要带上
        val cwd = fs.createTempDirectory("ohd-bundle-legacy-cwd")
        val legacyDevice = Session.legacyRoot(cwd).resolve("device")
        fs.createDirectories(legacyDevice)
        val legacy = writeSession(legacyDevice, "shot-old", LocalDateTime.now().minusMinutes(5))

        runBundle(cwd, Options(flags = emptySet()))

        assertFalse(fs.exists(Session.legacyRoot(cwd).resolve("cases")), "包不应落在执行目录")
        val context = fs.readString(newestCase().resolve("context.json"))
        assertTrue(context.contains(monkey.fileName.toString()), "长跑会话应按最后活动时间入选")
        assertFalse(context.contains(stale.fileName.toString()), "4h 前就停了的会话不该入选")
        assertTrue(context.contains(legacy.fileName.toString()), "执行目录下旧位置的会话也应入选")
    }

    @Test
    fun killedSessionArtifactsInferredFromNames() {
        val cwd = fs.createTempDirectory("ohd-bundle-killed")
        val s = Session.create("monkey")
        // 只有开工占位 manifest（status=running），产物未登记
        fs.writeString(s.dir.resolve("001-hilog.txt"), "I/app: hello\n")
        fs.writeString(s.dir.resolve("002-monkey-samples.csv"), "time,pss_kb,cpu_percent\n2026-12-28T10:00:00,100,1\n")
        fs.writeString(s.dir.resolve("003-monkey.ohd"), "tap 1 1\n")

        runBundle(cwd, Options(flags = setOf("latest-only")))
        val pkg = newestCase()
        assertTrue(fs.isRegularFile(pkg.resolve("logs/app.log")))
        assertTrue(fs.isRegularFile(pkg.resolve("metrics/sample.csv")))
        assertTrue(fs.isRegularFile(pkg.resolve("repro/steps.ohd")))
    }

    @Test
    fun extensionSessionWithExternalDirGoesToExt() {
        val cwd = fs.createTempDirectory("ohd-bundle-ext")
        val captures = fs.createTempDirectory("ohd-bundle-captures").resolve("20261228-030000")
        fs.createDirectories(captures)
        fs.writeString(captures.resolve("REPORT.md"), "# report\n")
        fs.writeString(captures.resolve("memory_samples.csv"), "ts,total\n1,2\n")
        fs.writeString(captures.resolve("hilog_filtered.log"), "x\n")
        fs.writeString(captures.resolve("capture.pid"), "123\n")
        val (spec, errors) = ExtSpec.parse(
            listOf(
                "#!/usr/bin/env python3",
                "# @ohd-collect report REPORT.md",
                "# @ohd-collect log hilog_filtered.log",
                "# @ohd-collect metrics *_samples.csv",
                "# @ohd-ignore capture.pid",
            ),
        )
        assertTrue(errors.isEmpty(), errors.toString())
        val ext = Extension("scene_capture", cwd.resolve("scene_capture.py"), ExtKind.PYTHON, "x", spec)
        val exit = ExtArtifacts.runInSession(ext, emptyMap(), true, null, null) { env ->
            val dir = OhdPath.of(env.getValue(ExtArtifacts.ENV_SESSION_DIR))
            fs.writeString(dir.resolve(ExtArtifacts.EXTERNAL_FILE), ExtArtifacts.externalJson(listOf(captures)))
            0
        }
        assertEquals(0, exit)

        runBundle(cwd, Options(flags = setOf("latest-only", "report")))
        val pkg = newestCase()
        val extDir = fs.list(pkg.resolve("ext")).use { it.toList() }.single()
        assertTrue(fs.isRegularFile(extDir.resolve("REPORT.md")), "外链目录的产物应收进 ext/<会话名>/")
        assertFalse(fs.exists(extDir.resolve("capture.pid")), "@ohd-ignore 的文件不该进包")
        assertTrue(fs.readString(pkg.resolve("report.md")).contains("REPORT.md"), "扩展报告应在 report.md 里列出")
        val completeness = fs.readString(pkg.resolve("COMPLETENESS.json"))
        assertTrue(Regex(""""logs"\s*:\s*\{[^}]*"status"\s*:\s*"ok"""").containsMatchIn(completeness), completeness)
        assertTrue(Regex(""""metrics"\s*:\s*\{[^}]*"status"\s*:\s*"ok"""").containsMatchIn(completeness), completeness)
    }

    @Test
    fun acceptsListsNewFlags() {
        val a = BundleCap().accepts
        assertTrue("report" in a && "zip" in a && "latest-only" in a)
        assertTrue(BundleCap().usage.contains("2h"))
    }

    private fun runBundle(cwd: OhdPath, options: Options): Int {
        val ctx = RunContext(
            env = Env(),
            out = Out(jsonMode = true),
            options = options,
            cwd = cwd,
        )
        return BundleCap().run(ctx)
    }

    private fun touchAll(dir: OhdPath, ms: Long) {
        fs.list(dir).use { s -> s.forEach { Files.setLastModifiedTime(it.toJavaPath(), FileTime.fromMillis(ms)) } }
        Files.setLastModifiedTime(dir.toJavaPath(), FileTime.fromMillis(ms))
    }

    private fun newestCase(): OhdPath = newestCaseIn(Session.evidenceRoot().resolve("cases"))

    private fun newestCaseIn(cases: OhdPath): OhdPath {
        return fs.list(cases).use { s ->
            s.filter { fs.isDirectory(it) }
                .maxByOrNull { fs.lastModifiedMillis(it) }
                ?: throw NoSuchElementException("cases 下没有会话目录：$cases")
        }
    }

    private fun writeSession(
        deviceRoot: OhdPath,
        capability: String,
        at: LocalDateTime,
        /** 文件名 → (内容, kind)；不给就只放一张截图 */
        files: Map<String, Pair<String, String>>? = null,
    ): OhdPath {
        val dir = deviceRoot.resolve("${tsFmt.format(at)}-$capability")
        fs.createDirectories(dir)
        val artifacts = if (files == null) {
            // 最小 JPEG（SOI+EOI），足以被 copy 进 frames/
            fs.writeBytes(dir.resolve("001-shot.jpeg"), byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            """[{"path": "001-shot.jpeg", "kind": "shot"}]"""
        } else {
            files.forEach { (name, v) -> fs.writeString(dir.resolve(name), v.first) }
            files.entries.joinToString(",", "[", "]") { (name, v) -> """{"path": "$name", "kind": "${v.second}"}""" }
        }
        val manifest = """
            {
              "schema": "ohd-manifest/1",
              "capability": "$capability",
              "device": {"model": "TestPhone", "softwareVersion": "OpenHarmony 1.0", "connectKey": "SERIAL12345678"},
              "artifacts": $artifacts
            }
        """.trimIndent()
        fs.writeString(dir.resolve("manifest.json"), manifest)
        return dir
    }
}
