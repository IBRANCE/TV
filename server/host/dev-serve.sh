#!/usr/bin/env bash
# 起一个**一次性**开发后端实例：不复用、不共享、退出即回收。
#
# 为什么不用 `java ... &`：父 shell 一死 java 就可能变孤儿，占端口和内存。
# 本脚本把 java 放进同一进程组，trap EXIT/INT/TERM 时回收；并登记到
# tmp/dev-instances/<pid>.json，供 dev-clean.sh 盘点。
#
# 用法：
#   bash server/host/dev-serve.sh --data-dir tmp/2026-12-14-x/inst
#   bash server/host/dev-serve.sh --data-dir tmp/... --port 19820
#
# stdout 里的 `PORT=` 行给调用方用；健康检查通过后才打印 ready。
set -euo pipefail

HOST_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HOST_DIR/../.." && pwd)"
TMP_ROOT="$REPO/tmp"
DATA_DIR=""
PORT=0
XMX=512
TIMEOUT_MIN=60
SESSION="${ZCODE_SESSION_ID:-pid-$$}"

while [ $# -gt 0 ]; do
  case "$1" in
    --data-dir|-DataDir) DATA_DIR="$2"; shift 2 ;;
    --port|-Port) PORT="$2"; shift 2 ;;
    --xmx|-Xmx) XMX="$2"; shift 2 ;;
    --timeout|-TimeoutMinutes) TIMEOUT_MIN="$2"; shift 2 ;;
    --session|-Session) SESSION="$2"; shift 2 ;;
    -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

