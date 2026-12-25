package ohd.core.actions

import ohd.core.DeviceKind
import ohd.core.Hdc
import ohd.core.OhdConfig
import ohd.core.Out
import ohd.platform.Env
import ohd.platform.OhdPath
import ohd.platform.fs

/**
 * 压测/连招前的 libkn.so 符号化兜底。
 *
 * `sym` 符号化 native 崩溃要求本地有一份 buildId 与设备一致的 libkn.so；
 * 本地 build 产物若与设备正在跑的版本对不上（或本地根本没有），崩溃后再找就晚了
 * ——设备可能已被重装覆盖。所以在驱动开跑前先把兜底做掉：
 *
 * 1. 优先从设备直接拉 libkn.so（root/模拟器可读；普通真机 shell 无权限读应用沙箱）。
 * 2. 拉不到 → 去用户设的 so 路径（OHD_SO_DIR）确认本地有没有 libkn.so：
 *    有就够用，没有才提醒备份。不勉强自己去碰无权限路径。
 */
object LibknBackup {
    // faultlog 揭示的稳定路径：OHOS 应用 native 库统一放这里，与 bundle 无关。
    const val DEVICE_PATH = "/data/storage/el1/bundle/libs/arm64/libkn.so"
    const val NAME = "libkn.so"

    /** 备份落点。SymCap 默认把它算进 soDirs，符号化时从这里也能找到。 */
    fun cacheDir(): OhdPath = Env.home.resolve(".ohd").resolve("so-cache")

    fun ensure(hdc: Hdc, out: Out) {
        if (hdc.kind != DeviceKind.OHOS) return
        // 1. 设备直拉（best-effort，不重试、不换路径）
        val local = cacheDir().resolve(NAME)
        if (hdc.recv(DEVICE_PATH, local).ok) {
            out.info("已备份设备 libkn.so → $local（符号化兜底）")
            return
        }
        // 2. 拉不到（无权限）→ 本地 so 路径确认
        if (localSoDirs().any { fs.isRegularFile(it.resolve(NAME)) }) return
        out.note(
            "SO_NOT_BACKED_UP",
            "warn",
            "设备侧读不到 libkn.so（shell 无权限），本地 OHD_SO_DIR 里也没有；" +
                "崩溃后符号化可能找不到 buildId 一致的 libkn.so，请先备份当前版本的 libkn.so",
        )
    }

    private fun localSoDirs(): List<OhdPath> =
        (OhdConfig.sysenv()("OHD_SO_DIR")
            ?.split(Env.pathSeparator[0], ',')
            ?.filter { it.isNotBlank() }
            ?.map { OhdPath.of(it) }
            ?: emptyList()) + cacheDir()
}
