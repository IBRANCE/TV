#!/usr/bin/env bash
# 载荷契约校验（Linux 版，不依赖 PowerShell）。
#
# 为什么需要它（2026-12-12）：
#   drpy 0.9.26 的 `sync-http*.js` 在历史上的多端打包线各漏一份，源码、
#   单测、CI 全绿，用户装上去才启动崩溃。根因不是某一次手滑，而是每个端各写一份
#   “要复制哪些文件”的清单，新增文件时必然漂移。
#
# 这份脚本把 `deploy/payloads/<id>.json` 当成唯一契约，做两件事：
#   1. 静态审计：源目录里的每个文件，必须被 include 命中或被 exclude 明确排除；
#      不能出现“谁都没管”的文件（新增文件忘了登记就会在这里红）。
#   2. 产物对账：给定插件 zip 或产物目录时，逐个比对契约里的文件是否真的进包，
#      且内容与源码一致（不是只看 manifest.json 在不在）。
#
# 用法：
#   bash deploy/scripts/verify-payloads.sh --audit-only
#   bash deploy/scripts/verify-payloads.sh --artifact-dir server/release
#   bash deploy/scripts/verify-payloads.sh --unit drpy --zip server/release/drpy-0.1.11.zip
#
# 也接受 PowerShell 风格别名（-AuditOnly / -ArtifactDir / -Only / -Unit / -Zip / -Quiet）。
# JSON 解析用 node（仓库已有），不引入 jq；解压清单与读取用 unzip。
# 退出码：0 = 通过；非 0 = 有 FAIL。
set -euo pipefail
shopt -s nocasematch

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CONTRACT_DIR="$ROOT/deploy/payloads"

AUDIT_ONLY=0
ARTIFACT_DIR=""
UNIT=""
ZIP=""
QUIET=0
ONLY_IDS=()

while [ $# -gt 0 ]; do
    case "$1" in
        --audit-only|-AuditOnly) AUDIT_ONLY=1; shift ;;
        --artifact-dir|-ArtifactDir) ARTIFACT_DIR="${2:?--artifact-dir 需要一个目录}"; shift 2 ;;
        --artifact-dir=*|-ArtifactDir=*) ARTIFACT_DIR="${1#*=}"; shift ;;
        --unit|-Unit) UNIT="${2:?--unit 需要一个 id}"; shift 2 ;;
        --unit=*|-Unit=*) UNIT="${1#*=}"; shift ;;
        --only|-Only)
            # 逗号或空白分隔都接受（旧 CI 两种写法都出现过）
            read -r -a _only <<< "${2:?--only 需要 id 列表}"
            for _id in "${_only[@]}"; do
                _id="${_id//,/}"
                _id="${_id#"${_id%%[![:space:]]*}"}"; _id="${_id%"${_id##*[![:space:]]}"}"
                [ -n "$_id" ] && ONLY_IDS+=("$_id")
            done
            shift 2 ;;
        --zip|-Zip) ZIP="${2:?--zip 需要一个文件}"; shift 2 ;;
        --zip=*|-Zip=*) ZIP="${1#*=}"; shift ;;
        -q|--quiet|-Quiet) QUIET=1; shift ;;
        -h|--help) sed -n '2,23p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) echo "未知参数：$1（用 --help 看用法）" >&2; exit 2 ;;
    esac
done

write_info() {
    [ "$QUIET" = "1" ] || printf '%s\n' "$1"
}

# 通配符语义与旧 PowerShell 脚本一致：* 可以跨目录（`server/drpy` 的 include "*"
# 表示整棵树，node_modules/* 也能一次盖掉整棵子树），且 PowerShell 的 -like 默认
# 大小写不敏感——bash 的 [[ x == pat ]] 默认敏感，所以显式打开 nocasematch。
glob_match() {
    local rel="$1"; shift
    local p
    for p in "$@"; do
        [ -n "$p" ] || continue
        # shellcheck disable=SC2053  # 模式侧故意不加引号
        if [[ "$rel" == $p ]]; then return 0; fi
    done
    return 1
}

in_list() {
    local needle="$1"; shift
    local x
    for x in "$@"; do
        [ "$x" = "$needle" ] && return 0
    done
    return 1
}

