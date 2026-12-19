#!/usr/bin/env bash
# 把已构建的 TV 安装到当前 Linux 用户目录（Omarchy / Arch 等非 Debian 系统）。
#
# 不调用 apt/pacman：直接解包 deb，安装到 ~/.local：
#   ~/.local/bin/tv-player
#   ~/.local/share/applications/TV.desktop
#   ~/.local/share/icons/hicolor/*/apps/tv-player.png
# 数据目录仍由应用决定：~/.local/share/com.tv.player；首次安装时从换品牌前
# 的旧 identifier 目录（com.*.tv / com.*.player）复制迁移。
#
# 用法：
#   bash deploy/scripts/install-local.sh --build        # 全量重编译 web/deb/插件，再安装
#   bash deploy/scripts/install-local.sh                # 用已有 deb 安装
#   bash deploy/scripts/install-local.sh --deb path/to/TV_x.y.z_amd64.deb
#   bash deploy/scripts/install-local.sh --no-plugins --no-restart
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
VERSION="$(node -p "require('$ROOT/client/package.json').version")"
PREFIX="${PREFIX:-$HOME/.local}"
WITH_PLUGINS=1
RESTART=1
BUILD=0
DEB=""
TARGET="x86_64-unknown-linux-gnu"

while [ $# -gt 0 ]; do
  case "$1" in
    --build) BUILD=1; shift ;;
    --no-build) BUILD=0; shift ;;
    --deb) DEB="$2"; shift 2 ;;
    --prefix) PREFIX="$2"; shift 2 ;;
    --no-plugins) WITH_PLUGINS=0; shift ;;
    --no-restart) RESTART=0; shift ;;
    -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done
PREFIX="${PREFIX/#\~/$HOME}"

log() { printf '\033[36m[install]\033[0m %s\n' "$*"; }
warn() { printf '\033[33m[install]\033[0m %s\n' "$*" >&2; }

need() { command -v "$1" >/dev/null 2>&1 || { echo "缺少命令：$1" >&2; exit 1; }; }
need ar; need tar; need install; need curl; need node

newest_deb() {
  find "$ROOT/client/apps/desktop/src-tauri/target/$TARGET/release/bundle/deb" "$ROOT/release" \
    -maxdepth 3 -name 'TV_*_amd64.deb' -printf '%T@ %p\n' 2>/dev/null \
    | sort -nr | head -1 | cut -d' ' -f2-
}

if [ "$BUILD" = "1" ]; then
  log "全量构建：web + deb + 所有本地插件（version=$VERSION）"
  # 壳/deb 构建时跳过插件，插件统一由 units.json 驱动构建，避免 apiserver 编两遍
  SKIP_PLUGINS=1 bash "$ROOT/client/apps/desktop/build-linux.sh"
  bash "$ROOT/deploy/scripts/build-plugins-linux.sh"
  install -d "$ROOT/release/v$VERSION"
  cp "$(newest_deb)" "$ROOT/release/v$VERSION/"
  bash "$ROOT/server/build-release-linux.sh" -o "$ROOT/release/v$VERSION"
fi

if [ -z "$DEB" ]; then
  DEB="$(newest_deb)"
fi
[ -n "$DEB" ] && [ -f "$DEB" ] || { echo "找不到 TV_*_amd64.deb；先跑 --build，或用 --deb 指定" >&2; exit 1; }
log "使用 deb：$DEB"

WORK="$ROOT/tmp/$(date +%Y-%m-%d)-install-local"
rm -rf "$WORK"
mkdir -p "$WORK/data" "$WORK/control"
ar p "$DEB" data.tar.gz | tar -xzf - -C "$WORK/data"
ar p "$DEB" control.tar.gz | tar -xzf - -C "$WORK/control"
PKG="$(sed -n 's/^Package: //p' "$WORK/control/control" | head -1)"
[ "$PKG" = "tv" ] || warn "deb 包名是 $PKG（预期 tv）"

DATA_ROOT="$HOME/.local/share"
NEW="$DATA_ROOT/com.tv.player"
# 换品牌前的旧 identifier 目录；不硬编码旧名字，只认带 data/ 或 plugins/ 的目录
legacy_dirs=()
while IFS= read -r d; do
  [ -n "$d" ] && [ "$d" != "$NEW" ] || continue
  if [ -d "$d/data" ] || [ -d "$d/plugins" ]; then
    legacy_dirs+=("$d")
  fi
done < <(find "$DATA_ROOT" -maxdepth 1 -type d \
  \( -name 'com.*.tv' -o -name 'com.*.player' \) -printf '%T@ %p\n' 2>/dev/null \
  | sort -nr | cut -d' ' -f2-)

# 停止正在运行的实例。只精确匹配当前二进制；换品牌前的 *-player 由下面的
# /proc 扫描按 data-dir 判断，不要再 `pkill -x '.*-player'`——pkill 的 -x 按
# 进程名精确匹配，不存在“正则”语义，那条命令实际什么也匹配不到，却让人误以为
# 已经收口。
if command -v pkill >/dev/null 2>&1; then
  pkill -x tv-player 2>/dev/null || true
  sleep 2
