#!/usr/bin/env bash
# 构建 ohd（installDist）。不自动跑——由使用者显式执行。
set -euo pipefail

SELF_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SELF_DIR/.." && pwd)"

GRADLE_BIN="${GRADLE:-}"
if [ -z "$GRADLE_BIN" ]; then
  if command -v gradle >/dev/null 2>&1; then
    GRADLE_BIN="$(command -v gradle)"
  else
    # 复用机器上已下载的 Gradle 发行版（避免要求再装一份）。
    # 深度是 dists/<hash>/<ver>/bin/gradle，且优先 8.x：Kotlin 2.2 尚未适配 Gradle 9。
    CANDIDATES="$(find "$HOME/.gradle/wrapper/dists" -maxdepth 6 -type f -path "*/bin/gradle" 2>/dev/null)"
    GRADLE_BIN="$(printf '%s\n' "$CANDIDATES" | grep -E '/gradle-8\.[0-9]+(\.[0-9]+)?/bin/gradle$' | sort -V | tail -1)"
    [ -n "$GRADLE_BIN" ] || GRADLE_BIN="$(printf '%s\n' "$CANDIDATES" | sort -V | tail -1)"
  fi
fi

if [ -z "$GRADLE_BIN" ] || [ ! -x "$GRADLE_BIN" ]; then
  echo "找不到 gradle：请安装 gradle，或设 GRADLE=/path/to/gradle" >&2
  exit 1
fi

MODE="${OHD_MODE:-all}"
EXTRA_ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --mode) MODE="$2"; shift 2 ;;
    --mode=*) MODE="${1#*=}"; shift ;;
    *) EXTRA_ARGS+=("$1"); shift ;;
  esac
done

TASKS=()
case "$MODE" in
  native)
    TASKS+=(":ohd-cli:linkReleaseExecutableMacosArm64")
    ;;
  jvm)
    TASKS+=("installDist")
    ;;
  all)
    if [ "$(uname -s)" = "Darwin" ] && [ "$(uname -m)" = "arm64" ]; then
      TASKS+=(":ohd-cli:linkReleaseExecutableMacosArm64")
    fi
    TASKS+=("installDist")
    ;;
  *)
    echo "未知 --mode: $MODE（可选：all / native / jvm）" >&2
    exit 2
    ;;
esac

echo "使用 gradle: $GRADLE_BIN (mode=$MODE)"
"$GRADLE_BIN" -p "$ROOT" --no-daemon "${TASKS[@]}" "${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}"

if [ -x "$ROOT/ohd-cli/build/bin/macosArm64/releaseExecutable/ohd.kexe" ]; then
  mkdir -p "$ROOT/dist/native"
  cp "$ROOT/ohd-cli/build/bin/macosArm64/releaseExecutable/ohd.kexe" "$ROOT/dist/native/ohd"
  chmod +x "$ROOT/dist/native/ohd"
fi
if [ -d "$ROOT/ohd-cli/build/install/ohd/lib" ]; then
  mkdir -p "$ROOT/dist/jvm"
  rm -rf "$ROOT/dist/jvm/lib"
  cp -R "$ROOT/ohd-cli/build/install/ohd/lib" "$ROOT/dist/jvm/lib"
fi
