#!/bin/sh
# 构建 ffmpeg 插件（Linux）。
#
# 产物：build/plugins/ffmpeg/{ffmpeg, manifest.json}
# manifest 是 tool 型：inject 把 {pluginDir}/ffmpeg 写进 policy.json 的 ffmpegPath。
#
# 下载源：BtbN/FFmpeg-Builds 固定 autobuild tag 里的 n9.1 分支 GPL 静态构建，
# 归档内附 LICENSE.txt。固定 tag 不用 latest：升版必须实测转码后再改
# （2026-12-19 实测：HEVC/mkv → H.264/mp4 转码与解码均通过）。
# 可用 FFMPEG_URL 覆盖为直连 tar.xz；离线时预置 build/plugins/ffmpeg/ffmpeg 即可跳过下载。
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
OUT="$ROOT/build/plugins/ffmpeg"
CACHE="$ROOT/build/.tmp/ffmpeg-dl"
ARCH="${ARCH:-x86_64}"
case "$ARCH" in
    x86_64) FF_PLAT=linux64 ;;
    arm64|aarch64) FF_PLAT=linuxarm64 ;;
    *) echo "ARCH 只支持 x86_64 / arm64" >&2; exit 2 ;;
esac

FF_VER=9.1
FF_TAG="${FFMPEG_TAG:-autobuild-2026-12-19-13-21}"
FF_SERIES="${FFMPEG_SERIES:-n9.1-55-g7b14643730}"
FF_ASSET="ffmpeg-$FF_SERIES-$FF_PLAT-gpl-$FF_VER.tar.xz"
FF_ASSET_DIR="${FF_ASSET%.tar.xz}"
FF_BASE="https://github.com/BtbN/FFmpeg-Builds/releases/download/$FF_TAG"
FF_URL="${FFMPEG_URL:-$FF_BASE/$FF_ASSET}"
TARBALL="$CACHE/$FF_ASSET"

mkdir -p "$OUT" "$CACHE"

ff_version_line() { [ -x "$1" ] && "$1" -hide_banner -version 2>/dev/null | head -1 || true; }

# 已有同版本二进制（含离线预置）就直接复用；版本不符才走下载 + 解包。
if ! ff_version_line "$OUT/ffmpeg" | grep -q "version n$FF_VER"; then
    if [ ! -s "$TARBALL" ]; then
        echo "  下载 ffmpeg $FF_VER（约 60MB）：$FF_URL"
        curl -L --fail --retry 3 -o "$TARBALL.part" "$FF_URL"
        mv "$TARBALL.part" "$TARBALL"
    fi

    # 校验 tar 包：FFMPEG_SHA256 优先；默认源用同 Release 的 checksums.sha256。
    # 自定义 FFMPEG_URL 且没给哈希时明确告警，不硬失败（与旧行为一致）。
    EXPECTED="${FFMPEG_SHA256:-}"
    if [ -z "$EXPECTED" ] && [ -z "${FFMPEG_URL:-}" ]; then
        CS="$CACHE/checksums.sha256"
        [ -s "$CS" ] || curl -fsSL --retry 2 -o "$CS" "$FF_BASE/checksums.sha256"
        EXPECTED=$(awk -v n="$FF_ASSET" '$2 == n { print $1; exit }' "$CS")
    fi
    if [ -n "$EXPECTED" ]; then
        ACTUAL=$(sha256sum "$TARBALL" | awk '{ print $1 }')
        if [ "$ACTUAL" != "$EXPECTED" ]; then
            echo "sha256 不匹配：期望 $EXPECTED，实际 $ACTUAL" >&2
            echo "已删除 $TARBALL；请检查 FFMPEG_URL / FFMPEG_TAG" >&2
            rm -f "$TARBALL"
            exit 1
        fi
        echo "  ffmpeg tar sha256 校验通过"
    else
        echo "  警告：没有可用的 ffmpeg tar sha256（FFMPEG_SHA256 / checksums.sha256），跳过校验" >&2
    fi

    rm -f "$OUT/ffmpeg"
    tar -xJf "$TARBALL" -C "$OUT" --strip-components=2 "$FF_ASSET_DIR/bin/ffmpeg"
fi
chmod +x "$OUT/ffmpeg"

if ! ff_version_line "$OUT/ffmpeg" | grep -q "version n$FF_VER"; then
    echo "ffmpeg 版本不符（期望 n$FF_VER）：$(ff_version_line "$OUT/ffmpeg")" >&2
    exit 1
fi

cat > "$OUT/manifest.json" <<'JSON'
{
  "id": "ffmpeg",
  "name": "FFmpeg 转码器",
  "version": "9.1",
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
# 升版时同步改 FF_VER 与 manifest 的 version，并实测转码。

SIZE=$(du -m "$OUT" | cut -f1)
echo "  ffmpeg 插件: ${SIZE}MB → $OUT"
"$OUT/ffmpeg" -hide_banner -version 2>&1 | head -1
