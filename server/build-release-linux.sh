#!/bin/bash
# 把 server/build/plugins/ 下的插件打成 zip，并生成插件源清单 packages.json。
#
# 为什么有 .sh：Linux 是唯一目标平台，发布机不一定装 PowerShell 7。
# 产物 schema 与旧 PowerShell 版一致；Linux 链路只用本脚本，不再依赖 pwsh。
#
# 用法：
#   bash server/build-release-linux.sh                 # 输出到 server/release
#   bash server/build-release-linux.sh -o release/vX   # 指定输出目录
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"      # = server/
OUT="$ROOT/release"
while [ $# -gt 0 ]; do
    case "$1" in
        -o|--out) OUT="$2"; shift 2 ;;
        -h|--help) echo "用法: $0 [-o 输出目录]"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

PLUGINS="$ROOT/build/plugins"
[ -d "$PLUGINS" ] || { echo "找不到 $PLUGINS，请先跑 deploy/scripts/build-plugins-linux.sh" >&2; exit 1; }
command -v zip >/dev/null || { echo "缺少 zip（Debian/Ubuntu: apt install zip）" >&2; exit 1; }
command -v node >/dev/null || { echo "缺少 node" >&2; exit 1; }

OUT="$(mkdir -p "$OUT" && cd "$OUT" && pwd)"
rm -f "$OUT"/*.zip "$OUT/packages.json"

# id|显示名|说明|依赖|hidden
META='
apiserver|影视后端|宿主后端：搜索 / 详情 / 播放 / 弹幕代理||0
danmu-api|弹幕增强|弹幕多源聚合|node|0
drpy|drpy 脚本运行时|执行 .js（drpy）源，需要 node 运行时|node|0
pyrt|Python 脚本运行时|执行 .py 源（依赖系统 python3）||0
ffmpeg|FFmpeg 转码器|把 MKV/HEVC 转成浏览器能播的格式（源文件不改动）||1
node|Node 运行时|drpy 与弹幕插件依赖的 Node 运行环境||1
'

ROWS="$OUT/.rows.tsv"
: > "$ROWS"
while IFS='|' read -r id display desc requires hidden; do
    [ -n "$id" ] || continue
    dir="$PLUGINS/$id"
    [ -d "$dir" ] || { echo "  跳过 $id（未构建）"; continue; }
    [ -f "$dir/manifest.json" ] || { echo "  跳过 $id（缺 manifest.json）"; continue; }

    ver="$(node -e "const j=require(process.argv[1]);process.stdout.write(String(j.version||'0.0.0'))" "$dir/manifest.json")"
    zipName="$id-$ver.zip"
    ( cd "$dir" && zip -qr "$OUT/$zipName" . )
    size="$(stat -c %s "$OUT/$zipName")"
    sha="$(sha256sum "$OUT/$zipName" | cut -d' ' -f1)"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$id" "$ver" "$display" "$desc" "$requires" "$hidden" "$zipName" >> "$ROWS"
    echo "  $zipName  $((size / 1024 / 1024))MB  sha256=${sha:0:12}…"
done <<< "$META"

# 缺资产必须说出来，不能只在包里悄悄少一个条目：danmu-api 是 AGPL 可选件，
# 公开构建按设计不产出；应用未安装时走内置直连。
if [ ! -d "$PLUGINS/danmu-api" ] || [ ! -f "$PLUGINS/danmu-api/manifest.json" ]; then
    echo "  说明：danmu-api 不随公开构建分发（AGPL + 体积）；未安装时应用用内置爱奇艺/腾讯直连。"
    echo "        需要该增强包时按 server/plugin-manifests/README-danmu-api.md 在本机构建。"
fi

node - "$OUT" "$ROWS" "$PLUGINS" <<'JS'
const fs = require('fs')
const path = require('path')
const [out, rowsFile, pluginsDir] = process.argv.slice(2)
const rows = fs.readFileSync(rowsFile, 'utf8').trim().split('\n').filter(Boolean)
const packages = {}
for (const line of rows) {
  const [id, version, display, desc, requires, hidden, zipName] = line.split('\t')
  const file = path.join(out, zipName)
  const buf = fs.readFileSync(file)
  const crypto = require('crypto')
  // 元数据真源是插件包内的 manifest.json（构建时由 plugin-manifests/ 复制）。
  // 缺字段按老插件处理：API 1、无 compatId、无能力位，客户端不因缺省拒绝安装。
  let mf = {}
  try {
    mf = JSON.parse(fs.readFileSync(path.join(pluginsDir, id, 'manifest.json'), 'utf8'))
  } catch {}
  const pluginApi = Number.isInteger(mf.pluginApi)
    ? mf.pluginApi
    : Number.isInteger(mf.plugin_api) ? mf.plugin_api : 1
  const compatId = typeof mf.compatId === 'string'
    ? mf.compatId
    : typeof mf.compat_id === 'string' ? mf.compat_id : ''
  const capabilities = Array.isArray(mf.capabilities)
    ? mf.capabilities.filter((x) => typeof x === 'string')
    : []
  packages[id] = {
    version,
    display_name: display,
    platform: ['linux-x64'],
    desc,
    size: buf.length,
    sha256: crypto.createHash('sha256').update(buf).digest('hex'),
    url: zipName,
    requires: requires ? requires.split(',').filter(Boolean) : [],
    hidden: hidden === '1',
    lasttime: new Date().toISOString().slice(0, 10),
    plugin_api: pluginApi,
    compat_id: compatId,
    capabilities,
  }
}
const manifest = {
  schema_version: 1,
  generated_at: new Date().toISOString(),
  author: { name: 'TV', url: 'https://github.com/IBRANCE/TV' },
  packages,
}
fs.writeFileSync(path.join(out, 'packages.json'), JSON.stringify(manifest, null, 2) + '\n')
console.log(`  packages.json：${Object.keys(packages).length} 个插件`)
JS

rm -f "$ROWS"
echo "完成：$OUT"
