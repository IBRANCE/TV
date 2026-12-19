#!/usr/bin/env bash
# 打包 Linux 桌面的 Python 运行时载荷 → server/build/plugins/pyrt/
#
# 为什么不用 Windows embeddable CPython：linux 上跑不了。桌面侧解释器来自系统
# python3，本脚本只提供：
#   · pyrt.py（跨平台，纯 Python）
#   · scripts/base（`from base.spider import Spider` 的落地）
#   · vendor/（纯 Python 依赖 + abi3 的 pycryptodome，按目标架构下载）
#
# ★ 依赖取舍（2026-11-27 实测源包 import 统计，110 个 .py 源）：
#   requests 28 / Crypto(pycryptodome) 26 / bs4 12 / lxml 4 / pyquery 1
#   → requests/bs4/Crypto 是纯 Python 或 abi3，可用固定 cp311 wheel。
#     lxml 是 CPython ABI 专属，**不能**跟着 --python-version 3.11 打：桌面
#     manifest.exec 就是系统 python3（实测 3.14），装错 ABI 在 import 时才炸。
#     所以 lxml/pyquery 单独用本机 python3 装进 vendor；缺它们 xgongchang/
#     zhizhewanshui/wuyuetian 等源直接 ModuleNotFoundError（实测 2026-12-17）。
#
# 用法：bash server/build-plugin-pyrt-linux.sh [aarch64|x86_64]
set -euo pipefail

ARCH="${1:-x86_64}"
case "$ARCH" in
  aarch64|arm64) ARCH=aarch64; PLAT=manylinux2014_aarch64 ;;
  x86_64|amd64)  ARCH=x86_64;  PLAT=manylinux2014_x86_64 ;;
  *) echo "未知架构：$ARCH（只支持 aarch64 / x86_64）" >&2; exit 1 ;;
esac

ROOT="$(cd "$(dirname "$0")" && pwd)"
SRC="$ROOT/pyrt"
OUT="$ROOT/build/plugins/pyrt"

[ -f "$SRC/pyrt.py" ] || { echo "缺 $SRC/pyrt.py" >&2; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT"

# 整棵 server/pyrt 复制：新增模块/子目录自动进包；只排除测试与私有源目录。
cp -R "$SRC/." "$OUT/"
rm -rf "$OUT/tests" "$OUT/scripts/py" "$OUT/.git"
find "$OUT" -name '__pycache__' -type d -prune -exec rm -rf {} + 2>/dev/null || true
find "$OUT" -maxdepth 1 -name '.*' -exec rm -rf {} + 2>/dev/null || true
[ -f "$OUT/pyrt.py" ] || { echo "pyrt 载荷缺 pyrt.py" >&2; exit 1; }
[ -f "$OUT/scripts/base/spider.py" ] || { echo "pyrt 载荷缺 scripts/base" >&2; exit 1; }

# manifest：exec 写 python3 → fpk 的 meowd 会走 deps.python_path()（fnOS 依赖
# python312）或 PATH 里的系统 python3。
# ★ 2026-11-28 中期分层：pyrt 只声明 pyRuntimeAddr（.py 源直连它），不再抢
#   jsRuntime —— jsRuntime 归 drpy，两个引擎互不代理。键名用 pyRuntimeAddr
#   而不是 pyRuntime（iOS 用 policy.pyRuntime 存启动状态对象）。
# manifest 真源直接拷 plugin-manifests：旧实现用 heredoc 只拷 version，会把
# pluginApi / compatId / capabilities 丢掉，导致 packages.json 与健康握手对账失效。
cp "$ROOT/plugin-manifests/pyrt.manifest.json" "$OUT/manifest.json"

# vendor：按目标架构下载 wheel 并解到 vendor/（pyrt.py 会把 <dir>/vendor 加进 sys.path）
echo "== vendor ($ARCH / $PLAT) =="
if python3 -m pip install --quiet --upgrade pip >/dev/null 2>&1 || true; then :; fi
set +e
python3 -m pip install \
    --target "$OUT/vendor" \
    --only-binary :all: \
    --implementation cp \
    --python-version 3.11 \
    --abi cp311 \
    --platform "$PLAT" \
    --no-compile \
    "requests>=2.31" "beautifulsoup4>=4.12" "pycryptodome>=3.20" 2>&1 | tail -6
PIP_RC=${PIPESTATUS[0]}
set -e
if [ "$PIP_RC" -ne 0 ]; then
    # vendor 已经是 .py 源的硬依赖（不是“有系统 requests 就能凑合”）：缺一块就
    # 会出现“包发出去、源才炸”的坏 payload，宁可在这里让构建失败。
    echo "::error::vendor 下载失败（pip rc=$PIP_RC）—— pyrt 打包中止，请检查网络/镜像后重试" >&2
    rm -rf "$OUT/vendor"
    exit 1
fi

# lxml/pyquery 必须按实际运行 pyrt.py 的解释器选 ABI；这里不再指定
# --python-version/--abi/--platform，让本机 python3 自己选 wheel。pyquery 是纯
# Python 但依赖 lxml，所以和 lxml 一起装。
python3 -m pip install \
    --target "$OUT/vendor" \
    --only-binary :all: \
    --no-compile \
    "lxml>=5.0" "pyquery>=2.0"

# 自检：dist-info 存在不代表能 import；同时断言模块真的来自 vendor，
# 防止本机 site-packages 里恰好有同名包把检查“喂饱”。
python3 - "$OUT/vendor" <<'PY'
import os, sys
vendor = os.path.abspath(sys.argv[1])
sys.path.insert(0, vendor)
import requests, bs4, Crypto, lxml.etree, pyquery
for name, mod in (("requests", requests), ("bs4", bs4), ("Crypto", Crypto),
                  ("lxml.etree", lxml.etree), ("pyquery", pyquery)):
    assert os.path.commonpath([vendor, mod.__file__]) == vendor, \
        "vendor 自检失败：%s 不来自 %s（而是 %s）" % (name, vendor, mod.__file__)
print("vendor self-check ok:", vendor)
PY

# 自检：pyrt.py 至少能被语法编译（-B：别在载荷里留 __pycache__，那是构建机的
# 字节码，可能带 Windows 路径且会与目标解释器版本不符）
python3 -B -m py_compile "$OUT/pyrt.py" 2>/dev/null || python3 -m py_compile "$OUT/pyrt.py"
find "$OUT" -name __pycache__ -type d -prune -exec rm -rf {} + 2>/dev/null || true

SIZE="$(du -sh "$OUT" | cut -f1)"
echo "pyrt 载荷（$ARCH）: $SIZE → $OUT"
ls -1 "$OUT"
