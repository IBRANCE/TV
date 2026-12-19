#!/usr/bin/env bash
# 盘点/回收 dev-serve.sh 起的开发 ApiServer 实例。
#
# 判活：登记表 PID 存在 + 命令行含 `--port=<登记端口>`；有 supervisorPid 时
# 还要求 dev-serve 本身存活。只 PID 存在不够（PID 会被复用）。
# 默认只报告；--apply 才动手，--include-unregistered 连未登记的 `ApiServer` 一起处理。
#
# 用法：
#   bash server/host/dev-clean.sh
#   bash server/host/dev-clean.sh --apply
#   bash server/host/dev-clean.sh --apply --include-unregistered
set -euo pipefail

HOST_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HOST_DIR/../.." && pwd)"
REG_DIR="$REPO/tmp/dev-instances"
APPLY=0
INCLUDE=0
KEEP_PORTS="9979 9981"

while [ $# -gt 0 ]; do
  case "$1" in
    --apply|-Apply) APPLY=1; shift ;;
    --include-unregistered|-IncludeUnregistered) INCLUDE=1; shift ;;
    --keep-ports|-KeepPorts) KEEP_PORTS="$2"; shift 2 ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

is_java_pid() {
  local exe
  exe="$(readlink -f "/proc/$1/exe" 2>/dev/null || true)"
  case "$exe" in */java|*/java[0-9]*) return 0 ;; *) return 1 ;; esac
}
proc_args() { tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null || true; }
is_api_server() {
  local pid="$1" port="$2" args
  is_java_pid "$pid" || return 1
  args="$(proc_args "$pid")"
  [[ "$args" == *ApiServer* && "$args" == *"--port=$port"* ]]
}
list_api_servers() {
  local d pid args port
  for d in /proc/[0-9]*; do
    pid="${d#/proc/}"
    is_java_pid "$pid" || continue
    args="$(proc_args "$pid")"
    [[ "$args" == *ApiServer* && "$args" == *"--port="* ]] || continue
    port="$(printf '%s' "$args" | sed -n 's/.*--port=\([0-9][0-9]*\).*/\1/p' | head -1)"
    printf '%s %s %s\n' "$pid" "${port:-0}" "$args"
  done
}

rows=()
declare -A REG_PIDS=()
if [ -d "$REG_DIR" ]; then
  while IFS= read -r -d '' f; do
    line="$(python3 - "$f" <<'PY'
import json,sys
try:
    d=json.load(open(sys.argv[1],encoding="utf-8"))
    print(d.get("pid",0),d.get("port",0),d.get("session",""),d.get("dataDir",""),d.get("supervisorPid",0))
except Exception:
    print("BAD 0 0 '' 0")
PY
)"
    read -r pid port session data sup <<< "$line"
    if [ "$pid" = "BAD" ]; then rows+=("BAD-REG|0|0||$f"); continue; fi
    REG_PIDS[$pid]=1
    if is_api_server "$pid" "$port"; then
      if [ "$sup" != "0" ] && ! kill -0 "$sup" 2>/dev/null; then
        rows+=("ORPHAN|$port|$pid|$session|$data")
      else
        rows+=("LIVE|$port|$pid|$session|$data")
      fi
    else
      rows+=("STALE|$port|$pid|$session|$data")
    fi
  done < <(find "$REG_DIR" -maxdepth 1 -name '*.json' -print0 2>/dev/null)
fi

while read -r pid port args; do
  [ -n "$pid" ] || continue
  [ -n "${REG_PIDS[$pid]:-}" ] && continue
  data="$(printf '%s' "$args" | sed -n 's/.*--data-dir=\([^ ]*\).*/\1/p' | head -1)"
  rows+=("UNREG|${port:-0}|$pid||$data")
done < <(list_api_servers)

if [ ${#rows[@]} -eq 0 ]; then echo "没有开发用 ApiServer 实例。"; exit 0; fi

printf '%-9s %-6s %-7s %s\n' STATE PORT PID DATA
live=0; stale=0; orphan=0; unreg=0
for r in "${rows[@]}"; do
  IFS='|' read -r st port pid session data <<< "$r"
  printf '%-9s %-6s %-7s %s\n' "$st" "$port" "$pid" "$data"
  case "$st" in LIVE) live=$((live+1));; STALE) stale=$((stale+1));; ORPHAN) orphan=$((orphan+1));; UNREG) unreg=$((unreg+1));; esac
done
echo "[dev-clean] live=$live stale=$stale orphan=$orphan unregistered=$unreg"

if [ "$APPLY" = "0" ]; then
  echo "[dev-clean] 仅报告。加 --apply 清理登记残留与孤儿；加 --include-unregistered 一并处理未登记实例。"
  exit 0
fi

for r in "${rows[@]}"; do
  IFS='|' read -r st port pid session data <<< "$r"
  case "$st" in
    STALE)
      for f in "$REG_DIR"/*.json; do
        [ -e "$f" ] || continue
        p="$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1])).get("pid",0))' "$f" 2>/dev/null || echo 0)"
        [ "$p" = "$pid" ] && rm -f "$f" && echo "[dev-clean] 删除登记残留 pid=$pid"
      done
      ;;
    ORPHAN)
      if is_api_server "$pid" "$port"; then kill -9 "$pid" 2>/dev/null || true; echo "[dev-clean] 已杀孤儿 pid=$pid port=$port"; fi
      for f in "$REG_DIR"/*.json; do
        [ -e "$f" ] || continue
        p="$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1])).get("pid",0))' "$f" 2>/dev/null || echo 0)"
        [ "$p" = "$pid" ] && rm -f "$f"
      done
      ;;
    UNREG)
      if [ "$INCLUDE" = "1" ] && [[ " $KEEP_PORTS " != *" $port "* ]] && is_api_server "$pid" "$port"; then
        kill -9 "$pid" 2>/dev/null || true; echo "[dev-clean] 已杀未登记实例 pid=$pid port=$port"
      fi
      ;;
  esac
done

left="$(list_api_servers | wc -l)"
echo "[dev-clean] 剩余 ApiServer 实例: $left"
