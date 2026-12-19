#!/usr/bin/env bash
# 发布前守卫：改了插件/模块的源，但版本号没动 → 直接红（Linux 版，不依赖 PowerShell）。
#
# 为什么需要它（2026-11-13）：
#   danmu-api / drpy / ffmpeg 的版本是手写在 manifest 里的（1.0.0 / 0.1.0 / 9.0.2），
#   升版本，清单里就是「同版本、不同内容」—— 客户端只看版本号，判定"已是最新"，
#
# ★ 判据是**源码有没有变**，不是 zip 的 sha256：
#   zip 里带时间戳，同版本重跑一次 sha 就不同 —— 拿 sha 当判据会在每次重跑时误报。
#
# 用法：
#   bash deploy/scripts/check-plugin-versions.sh --changed-ids drpy,pyrt
#   bash deploy/scripts/check-plugin-versions.sh --changed-ids ''      # 没有源改动
#
# 也接受 PowerShell 风格别名（-ChangedIds / -Version / -UploadDir / -BaselinePath）。
#
# --changed-ids：自上一个已发布 tag 起，**源码有改动**的单元 id（逗号分隔，由
#                detect-changed-plugins.sh 算出来）。为空 = 没有源改动，直接通过。
#                既接受 units 构建 id（danmu），也接受产物 id（danmu-api）。
# --version：当前壳版本（插件版本若等于它，说明随壳发布，不再判）；缺省读
#            client/package.json，不会因为漏传而静默跳过。
# --baseline：上一个发布产物的 packages.json（没有就明示"首次发版"跳过）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

if [ -t 1 ]; then
    RED=$'\033[31m'; GREEN=$'\033[32m'; YELLOW=$'\033[33m'; GRAY=$'\033[90m'; NC=$'\033[0m'
else
    RED=''; GREEN=''; YELLOW=''; GRAY=''; NC=''
fi

CHANGED_IDS=""
VERSION=""
UPLOAD_DIR=""
BASELINE_PATH=""
while [ $# -gt 0 ]; do
    case "$1" in
        --changed-ids|-ChangedIds) CHANGED_IDS="${2:-}"; shift 2 ;;
        --changed-ids=*|-ChangedIds=*) CHANGED_IDS="${1#*=}"; shift ;;
        --version|-Version) VERSION="${2:-}"; shift 2 ;;
        --version=*|-Version=*) VERSION="${1#*=}"; shift ;;
        --upload-dir|-UploadDir) UPLOAD_DIR="${2:-}"; shift 2 ;;
        --upload-dir=*|-UploadDir=*) UPLOAD_DIR="${1#*=}"; shift ;;
        --baseline|-BaselinePath) BASELINE_PATH="${2:-}"; shift 2 ;;
        --baseline=*|-BaselinePath=*) BASELINE_PATH="${1#*=}"; shift ;;
        -h|--help) sed -n '2,23p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) echo "未知参数：$1（用 --help 看用法）" >&2; exit 2 ;;
    esac
done

trim() {
    local s="$1"
    s="${s#"${s%%[![:space:]]*}"}"
    s="${s%"${s##*[![:space:]]}"}"
    printf '%s' "$s"
}

if [ -z "$(trim "$CHANGED_IDS")" ]; then
    echo '没有插件源改动（ChangedIds 为空），守卫跳过'
    exit 0
fi

if [ -z "$VERSION" ]; then
    if [ -n "$UPLOAD_DIR" ] && [ -d "$UPLOAD_DIR" ]; then
        apiserver_zip="$(find "$UPLOAD_DIR" -maxdepth 1 -name 'apiserver-*.zip' -type f 2>/dev/null | LC_ALL=C sort | head -1)"
        if [ -n "$apiserver_zip" ] && [[ "${apiserver_zip##*/}" =~ apiserver-([0-9]+\.[0-9]+\.[0-9]+)\.zip ]]; then
            VERSION="${BASH_REMATCH[1]}"
        fi
    fi
    # 缺省读壳版本：调用方漏传 --version 时不能静默放行（曾因此漏报 danmu 变更）。
    if [ -z "$VERSION" ] && [ -f "$ROOT/client/package.json" ]; then
        VERSION="$(node -p "require('$ROOT/client/package.json').version" 2>/dev/null || true)"
    fi
    if [ -z "$VERSION" ]; then
        echo '::warning::不知道当前壳版本，守卫跳过'
        exit 0
    fi
fi

if [ -z "$BASELINE_PATH" ] || [ ! -f "$BASELINE_PATH" ]; then
    echo '::warning::没有基线 packages.json，守卫跳过（首次发版）'
    exit 0
fi

# ★ 必须按 UTF-8 显式读：降低对调用方 locale 的依赖，packages.json 里的中文 desc
#   不能按 GBK 解。
if ! node -e 'JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))' "$BASELINE_PATH" 2>/dev/null; then
    echo "基线 packages.json 解析失败：$BASELINE_PATH" >&2
    exit 1
fi
if ! node -e 'const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")); process.exit(d.packages ? 0 : 1)' "$BASELINE_PATH"; then
    echo '::warning::基线 packages.json 没有 packages 字段，守卫跳过'
    exit 0
fi

# 基线里某条目的 version；条目不存在时退出码 2（调用方据此判"首次"）
baseline_version() {
    node -e '
const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))
const e = (d.packages || {})[process.argv[2]]
if (!e) process.exit(2)
process.stdout.write(e.version == null ? "" : String(e.version))
' "$BASELINE_PATH" "$1"
}