[ -n "$DATA_DIR" ] || { echo "必须传 --data-dir" >&2; exit 2; }
case "$DATA_DIR" in /*) DATA_FULL="$DATA_DIR" ;; *) DATA_FULL="$REPO/$DATA_DIR" ;; esac
DATA_FULL="$(cd "$(dirname "$DATA_FULL")" 2>/dev/null && pwd)/$(basename "$DATA_FULL")" 2>/dev/null || DATA_FULL="$REPO/$DATA_DIR"
mkdir -p "$DATA_FULL" "$TMP_ROOT/dev-instances"
case "$DATA_FULL/" in "$TMP_ROOT"/*) ;; *) echo "DataDir 必须位于仓库 tmp/ 下：$TMP_ROOT（收到 $DATA_FULL）" >&2; exit 2 ;; esac

port_free() {
  python3 - "$1" <<'PY'
import socket,sys
s=socket.socket(); s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1)
try:
    s.bind(("127.0.0.1",int(sys.argv[1]))); print("free")
except OSError:
    print("busy")
finally:
    s.close()
PY
}

if [ "$PORT" != "0" ]; then
  [ "$(port_free "$PORT")" = "free" ] || { echo "端口 $PORT 已被占用" >&2; exit 1; }
else
  START=$((19800 + ($(printf '%s' "$SESSION" | cksum | cut -d' ' -f1) % 100)))
  for i in $(seq 0 99); do
    p=$((19800 + (START - 19800 + i) % 100))
    if [ "$(port_free "$p")" = "free" ]; then PORT=$p; break; fi
  done
  [ "$PORT" != "0" ] || { echo "19800-19899 没有空闲端口" >&2; exit 1; }
fi

JAVA="${JAVA_HOME:+$JAVA_HOME/bin/java}"
[ -n "${JAVA:-}" ] && [ -x "$JAVA" ] || JAVA="$(command -v java || true)"
[ -n "$JAVA" ] || { echo "找不到 java（JAVA_HOME 或 PATH）" >&2; exit 1; }

# 踩过：只判缺失会一直跑旧字节码——改了源码但 classes/ 还在，实例看起来是新的，
# 实测行为却是旧版（2026-12-20 排查 liveAll 时被坑）。按源码时间戳判过期。
STALE="$(find "$HOST_DIR/src" -name '*.java' -newer "$HOST_DIR/classes/ApiServer.class" -print -quit 2>/dev/null || true)"
if [ ! -f "$HOST_DIR/classes/ApiServer.class" ] || [ -n "$STALE" ]; then
  echo "[dev-serve] classes/ 缺失或过期，javac 编译"
  mkdir -p "$HOST_DIR/classes"
  ( cd "$HOST_DIR" && find src -name '*.java' -print0 | xargs -0 javac -encoding UTF-8 -cp 'libs/*' -d classes )
fi

OUT_LOG="$DATA_FULL/dev-server.out.log"
ERR_LOG="$DATA_FULL/dev-server.err.log"
"$JAVA" \
  -Dfile.encoding=UTF-8 \
  -XX:+UnlockDiagnosticVMOptions -XX:-BytecodeVerificationRemote \
  -Xms64m "-Xmx${XMX}m" \
  -cp "$HOST_DIR/classes:$HOST_DIR/libs/*" ApiServer \
  "--port=$PORT" "--data-dir=$DATA_FULL" \
  >"$OUT_LOG" 2>"$ERR_LOG" &
PID=$!

REG_DIR="$TMP_ROOT/dev-instances"
REG_FILE="$REG_DIR/$PID.json"
python3 - "$REG_FILE" "$PID" "$PORT" "$DATA_FULL" "$SESSION" "$JAVA" "$OUT_LOG" "$$" <<'PY'
import json,sys,datetime
path,pid,port,data,session,java,outlog,sup=sys.argv[1:]
json.dump({"pid":int(pid),"port":int(port),"dataDir":data,"session":session,
           "java":java,"startedAt":datetime.datetime.now().astimezone().isoformat(),
           "outLog":outlog,"supervisorPid":int(sup)},
          open(path,"w",encoding="utf-8"),ensure_ascii=False,indent=2)
PY

cleanup() {
  if kill -0 "$PID" 2>/dev/null; then
    kill "$PID" 2>/dev/null || true
    for _ in 1 2 3 4 5; do kill -0 "$PID" 2>/dev/null || break; sleep 0.2; done
    kill -9 "$PID" 2>/dev/null || true
  fi
  rm -f "$REG_FILE"
  echo "[dev-serve] 已回收 port=$PORT pid=$PID"
}
trap cleanup EXIT INT TERM

echo "[dev-serve] java=$JAVA"
echo "[dev-serve] port=$PORT data=$DATA_FULL"
HEALTH="http://127.0.0.1:$PORT/api/health"
deadline=$((SECONDS + 45))
while [ $SECONDS -lt $deadline ]; do
  kill -0 "$PID" 2>/dev/null || { echo "ApiServer 启动即退出，看 $ERR_LOG" >&2; exit 1; }
  BODY="$(curl -fsS --max-time 2 "$HEALTH" 2>/dev/null || true)"
  if [ -n "$BODY" ]; then
    STATE="$(printf '%s' "$BODY" | python3 -c 'import json,sys;d=json.load(sys.stdin);print(("ok" if d.get("ok") else "notok")+"\t"+str(d.get("dataDir","")))' 2>/dev/null || true)"
    OK="${STATE%%$'\t'*}"; SAME="${STATE#*$'\t'}"
    if [ "$OK" = "ok" ] && [ "${SAME%/}" = "${DATA_FULL%/}" ]; then
      echo "[dev-serve] ready  PORT=$PORT PID=$PID"
      echo "[dev-serve] 登记：$REG_FILE（dev-clean.sh 可查）"
      END=$((SECONDS + TIMEOUT_MIN*60))
      while [ $SECONDS -lt $END ] && kill -0 "$PID" 2>/dev/null; do sleep 2; done
      [ $SECONDS -ge $END ] && echo "[dev-serve] 达到超时 ${TIMEOUT_MIN}m，回收"
      exit 0
    fi
  fi
  sleep 0.4
done
echo "45 秒内 /api/health 未就绪，看 $ERR_LOG" >&2
exit 1
