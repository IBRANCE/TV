#!/bin/sh
# 构建 danmu-api 插件（Linux）。
#
# 产物：
#   build/plugins/danmu-api/{manifest.json, danmu_api/, node_modules/, config/, package.json}
#   build/plugins/node/node          ← 内嵌运行时（danmu 的 execFallback 找 ../node/node）
#
# 前置：research/upstream/danmu_api 已 `npm install --omit=dev`（纯 JS 依赖）。
#
# ★ 这是**可选增强件**，不随公开构建分发：上游 danmu_api 是 AGPL-3.0，
#   随应用分发需开源整个应用；源码约 98MB / 9000+ 文件。公开构建里由
#   deploy/scripts/build-plugins-linux.sh 当作非必需单元跳过，不阻断其它插件。
#   未安装时应用默认使用内置直连（爱奇艺 + 腾讯），播放不受影响。
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
SRC="${DANMU_SRC:-$ROOT/../research/upstream/danmu_api}"
OUT="$ROOT/build/plugins/danmu-api"
NODE_OUT="$ROOT/build/plugins/node"

if [ ! -f "$SRC/danmu_api/server.js" ] || [ ! -d "$SRC/node_modules" ]; then
    cat >&2 <<EOF
danmu_api 上游源码不可用：$SRC

这是可选的弹幕增强件，**不随公开构建分发**：
  · 上游 danmu_api 为 AGPL-3.0，随应用分发需开源整个应用；
  · 源码约 98MB / 9000+ 文件，另需 node 运行时。
未安装时应用默认使用内置直连（爱奇艺 + 腾讯），播放不受影响。

需要本机增强时（仅本地私有构建，不要把产物放进公开 Release）：
  git clone https://github.com/huangxd-/danmu_api "$SRC"
  (cd "$SRC" && npm install --omit=dev)
  或设置 DANMU_SRC=/path/to/danmu_api 指向已有源码。
详见 server/plugin-manifests/README-danmu-api.md。
EOF
    exit 1
fi

NATIVE=$(find "$SRC/node_modules" -name '*.node' 2>/dev/null | wc -l | tr -d ' ')
[ "$NATIVE" = "0" ] && echo "  纯 JS 依赖" || echo "  警告：$NATIVE 个原生模块（跨机器可能不兼容）"

rm -rf "$OUT"
mkdir -p "$OUT"

# 复制运行所需：排除点开头的仓库文件与部署/测试目录
cp -R "$SRC/." "$OUT/"
# 只删根级的点开头项（.git/.github/.devcontainer…）。
# ★ 不能用 tar --exclude='.*'：那条模式会把 ./node_modules 一起排除（实测插件只剩 1MB）。
find "$OUT" -maxdepth 1 -name '.*' -exec rm -rf {} + 2>/dev/null || true
for d in node-functions netlify vercel.json netlify.toml wrangler.toml edgeone.json forward test tests; do
    rm -rf "$OUT/$d"
done

# 裁掉从不引用的重型包（实测：116MB → 47MB）
for d in '@electric-sql' 'drizzle-orm' '@esbuild'; do
    [ -e "$OUT/node_modules/$d" ] && { rm -rf "$OUT/node_modules/$d"; echo "  裁剪 $d"; }
done

# DANMU_API_BIND 补丁：上游把 host 写死 '::' / '0.0.0.0'，会忽略绑定地址
UTIL="$OUT/danmu_api/utils/server-listen-util.js"
if [ -f "$UTIL" ]; then
    python3 - "$UTIL" <<'PY'
import sys
p = sys.argv[1]
s = open(p, encoding='utf-8').read()
s = s.replace("host: '::'", "host: (process.env.DANMU_API_BIND || '::')")
s = s.replace("host: '0.0.0.0'", "host: (process.env.DANMU_API_BIND || '0.0.0.0')")
open(p, 'w', encoding='utf-8').write(s)
PY
    grep -q 'DANMU_API_BIND' "$UTIL" || { echo "DANMU_API_BIND 补丁未命中" >&2; exit 1; }
    echo "  listen util patched"
else
    echo "  警告：未找到 server-listen-util.js，跳过补丁"
fi

# 内嵌 node（优先用 PATH 上的 node；VM/CI 都已装）
mkdir -p "$NODE_OUT"
if [ ! -x "$NODE_OUT/node" ]; then
    NODE_BIN=$(command -v node || true)
    [ -n "$NODE_BIN" ] || { echo "找不到 node，无法内嵌（用户机器需自备 node）" >&2; exit 1; }
    cp "$NODE_BIN" "$NODE_OUT/node"
fi
chmod +x "$NODE_OUT/node"
echo "  node: $(du -m "$NODE_OUT/node" | cut -f1)MB"

cp "$ROOT/plugin-manifests/danmu-api.manifest.json" "$OUT/manifest.json"

SIZE=$(du -sm "$OUT" | cut -f1)
echo "完成: $OUT (${SIZE}MB)"
