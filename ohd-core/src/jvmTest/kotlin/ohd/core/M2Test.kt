package ohd.core

import ohd.core.actions.UiActions
import ohd.core.caps.FaultNames
import ohd.core.parsers.CrashParser
import ohd.core.parsers.NativeFrame
import ohd.core.symbol.SymbolizedText
import ohd.core.symbol.Symbolizer
import ohd.platform.OhdPath
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun fixture(name: String): String =
    Paths.get("src/jvmTest/resources/fixtures/$name").toFile().readText()

class CrashParserTest {

    @Test
    fun parsesJsCrash() {
        val r = CrashParser.parse(fixture("crash-jscrash.txt"), "jscrash-com.tencent.compose-1-20261016213908")
        assertEquals("jscrash", r.kind)
        assertEquals("SyntaxError", r.reason)
        assertEquals("com.tencent.compose", r.module)
        assertEquals("arm64-v8a", r.abi)
        assertTrue(r.buildInfo.contains("SGT-AL50"), "构建信息未解析：${r.buildInfo}")
        assertTrue(r.jsStack.isNotEmpty(), "JS 栈为空")
        assertTrue(r.nativeFrames.isNotEmpty(), "native 帧为空")
    }

    @Test
    fun framesCarryBuildIdAndSoName() {
        val r = CrashParser.parse(fixture("crash-jscrash.txt"))
        val libark = r.nativeFrames.first { it.soName == "libark_jsruntime.so" }
        assertEquals("/system/lib64/platformsdk/libark_jsruntime.so", libark.soPath)
        assertNotNull(libark.buildId, "buildId 缺失")
        assertEquals(32, libark.buildId!!.length)
        assertTrue(libark.pc > 0)
    }

    @Test
    fun parsesAppFreeze() {
        val r = CrashParser.parse(fixture("crash-appfreeze.txt"), "appfreeze-com.tencent.compose-1-20261016181424")
        assertEquals("appfreeze", r.kind)
        assertEquals("THREAD_BLOCK_6S", r.reason)
        assertTrue(r.nativeFrames.isNotEmpty(), "appfreeze 里应有 native 帧")
        assertTrue(r.threadHeaders.isNotEmpty(), "应解析出线程头 Tid:")
        assertTrue(r.pageHistory.isNotEmpty(), "应解析出页面轨迹")
    }

    @Test
    fun frameWithSymbolAndLongBuildId() {
        // 40 位 buildId + 内联符号 + 偏移
        val line = "#03 pc 0000000000040928 /system/lib64/chipset-sdk-sp/libsurface.z.so" +
            "(OHOS::BufferQueue::RequestBufferLocked(OHOS::BufferRequestConfig const&)+1772)" +
            "(ea3f413bfe7fd0f4fc193db36c0ec718)"
        val f = CrashParser.parseFrame(line)
        assertNotNull(f)
        assertEquals(3, f.index)
        assertEquals("libsurface.z.so", f.soName)
        assertEquals("ea3f413bfe7fd0f4fc193db36c0ec718", f.buildId)
        assertTrue(f.inlineSymbol!!.startsWith("OHOS::BufferQueue"))
    }

    @Test
    fun rejectsNonFrameLines() {
        assertEquals(null, CrashParser.parseFrame("at onCreate entry (x.ets:34:5)"))
        assertEquals(null, CrashParser.parseFrame(""))
    }
}

class FaultNamesTest {

    @Test
    fun classifiesByPrefix() {
        assertEquals("crash", FaultNames.kindOf("cppcrash-com.x-20020245-20261120140554"))
        assertEquals("crash", FaultNames.kindOf("jscrash-com.x-20020245-20261120140554"))
        assertEquals("freeze", FaultNames.kindOf("appfreeze-com.x-20020245-20261120140554"))
        assertEquals("freeze", FaultNames.kindOf("sysfreeze-foundation-1-20261120140554"))
        assertEquals("other", FaultNames.kindOf("syswarning-foundation-1-20261120140554"))
    }

