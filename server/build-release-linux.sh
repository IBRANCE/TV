#!/bin/bash
# 把 server/build/plugins/ 下的插件打成 zip，并生成插件源清单 packages.json。
#
# 为什么有 .sh：Linux 是唯一目标平台，发布机不一定装 PowerShell 7。
# 产物 schema 与旧 PowerShell 版一致；Linux 链路只用本脚本，不再依赖 pwsh。
#
# ★ 发布元数据（artifactId / 显示名 / 说明 / 依赖 / hidden）只从
#   deploy/units.json 读，不再维护第二份 META 表。artifact id 同时也是
#   build/plugins/ 下的目录名（danmu 单元的 artifactId 是 danmu-api）；
#   official 字段由发版入口换算成 --require，本脚本只认显式列表。
#
# 用法：
#   bash server/build-release-linux.sh                 # 输出到 server/release
#   bash server/build-release-linux.sh -o release/vX   # 指定输出目录
#   bash server/build-release-linux.sh -o release/vX --require apiserver,node,drpy
#       # 官方发版用：缺任一必需资产直接失败（不静默少包）
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"      # = server/
REPO="$(cd "$ROOT/.." && pwd)"
UNITS="$REPO/deploy/units.json"
OUT="$ROOT/release"
REQUIRE="${TV_RELEASE_REQUIRE:-}"
while [ $# -gt 0 ]; do
    case "$1" in
        -o|--out) OUT="$2"; shift 2 ;;
        --require) REQUIRE="$2"; shift 2 ;;
        --require=*) REQUIRE="${1#*=}"; shift ;;
        -h|--help) sed -n '2,19p' "$0"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

PLUGINS="$ROOT/build/plugins"
[ -d "$PLUGINS" ] || { echo "找不到 $PLUGINS，请先跑 deploy/scripts/build-plugins-linux.sh" >&2; exit 1; }
[ -f "$UNITS" ] || { echo "找不到 $UNITS" >&2; exit 1; }
command -v zip >/dev/null || { echo "缺少 zip（Debian/Ubuntu: apt install zip）" >&2; exit 1; }
command -v node >/dev/null || { echo "缺少 node" >&2; exit 1; }

# 平台标记：不再写死 linux-x64，按构建机/显式 ARCH 映射。
ARCH="${ARCH:-$(uname -m)}"
case "$ARCH" in
    x86_64|amd64) PLATFORM=linux-x64 ;;
    aarch64|arm64) PLATFORM=linux-arm64 ;;
    *) echo "不支持的架构：$ARCH（只发布 Linux x86_64 桌面版）" >&2; exit 2 ;;
esac

OUT="$(mkdir -p "$OUT" && cd "$OUT" && pwd)"
rm -f "$OUT"/*.zip "$OUT/packages.json"

# 从 units.json 读发布行（official 由发版入口换算成 --require，这里不重复判断）：
#   id（构建 id） | artifactId（清单键 + 产物目录） | 显示名 | 说明 | hidden | requiresPlugins
mapfile -t ROWS < <(node - "$UNITS" <<'JS'
const fs = require('fs')
const d = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'))
for (const u of d.plugins || []) {
  const id = u.id || ''
  if (!id) continue
  const art = u.artifactId || id
  const requires = Array.isArray(u.requiresPlugins) ? u.requiresPlugins.join(',') : ''
  console.log([
    id,
    art,
    u.displayName || id,
    u.desc || '',
    u.hidden ? '1' : '0',
    requires,
  ].join('\u001f'))
}
JS
)

declare -A ARTIFACT=()
for row in "${ROWS[@]}"; do
    IFS=$'\x1f' read -r id art display desc hidden requires <<< "$row"
    ARTIFACT["$id"]="$art"
done

# --require：artifactId 或构建 id 都认。检查的是“构建目录 + manifest 是否在”，
# 这样即使 zip 步骤还没开始，也能在打包前把缺件打出来。
if [ -n "$REQUIRE" ]; then
    missing=()
    IFS=',' read -r -a wants <<< "$REQUIRE"
    for want in "${wants[@]}"; do
        want="${want//[[:space:]]/}"
        [ -n "$want" ] || continue
        found=0
        for row in "${ROWS[@]}"; do
            IFS=$'\x1f' read -r id art display desc hidden requires <<< "$row"
            if [ "$want" = "$id" ] || [ "$want" = "$art" ]; then
                [ -d "$PLUGINS/$art" ] && [ -f "$PLUGINS/$art/manifest.json" ] && found=1
                break
            fi
        done
        [ "$found" = "1" ] || missing+=("$want")
    done
    if ((${#missing[@]})); then
        echo "缺少官方发版必需的插件资产：" >&2
        printf '  · %s\n' "${missing[@]}" >&2
        echo "先跑 deploy/scripts/build-plugins-linux.sh，或用 TV_RELEASE_REQUIRE= 显式放宽。" >&2
        exit 1
    fi
fi

PKG_ROWS="$OUT/.rows"
: > "$PKG_ROWS"
for row in "${ROWS[@]}"; do
    IFS=$'\x1f' read -r id art display desc hidden requires <<< "$row"
    dir="$PLUGINS/$art"
    [ -d "$dir" ] || { echo "  跳过 $art（未构建）"; continue; }
    [ -f "$dir/manifest.json" ] || { echo "  跳过 $art（缺 manifest.json）"; continue; }

    ver="$(node -e "const j=require(process.argv[1]);process.stdout.write(String(j.version||'0.0.0'))" "$dir/manifest.json")"
    zipName="$art-$ver.zip"
    ( cd "$dir" && zip -qr "$OUT/$zipName" . )
    size="$(stat -c %s "$OUT/$zipName")"
    sha="$(sha256sum "$OUT/$zipName" | cut -d' ' -f1)"

    # requires 用构建 id 写，清单里必须换成 artifactId（如 node 可能改名，danmu→danmu-api）。
    req_out=""
    IFS=',' read -r -a req_ids <<< "$requires"
    for rid in "${req_ids[@]}"; do
        [ -n "$rid" ] || continue
        req_out="${req_out:+$req_out,}${ARTIFACT[$rid]:-$rid}"
    done

    printf '%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\n' \
        "$art" "$ver" "$display" "$desc" "$req_out" "$hidden" "$zipName" >> "$PKG_ROWS"
    echo "  $zipName  $((size / 1024 / 1024))MB  sha256=${sha:0:12}…"
done

# 缺资产必须说出来，不能只在包里悄悄少一个条目：danmu-api 是 AGPL 可选件，
# 公开构建按设计不产出；应用未安装时走内置直连。
if [ ! -d "$PLUGINS/danmu-api" ] || [ ! -f "$PLUGINS/danmu-api/manifest.json" ]; then
    echo "  说明：danmu-api 不随公开构建分发（AGPL + 体积）；未安装时应用用内置爱奇艺/腾讯直连。"
    echo "        需要该增强包时按 server/plugin-manifests/README-danmu-api.md 在本机构建。"
fi

node - "$OUT" "$PKG_ROWS" "$PLUGINS" "$PLATFORM" <<'JS'
const fs = require('fs')
const path = require('path')
const [out, rowsFile, pluginsDir, platform] = process.argv.slice(2)
const rows = fs.readFileSync(rowsFile, 'utf8').trim().split('\n').filter(Boolean)
const packages = {}
for (const line of rows) {
  const [id, version, display, desc, requires, hidden, zipName] = line.split('\u001f')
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
    platform: [platform],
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
console.log(`  packages.json：${Object.keys(packages).length} 个插件（platform=${platform}）`)
JS

rm -f "$PKG_ROWS"
echo "完成：$OUT"
