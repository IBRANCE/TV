#!/bin/bash
# 本地全量构建（Linux）：门禁 → web → 单测 → deb → Arch 包 → 插件 → 清单 → 汇总到 release/v<版本>/。
# 只用于离线构建与本机验收，**不是发布路径**；正式发版走 .github/workflows/release.yml。
# Arch/Omarchy 包需要 makepkg；在 Debian/Ubuntu 构建机上自动跳过，不阻断 deb 构建。
# 不 git commit / tag / 上传——提交与发布节奏由维护者控制。
#
# 用法：
#   bash deploy/scripts/release-linux.sh                 # 全量（完整门禁 + 版本守卫）
#   bash deploy/scripts/release-linux.sh --plan          # 只打印步骤
#   bash deploy/scripts/release-linux.sh --skip-plugins  # 只出桌面包（deb + Arch 包）
#   bash deploy/scripts/release-linux.sh --skip-web      # 复用 web/dist（仍跑单测）
#   bash deploy/scripts/release-linux.sh --allow-dirty   # 允许未提交改动（不推荐）
#   bash deploy/scripts/release-linux.sh --baseline <packages.json>  # 指定上一版清单
#
# 官方资产完整性：默认要求 apiserver,node,drpy,pyrt,ffmpeg 五个插件都在产物里；
# 确需放宽时用 TV_RELEASE_REQUIRE= 或 --allow-missing-plugins。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PLAN=0
SKIP_PLUGINS=0
SKIP_WEB=0
ALLOW_DIRTY=0
BASELINE=""
ALLOW_MISSING=0
while [ $# -gt 0 ]; do
    case "$1" in
        --plan) PLAN=1; shift ;;
        --skip-plugins) SKIP_PLUGINS=1; shift ;;
        --skip-web) SKIP_WEB=1; shift ;;
        --allow-dirty) ALLOW_DIRTY=1; shift ;;
        --allow-missing-plugins) ALLOW_MISSING=1; shift ;;
        --baseline) BASELINE="${2:?--baseline 需要一个 packages.json}"; shift 2 ;;
        --baseline=*) BASELINE="${1#*=}"; shift ;;
        -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

VERSION="$(node -p "require('$ROOT/client/package.json').version")"
OUT="$ROOT/release/v$VERSION"
HEAD_SHA="$(git -C "$ROOT" rev-parse HEAD)"
HEAD_SHORT="$(git -C "$ROOT" rev-parse --short HEAD)"
BRANCH="$(git -C "$ROOT" rev-parse --abbrev-ref HEAD 2>/dev/null || echo '?')"
# 官方必需资产从 units.json 的 official 派生（当前 apiserver/node/drpy/pyrt/ffmpeg），
# 新增 official 插件时不需要再改这里和第二份列表。显式给 TV_RELEASE_REQUIRE
# （包括给空串）时以调用方为准。
if [ "${TV_RELEASE_REQUIRE+set}" = "set" ]; then
    REQUIRE="$TV_RELEASE_REQUIRE"
else
    REQUIRE="$(node -e '
const d = require(process.argv[1])
process.stdout.write((d.plugins || [])
  .filter((p) => p.official)
  .map((p) => p.artifactId || p.id)
  .join(","))
' "$ROOT/deploy/units.json")"
fi
[ "$ALLOW_MISSING" = "1" ] && REQUIRE=""

echo "版本：$VERSION"
echo "源码：$HEAD_SHORT（$BRANCH）"
echo "产物：$OUT"
if [ "$PLAN" = "1" ]; then
    echo "  1) git 工作区必须是干净的（--allow-dirty 可放宽），并打印 HEAD"
    echo "  2) 完整门禁：verify.sh（含载荷源目录审计 + check-deps --strict）"
    echo "  3) 版本一致性：bash deploy/scripts/bump-version.sh --check"
    echo "  4) 插件版本守卫：detect-changed-plugins.sh + check-plugin-versions.sh"
    echo "  5) 构建前端产物（--skip-web 则复用）→ vitest 全量"
    echo "  6) 桌面 deb：bash client/apps/desktop/build-linux.sh（web 不重复构建）"
    echo "  7) Arch/Omarchy 包：bash deploy/scripts/build-arch-pkg.sh（仅 x86_64 + makepkg）"
    [ "$SKIP_PLUGINS" = "0" ] && echo "  8) 本地插件：bash deploy/scripts/build-plugins-linux.sh"
    [ "$SKIP_PLUGINS" = "0" ] && echo "  9) 插件清单：bash server/build-release-linux.sh -o $OUT --require $REQUIRE"
    [ "$SKIP_PLUGINS" = "0" ] && echo " 10) 载荷产物对账：verify-payloads.sh --artifact-dir $OUT"
    echo " 11) 汇总 deb + Arch 包 + SHA256SUMS"
    exit 0
fi

# ── 0. 源码状态：产物必须对应一个确定的 commit ────────────────────────────
DIRTY="$(git -C "$ROOT" status --porcelain)"
if [ -n "$DIRTY" ] && [ "$ALLOW_DIRTY" = "0" ]; then
    echo "工作区不干净，产物无法对应任何 commit：" >&2
    printf '%s\n' "$DIRTY" | sed 's/^/  /' >&2
    echo "先提交（或确认只跑本地包时加 --allow-dirty）。" >&2
    exit 1