    @Test
    fun extractsLastTimestamp() {
        assertEquals("20261120140554", FaultNames.stampOf("cppcrash-com.x-20020245-20261120140554"))
        assertEquals(null, FaultNames.stampOf("cppcrash-com.x"))
    }

    @Test
    fun sinceAcceptsAbsoluteAndRelative() {
        assertEquals("20261228093000", FaultNames.parseSinceStamp("2026-12-28 09:30"))
        assertEquals("20261228000000", FaultNames.parseSinceStamp("2026-12-28"))
        assertEquals("20261228093015", FaultNames.parseSinceStamp("20261228093015"))
        assertEquals("00000000000000", FaultNames.parseSinceStamp("0"))
        val now = ohd.platform.TimeFmt.parse("20261228120000", "yyyyMMddHHmmss")!!
        assertEquals("20261228100000", FaultNames.parseSinceStamp("2h", now))
        assertFailsWith<OhdError> { FaultNames.parseSinceStamp("yesterday") }
        assertFailsWith<OhdError> { FaultNames.parseKinds("crash,anr") }
        assertEquals(setOf("crash", "freeze"), FaultNames.parseKinds("Crash, freeze"))
    }
}

class CrashIndexKeyTest {

    @Test
    fun keyFromSessionAndBundleFileNames() {
        val k = "cppcrash-com.x-20020249-20261226095422"
        assertEquals(k, ohd.core.analysis.CrashIndex.keyFromFileName("001-faultlog-$k.txt"))
        assertEquals(k, ohd.core.analysis.CrashIndex.keyFromFileName("012-symbolized-$k.txt"))
        assertEquals(k, ohd.core.analysis.CrashIndex.keyFromFileName("$k.symbols.json"))
        assertEquals(k, ohd.core.analysis.CrashIndex.keyFromFileName(k))
        assertEquals(null, ohd.core.analysis.CrashIndex.keyFromFileName("001-faultlog.txt"))
    }

    @Test
    fun keyFromContentMatchesDeviceName() {
        val key = ohd.core.analysis.CrashIndex.keyFromContent(fixture("crash-appfreeze.txt"))
        assertNotNull(key)
        assertTrue(key.startsWith("appfreeze-com.tencent.compose-"), key)
        assertTrue(Regex("""-\d{14}$""").containsMatchIn(key), key)
    }
}

class StackPartTest {

    @Test
    fun cppcrashKeepsHeadAndFaultThreadOnly() {
        val raw = """
            Module name:com.x
            Pid:100
            Reason:Signal:SIGSEGV(SEGV_MAPERR)
            Fault thread info:
            Tid:105, Name:worker
            #00 pc 0000000000001234 /data/libs/arm64/libkn.so(0123456789abcdef0123456789abcdef)
            Registers:
            x0:0000000000000000
            Other thread info:
            Tid:100, Name:main
            #00 pc 0000000000005678 /system/lib64/libace.z.so(0123456789abcdef0123456789abcdef)
            Maps:
            5a00-5b00 r--p libkn.so
        """.trimIndent()
        val part = CrashParser.stackPart(raw)
        assertTrue(part.contains("Reason:Signal"), part)
        assertTrue(part.contains("Tid:105") && part.contains("x0:"), part)
        assertTrue(!part.contains("Tid:100") && !part.contains("Maps:"), part)
        assertEquals(1, CrashParser.parse(part).nativeFrames.size)
    }

    @Test
    fun appfreezeKeepsMainThread() {
        val part = CrashParser.stackPart(fixture("crash-appfreeze.txt"))
        assertTrue(part.contains("Tid:10955"), "应保留主线程")
        assertTrue(!part.contains("Tid:11321"), "不应包含其它线程")
        assertTrue(part.contains("mainHandler") || part.contains("Reason:THREAD_BLOCK_6S"))
        assertTrue(CrashParser.parse(part).nativeFrames.isNotEmpty())
    }

