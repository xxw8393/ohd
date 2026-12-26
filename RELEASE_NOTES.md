# Release Notes — ohd v0.5.0

> 发布日期：2026-12-26 · 相对 `v0.4.0`

---

### 概要

- **新增鸿蒙常驻通道（`OhosAgentTransport` / `UitestDaemonTransport`）**：
  - `ohd-platform` 新增跨平台阻塞 `TcpSocket`（`jvmMain` 基于 `java.net.Socket`，`nativeMain` 基于 POSIX socket，兼容 macOS arm64 与 Linux x64；`mingwX64Main` 基于 Winsock2）。
  - `ohd-core` 新增 `OhosAgentTransport` 接口与线程安全注册表 `OhosAgentTransports`，以及基于 `hdc fport` 的默认长连接实现 `UitestDaemonTransport`（4 字节大端长度头 + JSON，默认按 `connectKey` 稳定映射到 `18000..27999` 避免多设备端口冲突）。
  - `DeviceOps.ensureOhosA11yClient` 在无障碍服务就绪后自动尝试建立长连接；`DeviceOps.captureLayout`（`dumpLayout`）与 `UiActions.perform`（`TAP` / `SWIPE` / `KEY`）优先走长连接，失败或未连接时自动回退现有 `hdc` 子进程路径。
- **Windows Native 单文件 `ohd.exe`（`mingwX64`）与 CI 发布矩阵**：
  - 4 个模块启用 `mingwX64()` target，`ohd-platform/src/mingwX64Main/` 补齐 Win32 / Winsock2 实现（`PlatformFs`、`Env`、`Mutex`、`RuntimeInfo`、`TcpSocket`、`Fs`、`Process`）。
  - 已在 Linux 上通过 `:ohd-cli:linkReleaseExecutableMingwX64` 交叉编译产出 `ohd.exe`，同时 JVM 与 Native `linuxX64` 单测全部通过。
  - `.github/workflows/release.yml` 增加 Windows Native 单文件 `ohd.exe` 打包步骤（`ohd-windows-amd64-native.zip`）。
- **测试与基准工具**：
  - 新增跨平台单测 `OhosAgentTransportsTest`（JVM + Native 均可运行）。
  - 新增宿主侧回环测试 `UitestDaemonTransportTest` / `UitestDaemonTransportLoopbackTest`。
  - 新增真机基线 A/B 脚本 `tools/bench-hdc.sh`，输出冷 `hdc` 的 `avg / p50 / p95` 延迟。

---

# Release Notes — ohd v0.4.0

> 发布日期：2026-12-25 · 相对 `v0.3.1`

---

### 概要

- **新增 `ohd gpuctx`**：解析 `hidumper -s RenderService -a dumpGpuMem` 的 GPU Memory 段（`hvgr0` 总值与 `kmd-ctx_*`），按 `VK`/`GLCL` 分组展示占用大头。
- **压测/连招前的 `libkn.so` 符号化兜底**：`monkey` / `soak` / `watch` 启动前尝试备份设备端 `libkn.so`（无权限时检查 `OHD_SO_DIR` 并给出告警），`sym` 默认将 `~/.ohd/so-cache` 纳入搜索路径。
- **`monitor` 时长与崩溃跟随**：默认时长自动跟随同 bundle 仍在跑的自动化命令（含设备侧 `kingkong -T`），崩溃重启后自动跟随新 pid；循环间隔保底 200ms 防止高 CPU 空转。
- **CLI 易用性重构 + `setup` 首次配置 + 内存分账分析**：简化命令入口，补齐首次环境配置与内存分账能力。
- **稳定性与校验加固**：
  - `DeviceOps`：`uitest dumpLayout` 统一加 `/bin/timeout -k 1 25`，避免设备端残留进程堵住后续 dump。
  - `LogCap`：`log start` 重复启动前检查状态文件，防止遗留孤儿 hilog 泵。
  - `DoctorCap`：新增 `hilog.orphan` 体检（排除当前 `doctor` 进程自身）。
  - `GoCap` / `BackCap` / `LoopCap`：加强同页/目标页验标校验，`loop` 透传 `--device` / `--platform`。
  - `MonkeyCap`：OHOS 压测期间保持亮屏并在退出时恢复；修复 `hdc.kind == DeviceKind.OHOS` 判断。
- **性能优化**：降低采样时的 CPU 与内存开销。
- **单测**：新增 `GpuCtxParserTest`；修正 `MonitorDurationTest` 断言。

---

# Release Notes — ohd v0.3.1

> 发布日期：2026-12-01 · 相对 `v0.3.0`（`6490f00`）

---

### 概要

