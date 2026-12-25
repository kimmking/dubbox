#!/usr/bin/env bash
# P5 治理热路径开销基准（与 KernelBench 同口径：预热 3000 → seq 20000 → conc8 24000）。
# 用法：run-p5-governance.sh [out.jsonl] [rounds=3]
# 开关矩阵：none（裸内核）/ gov-empty（GovernedClient 全 NOOP）/ policy / ledger / telemetry /
#           interceptor / all / all-async（异步批量账本+采样遥测）。
set -euo pipefail
OUT=${1:-/root/dubbox-p5/results/gov-bench.jsonl}
ROUNDS=${2:-3}
J=/usr/lib/jvm/java-21-openjdk-amd64/bin/java
BASE=/root/dubbox-p5
CERTS=/root/dubbox-p3/certs-p4
CP="$BASE/classes:/root/dubbox-p3/transport:/root/dubbox-p3/core:/root/dubbox-p3/codec:/root/dubbox-p5/wasm"
mkdir -p "$(dirname "$OUT")" "$BASE/work"
: > "$OUT"

for PAYLOAD in 64 4096; do
  for FLAGS in none gov-empty policy ledger telemetry interceptor all all-async; do
    for ROUND in $(seq 1 "$ROUNDS"); do
      PORT=$((9470 + ROUND))
      "$J" -Xms1g -Xmx1g -XX:+UseG1GC -cp "$CP" dev.dubbox.transport.GovernanceFlagBench \
        "$PORT" "$CERTS/server.pem" "$CERTS/server.key" "$CERTS/ca.pem" \
        "$FLAGS" "$PAYLOAD" 20000 8 3000 "$BASE/work" \
        | sed "s/}\$/,\"round\":$ROUND}/" >> "$OUT"
      echo "done payload=$PAYLOAD flags=$FLAGS round=$ROUND" >&2
    done
  done
done
echo "P5 DONE -> $OUT" >&2