    @Test
    fun jscrashWithoutThreadsUnchanged() {
        val raw = fixture("crash-jscrash.txt")
        assertEquals(raw, CrashParser.stackPart(raw))
    }
}

// 靠 `#!/bin/sh` 假 readelf / addr2line + 执行位驱动真实调用链，Windows 无对应语义，跳过。
@org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
class SymbolizerBatchTest {

    private fun script(dir: java.nio.file.Path, name: String, body: String): OhdPath {
        val f = dir.resolve(name)
        java.nio.file.Files.writeString(f, "#!/bin/sh\n$body\n")
        f.toFile().setExecutable(true)
        return OhdPath.of(f.toString())
    }

    @Test
    fun onlyMatchingSoIsSymbolizedInOneCall() {
        val tmp = java.nio.file.Files.createTempDirectory("ohd-sym")
        val libs = java.nio.file.Files.createDirectories(tmp.resolve("libs/arm64-v8a"))
        val elf = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())
        java.nio.file.Files.write(libs.resolve("libkn.so"), elf)
        java.nio.file.Files.write(libs.resolve("libold.so"), elf)
        val calls = tmp.resolve("calls.log")
        val readelf = script(
            tmp, "readelf",
            """case "${'$'}2" in *libkn.so) echo "Build ID: aaaaaaaaaaaaaaaa1111";; *) echo "Build ID: bbbbbbbbbbbbbbbb2222";; esac""",
        )
        // 每次调用记一行；按参数里的地址逐个吐 JSON
        val addr2line = script(
            tmp, "addr2line",
            """
            echo call >> "$calls"
            shift 6
            printf '['; sep=''
            for a in "${'$'}@"; do printf '%s{"Address":"%s","Symbol":[{"FunctionName":"fn_%s","FileName":"/src/A.kt","Line":7}]}' "${'$'}sep" "${'$'}a" "${'$'}a"; sep=','; done
            echo ']'
            """.trimIndent(),
        )
        val sym = Symbolizer(addr2line, readelf, listOf(OhdPath.of(libs.toString())))

        fun frame(i: Int, pc: String, so: String, id: String) =
            CrashParser.parseFrame("#%02d pc %s /data/libs/arm64/%s(%s)".format(i, pc, so, id))!!
        val frames = listOf(
            frame(0, "0000000000001000", "libkn.so", "aaaaaaaaaaaaaaaa"),
            frame(1, "0000000000002000", "libkn.so", "aaaaaaaaaaaaaaaa"),
            frame(2, "0000000000003000", "libold.so", "cccccccccccccccc"),
            frame(3, "0000000000004000", "libace.z.so", "dddddddddddddddd"),
        )
        val r = sym.resolveAll(frames)
        assertEquals("fn_0x1000", r[0].function)
        assertEquals("/src/A.kt:7", r[1].location)
        assertEquals("BUILD_ID_MISMATCH", r[2].note)
        assertEquals("MISSING_SO", r[3].note)
        assertEquals(1, java.nio.file.Files.readAllLines(calls).size, "同一 so 的地址应合并成一次 addr2line")

        // 第二份日志里同地址命中缓存，不再起进程
        sym.resolveAll(frames.take(1))
        assertEquals(1, java.nio.file.Files.readAllLines(calls).size)
    }
}

class SymbolizedTextTest {

    private fun resolved(f: NativeFrame, fn: String?, loc: String?, note: String?) =
        Symbolizer.Resolved(f, null, null, note == null, fn, loc, note)