- **补齐 Native 版图像能力（零 JVM 依赖闭环）**：
  - [ImageAnnotateNative.kt](ohd-image/src/nativeMain/kotlin/ohd/image/ImageAnnotateNative.kt)：纯 Kotlin 实现网格线、十字准星、Box 边框与 3×5 点阵数字坐标标签。
  - [GifWriterNative.kt](ohd-image/src/nativeMain/kotlin/ohd/image/GifWriterNative.kt)：纯 Kotlin 实现 GIF89a 多帧合成（支持 `maxWidth` 缩放、`maxFrames` 抽样、216 色调色板与 LZW 编码）。
  - [ImageOpsNative.kt](ohd-image/src/nativeMain/kotlin/ohd/image/ImageOpsNative.kt)：支持 `ImageTranscode.to` 及非 8-bit PNG 解码兜底（macOS 走 `sips`，Linux 自动回退 `ffmpeg` / `convert`）。
- **`ohd shot` 默认改用 JPEG**：无标注且未显式指定 `.png` 时，设备端默认使用 `snapshot_display -t jpeg`（真机实测单次截图耗时 722ms → 507ms，体积减小 ~40%）；需要标注或显式 `.png` 时自动走无损 PNG 链路。
- **新增 Native 图像单测**：`ImageOpsNativeTest` 覆盖标注、GIF 合成、JPEG 转码与非 PNG 解码兜底。

---

# Release Notes — ohd v0.3.0

> 发布日期：2026-12-01 · 相对 `v0.2.0`（`267ac37`）

---

### 概要

- **轻量验标成为默认路径**：移除 `--light` 开关与冗长轮询分支，`go` / `wait` / `back` 默认采用 `≤2` 次 dump、短 `settle`（`go` 200ms / `back` 150ms）与短超时（1.5s），兼顾速度与可靠性。
- **无动画 / 自定义 `settle` 配置**：支持环境变量 `OHD_NO_ANIM=1`（默认 `settle` 降为 `0ms`）与 `OHD_SETTLE_MS=<毫秒>`，也可继续用 `--settle` 显式覆盖。
- **单进程内循环命令 `ohd loop`**：支持在单进程内连续执行 `go` + `back`（`--rounds` / `--back-expect` / `--sleep-ms`），`WorldMap`、`LayoutCache`、`pidCache` 全程内存复用。
- **双端分目录构建**：`build.sh` 与 `dist/build.sh` 默认同时产出 Native（`dist/native/ohd`）与 JVM（`dist/jvm/lib`），支持 `--mode all|native|jvm` 按需单独构建，`install` 默认安装 Native 二进制。

---

# Release Notes — ohd v0.2.0

> 发布日期：2026-11-27 · 相对 `v0.1.0`（`3a3b6dc`）

---

## 中文

### 概要

本次发布完成 **Kotlin Multiplatform 迁移**：同一份源码同时编译到 JVM 与原生（macOS / Linux），
`ohd` 因此有了两种运行时产物。`v0.2.0` 起，**每个平台同时提供 JVM 包与原生包**，
按需二选一。

| | 启动耗时 | 分发包大小 |
|---|---|---|
| **原生**（新） | **约 6 ms** | 1.7 MB（压缩） |
| JVM | 约 51 ms（含 CDS） | 约 40 MB（自带运行时） |

> 测量条件：macOS arm64，各 3 轮 × 40 次交替执行取均值（native 5.6–6.0 ms，
> JVM 50.8–51.2 ms），**约 9 倍差异**。

`ohd` 是 agent 每步都调用的工具链，启动税会线性叠加——这是本次迁移的主要动机。
**计算性能两者持平**：图像解码、inflate、摘要、差分等基准在两端基本一致（部分 K/N 更快）。

### 发布产物

按平台 × 运行时，共 5 个包：

| 平台 | JVM 包（自带运行时） | 原生包（零运行时） |
|---|---|---|
| macOS arm64 | `ohd-0.2.0-darwin-arm64.zip` | `ohd-0.2.0-darwin-arm64-native.zip` |
| Linux x86-64 | `ohd-0.2.0-linux-x86_64.zip` | `ohd-0.2.0-linux-x86_64-native.zip` |
| Windows amd64 | `ohd-0.2.0-windows-amd64.zip` | —（原生入口只承诺 posix） |

解压即用：JVM 包内含 jlink 运行时，原生包是单个可执行文件。

### 新增

**双运行时**
- `dist/ohd` 优先使用原生可执行，找不到自动回退 JVM
- `OHD_FORCE_JVM=1` 强制走 JVM（对比性能 / 排查原生特有问题）
- `OHD_NATIVE_TARGET=linuxX64` 指定原生 target

**分发包**
- `dist/package-native.sh` — 原生包（单文件，零运行时依赖）
- `dist/install-native.sh` — 装成 `<prefix>/bin/ohd` 软链

