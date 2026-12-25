package ohd.core.caps

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ohd.core.Capability
import ohd.core.DeviceKind
import ohd.core.ExitCode
import ohd.core.Hdcs
import ohd.core.OhdError
import ohd.core.RunContext
import ohd.core.Session
import ohd.core.parsers.GpuCtxParser
import ohd.platform.Env
import ohd.platform.fmt

/** GPU 渲染上下文（kmd-ctx）占用观测：`hidumper -s RenderService -a dumpGpuMem`，按 VK/GLCL 分组定位显存大头。 */
class GpuCtxCap : Capability {
    override val name = "gpuctx"
    override val summary = "GPU 渲染上下文占用（dumpGpuMem 的 kmd-ctx，按 VK/GLCL 分组定位显存大头）"
    override val usage = "ohd gpuctx [--top N]"
    override val example = "ohd gpuctx --top 10"
    override val accepts: Set<String> = setOf("top")

    override fun run(ctx: RunContext): Int {
        val started = Env.nowMillis()
        val hdc = Hdcs.forDevice(ctx)
        if (hdc.kind != DeviceKind.OHOS) {
            throw OhdError(ExitCode.UNSUPPORTED, "gpuctx 仅 OHOS 支持", "依赖 hidumper -s RenderService，其他平台无此服务")
        }
        val session = Hdcs.session(ctx, "gpuctx")
        val r = Hdcs.sh(session, hdc, "hidumper -s RenderService -a dumpGpuMem", 30_000)
        Hdcs.requireOk(r, "GPU 上下文查询")
        if (session != null) {
            val p = session.nextPath("gpuctx", "txt")
            Session.writeText(p, r.stdout)
            session.register(p, "gpuctx-raw")
        }
        val report = GpuCtxParser.parse(r.stdout)
        val total = report.totalKb
        val top = ctx.options.int("top", 10)
        val rows = report.rows.sortedByDescending { it.usedKb }.take(top)
        if (ctx.out.jsonMode) {
            val data = buildJsonObject {
                put("totalKb", total)
                put("rows", buildJsonArray {
                    rows.forEach { row ->
                        add(buildJsonObject {
                            put("ctx", row.ctx)
                            put("type", row.type)
                            put("usedKb", row.usedKb)
                            put("pct", if (total > 0) fmt("%.1f%%", row.usedKb * 100.0 / total) else "-")
                        })
                    }
                })
            }
            ctx.out.finish("gpuctx", true, data, Env.nowMillis() - started)
            return ExitCode.OK
        }
        ctx.out.table(
            listOf("ctx", "类型", "占用(KB)", "占比"),
            rows.map { row ->
                val pct = if (total > 0) fmt("%.1f%%", row.usedKb * 100.0 / total) else "-"
                listOf(row.ctx, row.type, row.usedKb.toString(), pct)
            }
        )
        ctx.out.info("hvgr0 总占用 = ${total}KB；仅第 3 列口径已标定（各 ctx 求和 = 总值），其余列口径未定")
        return ExitCode.OK
    }
}
