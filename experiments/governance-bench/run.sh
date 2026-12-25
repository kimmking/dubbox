#!/usr/bin/env bash
# ROADMAP 主题 5：治理热路径开销基准（GovernanceBench 驱动）。
# 每个配置独立 JVM（消除「先跑的配置吃 JIT 冷启动」的顺序偏差），3 轮，取中位。
# 用法：experiments/governance-bench/run.sh  （env: GOV_SEQN=20000 GOV_ROUNDS=3 GOV_CONFIGS=... GOV_PORT=9630）
set -uo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"
JAVA_DIR=${JAVA_HOME:-$HOME/.jenv/versions/25}
JAVA="$JAVA_DIR/bin/java"
CP=${GOV_CP:-"dubbox-transport-http/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes"}
CERTS=${GOV_CERTS:-dubbox-transport-http/certs}
SEQN=${GOV_SEQN:-20000}
ROUNDS=${GOV_ROUNDS:-3}
CONFIGS=${GOV_CONFIGS:-base,cgov,policy,telemetry,ledger,interceptor,all,all-async}
PORT=${GOV_PORT:-9630}
PAYLOAD=${GOV_PAYLOAD:-64}
mkdir -p p4-results
OUT=p4-results/p4.2-governance-local-$(date +%H%M%S).txt
: > "$OUT"
echo "== GovernanceBench local $(date '+%F %T') | $("$JAVA" -version 2>&1 | head -1) | payload=$PAYLOAD seqN=$SEQN rounds=$ROUNDS" | tee -a "$OUT"
for r in $(seq 1 "$ROUNDS"); do
  for cfg in ${CONFIGS//,/ }; do
    "$JAVA" -Xms1g -Xmx1g -XX:+UseG1GC -Dgov.seqN="$SEQN" -cp "$CP" \
      dev.dubbox.transport.GovernanceBench "$PORT" "$CERTS/server.pem" "$CERTS/server.key" "$CERTS/ca.pem" \
      "$PAYLOAD" "$cfg" 2>/dev/null | grep '^{' | sed "s/^/[round=$r] /" | tee -a "$OUT"
    PORT=$((PORT + 1))
  done
done
echo "== done: $OUT" | tee -a "$OUT"
