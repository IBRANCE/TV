#!/bin/bash
# Linux / CI 侧的 apiserver fat jar 构建。
#
# 编译 + 合并依赖 + 打 fat jar 三步。运行时依赖系统 Java，不打包 jlink JRE；
# spider.jar 由用户导入源包，运行时单独挂 classpath。
#
# 三条必须保持的规则：
#   1. 排除 spider.jar：里面有只差大小写的同名类路径，Windows 解压会互相覆盖
#      （见本文件下方循环），而且设计上它就是单独挂 -cp 的。
#   2. 每个依赖解包后立刻删 META-INF/*.SF|*.RSA|*.DSA：bcprov 是签名 jar，
#      只删一次兜底不够，运行时会抛 Invalid signature file digest。
#   3. jar --main-class ApiServer（fpk 的启动参数不写主类，靠这个）。
#
# 用法：
#   bash server/build-plugin-linux.sh
#   OUT=/tmp/x bash server/build-plugin-linux.sh   # 产物落到别处
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="${OUT:-$ROOT/build/plugins/apiserver}"
TMP="$ROOT/build/.tmp/plugin-build-linux"

command -v javac >/dev/null || { echo "缺少 javac（需要 JDK 21+）" >&2; exit 1; }
command -v jar   >/dev/null || { echo "缺少 jar（需要 JDK 21+）" >&2; exit 1; }

rm -rf "$TMP" "$OUT"
mkdir -p "$TMP/classes" "$OUT"

echo "[1/2] javac"
mapfile -t SOURCES < <(find "$ROOT/host/src" -name '*.java' | sort)
echo "  源文件: ${#SOURCES[@]} 个"
# --release 21：锁定字节码版本，别让构建机的 JDK 版本绑架运行时门槛。
# 实测：本机 javac 27 裸编会产出 major 71（需 java≥27）；当前发布件是 major 65（Java 21）。
# 依赖系统 java 的前提下，锁 21 才能跑在更多系统上、与现有 apiserver.jar 一致。
javac --release 21 -encoding UTF-8 -cp "$ROOT/host/libs/*" -d "$TMP/classes" "${SOURCES[@]}"

echo "[2/2] fat jar"
for dep in "$ROOT"/host/libs/*.jar; do
    name="$(basename "$dep")"
    [ "$name" = "spider.jar" ] && continue
    d="$TMP/dep-$name"
    mkdir -p "$d"
    (
        cd "$d"
        jar xf "$dep"
        rm -f META-INF/*.SF META-INF/*.RSA META-INF/*.DSA
        # asm/gson 等依赖自带 module-info.class：并进 fat jar 会把它变成模块，
        # 随后 `jar --main-class ApiServer` 报「unnamed package」（默认包类不能当模块主类）。
        find . -name module-info.class -delete
    )
    cp -r "$d/." "$TMP/classes/"
done
rm -f "$TMP/classes/META-INF/"*.SF "$TMP/classes/META-INF/"*.RSA "$TMP/classes/META-INF/"*.DSA

(
    cd "$TMP/classes"
    jar --create --file "$OUT/apiserver.jar" --main-class ApiServer .
)

# 版本文件：ApiServer 运行时读（src/shared/ApiServer.java 的 resolveVersion），
# 这样 jar 与版本解耦——插件/fpk 按源码 hash 的缓存才能跨版本复用。
VER="$(sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' \
    "$ROOT/plugin-manifests/apiserver.manifest.json" | head -1)"
[ -n "$VER" ] || { echo "读不到 plugin-manifests/apiserver.manifest.json 的 version" >&2; exit 1; }
printf '%s\n' "$VER" > "$OUT/VERSION"

# manifest 必须进包：安装器按 manifest 识别 id / 端口 / 启动参数；缺了会拒绝安装。
cp -f "$ROOT/plugin-manifests/apiserver.manifest.json" "$OUT/manifest.json"

# 公开构建不产出 guard-libs：加密 Guard 源所需的 unidbg/dex2jar 支持包不随本仓库分发。
# GuardShell 保留识别与适配逻辑，找不到 guard-libs 时对 Guard 源优雅降级（不崩、提示不可用）。
rm -rf "$OUT/guard-libs"

ls -lh "$OUT/apiserver.jar"
echo "  VERSION: $VER"
