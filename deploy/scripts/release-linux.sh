#!/bin/bash
# 本地发版总编排（Linux）：web → deb → 插件 → 清单 → 汇总到 release/v<版本>/。
#
# 为什么不调 CI：CI 要额度、要盯；本地跑同一批脚本，产物一样。
# 不 git commit / tag / 上传——提交与发布节奏由维护者控制。
#
# 用法：
#   bash deploy/scripts/release-linux.sh                 # 全量（先跑发版前门禁）
#   bash deploy/scripts/release-linux.sh --plan          # 只打印步骤
#   bash deploy/scripts/release-linux.sh --skip-plugins  # 只出 deb
#   bash deploy/scripts/release-linux.sh --skip-web      # 复用 web/dist
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PLAN=0
SKIP_PLUGINS=0
SKIP_WEB=0
while [ $# -gt 0 ]; do
    case "$1" in
        --plan) PLAN=1; shift ;;
        --skip-plugins) SKIP_PLUGINS=1; shift ;;
        --skip-web) SKIP_WEB=1; shift ;;
        -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

VERSION="$(node -p "require('$ROOT/client/package.json').version")"
OUT="$ROOT/release/v$VERSION"

echo "版本：$VERSION"
echo "产物：$OUT"
if [ "$PLAN" = "1" ]; then
    echo "  1) 发版前门禁：verify.sh --fast + check-deps --strict + vitest 全量"
    echo "  2) 版本一致性：bash deploy/scripts/bump-version.sh --check"
    echo "  3) 桌面 deb：bash client/apps/desktop/build-linux.sh"
    [ "$SKIP_PLUGINS" = "0" ] && echo "  4) 本地插件：bash deploy/scripts/build-plugins-linux.sh"
    [ "$SKIP_PLUGINS" = "0" ] && echo "  5) 插件清单：bash server/build-release-linux.sh -o $OUT"
    echo "  6) 汇总 deb + SHA256SUMS"
    exit 0
fi

# 发版前门禁：只靠 pnpm build 挡不住单测回退和分层反向依赖。
# verify.sh --fast 已含 check-deps --strict，这里再显式跑一次让失败项一眼可见；
# vitest 全量必须过，才允许开始打包（lead 统一收口时不再重复跑全量）。
echo "发版前门禁：verify.sh --fast"
bash "$ROOT/deploy/scripts/verify.sh" --fast
echo "发版前门禁：check-deps --strict"
node "$ROOT/deploy/scripts/check-deps.mjs" --strict
echo "发版前门禁：vitest 全量"
( cd "$ROOT/client/apps/web" && npx vitest run )

# 版本一致性检查（纯 bash，无 pwsh 依赖）
bash "$ROOT/deploy/scripts/bump-version.sh" --check

rm -rf "$OUT"
mkdir -p "$OUT"

export SKIP_PLUGINS
export MEOW_SKIP_WEB_BUILD="$SKIP_WEB"
bash "$ROOT/client/apps/desktop/build-linux.sh"

if [ "$SKIP_PLUGINS" = "0" ]; then
    # apiserver 已由 build-linux.sh 构建，这里跳过避免重复编译
    bash "$ROOT/deploy/scripts/build-plugins-linux.sh" --skip apiserver
    bash "$ROOT/server/build-release-linux.sh" -o "$OUT"
fi

DEB_DIR="$ROOT/client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/bundle/deb"
DEB="$(find "$DEB_DIR" -maxdepth 1 -name '*.deb' -printf '%T@ %p\n' 2>/dev/null | sort -nr | head -1 | cut -d' ' -f2- || true)"
[ -n "$DEB" ] || { echo "没找到 deb（$DEB_DIR）" >&2; exit 1; }
cp "$DEB" "$OUT/"

( cd "$OUT" && sha256sum * > SHA256SUMS.txt )
echo
echo "完成：$OUT"
ls -lh "$OUT"
