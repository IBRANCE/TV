#!/bin/bash
# 构建 Node 运行时插件（tool 型）：把构建机的 node 复制进包，供 drpy / 弹幕插件使用。
#
# 为什么单独一个单元：以前 node 是 danmu 插件构建的副产物；danmu 上游源码不入库、
# 公开构建会跳过，结果 drpy 的 requires:["node"] 永远装不上。现在 node 独立构建。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"      # = server/
OUT="${NODE_OUT:-$ROOT/build/plugins/node}"

NODE_BIN="$(command -v node || true)"
[ -n "$NODE_BIN" ] || { echo "找不到 node（构建机需要 Node 22+）" >&2; exit 1; }
VER="$("$NODE_BIN" --version | sed 's/^v//')"

rm -rf "$OUT"
mkdir -p "$OUT"
cp "$NODE_BIN" "$OUT/node"
chmod +x "$OUT/node"

cat > "$OUT/manifest.json" <<JSON
{
  "id": "node",
  "name": "Node 运行时",
  "version": "$VER",
  "tool": true,
  "required": false,
  "fatal": false,
  "exec": "node",
  "execFallback": ["../node/node", "node"],
  "args": [],
  "autostart": false
}
JSON

echo "[node] $OUT (node $VER, $(du -h "$OUT/node" | cut -f1))"
