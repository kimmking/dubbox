#!/usr/bin/env bash
# ROADMAP 主题 7 验收基准（本机）：2.7 泛化桥 vs 3.3 Triple 直连桥，同机同轮。
# 拓扑（全部本机）：
#   客户端 --mTLS H2Server 桥端点(9447 DubboBridge / 9448 TripleBridge)--> 后端 provider
#   2.7 侧：Dubbo 2.7.18 dubbo:// 协议（GenericService.$invoke 泛化调用）
#   3.3 侧：Dubbo 3.3.8 Triple（gRPC 兼容形态，明文 h2c）直连；内核 h2c 轻量客户端（GrpcH2Client）
# 两类指标：
#   mode=bridge  端到端（含客户端→桥端点共享的 mTLS hop）        → results/bridge-bench.jsonl
#   mode=handler 桥 handler 级（不含共享 hop，桥接本身的开销）  → results/handler-bench.jsonl
# 用法：run.sh [outDir] [handlerSeqN=1000] [handlerRounds=3] [handlerWarmup=2000] [handlerPayloads="64 4096 16384"]
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUTDIR=${1:-$HERE/results}
HSEQ=${2:-1000}
HROUNDS=${3:-3}
HWARM=${4:-2000}
PAYLOADS=${5:-"64 4096 16384"}
E2E_PAYLOADS=${E2E_PAYLOADS:-"64 4096"}
CERTS=${CERT_DIR:-$ROOT/experiments/e6-dubbo-perf/certs}
PROTOSET="$ROOT/dubbox-bridge-dubbo-triple/src/test/resources/bridge_echo.protoset"
export PATH=/opt/homebrew/bin:$PATH
JAVA=${JAVA:-java}
OPENS="--add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.net=ALL-UNNAMED --add-opens java.base/java.math=ALL-UNNAMED"
# 本机 JDK 默认带了系统代理（http/socks proxy → 127.0.0.1:7897），会把 Dubbo 2.7 NettyClient 的直连劫持到代理；
# 基准全程 loopback 直连，显式清空代理系统属性。
NOPROXY="-Dhttp.proxyHost= -Dhttp.proxyPort= -Dhttps.proxyHost= -Dhttps.proxyPort= -DsocksProxyHost= -DsocksProxyPort="
P27=20881
P33=50073
B27=9447
B33=9448

mkdir -p "$HERE/build" "$HERE/logs" "$OUTDIR"
: > "$OUTDIR/bridge-bench.jsonl"
: > "$OUTDIR/handler-bench.jsonl"

cleanup() {
  kill ${PID27:-} ${PID33:-} ${PIDB27:-} ${PIDB33:-} 2>/dev/null || true
  pkill -f 'dev.dubbox.bridge.bench.EchoProvider27' 2>/dev/null || true
  pkill -f 'dev.dubbox.bridge.triple.TripleEchoProvider' 2>/dev/null || true
  pkill -f 'dev.dubbox.bridge.dubbo.DubboBridgeServer 9447' 2>/dev/null || true
  pkill -f 'dev.dubbox.bridge.triple.TripleBridgeServer 9448' 2>/dev/null || true
}
trap cleanup EXIT
cleanup
sleep 0.3

wait_ready() {
  local log=$1 marker=$2
  for _ in $(seq 1 200); do
    if grep -q "$marker" "$log" 2>/dev/null; then return 0; fi
    sleep 0.1
  done
  echo "NOT READY: $log (want '$marker')" >&2
  tail -20 "$log" >&2
  return 1
}

echo "== build modules + classpaths ==" >&2
( cd "$ROOT" && mvn -o -q -pl dubbox-bridge-dubbo,dubbox-bridge-dubbo-triple -am install -DskipTests \
  && mvn -o -q -pl dubbox-bridge-dubbo-triple test-compile )
( cd "$ROOT" && mvn -o -q -pl dubbox-bridge-dubbo dependency:build-classpath \
  -Dmdep.outputFile="$HERE/build/cp27.txt" -DincludeScope=test )
( cd "$ROOT" && mvn -o -q -pl dubbox-bridge-dubbo-triple dependency:build-classpath \
  -Dmdep.outputFile="$HERE/build/cp33.txt" -DincludeScope=test )

