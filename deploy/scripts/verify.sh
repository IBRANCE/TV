#!/usr/bin/env bash
# 部署/发版自检（Linux 桌面版，不依赖 PowerShell）。改完脚本、加完插件、动过文档后跑一次。
#
# 目标平台只有 Linux x86_64 桌面版；已删平台与容器化部署文件不允许回流。
#
# 用法：
#   bash deploy/scripts/verify.sh
#   bash deploy/scripts/verify.sh --fast   # 跳过耗时项（载荷源目录审计）
#
# 也接受 PowerShell 风格别名（-Fast）。
# 退出码 0 = 全通过；非 0 = 有 FAIL（明细已打印）。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
UNITS="$ROOT/deploy/units.json"

if [ -t 1 ]; then
    RED=$'\033[31m'; GREEN=$'\033[32m'; CYAN=$'\033[36m'; YELLOW=$'\033[33m'; NC=$'\033[0m'
else
    RED=''; GREEN=''; CYAN=''; YELLOW=''; NC=''
fi

FAST=0
while [ $# -gt 0 ]; do
    case "$1" in
        -f|--fast|-Fast) FAST=1; shift ;;
        -h|--help) sed -n '2,17p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) echo "未知参数：$1（用 --help 看用法）" >&2; exit 2 ;;
    esac
done

TOTAL=0
FAILED=0
units_ok=0

check() {
    local name="$1"; shift
    local start ms rc outfile detail
    start="$(date +%s%3N)"
    outfile="$(mktemp)"
    if "$@" > "$outfile" 2>&1; then rc=0; else rc=$?; fi
    ms=$(( $(date +%s%3N) - start ))
    detail="$(cat "$outfile")"
    rm -f "$outfile"
    TOTAL=$((TOTAL + 1))
    if [ "$rc" -eq 0 ]; then
        printf '%sOK  %s %-24s %4sms  %s\n' "$GREEN" "$NC" "$name" "$ms" "$detail"
    else
        FAILED=$((FAILED + 1))
        printf '%sFAIL%s %-24s %4sms\n' "$RED" "$NC" "$name" "$ms"
        printf '%s\n' "$detail" | sed 's/^/       /'
    fi
}

# ---------------------------------------------------------------- units.json 读取
units_plugin_rows() {
    node -e '
const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))
for (const u of d.plugins || []) {
  console.log([u.id || "", u.script || "", u.required ? "1" : "0", u.payload || "", u.payloadWhy || ""].join("\u001f"))
}
' "$UNITS"
}

units_chain_rows() {
    node -e '
const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))
for (const [name, c] of Object.entries(d.chains || {})) {
  if (name.startsWith("_")) continue
  console.log(name + "\u001f" + ((c && c.script) || ""))
}
' "$UNITS"
}

units_plugin_count() {
    node -e 'const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")); process.stdout.write(String((d.plugins || []).length))' "$UNITS"
}

units_chain_count() {
    node -e 'const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")); process.stdout.write(String(Object.keys(d.chains || {}).filter(k => !k.startsWith("_")).length))' "$UNITS"
}

units_script() {
    node -e '
const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))
const e = d[process.argv[2]] || {}
process.stdout.write(String(e.script || ""))
' "$UNITS" "$1"
}

# ---------------------------------------------------------------- 检查项
chk_units() {
    if [ ! -f "$UNITS" ]; then
        echo '文件不存在：deploy/units.json'
        return 1
    fi
    if ! node -e 'JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))' "$UNITS" 2>/dev/null; then
        echo '不是合法 JSON：deploy/units.json'
        return 1
    fi
    units_ok=1
    printf '插件 %s 个，链路 %s 条\n' "$(units_plugin_count)" "$(units_chain_count)"
}

