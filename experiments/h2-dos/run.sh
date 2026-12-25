#!/usr/bin/env bash
# ROADMAP 主题 11（2026-12-25）：HTTP/2 攻击面与资源耗尽度量（本机 loopback）。
# 起 DosServer（明文 H2Server，Echo + SlowDuplex），跑 attack.py 8 类攻击 + 正常探针，落盘 results/*.jsonl。
# 用法：run.sh [outDir] [label]
#   label 默认 after；基线对照（修改前）用 BASELINE_CLASSES=<cp> 指定旧构建产物，label=before。
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUTDIR=${1:-$HERE/results}
LABEL=${2:-after}
export PATH=/opt/homebrew/bin:$PATH
MVN=${MVN:-mvn}
JAVA=${JAVA_BIN:-$(command -v java)}

mkdir -p "$HERE/build/classes" "$HERE/build/logs" "$OUTDIR"
echo "== build kernel (offline, skip tests) ==" >&2
( cd "$ROOT" && "$MVN" -o -q -pl dubbox-core,dubbox-codec-proto,dubbox-transport-http -am install -DskipTests )
CP=${BASELINE_CLASSES:-"$ROOT/dubbox-core/target/classes:$ROOT/dubbox-codec-proto/target/classes:$ROOT/dubbox-transport-http/target/classes"}
javac -cp "$CP" -d "$HERE/build/classes" "$HERE"/src/*.java

PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')
LOG="$HERE/build/logs/server-$LABEL.log"
STATS="$HERE/build/logs/stats-$LABEL.log"
: > "$STATS"
"$JAVA" -cp "$HERE/build/classes:$CP" dev.dubbox.dos.DosServer "$PORT" "$STATS" >"$LOG" 2>&1 &
SPID=$!
trap 'kill $SPID 2>/dev/null || true' EXIT
for _ in $(seq 1 100); do
  if grep -q '^READY ' "$LOG" 2>/dev/null; then break; fi
  sleep 0.1
done
grep '^READY ' "$LOG" || { echo "server failed to start"; cat "$LOG"; exit 1; }
echo "== attacks -> $OUTDIR/h2-dos-$LABEL.jsonl ==" >&2
python3 "$HERE/attack.py" --host 127.0.0.1 --port "$PORT" --stats "$STATS" --out "$OUTDIR/h2-dos-$LABEL.jsonl" | tee "$HERE/build/logs/attack-$LABEL.log" >&2
echo "H2-DOS DONE ($LABEL) -> $OUTDIR/h2-dos-$LABEL.jsonl" >&2