    @Test
    fun annotatesFramesInPlaceAndSkipsMissingSo() {
        val raw = """
            Reason:Signal:SIGSEGV(SEGV_MAPERR)
            Tid:1, Name:main
            #00 pc 0000000000001234 /data/storage/el1/bundle/libs/arm64/libkn.so(abc)(0123456789abcdef0123456789abcdef)
            #01 pc 0000000000005678 /system/lib64/libace.z.so(0123456789abcdef0123456789abcdef)
            Tid:2, Name:worker
            #00 pc 0000000000001234 /data/storage/el1/bundle/libs/arm64/libkn.so(abc)(0123456789abcdef0123456789abcdef)
        """.trimIndent()
        val frames = CrashParser.parse(raw).nativeFrames
        assertEquals(3, frames.size)
        val out = SymbolizedText.render(
            raw,
            listOf(
                resolved(frames[0], "kfun:foo()", "Foo.kt:12", null),
                resolved(frames[1], null, null, "MISSING_SO"),
                resolved(frames[2], "kfun:foo()", "Foo.kt:12", "BUILD_ID_MISMATCH"),
            ),
            header = listOf("来源: test"),
        )
        val lines = out.lines()
        assertEquals("# 来源: test", lines[0])
        val i0 = lines.indexOfFirst { it.startsWith("#00 pc") }
        assertEquals("    -> kfun:foo() at Foo.kt:12", lines[i0 + 1])
        assertTrue(lines[i0 + 3].startsWith("Tid:2"), "缺 so 的帧不应插标注：\n$out")
        assertTrue(lines.last { it.contains("->") }.contains("[BUILD_ID_MISMATCH"), out)
        assertTrue(out.contains("Reason:Signal:SIGSEGV"), "原文必须保留")
    }
}

class UiActionsTest {

    @Test
    fun parsesScriptWithCommentsAndAliases() {
        val script = """
            # 登录流程
            tap 640 1200
            doubleTap 100 200
            longPress 100 300
            swipe 100 800 100 200 600
            key Back
            text hello world
            inputText 300 500 用户名
            sleep 500ms
            shot
        """.trimIndent()
        val actions = UiActions.parseScript(script)
        assertEquals(9, actions.size, "注释应被跳过")
        assertEquals(UiActions.Kind.TAP, actions[0].kind)
        assertEquals(UiActions.Kind.SHOT, actions.last().kind)
        // text 后的整段作为单个参数（含空格）
        assertEquals("hello world", actions.first { it.kind == UiActions.Kind.TEXT }.args[0])
        assertEquals(3, actions.first { it.kind == UiActions.Kind.INPUT_TEXT }.args.size)
    }

    @Test
    fun unknownActionReportsLineNumber() {
        val e = assertFailsWith<UiActions.ScriptError> {
            UiActions.parseScript("tap 1 2\nfoobar 3 4")
        }
        assertTrue(e.message!!.contains("第 2 行"), e.message)
    }

    @Test
    fun missingArgsRejected() {
        val e = assertFailsWith<UiActions.ScriptError> { UiActions.parseScript("tap 640") }
        assertTrue(e.message!!.contains("参数不足"), e.message)
    }

    @Test
    fun nonIntegerCoordinateRejected() {
        val e = assertFailsWith<UiActions.ScriptError> { UiActions.parseScript("tap abc 200") }
        assertTrue(e.message!!.contains("不是整数"), e.message)
    }

    @Test
    fun commandsMatchUitestSyntax() {
        val a = UiActions.parseScript(
            """
            tap 10 20
            doubleTap 30 40
            swipe 1 2 3 4 600
            key Back
            text hi there
            """.trimIndent(),
        )
        assertEquals("uitest uiInput click 10 20", UiActions.shellCommand(a[0]))
        assertEquals("uitest uiInput doubleClick 30 40", UiActions.shellCommand(a[1]))
        assertEquals("uitest uiInput swipe 1 2 3 4 600", UiActions.shellCommand(a[2]))
        assertEquals("uitest uiInput keyEvent Back", UiActions.shellCommand(a[3]))
        assertTrue(UiActions.shellCommand(a[4])!!.startsWith("uitest uiInput text 'hi there'"))
    }

    @Test
    fun singleQuoteEscaped() {
        assertEquals("'it'\\''s'", UiActions.quote("it's"))
    }
}