chk_paths() {
    local missing=() id script rest name kind
    while IFS=$'\x1f' read -r id script rest; do
        [ -n "$script" ] || continue
        [ -f "$ROOT/$script" ] || missing+=("$id → $script")
    done < <(units_plugin_rows)
    while IFS=$'\x1f' read -r cname script; do
        [ -n "$script" ] || continue
        [ -f "$ROOT/$script" ] || missing+=("$cname → $script")
    done < <(units_chain_rows)
    for kind in index version; do
        script="$(units_script "$kind")"
        [ -z "$script" ] || [ -f "$ROOT/$script" ] || missing+=("$script")
    done
    if ((${#missing[@]})); then
        echo '缺失：'
        printf '       %s\n' "${missing[@]}"
        return 1
    fi
    echo '全部存在'
}

chk_syntax() {
    local files=() checked=() bad=() f out
    local -A seen=()
    while IFS=$'\x1f' read -r id script rest; do
        [ -n "$script" ] && files+=("$script")
    done < <(units_plugin_rows)
    while IFS=$'\x1f' read -r cname script; do
        [ -n "$script" ] && files+=("$script")
    done < <(units_chain_rows)
    files+=('deploy/scripts/build-plugins-linux.sh' 'deploy/scripts/release-linux.sh' 'deploy/scripts/install-local.sh' 'deploy/scripts/build-arch-pkg.sh' 'server/build-release-linux.sh' 'deploy/arch/PKGBUILD.in')

    for f in "${files[@]}"; do
        [ -n "$f" ] || continue
        # 去重（ps1 的 Select-Object -Unique 同义）
        [ -n "${seen[$f]+x}" ] && continue
        seen[$f]=1
        [ -f "$ROOT/$f" ] || continue
        checked+=("$f")
        if ! out="$(bash -n "$ROOT/$f" 2>&1)"; then
            bad+=("$f : $out")
        fi
    done
    if ((${#bad[@]})); then
        printf '%s\n' "${bad[@]}"
        return 1
    fi
    printf '%s 个脚本通过\n' "${#checked[@]}"
}

chk_payloads() {
    local p="$ROOT/deploy/scripts/verify-payloads.sh" id script required payload payload_why missing=() out
    if [ ! -f "$p" ]; then
        echo '缺 deploy/scripts/verify-payloads.sh'
        return 1
    fi
    while IFS=$'\x1f' read -r id script required payload payload_why; do
        if [ -n "$payload" ] && [ ! -f "$ROOT/deploy/payloads/$payload.json" ]; then
            missing+=("$id → deploy/payloads/$payload.json")
        fi
        if [ -z "$payload" ] && [ -z "$payload_why" ]; then
            missing+=("$id 没有 payload 契约，也没有 payloadWhy 说明")
        fi
    done < <(units_plugin_rows)
    if ((${#missing[@]})); then
        echo '载荷契约映射缺失：'
        printf '       %s\n' "${missing[@]}"
        return 1
    fi
    if [ "$FAST" = "1" ]; then
        echo '映射完整（-Fast 跳过源目录审计）'
        return 0
    fi
    if ! out="$(bash "$p" --audit-only --quiet 2>&1)"; then
        printf '%s\n' "$out"
        return 1
    fi
    echo '映射完整，源目录无未归属文件'
}

chk_version() {
    local bump out
    bump="$(units_script version)"
    if [ -z "$bump" ]; then
        echo 'units.json 没有 version.script'
        return 1
    fi
    if ! out="$(bash "$ROOT/$bump" --check 2>&1)"; then
        printf '%s\n' "$out"
        return 1
    fi
    printf '%s\n' "$out" | tail -1
}

chk_changelog() {
    local version cv hv bad=()
    version="$(node -p "require('$ROOT/client/package.json').version")"
    [ -f "$ROOT/CHANGELOG.md" ] || { echo '缺 CHANGELOG.md'; return 1; }
    [ -f "$ROOT/history.json" ] || { echo '缺 history.json'; return 1; }
    # history.json 是应用内「版本历史」的运行时数据源，CHANGELOG.md 是文档站来源；
    # 两者都不在 bump-version 的 7 处清单里，只能在这里卡住首条版本。
    cv="$(sed -nE 's/^##[[:space:]]+([0-9]+\.[0-9]+\.[0-9]+).*/\1/p' "$ROOT/CHANGELOG.md" | head -1)"
    hv="$(node -e '
const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))
process.stdout.write(String((d.versions && d.versions[0] && d.versions[0].version) || ""))
' "$ROOT/history.json" 2>/dev/null || true)"
    [ "$cv" = "$version" ] || bad+=("CHANGELOG.md 首节 ${cv:-<无>}，应为 $version")
    [ "$hv" = "$version" ] || bad+=("history.json 首条 ${hv:-<无>}，应为 $version")
    if ((${#bad[@]})); then
        printf '%s\n' "${bad[@]}"
        echo '       => 发版前把 CHANGELOG 与 history.json 的首条同步到当前版本'
        return 1
    fi
    echo "CHANGELOG / history 首条均为 $version"
}

# ---------------------------------------------------------------- 5. 文档里的脚本路径
chk_doc_paths() {
    local docs=() d rel r leaf checked=0 bad=() refs=() f
    for f in AGENTS.md README.md README.en.md deploy/README.md; do
        [ -f "$ROOT/$f" ] && docs+=("$ROOT/$f")
    done
    # 只查索引与当前文档；docs/ 下的历史快照保留旧脚本名，不参与校验
    [ -f "$ROOT/docs/00-目录索引.md" ] && docs+=("$ROOT/docs/00-目录索引.md")
    while IFS= read -r f; do
        docs+=("$f")
    done < <(find "$ROOT/site/docs" -type f -name '*.md' 2>/dev/null | LC_ALL=C sort)

    # 仓库内所有 .sh/.ps1 的文件名（判 `./xxx.sh` 这种只写文件名的引用）
    declare -A known=()
    while IFS= read -r f; do
        known["$f"]=1
    done < <(find "$ROOT/deploy" "$ROOT/server" "$ROOT/client" -type f \
                \( -name '*.sh' -o -name '*.ps1' \) -printf '%f\n' 2>/dev/null | LC_ALL=C sort -u)

    for d in "${docs[@]}"; do
        rel="${d#"$ROOT"/}"
        mapfile -t refs < <(grep -oE '[A-Za-z0-9_./-]*/[A-Za-z0-9_./-]*\.(sh|ps1)' "$d" 2>/dev/null | LC_ALL=C sort -u)
        for r in "${refs[@]}"; do
            [[ "$r" == *'<'* || "$r" == *'*'* ]] && continue
            [[ "$r" == /* ]] && continue
            [[ "$r" =~ ^[A-Za-z]: ]] && continue
            checked=$((checked + 1))
            if [[ "$r" == ./* ]]; then
                leaf="${r##*/}"
                if [ -z "${known[$leaf]+x}" ]; then
                    bad+=("$rel  →  $r（仓库内无同名脚本）")
                fi
                continue
            fi
            if [ ! -e "$ROOT/$r" ] && [ ! -e "$(dirname "$d")/$r" ]; then
                bad+=("$rel  →  $r")
            fi
        done
    done
    if ((${#bad[@]})); then
        echo '以下脚本引用不存在：'
        printf '       %s\n' "${bad[@]}"
        echo '       => 文档过时了，改成 units.json 里的实际路径'
        return 1
    fi
    printf '%s 份文档、%s 处引用全部有效\n' "${#docs[@]}" "$checked"
}

chk_docs_index() {
    local docs_dir="$ROOT/docs" index="$ROOT/docs/00-目录索引.md" active=() d name bad=()
    [ -f "$index" ] || { echo '缺 docs/00-目录索引.md'; return 1; }
    while IFS= read -r d; do
        active+=("$d")
    done < <(find "$docs_dir" -maxdepth 1 -type f -name '*.md' ! -name '00-目录索引.md' 2>/dev/null | LC_ALL=C sort)
    for d in "${active[@]}"; do
        name="${d##*/}"
        grep -qiF -- "$name" "$index" || bad+=("$name 未在 00-目录索引.md 登记")
    done
    if ((${#bad[@]})); then
        printf '%s\n' "${bad[@]}"
        return 1
    fi
    printf '活跃 %s 份，全部已登记\n' "${#active[@]}"
}

chk_forbidden() {
    local forbidden=('client/apps/tv' 'client/apps/ios' 'client/apps/fnos' 'deploy/docker' 'server/qqbot' '.dockerignore') hit=() f
    for f in "${forbidden[@]}"; do
        [ -e "$ROOT/$f" ] && hit+=("$f")
    done
    if ((${#hit[@]})); then
        echo '这些目录已随收窄删除，不要重新引入：'
        printf '       %s\n' "${hit[@]}"
        return 1
    fi
    echo '干净'
}

chk_deps() {
    local out
    # 分层依赖方向门禁（规则见 site/docs/dev/architecture.md 第九章）。
    # 成功时只取末行摘要，失败时透传全部违规明细。
    # 固定 --strict：stale 白名单必须当场清掉，不能让已修的违规继续占位放行同类回退。
    if out="$(node "$ROOT/deploy/scripts/check-deps.mjs" --strict 2>&1)"; then
        printf '%s\n' "$out" | tail -1
    else
        printf '%s\n' "$out"
        return 1
    fi
}

chk_build_dir() {
    local build_dir="$ROOT/build" found=() f
    if [ ! -d "$build_dir" ]; then
        echo '无 build/ 目录'
        return 0
    fi
    while IFS= read -r f; do
        found+=("$f")
    done < <(find "$build_dir" -type f \( -name '*.py' -o -name '*.ps1' -o -name '*.mjs' -o -name '*.sh' \) 2>/dev/null | LC_ALL=C sort)
    if ((${#found[@]} == 0)); then
        echo '干净'
        return 0
    fi
    local i=0
    echo "⚠ build/ 下有 ${#found[@]} 个脚本，按 AGENTS §0.1 该放 tmp/<日期>-<主题>/："
    for f in "${found[@]}"; do
        i=$((i + 1))
        [ "$i" -le 3 ] || break
        echo "  ${f#"$ROOT"/}"
    done
    printf '历史遗留 %s 个（不 FAIL，新增请放 tmp/）\n' "${#found[@]}"
}

# ---------------------------------------------------------------- 主流程
printf '\n%s===== 部署自检（Linux 桌面版）=====%s\n' "$CYAN" "$NC"
printf '仓库根：%s\n\n' "$ROOT"

check 'units.json 可读' chk_units
if [ "$units_ok" != "1" ]; then
    printf '%s\n' '' "${RED}units.json 读不到，后续检查无法进行。${NC}"
    exit 1
fi

check '构建单元路径存在' chk_paths
check 'shell 脚本语法' chk_syntax
check '载荷契约覆盖' chk_payloads
check '依赖方向门禁' chk_deps
check '版本号一致（7 处）' chk_version
check '更新说明与版本同步' chk_changelog
check '文档里的脚本路径' chk_doc_paths
check 'docs 索引登记' chk_docs_index
check '已移除平台目录不回流' chk_forbidden
check '构建目录无一次性脚本' chk_build_dir

echo
if [ "$FAILED" -gt 0 ]; then
    printf '%s%s/%s 通过，%s 项 FAIL%s\n' "$RED" "$((TOTAL - FAILED))" "$TOTAL" "$FAILED" "$NC"
    exit 1
fi
printf '%s%s/%s 通过%s\n' "$GREEN" "$TOTAL" "$TOTAL" "$NC"
exit 0