# 当前源码里的版本（2026-11-24 补）。
#
# 原实现只拿**基线版本**跟壳版本比，于是「插件源一改就必红」——它根本读不到
# 这次到底有没有升版本（drpy 0.1.0→0.1.1 也照样拦，1.2.22 发版实测）。
# 判据改成：当前版本 ≠ 基线版本 = 已升版本，通过。
current_unit_version() {
    local id="$1" p
    case "$id" in
        drpy|danmu-api|pyrt|apiserver)
            p="$ROOT/server/plugin-manifests/$id.manifest.json"
            [ -f "$p" ] || { echo ''; return 0; }
            node -e '
const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))
process.stdout.write(d.version == null ? "" : String(d.version))
' "$p"
            ;;
        ffmpeg)
            p="$ROOT/server/build-plugin-ffmpeg-linux.sh"
            [ -f "$p" ] || { echo ''; return 0; }
            grep -oE '"version"[[:space:]]*:[[:space:]]*"[^"]+"' "$p" | head -1 |
                sed -E 's/.*"([^"]+)"$/\1/'
            ;;
        *)
            echo ''
            ;;
    esac
}

IFS=', ' read -r -a changed <<< "$CHANGED_IDS"
BAD_IDS=(); BAD_VERS=()
for raw in "${changed[@]}"; do
    id="$(trim "$raw")"
    [ -n "$id" ] || continue

    # units 里构建 id 是 danmu，产物键却是 danmu-api（旧版还叫过 danmu-payload）。
    # detect-changed-plugins.sh 输出 units id，这里必须先归一，否则永远“基线无此条目”。
    case "$id" in
        danmu|danmu-api) id=danmu-api; keys=("danmu-api" "danmu-payload") ;;
        *) keys=("$id") ;;
    esac

    for k in "${keys[@]}"; do
        if ! old_ver="$(baseline_version "$k" 2>/dev/null)"; then
            printf '%s  · %s：基线无此条目（首次），跳过%s\n' "$GRAY" "$k" "$NC"
            continue
        fi
        # 版本等于壳版本 = 随壳发布（如 apiserver），内容本来就会变，不判
        if [ "$old_ver" = "$VERSION" ]; then
            printf '%s  · %s：版本跟壳走（%s），跳过%s\n' "$GRAY" "$k" "$old_ver" "$NC"
            continue
        fi
        # 当前源码里的版本已不同于基线 = 这次确实升了版本
        new_ver="$(current_unit_version "$id")"
        if [ -n "$new_ver" ] && [ "$new_ver" != "$old_ver" ]; then
            printf '%s  · %s：%s → %s（已升版本，通过）%s\n' "$GRAY" "$k" "$old_ver" "$new_ver" "$NC"
            continue
        fi
        BAD_IDS+=("$k"); BAD_VERS+=("$old_ver")
    done
done

if [ "${#BAD_IDS[@]}" -eq 0 ]; then
    printf '%s守卫通过：改动过的单元都已升版本（或版本跟壳走）%s\n' "$GREEN" "$NC"
    exit 0
fi

echo
for i in "${!BAD_IDS[@]}"; do
    printf '%s::error::%s 的源码这次有改动，但清单里的版本仍是 %s —— 请先升版本号%s\n' \
        "$RED" "${BAD_IDS[$i]}" "${BAD_VERS[$i]}" "$NC"
done
echo
printf '%s规则：客户端只按版本号判断更新；改了内容不升版本 = 用户永远收不到这份更新。%s\n' "$YELLOW" "$NC"
printf '%s修法：%s\n' "$YELLOW" "$NC"
printf '  · danmu/api → server/plugin-manifests/danmu-api.manifest.json 的 version\n'
printf '  · drpy      → server/plugin-manifests/drpy.manifest.json 的 version\n'
printf '  · ffmpeg    → server/build-plugin-ffmpeg-linux.sh 里的 version\n'
printf '  · pyrt      → server/plugin-manifests/pyrt.manifest.json 的 version\n'
exit 1
