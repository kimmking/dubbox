#!/usr/bin/env bash
# 影子流量离线演练（本仓库可执行部分；2 周生产影子流量仍需真实业务服务与控制面）。
# 用法（仓库根目录）：./experiments/shadow-drill/run.sh [duration_s] [qps]
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT="${OUT:-$ROOT/experiments/shadow-drill/out}"
DURATION="${1:-20}"
QPS="${2:-100}"
CP="$ROOT/dubbox-transport-http/target/classes:$ROOT/dubbox-core/target/classes:$ROOT/dubbox-codec-proto/target/classes"
mkdir -p "$OUT"
if [ ! -f "$ROOT/dubbox-transport-http/certs/server.key" ]; then
  "$ROOT/dubbox-transport-http/gen_certs.sh" >/dev/null
fi
javac -cp "$CP" -d "$OUT/classes" "$ROOT/experiments/shadow-drill/ShadowReplay.java"
cd "$ROOT"
java -cp "$OUT/classes:$CP" dev.dubbox.shadow.ShadowReplay \
  -duration-s "$DURATION" -qps "$QPS" -certs "dubbox-transport-http/certs" -out "$OUT"
