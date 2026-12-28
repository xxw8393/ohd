#!/usr/bin/env bash
# 打通用 JVM 包：只有 jar + 启动器，不带运行时，macOS / Linux / Windows 共用一份。
# 需要本机 JDK 21+（jar 按 jvmToolchain(21) 编译）。不装 JDK 的场景用原生包或 package.sh 的自带运行时包。
# 产物：dist/ohd-<版本>-jvm.zip
# 用法：dist/package-jvm.sh [--skip-build]
set -euo pipefail
cd "$(dirname "$0")/.."

VERSION="$(grep -m1 -E '^[[:space:]]*version *=' build.gradle.kts 2>/dev/null | sed 's/.*"\(.*\)".*/\1/' || echo 0.6.0)"
VERSION="${VERSION:-0.6.0}"
NAME="ohd-${VERSION}-jvm"

if [ "${1:-}" != "--skip-build" ]; then
  echo "==> 构建（jvm）"
  ./dist/build.sh --mode jvm
fi
[ -d ohd-cli/build/install/ohd/lib ] || { echo "缺 ohd-cli/build/install/ohd/lib：先跑 dist/build.sh --mode jvm" >&2; exit 1; }

echo "==> 组装"
OUT="dist/${NAME}"
rm -rf "$OUT"
mkdir -p "$OUT"
cp -R ohd-cli/build/install/ohd/lib "$OUT/lib"
cp dist/ohd dist/ohd.bat "$OUT/"
cp dist/smoke.sh dist/smoke.bat "$OUT/" 2>/dev/null || true
chmod +x "$OUT/ohd" "$OUT/smoke.sh" 2>/dev/null || true

# 说明模板是按「自带运行时」写的：换掉开头那句、去掉 runtime/ 那行
sed -e "s/@VERSION@/${VERSION}/g" \
    -e "s/@PLATFORM@/jvm 通用/g" \
    -e "s#@OHD@#ohd#g" \
    -e "s#@SMOKE@#smoke.sh / smoke.bat#g" \
    -e "s#^本目录自带 Java 运行时.*#通用 JVM 包：macOS / Linux 用 ohd，Windows 用 ohd.bat。需要本机 JDK 21+（java 在 PATH 上）；不想装 JDK 用原生包。#" \
    -e "/runtime\/ 精简 JRE/d" \
    dist/README.dist.txt > "$OUT/README.txt"
cp README.md "$OUT/README.md"
rm -rf "$OUT/extensions.example"
mkdir -p "$OUT/extensions.example"
cp examples/extensions/* "$OUT/extensions.example/"
chmod +x "$OUT/extensions.example/"*.sh 2>/dev/null || true

echo "==> 压缩"
rm -f "dist/${NAME}.zip"
( cd dist && zip -qr "${NAME}.zip" "${NAME}" )
du -sh "dist/${NAME}.zip"
echo "完成：dist/${NAME}.zip"
