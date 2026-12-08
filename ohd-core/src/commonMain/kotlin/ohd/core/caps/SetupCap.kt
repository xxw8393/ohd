package ohd.core.caps

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ohd.core.Capability
import ohd.core.Devices
import ohd.core.ExitCode
import ohd.core.OhdConfig
import ohd.core.RunContext
import ohd.platform.Env
import ohd.platform.OhdPath
import ohd.platform.fs

/**
 * 首次使用一条命令配好：hdc / llvm / python / JAVA_HOME / hap 目录 / so 目录 / 默认设备。
 *
 * 非交互：无 stdin，靠探测 + 输出引导。hap-dir / so-dir 传目录直接用；传 .hap/.so 文件
 * 自动拷贝到 `~/.ohd/hap` / `~/.ohd/so` 再固化目录。探测不到或没传就跳过并提示下一步。
 * 要人工补用 `ohd config set`，要选默认设备用 `ohd devices use <key>`。
 */
class SetupCap : Capability {
    override val name = "setup"
    override val summary = "首次配置：固化 hdc/llvm/python/JAVA_HOME/hap 目录/so 目录/默认设备"
    override val usage = "ohd setup [--dry-run] [--hap-dir <目录|.hap>] [--so-dir <目录|.so>] [--json]"
    override val example = "ohd setup --hap-dir ~/build/signed/app.hap --so-dir ~/build/libs"
    override val accepts: Set<String> = setOf("dry-run", "hap-dir", "so-dir")
    override val maxPositionals = 0

    override fun run(ctx: RunContext): Int {
        val started = Env.nowMillis()
        val dryRun = ctx.options.bool("dry-run")
        val changes = mutableListOf<Pair<String, String>>()

        // 注意别叫 put：会遮蔽下面 buildJsonObject 里的 put，导致迭代 changes 时又往里加，
        // 最终 ConcurrentModificationException。
        fun stage(key: String, value: String?) {
            if (value.isNullOrBlank()) return
            changes += key to value
            if (!dryRun) OhdConfig.set(key, value)
        }

        // 工具链：探测到就固化（ctx.env 已含「配置优先」，这里把 PATH/SDK 探测结果沉淀下来）
        if (ctx.env.hdc.found) stage("OHD_HDC", ctx.env.hdc.path?.toString())
        if (ctx.env.llvmAddr2line.found) stage("OHD_LLVM_ADDR2LINE", ctx.env.llvmAddr2line.path?.toString())
        stage("JAVA_HOME", Env.getRaw("JAVA_HOME"))
        stage("OHD_PYTHON", Env.getRaw("OHD_PYTHON") ?: Env.getRaw("PYTHON"))

        // hap / so：传目录直接用；传 .hap/.so 文件则拷贝到 ~/.ohd/{hap,so}/ 再固化该目录
        val copied = mutableListOf<String>()
        stage("OHD_HAP_DIR", resolveAssetDir(ctx, "hap-dir", "hap", dryRun, copied))
        stage("OHD_SO_DIR", resolveAssetDir(ctx, "so-dir", "so", dryRun, copied))

        // 默认设备：恰好一台在线就固化；多台不猜，交给 devices use
        val devices = Devices.all(ctx.env)
        val sysenv = OhdConfig.sysenv()
        if (devices.size == 1 && sysenv("OHD_DEVICE").isNullOrBlank()) {
            stage("OHD_DEVICE", devices.first().key)
        }

        val json = buildJsonObject {
            put("path", OhdConfig.path().toString())
            put("changes", buildJsonObject { changes.forEach { (k, v) -> put(k, v) } })
            put("copied", buildJsonArray { copied.forEach { add(JsonPrimitive(it)) } })
            put("devices", devices.size)
        }
        if (ctx.out.jsonMode) {
            ctx.out.finish(name, changes.isNotEmpty(), json, Env.nowMillis() - started)
            return ExitCode.OK
        }

        if (changes.isEmpty()) {
            ctx.out.info("没有可固化的配置（hdc/llvm 未探测到、未传 hap/so、无唯一在线设备）")
            ctx.out.info("下一步引导：")
            ctx.out.info("  1) 传 hap/so：ohd setup --hap-dir <签名 hap 目录或 .hap 文件> --so-dir <debug .so 目录或 .so 文件>")
            ctx.out.info("  2) 传 .hap/.so 文件时自动拷贝到 ~/.ohd/hap 与 ~/.ohd/so 并固化，install/sym 无显式路径会从这里找")
            ctx.out.info("  3) 人工补单项：ohd config set <键> <值>；选默认设备：ohd devices use <key>")
        } else {
            changes.forEach { (k, v) -> ctx.out.info("${if (dryRun) "[dry-run] " else ""}$k = $v") }
            copied.forEach { ctx.out.info("${if (dryRun) "[dry-run] " else ""}已拷贝 → $it") }
            ctx.out.info(if (dryRun) "dry-run：未写入" else "已写入 ${OhdConfig.path()}")
        }
        if (devices.size > 1) ctx.out.warn("多台在线设备，未固化默认设备；用 ohd devices use <key> 指定")
        if (devices.isEmpty() && sysenv("OHD_DEVICE").isNullOrBlank()) {
            ctx.out.warn("未检测到在线设备；连上后跑 ohd devices use <key>")
        }
        return ExitCode.OK
    }

    /** 传目录直接用；传文件拷贝到 `~/.ohd/<subdir>/` 后固化该目录。 */
    private fun resolveAssetDir(
        ctx: RunContext,
        flag: String,
        subdir: String,
        dryRun: Boolean,
        copied: MutableList<String>,
    ): String? {
        val raw = ctx.options.str(flag) ?: return null
        val p = OhdPath.of(raw).toAbsolutePath().normalize()
        return when {
            !fs.exists(p) -> {
                ctx.out.warn("$subdir 路径不存在，已跳过：$raw")
                null
            }
            // 固化绝对路径：以后在别的 cwd 跑 install/sym 也能找到
            fs.isDirectory(p) -> p.toString()
            fs.isRegularFile(p) -> {
                val dir = Env.home.resolve(".ohd").resolve(subdir)
                val dst = dir.resolve(p.fileName?.toString() ?: return raw)
                if (!dryRun) {
                    fs.createDirectories(dir)
                    fs.copy(p, dst, replaceExisting = true)
                }
                copied += dst.toString()
                dir.toString()
            }
            else -> {
                ctx.out.warn("$subdir 既不是文件也不是目录，已跳过：$raw")
                null
            }
        }
    }
}