fi
# 清掉旧实例遗留的插件进程与旧品牌壳（按 data-dir 判断，不误伤别的项目）
for d in /proc/[0-9]*; do
  pid="${d#/proc/}"
  exe="$(readlink -f "$d/exe" 2>/dev/null || true)"
  case "$exe" in
    */java|*/java[0-9]*|*/node*|*/python*|*-player) ;;
    *) continue ;;
  esac
  args="$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null || true)"
  cwd="$(readlink -f "$d/cwd" 2>/dev/null || true)"
  matched=0
  case "$args" in *"$NEW/data"*) matched=1 ;; esac
  case "$cwd" in "$NEW"/*) matched=1 ;; esac
  for old in ${legacy_dirs[@]+"${legacy_dirs[@]}"}; do
    case "$args" in *"$old/data"*) matched=1 ;; esac
    case "$cwd" in "$old"/*) matched=1 ;; esac
  done
  [ "$matched" = "1" ] && kill -9 "$pid" 2>/dev/null || true
done
sleep 1

# 安装二进制 / 图标 / 桌面入口
install -d "$PREFIX/bin" "$PREFIX/share/applications" "$PREFIX/share/icons/hicolor/32x32/apps" "$PREFIX/share/icons/hicolor/128x128/apps" "$PREFIX/share/icons/hicolor/256x256@2/apps"
install -m 755 "$WORK/data/usr/bin/tv-player" "$PREFIX/bin/tv-player"
for s in 32x32 128x128 256x256@2; do
  src="$WORK/data/usr/share/icons/hicolor/$s/apps/tv-player.png"
  [ -f "$src" ] && install -m 644 "$src" "$PREFIX/share/icons/hicolor/$s/apps/tv-player.png"
done
cat > "$PREFIX/share/applications/TV.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=TV
Comment=TV Linux 桌面影视客户端
Exec=$PREFIX/bin/tv-player
Icon=$PREFIX/share/icons/hicolor/128x128/apps/tv-player.png
Terminal=false
Categories=AudioVideo;Player;
StartupWMClass=tv-player
EOF
chmod 644 "$PREFIX/share/applications/TV.desktop"
# 旧品牌的桌面入口不再保留（数据目录/旧二进制不动）
for old_desktop in "$PREFIX/share/applications"/com.*.tv.desktop "$PREFIX/share/applications"/com.*.player.desktop; do
  [ -f "$old_desktop" ] || continue
  base="$(basename "$old_desktop")"
  [ "$base" = "com.tv.player.desktop" ] && continue
  mv "$old_desktop" "$WORK/$base.bak"
done
command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "$PREFIX/share/applications" >/dev/null 2>&1 || true

# 数据目录：新目录为空时，从换品牌前的旧目录复制迁移（不删旧目录）
install -d "$NEW"
if [ -z "$(ls -A "$NEW" 2>/dev/null || true)" ]; then
  for old in ${legacy_dirs[@]+"${legacy_dirs[@]}"}; do
    log "迁移旧数据：$old → $NEW"
    cp -a "$old/." "$NEW/"
    break
  done
fi

# 插件：优先用构建目录；没有则从 release/v<版本> 的 zip 解压
if [ "$WITH_PLUGINS" = "1" ]; then
  # 插件清单从 units.json 读（artifactId 才是 build/plugins 下的目录名，
  # 例如 units id=danmu → danmu-api）。硬编码列表会漏掉后来新增的单元。
  while IFS= read -r id; do
    [ -n "$id" ] || continue
    if [ -d "$ROOT/server/build/plugins/$id" ]; then
      rm -rf "$NEW/plugins/$id"
      install -d "$NEW/plugins"
      cp -a "$ROOT/server/build/plugins/$id" "$NEW/plugins/$id"
    fi
  done < <(node -e '
const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))
for (const u of d.plugins || []) console.log(u.artifactId || u.id || "")
' "$ROOT/deploy/units.json")
  if [ -d "$ROOT/release/v$VERSION" ] && command -v unzip >/dev/null 2>&1; then
    for z in "$ROOT/release/v$VERSION"/*.zip; do
      [ -f "$z" ] || continue
      base="$(basename "$z" .zip)"; id="${base%-*}"
      [ -d "$NEW/plugins/$id" ] && continue
      install -d "$NEW/plugins/$id"
      unzip -q "$z" -d "$NEW/plugins/$id"
    done
  fi
fi

# 内置插件源（旧数据里可能还记录着旧品牌的应用更新源）
node -e '
const fs = require("fs")
const data = {
  current: "builtin",
  items: [{
    id: "builtin",
    name: "内置插件源",
    url: "https://github.com/IBRANCE/TV/releases/latest/download/packages.json",
  }],
}
fs.writeFileSync(process.argv[1], JSON.stringify(data, null, 2) + "\n")
' "$NEW/plugin-sources.json"

if [ "$RESTART" = "1" ]; then
  if [ -n "${WAYLAND_DISPLAY:-}" ] || [ -n "${DISPLAY:-}" ]; then
    log "启动 $PREFIX/bin/tv-player"
    setsid -f "$PREFIX/bin/tv-player" > "$NEW/tv-player.log" 2>&1 || true
    for i in $(seq 1 25); do
      if curl -fsS --max-time 1 http://127.0.0.1:9979/api/health >/dev/null 2>&1; then
        log "已启动：http://127.0.0.1:9979/api/health"
        break
      fi
      sleep 0.6
    done
  else
    warn "没有图形会话（DISPLAY/WAYLAND_DISPLAY），已安装但不自动启动"
  fi
fi

log "完成：$PREFIX/bin/tv-player"
log "数据：$NEW"
log "入口：$PREFIX/share/applications/TV.desktop"