> ⚠️ `dist/ohd` 是 bash 脚本，**bash 自身启动就要约 6 ms**，与二进制本身相当。
> 要拿到完整的 6 ms 启动，必须用 `install-native.sh` 装软链（实测 5.8 ms vs 直调脚本 12.5 ms）。

**`monkey --avoid-text`**
按 text/description 子串跳过有风险的可点击入口，长跑压测用。不改动 WorldMap 标签。

**中英文双语 README**
`README.md` / `README.en.md`，两版互链。

### 修复

| 问题 | 影响 |
|---|---|
| `shot --out x.jpg` **报告成功但没落盘** | `ImageIO.write` 对 RGBA 写 JPEG 返回 `false` 而不抛异常。原生版已改为明确报错 |
| 非当前会话的文件 mtime 读成 0 | K/N 侧 `lastModifiedMillis` 对不存在的文件返回 `0`，会被排序当成 1970 年、**静默选错会话**。已统一为抛异常 |
| 验标通过后地图墓碑不清 | `confirmPage(verified = true)` 从未被调用，「验标成功→清墓碑」是死代码。修复后坐标可用率可从 269/899 继续爬升 |
| 时区/时间格式在非东八区机器上漂移 | `SummaryCap` 曾用本机偏移解析设备时间戳，已钉死 `+0800` |

### 优化

- **世界地图查询**：`findMapTap` 1.56 ms → 0.13~0.65 ms（中文/专有词 3~12 倍）。
  瓶颈是逐项 `lowercase()` 而非扫表，故索引键取 raw label，归一推迟到查询时
- **`go` 提速**：map-first 默认开启、settle 去重、pid 缓存、前台 5s 节流
- **`CaseFacts`**：原本 `ImageIO.read` 全量解码只为拿宽高，改为 `imageSizeOf` 读文件头
- **`ShotCap` 亮度检测**：从 AWT 改纯 Kotlin `PngDecode`

### 已知限制

**原生版仅三项降级**，且都**明确报错而非产出坏图**：

| 能力 | 原生版 | JVM 版 |
|---|---|---|
| 图像标注图（`shot --grid/--boxes`） | ✗ | ✓ |
| GIF 合成（`video` / `bundle` 的 replay.gif） | ✗ | ✓ |
| 视频帧解码（`video` 内嵌帧） | ✗ | ✓ |

其余功能**完全等价**。需要这三项请用 JVM 包。

**平台验证状态**：

| 平台 | 状态 |
|---|---|
| macOS arm64 | ✅ 已实机验证（`selftest`、真机 `shot`/`tree`/`map`/`diff`） |
| Linux x86-64 | ⚠️ **编译 + 链接通过（有效 ELF），未实机运行** |
| Windows | JVM 包（原生入口只承诺 posix） |

**长跑能力未在原生上验证**：`monkey` / `soak` / `record` 的长跑收尾（协程 + 信号处理）
尚需解锁设备实操回归。

### 升级注意

- **无破坏性 CLI 变更**：命令、参数、输出格式均未变
- 若你在脚本里硬编码了 `ohd-cli/build/install/ohd/lib/ohd-cli-0.2.0.jar`，
  注意 KMP 迁移后名为 `ohd-cli-jvm-0.2.0.jar`。`dist/ohd` 用 `-cp "$LIB/*"` 通配，不受影响
- CDS 归档需重新生成：`./dist/cds.sh`（否则 CDS 归档失效（`-Xshare:auto` 会静默降级，功能不受影响，仅失去 CDS 收益））

---

## English

### Summary

This release completes the **Kotlin Multiplatform migration**: a single codebase now
compiles to both JVM and native (macOS / Linux), giving `ohd` two runtime artifacts.
Starting with `v0.2.0`, **every platform ships both a JVM package and a native package** —
pick whichever you need.

| | Startup | Package size |
|---|---|---|
| **Native** (new) | **~6 ms** | 1.7 MB (zipped) |
| JVM | ~51 ms (with CDS) | ~40 MB (bundled runtime) |

> Measured on macOS arm64: 3 rounds x 40 runs each, alternating (native 5.6-6.0 ms,
> JVM 50.8-51.2 ms) — roughly **9x**.

`ohd` is invoked by agents on every step, so startup cost compounds linearly — that is the
main motivation for this work. **Compute performance is on par**: image decoding, inflate,
digests and diffing benchmark essentially equal on both runtimes (some paths are faster on K/N).

### Release artifacts

5 packages across platform x runtime:

| Platform | JVM package (bundled runtime) | Native package (zero deps) |
|---|---|---|
| macOS arm64 | `ohd-0.2.0-darwin-arm64.zip` | `ohd-0.2.0-darwin-arm64-native.zip` |
| Linux x86-64 | `ohd-0.2.0-linux-x86_64.zip` | `ohd-0.2.0-linux-x86_64-native.zip` |
| Windows amd64 | `ohd-0.2.0-windows-amd64.zip` | — (native entry points are posix-only) |

