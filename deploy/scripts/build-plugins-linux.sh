#!/bin/bash
# 构建「本地插件链」的 Linux 驱动。
#
# units.json 的 plugins 数组是唯一真源：每个单元直接声明自己的 .sh 脚本，
# 这里只按顺序执行、汇总成败，不再维护 id → 脚本的第二份映射。
#
# 产物：server/build/plugins/<id>/（目录）。打成 zip + packages.json 仍由
# server/build-release-linux.sh 负责。
#
# 用法：
#   bash deploy/scripts/build-plugins-linux.sh                 # 全部
#   bash deploy/scripts/build-plugins-linux.sh --only drpy,ffmpeg
#   SKIP=danmu,pyrt bash deploy/scripts/build-plugins-linux.sh  # 跳过重型（上游/解释器下载）
set -uo pipefail

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
ONLY="${ONLY:-}"
SKIP="${SKIP:-}"

while [ $# -gt 0 ]; do
    case "$1" in
        --only) ONLY="$2"; shift 2 ;;
        --skip) SKIP="$2"; shift 2 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

# 从 units.json 读 id → 脚本（唯一真源，不再手写映射）
mapfile -t ROWS < <(node - "$ROOT/deploy/units.json" <<'JS'
const fs = require('fs')
const d = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'))
for (const u of d.plugins || []) {
  if (u.chain !== 'plugins') continue
  console.log([u.id, u.script, u.required ? '1' : '0', u.note || ''].join('\t'))
}
JS
)

in_list() { case ",${2}," in *",${1},"*) return 0 ;; *) return 1 ;; esac; }
print_note() { [ -n "${1:-}" ] && echo "  说明：$1"; }

built=""; skipped=""; warned=""; failed=""
for row in "${ROWS[@]}"; do
    IFS=$'\t' read -r id script required note <<< "$row"
    if [ -n "$ONLY" ] && ! in_list "$id" "$ONLY"; then continue; fi
    if [ -n "$SKIP" ] && in_list "$id" "$SKIP"; then
        echo "跳过 $id（SKIP）"; print_note "$note"; skipped="$skipped $id"; continue
    fi
    if [ -z "$script" ] || [ ! -f "$ROOT/$script" ]; then
        echo "跳过 $id（脚本不存在：$script）"; print_note "$note"; skipped="$skipped $id"; continue
    fi
    echo; echo "=== $id → $script ==="
    if bash "$ROOT/$script"; then built="$built $id"; else
        if [ "$required" = "1" ]; then
            echo "  x $id 构建失败（必需）" >&2; failed="$failed $id"
        else
            echo "  ! $id 构建失败（非必需继续）" >&2; print_note "$note"; warned="$warned $id"
        fi
    fi
done

echo; echo "===== 小结 ====="
echo "  已构建：${built:-（无）}"
[ -n "$skipped" ] && echo "  已跳过：$skipped"
[ -n "$warned" ]  && echo "  有警告：$warned（非必需，失败不阻断）"
[ -n "$failed" ]  && { echo "  失败：$failed（必需单元）" >&2; exit 1; }
echo "  下一步：bash server/build-release-linux.sh -o <dir> 打 zip + packages.json"