CP_COMMON="$ROOT/dubbox-core/target/classes:$ROOT/dubbox-transport-http/target/classes"
CP27="$ROOT/dubbox-bridge-dubbo/target/classes:$CP_COMMON:$(cat "$HERE/build/cp27.txt")"
CP33="$ROOT/dubbox-bridge-dubbo-triple/target/test-classes:$ROOT/dubbox-bridge-dubbo-triple/target/classes:$CP_COMMON:$(cat "$HERE/build/cp33.txt")"
H27_CP="$HERE/build/classes27:$HERE/build/classes:$CP27"
H33_CP="$HERE/build/classes33:$HERE/build/classes:$CP33"

javac -cp "$CP_COMMON" -d "$HERE/build/classes" "$HERE"/src/bench/BridgeBench.java
javac -cp "$HERE/build/classes:$CP27" -d "$HERE/build/classes27" "$HERE"/src/provider27/*.java "$HERE"/src/bench/HandlerBench27.java
javac -cp "$HERE/build/classes:$CP33" -d "$HERE/build/classes33" "$HERE"/src/bench/HandlerBench33.java

echo "== start providers ==" >&2
$JAVA $OPENS $NOPROXY -cp "$HERE/build/classes27:$CP27" dev.dubbox.bridge.bench.EchoProvider27 "$P27" \
  > "$HERE/logs/provider27.log" 2>&1 &
PID27=$!
$JAVA $OPENS $NOPROXY -cp "$CP33" dev.dubbox.bridge.triple.TripleEchoProvider "$P33" > "$HERE/logs/provider33.log" 2>&1 &
PID33=$!
wait_ready "$HERE/logs/provider27.log" "READY dubbo-2.7"
wait_ready "$HERE/logs/provider33.log" "READY dubbo-triple"

echo "== handler-level bench (payloads=$PAYLOADS seq=$HSEQ rounds=$HROUNDS warmup=$HWARM) ==" >&2
for PAYLOAD in $PAYLOADS; do
  for pass in 1 2; do
    if [ $((pass % 2)) -eq 1 ]; then order="27 33"; else order="33 27"; fi
    for which in $order; do
      if [ "$which" = "27" ]; then
        $JAVA $OPENS $NOPROXY -cp "$H27_CP" dev.dubbox.bridge.bench.HandlerBench27 \
          "dubbo://127.0.0.1:$P27" "$PAYLOAD" "$HWARM" "$HSEQ" "$HROUNDS" \
          | grep '^{' | tee -a "$OUTDIR/handler-bench.jsonl"
      else
        $JAVA $OPENS $NOPROXY -cp "$H33_CP" dev.dubbox.bridge.bench.HandlerBench33 \
          "$P33" "$PROTOSET" "$PAYLOAD" "$HWARM" "$HSEQ" "$HROUNDS" \
          | grep '^{' | tee -a "$OUTDIR/handler-bench.jsonl"
      fi
    done
  done
  echo "handler payload=$PAYLOAD done" >&2
done

echo "== start bridge endpoints (mTLS H2Server) ==" >&2
$JAVA $OPENS $NOPROXY -cp "$H27_CP" dev.dubbox.bridge.dubbo.DubboBridgeServer "$B27" \
  "$CERTS/server.pem" "$CERTS/server.key" "$CERTS/ca.pem" \
  "dubbo://127.0.0.1:$P27" dev.dubbox.bridge.bench.EchoService27 > "$HERE/logs/bridge27.log" 2>&1 &
PIDB27=$!
$JAVA $OPENS $NOPROXY -cp "$H33_CP" dev.dubbox.bridge.triple.TripleBridgeServer "$B33" \
  "$CERTS/server.pem" "$CERTS/server.key" "$CERTS/ca.pem" \
  "http://127.0.0.1:$P33" "$PROTOSET" dubbox.bridge.triple.v1.BridgeEcho > "$HERE/logs/bridge33.log" 2>&1 &
PIDB33=$!
wait_ready "$HERE/logs/bridge27.log" "READY dubbox-bridge-dubbo"
wait_ready "$HERE/logs/bridge33.log" "READY dubbox-bridge-dubbo-triple"

echo "== end-to-end bench (payloads=$E2E_PAYLOADS seq=600 rounds=3 warmup=2000) ==" >&2
for PAYLOAD in $E2E_PAYLOADS; do
  $JAVA $OPENS $NOPROXY -cp "$HERE/build/classes:$CP_COMMON" \
    dev.dubbox.bridge.bench.BridgeBench "$B27" "$B33" "$CERTS" "$PAYLOAD" 600 3 2000 \
    | grep '^{' | tee -a "$OUTDIR/bridge-bench.jsonl"
done
echo "TRIPLE-BRIDGE BENCH DONE -> $OUTDIR" >&2