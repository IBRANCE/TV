#!/bin/sh
# Linux 桌面版构建（本机与 CI 共用同一份）。
#
# 顺序：web 产物 → 后端插件 → tauri build(deb) → 断言。
# Linux 是唯一 PC 目标；Windows / macOS 构建链已随分发收窄下线。
# 运行时**依赖系统 java**（不打包 jre），插件见
# server/build-plugin-linux.sh（已 --release 21 锁字节码）。
#
# 用法：
#   sh client/apps/desktop/build-linux.sh
#   SKIP_PLUGINS=1 sh ...        # 只出壳（调试用）
#   TV_SKIP_WEB_BUILD=1 sh ... # 复用已有 web/dist（CI 复用 web job artifact）
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
REPO=$(CDPATH= cd -- "$ROOT/../../.." && pwd)
SKIP_PLUGINS="${SKIP_PLUGINS:-0}"
TARGET="${TARGET:-x86_64-unknown-linux-gnu}"

while [ $# -gt 0 ]; do
    case "$1" in
        --skip-plugins) SKIP_PLUGINS=1; shift ;;
        --target) TARGET="$2"; shift 2 ;;
        *) break ;;
    esac
done

echo "[1/4] web 产物"
if [ "${TV_SKIP_WEB_BUILD:-0}" = "1" ]; then
    echo "  跳过（TV_SKIP_WEB_BUILD=1，复用已有 dist）"
    [ -s "$REPO/client/apps/web/dist/index.html" ] || { echo "缺少 web/dist，不能跳过" >&2; exit 1; }
else
    (cd "$REPO/client" && pnpm --filter @tv/web build)
fi

echo "[2/4] 后端插件"
if [ "$SKIP_PLUGINS" = "1" ]; then
    echo "  跳过（SKIP_PLUGINS=1）"
else
    [ -f "$REPO/server/build-plugin-linux.sh" ] || { echo "未找到 server/build-plugin-linux.sh" >&2; exit 1; }
    command -v javac >/dev/null || { echo "缺少 javac（构建 apiserver 需要 JDK 21+）" >&2; exit 1; }
    bash "$REPO/server/build-plugin-linux.sh"
fi

echo "[3/4] tauri build (target=$TARGET, bundles=deb)"
# tauri.conf.json 的 beforeBuildCommand 会再跑一次 pnpm build —— 本脚本第 1 步
# 已经构建过 web/dist，重复构建既慢又会让 vitest/发版测到不同产物。用 --config
# 把 beforeBuildCommand 置空（null），保证 web 产物只在本脚本里构建一次。
# TV_SKIP_WEB_BUILD=1 复用已有 dist 时同理：不能再让 tauri 偷偷重建。
(cd "$ROOT" && pnpm tauri build --target "$TARGET" --bundles deb \
    --config '{"build":{"beforeBuildCommand":null}}')

echo "[4/4] 断言产物"
DEB_DIR="$ROOT/src-tauri/target/$TARGET/release/bundle/deb"
SRC=$(find "$DEB_DIR" -maxdepth 1 -name '*.deb' -printf '%T@ %p\n' 2>/dev/null | sort -nr | head -1 | cut -d' ' -f2-)
[ -n "$SRC" ] || { echo "构建结束但没找到 deb（$DEB_DIR）" >&2; exit 1; }
echo "  deb: $SRC ($(du -h "$SRC" | cut -f1))"
echo "OK: Linux deb 构建完成。运行时需要系统 java（javac 不必须，java 必须）。"
