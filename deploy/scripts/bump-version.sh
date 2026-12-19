#!/usr/bin/env bash
# 版本号一键提升 / 一致性校验（Linux 版，不依赖 PowerShell）。
#
# ## 为什么要这个脚本
#
# 版本号散在 **7 处**，"代码是新的、跑起来是旧行为"的事故里，有两次根因
# 就是漏改（Cargo.lock、manifest）。本脚本一次输入，全量替换，替换后逐处回读校验。
#
# ## 覆盖的位置（与 AGENTS.md §4.1 同步维护）
#
#   前端 3× package.json（client / web / desktop）
#   tauri.conf.json + 桌面 Cargo.toml + Cargo.lock（仅 tv-player 条目）
#   server/plugin-manifests/apiserver.manifest.json
#
# ApiServer.java 不在清单里：后端版本运行时读 VERSION 文件，写进源码会让按源码
# hash 的构建缓存每版失效。
#
# ## 用法
#
#   bash deploy/scripts/bump-version.sh --check                 # 只校验当前树是否一致
#   bash deploy/scripts/bump-version.sh --version 0.9.13        # 提升版本
#   bash deploy/scripts/bump-version.sh --version 0.0.1 --allow-downgrade  # 明确重置
#   bash deploy/scripts/bump-version.sh --version 0.9.13 --dry-run  # 预演，不写盘
#
# 也接受 PowerShell 风格别名（-Check / -Version / -DryRun），方便旧文档与 CI 直接改指。
# 不做 git 提交——提交节奏由人控制（AGENTS.md §三）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

if [ -t 1 ]; then
    RED=$'\033[31m'; GREEN=$'\033[32m'; CYAN=$'\033[36m'; NC=$'\033[0m'
else
    RED=''; GREEN=''; CYAN=''; NC=''
fi

VERSION=""
CHECK=0
DRY_RUN=0
ALLOW_DOWNGRADE=0
while [ $# -gt 0 ]; do
    case "$1" in
        -c|--check|-Check) CHECK=1; shift ;;
        -v|--version|-Version) VERSION="${2:?--version 需要一个版本号}"; shift 2 ;;
        --version=*) VERSION="${1#*=}"; shift ;;
        -n|--dry-run|-DryRun) DRY_RUN=1; shift ;;
        --allow-downgrade|-AllowDowngrade) ALLOW_DOWNGRADE=1; shift ;;
        -h|--help) sed -n '2,26p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) echo "未知参数：$1（用 --help 看用法）" >&2; exit 2 ;;
    esac
done

# ---------------------------------------------------------------- 清单定义
# 7 处版本号。Cargo.lock 用 awk 单独处理：第三方包（如 dbus）也可能恰好同版本，
# 只能动 tv-player 那条。crate 名历史上是 tv-player，两个都认，避免改名后再漂。
ENTRIES=(
    'client/package.json'
    'client/apps/web/package.json'
    'client/apps/desktop/package.json'
    'client/apps/desktop/src-tauri/tauri.conf.json'
    'client/apps/desktop/src-tauri/Cargo.toml'
    'client/apps/desktop/src-tauri/Cargo.lock'
    'server/plugin-manifests/apiserver.manifest.json'
)

read_current_version() {
    node -e 'process.stdout.write(String(require(process.argv[1]).version))' "$ROOT/client/package.json"
}

# 读某个受管位置的**真实版本字段**，而不是全文 grep 子串。
# grep 会把注释、依赖版本、别的 "version" 字段也算命中（例如 Cargo.toml 里
# `serde = { version = "0.0.4" }`），改了主版本却漏改依赖时照样“通过”。
read_managed_version() {
    local rel="$1" f="$ROOT/$1"
    case "$rel" in
        *.json)
            node -e '
