#!/usr/bin/env bash
# 输出「上一个已发布 tag → HEAD」之间有源码改动的插件单元。
# tag 约定统一为 v<版本>；历史 release-v* tag 仍兼容。
# 供 release-linux.sh 与 release.yml 的版本守卫使用（不做按需构建：
# 现在每次发版都全量构建，避免“继承上一版资产”带来的漏更新）。
#
# 用法：detect-changed-plugins.sh [当前 tag]
# 输出：prev=<tag> / changed=<构建 id,逗号分隔>
#   changed 用 units.json 的构建 id（如 danmu）。
set -euo pipefail

CUR="${1:-${GITHUB_REF_NAME:-}}"
# ★ 基线（2026-12-13）：优先用调用方给的 ref，一般是「最近一个已发布、带
#   packages.json 的 Release」的 tag。只按上一个 release-v* tag 比会漏：
#   1.5.10 的 CI 挂了、Release 从未生成，包内容相对 1.5.9 已变（drpy/pyrt
#   的打包脚本重写过），但 1.5.9→1.5.10 之间就比不出差异，守卫放行。
BASE_REF="${2:-}"
git fetch --tags --force --quiet ${BASE_REF:+origin} 2>/dev/null || true

PREV=""
if [ -n "$BASE_REF" ]; then
  PREV="$BASE_REF"
else
  while read -r t; do
    [ -z "$t" ] && continue
    [ "$t" = "$CUR" ] && continue
    if git merge-base --is-ancestor "$t" HEAD 2>/dev/null; then PREV="$t"; break; fi
  # 两种 tag 都要认：历史 release-v* 与当前 v*（2026-12-19 统一）。
  done < <(git tag -l 'v*' 'release-v*' --sort=-v:refname)
fi

CHANGED=""
add() { CHANGED="${CHANGED:+$CHANGED,}$1"; }
if [ -n "$PREV" ]; then
  # 用命令替换判空，不要 `git diff | grep -q`（SIGPIPE + pipefail，踩过）
  # ★ 判据含「打包脚本」和「载荷契约」：文件集/包含规则改了，即使源目录没动，
  #   zip 内容也变，用户按版本号判断更新，不升版本就等于没发
  #   （1.5.11 的 drpy/pyrt 就是这样）。契约里的 compareExclude 只影响校验、
  #   不改产物，改了也要求升版本属于宁严勿漏，按提示升即可。
  [ -n "$(git diff --name-only "$PREV"..HEAD -- server/drpy server/plugin-manifests/drpy.manifest.json server/build-plugin-drpy-linux.sh deploy/payloads/drpy.json deploy/payloads/park.json)" ] && add drpy
  # 源目录 server/danmu-api 与 manifest 都算：只改 manifest 里的 desc/依赖也会影响清单。
  [ -n "$(git diff --name-only "$PREV"..HEAD -- server/danmu-api server/build-plugin-danmu-linux.sh server/plugin-manifests/danmu-api.manifest.json deploy/payloads/danmu.json)" ] && add danmu
  [ -n "$(git diff --name-only "$PREV"..HEAD -- server/build-plugin-ffmpeg-linux.sh)" ] && add ffmpeg
  [ -n "$(git diff --name-only "$PREV"..HEAD -- server/pyrt server/build-plugin-pyrt-linux.sh server/plugin-manifests/pyrt.manifest.json deploy/payloads/pyrt.json)" ] && add pyrt
  # apiserver 版本跟壳走（运行期读 VERSION），守卫只校验“壳版本已升”。
  [ -n "$(git diff --name-only "$PREV"..HEAD -- server/host/src server/build-plugin-linux.sh server/plugin-manifests/apiserver.manifest.json)" ] && add apiserver
  # node 不检测：它的版本是构建机 node --version，源码改动无法用静态版本号表达。
fi

echo "prev=$PREV"
echo "changed=$CHANGED"