Unzip and run: the JVM package bundles a jlink runtime, the native package is a single
executable.

### Added

**Dual runtime**
- `dist/ohd` prefers the native executable and falls back to JVM automatically
- `OHD_FORCE_JVM=1` forces the JVM build (for benchmarking or isolating native-only issues)
- `OHD_NATIVE_TARGET=linuxX64` overrides the native target

**Packaging**
- `dist/package-native.sh` — native package (single file, zero runtime dependencies)
- `dist/install-native.sh` — installs a `<prefix>/bin/ohd` symlink

> ⚠️ `dist/ohd` is a bash script, and **bash alone costs ~6 ms to start** — as much as the
> binary itself. For the full 6 ms, install the symlink via `install-native.sh`
> (measured 5.8 ms vs 12.5 ms through the script).

**`monkey --avoid-text`**
Skips risky clickable entries by text/description substring, for long stress runs. Does not
modify WorldMap labels.

**Bilingual README**
`README.md` (Chinese) / `README.en.md` (English), cross-linked.

### Fixed

| Issue | Impact |
|---|---|
| `shot --out x.jpg` **reported success but wrote nothing** | `ImageIO.write` returns `false` (no exception) when writing an RGBA image as JPEG. Native now fails loudly |
| mtime of a missing file read as 0 | K/N `lastModifiedMillis` returned `0` for missing files, which sorts as 1970 and **silently picks the wrong session**. Unified to throw |
| Map tombstones not cleared after verification | `confirmPage(verified = true)` had no call sites — the "verified clears tombstone" branch was dead code. Fixed; coordinate usability now climbs past 269/899 |
| Timestamps drifted on non-UTC+8 machines | `SummaryCap` parsed device timestamps with the local offset; now pinned to `+0800` |

### Improved

- **World-map lookup**: `findMapTap` 1.56 ms → 0.13-0.65 ms (3-12x for Chinese / proper nouns).
  The bottleneck was per-item `lowercase()`, not table scanning, so the index key is the raw
  label and normalisation is deferred to query time
- **`go` speedups**: map-first on by default, settle dedup, pid caching, 5 s foreground throttling
- **`CaseFacts`**: fully decoded images just to read width/height; now uses `imageSizeOf` (header only)
- **`ShotCap` luminance check**: moved from AWT to pure-Kotlin `PngDecode`

### Known limitations

**Only three capabilities are degraded on native**, and each **fails loudly instead of
producing broken artifacts**:

| Capability | Native | JVM |
|---|---|---|
| Annotated screenshots (`shot --grid/--boxes`) | ✗ | ✓ |
| GIF composition (`video` / `bundle` replay.gif) | ✗ | ✓ |
| Video-frame decoding (`video` inline frames) | ✗ | ✓ |

Everything else is **fully equivalent**. Use the JVM package if you need these three.

**Platform verification status**:

| Platform | Status |
|---|---|
| macOS arm64 | ✅ Verified on device (`selftest`, real-device `shot`/`tree`/`map`/`diff`) |
| Linux x86-64 | ⚠️ **Compiles and links (valid ELF), not run on a real machine** |
| Windows | JVM package (native entry points are posix-only) |

**Long-run paths are not verified on native yet**: `monkey` / `soak` / `record` lifecycle
(coroutines + signal handling) still need an unlocked device to regress properly.

### Upgrade notes

- **No breaking CLI changes**: commands, flags and output formats are unchanged
- If you hard-coded `ohd-cli/build/install/ohd/lib/ohd-cli-0.2.0.jar`, note it is now
  `ohd-cli-jvm-0.2.0.jar`. `dist/ohd` uses the `-cp "$LIB/*"` wildcard, so it is unaffected
- Regenerate the CDS archive: `./dist/cds.sh` (**re-run it after every `dist/build.sh`**, which rewrites the jars) (otherwise the CDS archive goes stale (`-Xshare:auto`
  degrades silently — functionality is unaffected, you just lose the CDS benefit))

---

## 附：主要提交 / Main commits

| Commit | 说明 |
|---|---|
| `f751f5b` | `refactor(kmp)` — KMP 迁移，四个模块 × 三个 target |
| `46f3566` | `feat(monkey)` — `--avoid-text` |
| `333bb3b` | `fix(go)` — 验标后清墓碑 |
| `e4cb71f` | `perf(worldmap)` — label 倒排索引 |
| `1ec20e8` | `docs(readme)` — 双运行时说明 + 英文版 |

规模：200 files changed, +20571 / −2948