fi
[ -n "$DIRTY" ] && echo "⚠ 工作区有未提交改动（--allow-dirty）：产物不对应 HEAD $HEAD_SHORT"
[ "$BRANCH" != "main" ] && echo "⚠ 当前分支 $BRANCH 不是 main"

# ── 1. 发版前门禁 ────────────────────────────────────────────────────────
# 发版路径用完整 verify.sh：--fast 会跳过载荷源目录审计，而源目录漏文件正是
# 上次 drpy 启动崩溃的根因。check-deps --strict 已含在 verify.sh 里，不重复跑。
echo "发版前门禁：verify.sh（完整）"
bash "$ROOT/deploy/scripts/verify.sh"

# 版本一致性检查（纯 bash，无 pwsh 依赖）
bash "$ROOT/deploy/scripts/bump-version.sh" --check

# ── 2. 插件版本守卫 ──────────────────────────────────────────────────────
# 客户端只按版本号判断更新；改了插件源码不升版本 = 用户永远收不到。
echo "插件版本守卫"
DETECT="$(bash "$ROOT/deploy/scripts/detect-changed-plugins.sh")"
PREV_TAG="$(printf '%s\n' "$DETECT" | sed -n 's/^prev=//p')"
CHANGED="$(printf '%s\n' "$DETECT" | sed -n 's/^changed=//p')"
[ -n "$PREV_TAG" ] && echo "  基线 tag：$PREV_TAG"
if [ -z "$BASELINE" ]; then
    BASELINE="$(find "$ROOT/release" -maxdepth 3 -name packages.json \
        ! -path "$OUT/*" -printf '%T@ %p\n' 2>/dev/null | sort -nr | head -1 | cut -d' ' -f2- || true)"
fi
[ -n "$BASELINE" ] && echo "  基线清单：${BASELINE#"$ROOT"/}"
GUARD_ARGS=(--changed-ids "$CHANGED" --version "$VERSION")
[ -n "$BASELINE" ] && GUARD_ARGS+=(--baseline "$BASELINE")
bash "$ROOT/deploy/scripts/check-plugin-versions.sh" "${GUARD_ARGS[@]}"

# ── 3. 前端产物 + 单测（单测必须针对本次 dist）────────────────────────────
if [ "$SKIP_WEB" = "0" ]; then
    echo "构建前端产物"
    ( cd "$ROOT/client" && pnpm --filter @tv/web build )
else
    echo "复用已有 web/dist（--skip-web）"
    [ -s "$ROOT/client/apps/web/dist/index.html" ] || { echo "缺少 web/dist，不能跳过" >&2; exit 1; }
fi
echo "单测：vitest 全量"
( cd "$ROOT/client/apps/web" && npx vitest run )

# ── 4. 构建 ──────────────────────────────────────────────────────────────
rm -rf "$OUT"
mkdir -p "$OUT"

export SKIP_PLUGINS
# 前端已在上面构建/校验过；build-linux.sh 内部也会用 --config 阻止 tauri 再构建。
export TV_SKIP_WEB_BUILD=1
bash "$ROOT/client/apps/desktop/build-linux.sh"

if [ "$SKIP_PLUGINS" = "0" ]; then
    # apiserver 已由 build-linux.sh 构建，这里跳过避免重复编译
    bash "$ROOT/deploy/scripts/build-plugins-linux.sh" --skip apiserver
    INDEX_ARGS=(-o "$OUT")
    [ -n "$REQUIRE" ] && INDEX_ARGS+=(--require "$REQUIRE")
    bash "$ROOT/server/build-release-linux.sh" "${INDEX_ARGS[@]}"

    echo "载荷产物对账"
    bash "$ROOT/deploy/scripts/verify-payloads.sh" --artifact-dir "$OUT"
fi

DEB_DIR="$ROOT/client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/bundle/deb"
DEB="$(find "$DEB_DIR" -maxdepth 1 -name '*.deb' -printf '%T@ %p\n' 2>/dev/null | sort -nr | head -1 | cut -d' ' -f2- || true)"
[ -n "$DEB" ] || { echo "没找到 deb（$DEB_DIR）" >&2; exit 1; }
cp "$DEB" "$OUT/"

# Arch/Omarchy 直接安装包。只有 Arch 系构建机有 makepkg；其它构建机跳过，
# 不改变 deb / 插件发版结果。
if [ "$(uname -m)" = "x86_64" ] && command -v makepkg >/dev/null 2>&1; then
    echo "Arch/Omarchy pacman 包"
    bash "$ROOT/deploy/scripts/build-arch-pkg.sh" --out "$OUT"
else
    echo "跳过 Arch/Omarchy 包：需要 x86_64 + makepkg（仅 Arch 系构建机可出）"
fi

( cd "$OUT" && sha256sum * > SHA256SUMS.txt )
echo
echo "完成：$OUT"
echo "源码：$HEAD_SHA"
ls -lh "$OUT"