const fs = require("fs")
const d = JSON.parse(fs.readFileSync(process.argv[1], "utf8"))
process.stdout.write(d.version == null ? "" : String(d.version))
' "$f" 2>/dev/null || true
            ;;
        *Cargo.toml)
            # 只认 [package] 段里的 version，且 crate 名必须是 tv-player。
            awk '
                /^\[/ { sec = $0; next }
                sec == "[package]" && /^name[[:space:]]*=/ {
                    n = $0; sub(/^[^=]*=[[:space:]]*/, "", n); gsub(/"/, "", n)
                    name = n
                }
                sec == "[package]" && name == "tv-player" && /^version[[:space:]]*=/ {
                    v = $0; sub(/^[^=]*=[[:space:]]*/, "", v); gsub(/"/, "", v)
                    print v; exit
                }
            ' "$f"
            ;;
        *Cargo.lock)
            # 第三方包也可能恰好同版本，只能取 tv-player 条目。
            awk '
                /^name[[:space:]]*=/ {
                    n = $0; sub(/^[^=]*=[[:space:]]*/, "", n); gsub(/"/, "", n); cur = n
                }
                cur == "tv-player" && /^version[[:space:]]*=/ {
                    v = $0; sub(/^[^=]*=[[:space:]]*/, "", v); gsub(/"/, "", v)
                    print v; exit
                }
            ' "$f"
            ;;
    esac
}

# 返回不一致清单（空 = 通过）。
check_consistency() {
    local expect="$1" rel f got
    for rel in "${ENTRIES[@]}"; do
        f="$ROOT/$rel"
        if [ ! -f "$f" ]; then
            printf '  x %s  文件不存在\n' "$rel"
            continue
        fi
        got="$(read_managed_version "$rel")"
        if [ "$got" != "$expect" ]; then
            if [[ "$rel" == *Cargo.lock ]]; then
                # Cargo.lock 由 cargo 生成，只改 Cargo.toml 不会自动同步它。
                # 不给出修法的话，下一个人只会看到"版本不一致"却不知道怎么办
                # （实际卡过一次 CI：prepare 的版本校验失败，整条发版链 skipped）。
                printf '  x %s  当前 %s，应为 %s（Cargo.lock 未同步 Cargo.toml）\n' \
                    "$rel" "${got:-<空>}" "$expect"
                printf '     修法1（推荐）：cd client/apps/desktop/src-tauri; cargo update -p tv-player --offline\n'
                printf '     修法2：手动把 tv-player 条目的 version 改成 %s\n' "$expect"
            else
                printf '  x %s  当前 %s，应为 %s\n' "$rel" "${got:-<空>}" "$expect"
            fi
        fi
    done
    return 0
}

# 生成替换后的文本到 stdout（不碰原文件）
generate() {
    local rel="$1" old="$2" new="$3"
    case "$rel" in
        *Cargo.lock)
            awk -v old="$old" -v new="$new" '
                { line[NR] = $0 }
                END {
                    for (i = 1; i <= NR; i++) {
                        l = line[i]; sub(/\r$/, "", l)
                        if (i < NR && l ~ /^name = "(tv|tv)-player"[[:space:]]*$/) {
                            n = line[i + 1]; sub(/\r$/, "", n)
                            if (n == "version = \"" old "\"") {
                                print line[i]
                                cr = (line[i + 1] ~ /\r$/) ? "\r" : ""
                                printf "version = \"%s\"%s\n", new, cr
                                i++
                                continue
                            }
                        }
                        print line[i]
                    }
                }' "$ROOT/$rel"
            ;;
        *Cargo.toml)
            sed "s/^version = \"$old\"/version = \"$new\"/" "$ROOT/$rel"
            ;;
        *)
            sed "s/\"version\": \"$old\"/\"version\": \"$new\"/g" "$ROOT/$rel"
            ;;
    esac
}

apply_change() {
    local rel="$1" old="$2" new="$3" f="$ROOT/$1"
    case "$rel" in
        *Cargo.lock)
            generate "$rel" "$old" "$new" > "$f.tmp.bump.$$"
            mv "$f.tmp.bump.$$" "$f"
            ;;
        *Cargo.toml)
            sed -i "s/^version = \"$old\"/version = \"$new\"/" "$f"
            ;;
        *)
            sed -i "s/\"version\": \"$old\"/\"version\": \"$new\"/g" "$f"
            ;;
    esac
}

# ---------------------------------------------------------------- 主流程
current="$(read_current_version 2>/dev/null || true)"
if [ -z "$current" ]; then
    echo '读不到 client/package.json 的 version' >&2
    exit 1
fi

if [ -n "$VERSION" ] && ! [[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "版本号必须是三段数字（如 0.9.13），收到：$VERSION" >&2
    exit 1
fi

if [ "$CHECK" = "1" ]; then
    bad="$(check_consistency "$current")"
    if [ -n "$bad" ]; then
        printf '%s版本不一致（当前 %s）：%s\n' "$RED" "$current" "$NC" >&2
        printf '%s\n' "$bad" >&2
        exit 1
    fi
    printf '%s版本一致：全部位置均为 %s%s\n' "$GREEN" "$current" "$NC"
    exit 0
fi

if [ -z "$VERSION" ]; then
    echo '需要 --version x.y.z，或用 --check 只做校验' >&2
    exit 1
fi
if [ "$VERSION" = "$current" ]; then
    echo "目标版本与当前相同（$current），无事可做"
    exit 0
fi
# 禁止倒退：镜像 tag 倒退同样会造成"拉到旧包"的错觉。
# 维护者明确重置版本时可用 --allow-downgrade。
if [ "$ALLOW_DOWNGRADE" = "0" ] && printf '%s\n%s\n' "$VERSION" "$current" | sort -V -C; then
    echo "目标版本 $VERSION 不大于当前 $current，禁止倒退（确需重置用 --allow-downgrade）" >&2
    exit 1
fi

failed=""
for rel in "${ENTRIES[@]}"; do
    f="$ROOT/$rel"
    if [ ! -f "$f" ]; then
        failed="${failed}  x ${rel}  文件不存在"$'\n'
        continue
    fi
    if cmp -s "$f" <(generate "$rel" "$current" "$VERSION"); then
        failed="${failed}  x ${rel}  未找到 ${current}（可能已改过或模式漂移）"$'\n'
        continue
    fi
    if [ "$DRY_RUN" = "1" ]; then
        echo "  [dry] $rel"
    else
        apply_change "$rel" "$current" "$VERSION"
        echo "  ok $rel"
    fi
done

if [ -n "$failed" ]; then
    printf '\n%s以下位置没改到，必须人工处理：%s\n' "$RED" "$NC" >&2
    printf '%s' "$failed" >&2
    exit 1
fi

if [ "$DRY_RUN" = "1" ]; then
    printf '\n%s预演完成，未写盘。去掉 --dry-run 实际执行。%s\n' "$CYAN" "$NC"
    exit 0
fi

# 写完必须回读，别信"替换没抛错就是改了"。
if ! bash "${BASH_SOURCE[0]}" --check; then
    echo '替换后回读校验失败，见上方清单' >&2
    exit 1
fi

printf '\n%s版本已提升：%s → %s%s\n' "$GREEN" "$current" "$VERSION" "$NC"
printf '%s下一步：git diff 复查后自行提交（本脚本不代提交）。%s\n' "$CYAN" "$NC"
