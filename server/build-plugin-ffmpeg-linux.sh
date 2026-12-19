#!/bin/sh
# 构建 ffmpeg 插件（Linux）。
#
# 产物：build/plugins/ffmpeg/{ffmpeg, manifest.json}
# manifest 是 tool 型：inject 把 {pluginDir}/ffmpeg 写进 policy.json 的 ffmpegPath。
#
# 下载源：自有 Release（vendor 自 eugeneware/ffmpeg-static b6.1.1，GPL 构建见 LICENSE 资产）。
# 固定 tag 不用 latest：ffmpeg 静态二进制升版必须实测转码后再改。
# 可用 FFMPEG_URL 覆盖（如直连上游）；离线时预置到 build/plugins/ffmpeg/ffmpeg 即可跳过下载。
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
OUT="$ROOT/build/plugins/ffmpeg"
CACHE="$ROOT/build/.tmp/ffmpeg-dl"
ARCH="${ARCH:-x86_64}"
case "$ARCH" in
    x86_64) FF_ASSET=x64 ;;
    arm64|aarch64) FF_ASSET=arm64 ;;
    *) echo "ARCH 只支持 x86_64 / arm64" >&2; exit 2 ;;
esac
BIN_URL="${FFMPEG_URL:-https://github.com/IBRANCE/meow-sources-hub/releases/download/toolchain-v1/ffmpeg-linux-$FF_ASSET}"

mkdir -p "$OUT" "$CACHE"

# 低于 20MB 视为下载不全，重下（静态 ffmpeg 一般 >50MB）
if [ ! -s "$OUT/ffmpeg" ] || [ "$(du -m "$OUT/ffmpeg" | cut -f1)" -lt 20 ]; then
    echo "  下载 ffmpeg（约 80MB）：$BIN_URL"
    curl -L --fail --retry 3 -o "$OUT/ffmpeg" "$BIN_URL"
fi
chmod +x "$OUT/ffmpeg"

cat > "$OUT/manifest.json" <<'JSON'
{
  "id": "ffmpeg",
  "name": "FFmpeg 转码器",
  "version": "9.0.2",
  "capability": "tool",
  "required": false,
  "fatal": false,
  "tool": true,
  "exec": "ffmpeg",
  "args": [],
  "autostart": false,
  "inject": {
    "target": "{appData}/data/policy.json",
    "key": "ffmpegPath",
    "value": "{pluginDir}/ffmpeg"
  }
}
JSON
# 版本与 build-plugin-ffmpeg-macos.sh 保持一致；如升级请两边同改。

SIZE=$(du -m "$OUT" | cut -f1)
echo "  ffmpeg 插件: ${SIZE}MB → $OUT"
"$OUT/ffmpeg" -hide_banner -version 2>&1 | head -1