sort_array() {
    local -n _arr="$1"
    ((${#_arr[@]})) || return 0
    mapfile -t _arr < <(printf '%s\n' "${_arr[@]}" | LC_ALL=C sort)
}

# ---------------------------------------------------------------- 契约加载
# 把契约 JSON 拆成 bash 变量（数组字段逐条追加）。JSON 解析交给 node：
# 仓库已有 Node，且不能把 jq 变成硬依赖。
load_contract() {
    local path="$1" key val line_file
    C_ID=""; C_SOURCE=""; C_OPTIONAL_SOURCE=0; C_OPTIONAL_ARTIFACT=0
    C_INCLUDE=(); C_EXCLUDE=(); C_REQUIRED=()
    C_COMPARE=(); C_COMPARE_EXCLUDE=(); C_ARTIFACT=()

    line_file="$(mktemp)"
    if ! node - "$path" > "$line_file" <<'JS'
const fs = require('fs')
const d = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'))
const emit = (k, v) => {
  if (v === undefined || v === null || v === '') return
  if (Array.isArray(v)) { for (const x of v) console.log(k + '\t' + x) }
  else if (typeof v === 'boolean') console.log(k + '\t' + (v ? '1' : '0'))
  else console.log(k + '\t' + String(v))
}
for (const k of ['id', 'source', 'optionalSource', 'optionalArtifact', 'include', 'exclude', 'required', 'compare', 'compareExclude', 'artifact']) {
  emit(k, d[k])
}
JS
    then
        rm -f "$line_file"
        echo "契约解析失败（不是合法 JSON）：$path"
        return 1
    fi
    while IFS=$'\t' read -r key val; do
        case "$key" in
            id) C_ID="$val" ;;
            source) C_SOURCE="$val" ;;
            optionalSource) C_OPTIONAL_SOURCE="$val" ;;
            optionalArtifact) C_OPTIONAL_ARTIFACT="$val" ;;
            include) C_INCLUDE+=("$val") ;;
            exclude) C_EXCLUDE+=("$val") ;;
            required) C_REQUIRED+=("$val") ;;
            compare) C_COMPARE+=("$val") ;;
            compareExclude) C_COMPARE_EXCLUDE+=("$val") ;;
            artifact) C_ARTIFACT+=("$val") ;;
        esac
    done < "$line_file"
    rm -f "$line_file"

    [ -n "$C_ID" ] && [ "$C_ID" != "null" ] || { echo "契约缺字段 id：$path"; return 1; }
    [ -n "$C_SOURCE" ] || { echo "契约缺字段 source：$path"; return 1; }
    ((${#C_INCLUDE[@]})) || { echo "契约缺字段 include：$path"; return 1; }
    ((${#C_REQUIRED[@]})) || { echo "契约缺字段 required：$path"; return 1; }
    return 0
}

# 返回全局：C_EXISTS / C_FILES / C_UNCLAIMED
collect_files() {
    local src="$ROOT/$C_SOURCE" f rel
    C_EXISTS=0
    C_FILES=(); C_UNCLAIMED=()

    if [ ! -d "$src" ]; then
        if [ "$C_OPTIONAL_SOURCE" = "1" ]; then
            return 0
        fi
        echo "源目录不存在：$C_SOURCE"
        return 1
    fi
    C_EXISTS=1

    while IFS= read -r -d '' f; do
        rel="${f#"$src"/}"
        if glob_match "$rel" "${C_EXCLUDE[@]:-}"; then continue; fi
        if glob_match "$rel" "${C_INCLUDE[@]:-}"; then
            C_FILES+=("$rel")
        else
            C_UNCLAIMED+=("$rel")
        fi
    done < <(find "$src" -type f -print0)

    sort_array C_FILES
    sort_array C_UNCLAIMED
}

# 跨平台 checkout 的换行可能被 Git 改成 CRLF；打包保留 staging 字节，
# 但契约要校验的是源码内容，不是 Windows 换行噪音。比较前统一 LF、剥 BOM。
norm_hash_file() {
    node -e '
const fs = require("fs"), c = require("crypto")
let b = fs.readFileSync(process.argv[1])
if (b.length >= 3 && b[0] === 0xef && b[1] === 0xbb && b[2] === 0xbf) b = b.subarray(3)
const t = b.toString("utf8").replace(/\r\n/g, "\n").replace(/\r/g, "\n")
process.stdout.write(c.createHash("sha256").update(Buffer.from(t, "utf8")).digest("hex"))
' "$1"
}

norm_hash_stdin() {
    node -e '
const fs = require("fs"), c = require("crypto")
let b = fs.readFileSync(0)
if (b.length >= 3 && b[0] === 0xef && b[1] === 0xbb && b[2] === 0xbf) b = b.subarray(3)
const t = b.toString("utf8").replace(/\r\n/g, "\n").replace(/\r/g, "\n")
process.stdout.write(c.createHash("sha256").update(Buffer.from(t, "utf8")).digest("hex"))
'
}

# ---------------------------------------------------------------- 审计/对账
assert_source_contract() {
    if ! collect_files; then return 1; fi
    if [ "$C_EXISTS" = "0" ]; then
        echo "跳过（源目录不存在，可选）：$C_ID"
        return 0
    fi
    if ((${#C_UNCLAIMED[@]})); then
        printf '%s 有未归属文件（既没 include、也没 exclude）：\n' "$C_ID"
        printf '%s\n' "${C_UNCLAIMED[@]}"
        printf '=> 在 deploy/payloads/%s.json 里决定它进包还是排除\n' "$C_ID"
        return 1
    fi
    local rel missing=()
    for rel in "${C_REQUIRED[@]}"; do
        # manifest.json 等生成文件不在源码里，产物校验时再查
        [ "$rel" = "manifest.json" ] && continue
        if [ ! -e "$ROOT/$C_SOURCE/$rel" ]; then missing+=("$rel"); fi
    done
    if ((${#missing[@]})); then
        printf '%s 必需文件不在源码里：\n' "$C_ID"
        printf '%s\n' "${missing[@]}"
        return 1
    fi
    printf '%s：%s 个文件已归属\n' "$C_ID" "${#C_FILES[@]}"
}

assert_zip_contract() {
    local zip="$1"
    local -A zent=()
    local e rel bad=() compare=()

    [ -f "$zip" ] || { echo "zip 不存在：$zip"; return 1; }
    command -v unzip >/dev/null 2>&1 || { echo '缺少 unzip，无法读取插件产物'; return 1; }

    if ! collect_files; then return 1; fi
    if [ "$C_EXISTS" = "0" ]; then
        echo "跳过（源目录不存在，可选）：$C_ID"
        return 0
    fi

    local -a entries=()
    if ! mapfile -t entries < <(unzip -Z1 "$zip" 2>/dev/null); then
        echo "zip 读不了：$zip"
        return 1
    fi
    for e in "${entries[@]}"; do
        [[ "$e" == */ ]] && continue
        zent["${e//\\//}"]=1
    done

    for rel in "${C_REQUIRED[@]}"; do
        [ -n "${zent[$rel]+x}" ] || bad+=("缺必需文件 $rel")
    done

    # compare 为空 = 比对所有 include 命中的源码文件；有 compare 时只比对列出的模式
    if ((${#C_COMPARE[@]})); then
        for rel in "${C_FILES[@]}"; do
            glob_match "$rel" "${C_COMPARE[@]}" && compare+=("$rel")
        done
    else
        compare=("${C_FILES[@]}")
    fi
    # npm ci / npm install 会重写 lock（换行、resolved 字段），它不是源码事实，
    # 不能逐字节比；但 required 里仍然要求存在。
    if ((${#C_COMPARE_EXCLUDE[@]})); then
        local kept=()
        for rel in "${compare[@]}"; do
            glob_match "$rel" "${C_COMPARE_EXCLUDE[@]}" || kept+=("$rel")
        done
        compare=("${kept[@]}")
    fi

    local src_hash zip_hash
    for rel in "${compare[@]}"; do
        if [ -z "${zent[$rel]+x}" ]; then
            bad+=("缺源码文件 $rel")
            continue
        fi
        src_hash="$(norm_hash_file "$ROOT/$C_SOURCE/$rel")"
        zip_hash="$(unzip -p "$zip" "$rel" | norm_hash_stdin)"
        [ "$src_hash" = "$zip_hash" ] || bad+=("内容不一致 $rel")
    done

    if ((${#bad[@]})); then
        printf '%s 产物对账失败：%s\n' "$C_ID" "$zip"
        printf '%s\n' "${bad[@]}"
        return 1
    fi
    printf '%s：%s（%s 个文件与源码一致）\n' "$C_ID" "$zip" "${#compare[@]}"
}

# ---------------------------------------------------------------- 主流程
if [ ! -d "$CONTRACT_DIR" ]; then
    echo '契约目录不存在：deploy/payloads' >&2
    exit 1
fi

CONTRACT_IDS=()
CONTRACT_PATHS=()
while IFS=$'\t' read -r cid cpath; do
    CONTRACT_IDS+=("$cid")
    CONTRACT_PATHS+=("$cpath")
done < <(
    for f in "$CONTRACT_DIR"/*.json; do
        [ -e "$f" ] || continue
        cid="$(node -e 'try { const d = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")); process.stdout.write(String(d.id || "")) } catch (e) { process.stdout.write("") }' "$f")"
        printf '%s\t%s\n' "$cid" "$f"
    done | LC_ALL=C sort -t$'\t' -k1,1
)

if [ "${#CONTRACT_PATHS[@]}" -eq 0 ]; then
    echo 'deploy/payloads 下没有契约' >&2
    exit 1
fi

# 过滤：--only 先、--unit 后（与旧脚本顺序一致）
if ((${#ONLY_IDS[@]})); then
    kept_ids=(); kept_paths=()
    for i in "${!CONTRACT_PATHS[@]}"; do
        if in_list "${CONTRACT_IDS[$i]}" "${ONLY_IDS[@]}"; then
            kept_ids+=("${CONTRACT_IDS[$i]}"); kept_paths+=("${CONTRACT_PATHS[$i]}")
        fi
    done
    CONTRACT_IDS=("${kept_ids[@]}"); CONTRACT_PATHS=("${kept_paths[@]}")
    if [ "${#CONTRACT_PATHS[@]}" -eq 0 ]; then
        echo "没有匹配 --only 的契约：$(IFS=,; echo "${ONLY_IDS[*]}")" >&2
        exit 1
    fi
fi

if [ -n "$UNIT" ]; then
    kept_ids=(); kept_paths=()
    for i in "${!CONTRACT_PATHS[@]}"; do
        if [ "${CONTRACT_IDS[$i]}" = "$UNIT" ]; then
            kept_ids+=("${CONTRACT_IDS[$i]}"); kept_paths+=("${CONTRACT_PATHS[$i]}")
        fi
    done
    CONTRACT_IDS=("${kept_ids[@]}"); CONTRACT_PATHS=("${kept_paths[@]}")
    if [ "${#CONTRACT_PATHS[@]}" -eq 0 ]; then
        echo "没有契约：$UNIT" >&2
        exit 1
    fi
fi

if [ -n "$ZIP" ]; then
    if [ -z "$UNIT" ]; then
        echo '--zip 必须配合 --unit 使用' >&2
        exit 1
    fi
    load_contract "${CONTRACT_PATHS[0]}" || exit 1
    if ! msg="$(assert_zip_contract "$ZIP" 2>&1)"; then
        printf '%s\n' "$msg" >&2
        exit 1
    fi
    [ "$QUIET" = "1" ] || printf 'OK  %s\n' "$msg"
    exit 0
fi

MESSAGES=()
for i in "${!CONTRACT_PATHS[@]}"; do
    load_contract "${CONTRACT_PATHS[$i]}" || exit 1
    if ! msg="$(assert_source_contract 2>&1)"; then
        printf '载荷契约审计失败：\n%s\n' "$(printf '%s\n' "$msg" | sed 's/^/       /')" >&2
        exit 1
    fi
    MESSAGES+=("$msg")
done

if [ "$AUDIT_ONLY" = "0" ]; then
    if [ -z "$ARTIFACT_DIR" ]; then
        echo '需要 --artifact-dir，或显式给 --audit-only' >&2
        exit 1
    fi
    if [ ! -d "$ARTIFACT_DIR" ]; then
        echo "产物目录不存在：$ARTIFACT_DIR" >&2
        exit 1
    fi

    for i in "${!CONTRACT_PATHS[@]}"; do
        load_contract "${CONTRACT_PATHS[$i]}" || exit 1
        ((${#C_ARTIFACT[@]})) || continue
        collect_files || exit 1
        [ "$C_EXISTS" = "1" ] || continue

        zips=()
        for f in "$ARTIFACT_DIR"/*; do
            [ -f "$f" ] || continue
            glob_match "${f##*/}" "${C_ARTIFACT[@]}" && zips+=("$f")
        done
        if ((${#zips[@]})); then
            mapfile -t zips < <(printf '%s\n' "${zips[@]}" | LC_ALL=C sort -u)
        fi

        if [ "${#zips[@]}" -eq 0 ]; then
            if [ "$C_OPTIONAL_SOURCE" = "1" ] || [ "$C_OPTIONAL_ARTIFACT" = "1" ]; then
                MESSAGES+=("跳过（没有产物，可选）：$C_ID")
                continue
            fi
            echo "找不到 $C_ID 的产物（${C_ARTIFACT[*]}）：$ARTIFACT_DIR" >&2
            exit 1
        fi
        # 多架构/多版本时逐个校验；同名多份说明目录混了旧产物，直接报出来
        for z in "${zips[@]}"; do
            if ! msg="$(assert_zip_contract "$z" 2>&1)"; then
                printf '载荷产物校验失败：\n%s\n' "$(printf '%s\n' "$msg" | sed 's/^/       /')" >&2
                exit 1
            fi
            MESSAGES+=("$msg")
        done
    done
fi

for m in "${MESSAGES[@]:-}"; do
    [ -n "$m" ] && write_info "  $m"
done
if [ "$QUIET" = "0" ]; then
    printf '载荷契约校验通过（%s 份契约）\n' "${#CONTRACT_PATHS[@]}"
fi
exit 0
