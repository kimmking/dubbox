#!/usr/bin/env bash
# E2 基准：同机依次跑 jdk-h2 与 grpc-java，场景/消息/统计口径完全一致。
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"
JAVAC_FLAGS=""
# bench-host 上 Java 17 只有 JRE：用 JDK21 javac --release 17 编译，仍用 Java 17 运行
if [ ! -x "$JAVAC" ]; then JAVAC="/usr/lib/jvm/java-21-openjdk-amd64/bin/javac"; JAVAC_FLAGS="--release 17"; fi
SEQ_N="${SEQ_N:-20000}"
COLD_N="${COLD_N:-20}"
RUN_TAG="${RUN_TAG:-single}"
mkdir -p results jdk/out

echo "[build] javac jdk sources (zero third-party deps)"
"$JAVAC" $JAVAC_FLAGS -d jdk/out jdk/src/dubbox/bench/*.java

wait_ready() {
  for _ in $(seq 1 150); do
    grep -q '^READY' "$1" 2>/dev/null && return 0
    sleep 0.1
  done
  echo "server did not become ready: $1"; cat "$1"; return 1
}

echo "[1/2] jdk-h2 (JDK HttpClient + JDK-only HTTP/2 server, mTLS)"
"$JAVA" -Xms512m -Xmx512m -XX:+UseG1GC -cp jdk/out dubbox.bench.JdkH2Server 9443 certs/server.pem certs/server.key certs/ca.pem > results/${RUN_TAG}-jdk-server.log 2>&1 &
P1=$!
trap 'kill $P1 2>/dev/null || true' EXIT
wait_ready results/${RUN_TAG}-jdk-server.log
"$JAVA" -Xms512m -Xmx512m -XX:+UseG1GC -cp jdk/out dubbox.bench.BenchClient 9443 certs/client.pem certs/client.key certs/ca.pem results/${RUN_TAG}-jdk-h2.jsonl "$SEQ_N" "$COLD_N" | tee results/${RUN_TAG}-jdk-h2.stdout
kill $P1 2>/dev/null || true; wait $P1 2>/dev/null || true
trap - EXIT

echo "[2/2] grpc-java (Netty, mTLS)"
CP="grpc/target/classes:$(cat grpc/target/cp.txt)"
"$JAVA" -Xms512m -Xmx512m -XX:+UseG1GC -cp "$CP" dubbox.bench.grpc.GrpcBenchServer 9444 certs/server.pem certs/server.key certs/ca.pem > results/${RUN_TAG}-grpc-server.log 2>&1 &
P2=$!
trap 'kill $P2 2>/dev/null || true' EXIT
wait_ready results/${RUN_TAG}-grpc-server.log
"$JAVA" -Xms512m -Xmx512m -XX:+UseG1GC -cp "$CP" dubbox.bench.grpc.GrpcBenchClient 9444 certs/client.pem certs/client.key certs/ca.pem results/${RUN_TAG}-grpc-java.jsonl "$SEQ_N" "$COLD_N" | tee results/${RUN_TAG}-grpc-java.stdout
kill $P2 2>/dev/null || true; wait $P2 2>/dev/null || true
trap - EXIT

echo "[done] results in $(pwd)/results"
ls -la results/*.jsonl
