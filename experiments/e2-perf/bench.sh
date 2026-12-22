#!/usr/bin/env bash
# E2 基准：同机跑 jdk-h2 变体与 grpc-java，场景/消息/统计口径完全一致。
# 变体通过环境变量控制：
#   RUN_TAG          结果文件名前缀（默认 single）
#   OPT_TAG          变体名（写入结果文件名：base / opt / opt-vt / grpc17 / grpc21）
#   DUBBOX_BENCH_OPT 服务端优化开关（nodelay,batchflush,window,vthread）
#   JAVA_HOME        运行时（bench-host：17 有 JRE 无 javac，javac 用 JDK21 --release 17）
#   PHASES           all | jdk | grpc（默认 all）
set -euo pipefail
cd "$(dirname "$0")"
PHASES="${PHASES:-all}"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"
JAVAC_FLAGS=""
# bench-host 上 Java 17 只有 JRE：用 JDK21 javac --release 17 编译，运行时按 JAVA_HOME 选择
if [ ! -x "$JAVAC" ]; then JAVAC="/usr/lib/jvm/java-21-openjdk-amd64/bin/javac"; JAVAC_FLAGS="--release 17"; fi
SEQ_N="${SEQ_N:-20000}"
COLD_N="${COLD_N:-20}"
RUN_TAG="${RUN_TAG:-single}"
OPT_TAG="${OPT_TAG:-base}"
mkdir -p results jdk/out

echo "[build] javac jdk sources (zero third-party deps, release 17)"
"$JAVAC" $JAVAC_FLAGS -d jdk/out jdk/src/dubbox/bench/*.java

wait_ready() {
  for _ in $(seq 1 150); do
    grep -q '^READY' "$1" 2>/dev/null && return 0
    sleep 0.1
  done
  echo "server did not become ready: $1"; cat "$1"; return 1
}

if [ "$PHASES" = "all" ] || [ "$PHASES" = "jdk" ]; then
  SERVER_CLASS="${SERVER_CLASS:-dubbox.bench.JdkH2Server}"
  echo "[jdk-h2] server=$SERVER_CLASS opt=$DUBBOX_BENCH_OPT tag=$OPT_TAG runtime=$JAVA_HOME (mTLS)"
  DUBBOX_BENCH_OPT="${DUBBOX_BENCH_OPT:-}" "$JAVA" -Xms512m -Xmx512m -XX:+UseG1GC -cp jdk/out "$SERVER_CLASS" 9443 certs/server.pem certs/server.key certs/ca.pem > results/${RUN_TAG}-jdk-$OPT_TAG-server.log 2>&1 &
  P1=$!
  trap 'kill $P1 2>/dev/null || true' EXIT
  wait_ready results/${RUN_TAG}-jdk-$OPT_TAG-server.log
  "$JAVA" -Xms512m -Xmx512m -XX:+UseG1GC -cp jdk/out dubbox.bench.BenchClient 9443 certs/client.pem certs/client.key certs/ca.pem results/${RUN_TAG}-jdk-$OPT_TAG.jsonl "$SEQ_N" "$COLD_N" | tee results/${RUN_TAG}-jdk-$OPT_TAG.stdout
  kill $P1 2>/dev/null || true; wait $P1 2>/dev/null || true
  trap - EXIT
fi

if [ "$PHASES" = "all" ] || [ "$PHASES" = "grpc" ]; then
  echo "[grpc-java] tag=$OPT_TAG runtime=$JAVA_HOME (Netty, mTLS)"
  CP="grpc/target/classes:$(cat grpc/target/cp.txt)"
  "$JAVA" -Xms512m -Xmx512m -XX:+UseG1GC -cp "$CP" dubbox.bench.grpc.GrpcBenchServer 9444 certs/server.pem certs/server.key certs/ca.pem > results/${RUN_TAG}-$OPT_TAG-grpc-server.log 2>&1 &
  P2=$!
  trap 'kill $P2 2>/dev/null || true' EXIT
  wait_ready results/${RUN_TAG}-$OPT_TAG-grpc-server.log
  "$JAVA" -Xms512m -Xmx512m -XX:+UseG1GC -cp "$CP" dubbox.bench.grpc.GrpcBenchClient 9444 certs/client.pem certs/client.key certs/ca.pem results/${RUN_TAG}-$OPT_TAG-grpc-java.jsonl "$SEQ_N" "$COLD_N" | tee results/${RUN_TAG}-$OPT_TAG-grpc-java.stdout
  kill $P2 2>/dev/null || true; wait $P2 2>/dev/null || true
  trap - EXIT
fi

echo "[done] results in $(pwd)/results"
ls -la results/*.jsonl
