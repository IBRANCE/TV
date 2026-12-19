#!/bin/bash
# 把已构建的 Tauri 桌面壳打成 Arch/Omarchy 可直接安装的 pacman 包：
#   tv-<版本>-<pkgrel>-x86_64.pkg.tar.zst
# 安装：sudo pacman -U tv-<版本>-<pkgrel>-x86_64.pkg.tar.zst
#
# 为什么要 makepkg 而不是手拼 tar.zst：pacman 包需要 .PKGINFO / .MTREE，
# 还要把文件归属写对；makepkg 负责这些，手拼容易装不上或 `pacman -Qkk` 报错。
# 因此本脚本只能在 Arch 系（有 makepkg + fakeroot）上运行；Debian/Ubuntu
# 构建机没有这些工具时由 release-linux.sh 跳过，不影响 deb 发版。
#
# 用法：
#   bash deploy/scripts/build-arch-pkg.sh
#   bash deploy/scripts/build-arch-pkg.sh --out release/v0.0.4
#   bash deploy/scripts/build-arch-pkg.sh --binary /path/to/tv-player
#   bash deploy/scripts/build-arch-pkg.sh --version 0.0.4 --pkgrel 2
#
# 默认读 client/package.json 的版本号，产物写到 release/v<版本>/。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT=""
BIN=""
VERSION=""
PKGREL="1"
KEEP=0

usage() {
    sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
    case "$1" in
        --out) OUT="${2:?--out 需要一个目录}"; shift 2 ;;
        --out=*) OUT="${1#*=}"; shift ;;
        --binary) BIN="${2:?--binary 需要一个文件}"; shift 2 ;;
        --binary=*) BIN="${1#*=}"; shift ;;
        --version) VERSION="${2:?--version 需要一个版本号}"; shift 2 ;;
        --version=*) VERSION="${1#*=}"; shift ;;
        --pkgrel) PKGREL="${2:?--pkgrel 需要一个整数}"; shift 2 ;;
        --pkgrel=*) PKGREL="${1#*=}"; shift ;;
        --keep) KEEP=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "未知参数：$1" >&2; usage >&2; exit 2 ;;
    esac
done

[ "$(uname -m)" = "x86_64" ] || { echo "只支持 x86_64（当前 $(uname -m)）" >&2; exit 2; }
command -v makepkg >/dev/null 2>&1 || {
    echo "缺少 makepkg：Arch 包只能在 Arch 系构建机上打（Omarchy 自带）。" >&2
    exit 2
}
command -v fakeroot >/dev/null 2>&1 || { echo "缺少 fakeroot（pacman -S base-devel）" >&2; exit 2; }
[ "$(id -u)" -ne 0 ] || { echo "makepkg 不允许以 root 运行" >&2; exit 2; }

if [ -z "$VERSION" ]; then
    if command -v node >/dev/null 2>&1; then
        VERSION="$(node -p "require('$ROOT/client/package.json').version")"
    else
        VERSION="$(sed -n 's/^[[:space:]]*"version": "\([^"]*\)".*/\1/p' \
            "$ROOT/client/package.json" | head -1)"
    fi
fi
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || {
    echo "版本号不合法：${VERSION:-<空>}（应为 x.y.z）" >&2
    exit 2
}
[[ "$PKGREL" =~ ^[0-9]+$ ]] || { echo "pkgrel 必须是整数：$PKGREL" >&2; exit 2; }

[ -n "$BIN" ] || BIN="$ROOT/client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/tv-player"
case "$BIN" in /*) ;; *) BIN="$ROOT/$BIN" ;; esac
[ -x "$BIN" ] || {
    echo "找不到桌面二进制：$BIN" >&2
    echo "先跑 bash client/apps/desktop/build-linux.sh（或 release-linux.sh）。" >&2
    exit 2
}

[ -n "$OUT" ] || OUT="$ROOT/release/v$VERSION"
case "$OUT" in /*) ;; *) OUT="$ROOT/$OUT" ;; esac

WORK="$ROOT/tmp/$(date +%F)-arch-pkg"
rm -rf "$WORK"
mkdir -p "$OUT"
STAGE="$WORK/stage"
mkdir -p "$STAGE/usr/bin" "$STAGE/usr/share/applications" \
    "$STAGE/usr/share/icons/hicolor/32x32/apps" \
    "$STAGE/usr/share/icons/hicolor/128x128/apps" \
    "$STAGE/usr/share/icons/hicolor/256x256/apps"

echo "版本：$VERSION-$PKGREL"
echo "二进制：${BIN#"$ROOT"/}"
install -m755 "$BIN" "$STAGE/usr/bin/tv-player"
install -m644 "$ROOT/deploy/arch/tv.desktop" "$STAGE/usr/share/applications/TV.desktop"
install -m644 "$ROOT/client/apps/desktop/src-tauri/icons/32x32.png" \
    "$STAGE/usr/share/icons/hicolor/32x32/apps/tv-player.png"
install -m644 "$ROOT/client/apps/desktop/src-tauri/icons/128x128.png" \
    "$STAGE/usr/share/icons/hicolor/128x128/apps/tv-player.png"
# 128x128@2x.png 实际是 256x256，落到标准的 256x256 目录（Tauri deb 的 256x256@2 是它的命名习惯）。
install -m644 "$ROOT/client/apps/desktop/src-tauri/icons/128x128@2x.png" \
    "$STAGE/usr/share/icons/hicolor/256x256/apps/tv-player.png"

# 模板里的路径是构建期绝对路径；仓库路径含空格时会破坏单引号，这里直接拒绝。
case "$STAGE" in *"'"*) echo "构建目录含单引号，无法生成 PKGBUILD：$STAGE" >&2; exit 2 ;; esac
sed -e "s|@PKGVER@|$VERSION|g" \
    -e "s|@PKGREL@|$PKGREL|g" \
    -e "s|@STAGE@|$STAGE|g" \
    "$ROOT/deploy/arch/PKGBUILD.in" > "$WORK/PKGBUILD"

echo "makepkg：$WORK"
( cd "$WORK" && makepkg -f --nodeps --noconfirm )

PKG="$(find "$WORK" -maxdepth 1 -type f -name "tv-$VERSION-$PKGREL-*.pkg.tar.*" -print -quit)"
[ -n "$PKG" ] || { echo "makepkg 结束但没有产物（$WORK）" >&2; exit 1; }

# 断言包内确实有桌面入口和二进制；tar 里路径不带前导 ./，bsdtar 输出与之一致。
LIST="$(bsdtar -tf "$PKG")"
for f in .PKGINFO usr/bin/tv-player usr/share/applications/TV.desktop; do
    printf '%s\n' "$LIST" | grep -qx -- "$f" || {
        echo "包内缺少 $f：$PKG" >&2
        exit 1
    }
done

cp -f "$PKG" "$OUT/"
[ "$KEEP" = "1" ] || rm -rf "$WORK"

echo
echo "Arch 包：${OUT#"$ROOT"/}/$(basename "$PKG")"
echo "安装：sudo pacman -U ${OUT#"$ROOT"/}/$(basename "$PKG")"
