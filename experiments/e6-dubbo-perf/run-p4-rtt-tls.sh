#!/usr/bin/env bash
# P4 公平基准：RTT（tc netem on lo）× TLS（Dubbo 明文/mTLS）× payload（64B/4KiB/256KiB），3 轮中位。
# 用法：run-p4-rtt-tls.sh <out.jsonl> [seqN=2000] [concThreads=8] [concPerThread=250] [rounds=3]
# 说明：lo 单向 netem delay d ⇒ 往返额外 2d；rtt_ms 字段为往返额外延迟（0.1 / 1 / 10 ms）。
set -euo pipefail
OUT=${1:-/root/dubbox-p4/results/p4-rtt-tls.jsonl}
SEQ=${2:-2000}
CONCT=${3:-8}
CONCP=${4:-250}
ROUNDS=${5:-3}
J=/usr/lib/jvm/java-21-openjdk-amd64/bin/java
BASE=/root/dubbox-p2/experiments/e6-dubbo-perf
CERTS=/root/dubbox-p3/certs-p4
DBX_CP="$BASE/classes:/root/dubbox-p3/transport:/root/dubbox-p3/core:/root/dubbox-p3/codec"
DUBBO_CP="$BASE/classes:$BASE/lib/*:$BASE/target/classes"
LOG=/root/dubbox-p4/logs
mkdir -p "$(dirname "$OUT")" "$LOG"
: > "$OUT"

cleanup() {
  tc qdisc del dev lo root 2>/dev/null || true
  fuser -k 9461/tcp 2>/dev/null || true
  fuser -k 50072/tcp 2>/dev/null || true
}
trap cleanup EXIT

emit() {
  local impl=$1 tls=$2 rtt=$3 payload=$4 round=$5 warmup=$6 line=$7
  python3 -c '
import json,sys
impl,tls,rtt,payload,round_,warmup = sys.argv[1:7]
d = json.loads(sys.argv[7])
d.update({"impl":impl,"dubbo_tls":tls,"rtt_ms":float(rtt),"round":int(round_),"warmup":int(warmup)})
print(json.dumps(d,separators=(",",":")),flush=True)
' "$impl" "$tls" "$rtt" "$payload" "$round" "$warmup" "$line" >> "$OUT"
}

wait_ready() {
  local log=$1 marker=$2
  for _ in $(seq 1 150); do
    if grep -q "$marker" "$log" 2>/dev/null; then return 0; fi
    sleep 0.1
  done
  echo "server not ready: $log" >&2; tail -20 "$log" >&2; return 1
}

for spec in "0.05ms:0.1:1000:2000:250" "0.5ms:1:500:1000:125" "5ms:10:200:400:50"; do
  IFS=: read -r DELAY RTT WARMUP SEQ CONCP <<< "$spec"
  tc qdisc replace dev lo root netem delay "$DELAY"
  echo "=== RTT extra ${RTT}ms (netem delay ${DELAY}) warmup=${WARMUP} seq=${SEQ} concP=${CONCP} ===" >&2
  for PAYLOAD in 64 4096 262144; do
    for DTLS in false true; do
      for ROUND in $(seq 1 "$ROUNDS"); do
        # Dubbox mTLS (服务端与客户端同机，走 lo 注入 RTT)
        "$J" -cp "$DBX_CP" dubbox.bench.v1.FairBenchServer 9461 tls \
          "$CERTS/server.pem" "$CERTS/server.key" "$CERTS/ca.pem" > "$LOG/dbx-server.log" 2>&1 &
        wait_ready "$LOG/dbx-server.log" 'READY dubbox-h2'
        "$J" -cp "$DBX_CP" dubbox.bench.v1.FairBenchClient 127.0.0.1 9461 tls \
          "$PAYLOAD" "$SEQ" "$CONCT" "$CONCP" "$CERTS" "$WARMUP" | while IFS= read -r line; do
            emit dubbox mtls "$RTT" "$PAYLOAD" "$ROUND" "$WARMUP" "$line"
          done
        fuser -k 9461/tcp 2>/dev/null || true
        sleep 0.3

        # Dubbo 3.3 Triple（明文或 mTLS，同一 CA 证书）
        "$J" -Dport=50072 -Dssl="$DTLS" -DcertDir="$CERTS" -cp "$DUBBO_CP" \
          dubbox.bench.v1.DubboTripleBenchServer > "$LOG/dubbo-server.log" 2>&1 &
        wait_ready "$LOG/dubbo-server.log" 'READY dubbo-triple'
        "$J" -Dssl="$DTLS" -DcertDir="$CERTS" -cp "$DUBBO_CP" \
          dubbox.bench.v1.DubboTripleBenchClient 50072 "$SEQ" "$CONCT" "$CONCP" "$PAYLOAD" 127.0.0.1 "$WARMUP" \
          | grep '^{' | while IFS= read -r line; do
            emit dubbo "$DTLS" "$RTT" "$PAYLOAD" "$ROUND" "$WARMUP" "$line"
          done
        fuser -k 50072/tcp 2>/dev/null || true
        sleep 0.3
      done
      echo "done rtt=${RTT}ms payload=${PAYLOAD} dubbo_tls=${DTLS}" >&2
    done
  done
done
echo "P4 DONE -> $OUT" >&2
