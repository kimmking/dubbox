#!/usr/bin/env bash
# ROADMAP 主题 4：同 TLS 公平对照 + RTT 扫描（本机可跑；147 上同一脚本换 JAVA 路径即可）。
#
# 做三件事：
#   A) RTT≈0 的同 TLS 公平对照：Dubbox mTLS / Dubbo 3.3 Triple TLS / Dubbo 3.3 Triple 明文，
#      payload 64 B 与 256 KiB，各 3 轮，sequential(3000) + concurrent8(8×300)。
#   B) 用 experiments/rtt-proxy/DelayProxy 注入 RTT 0.1 / 1 / 10 ms（单程=RTT/2），
#      payload 64 B（三实现 × 三 RTT，1 轮）+ 256 KiB（RTT 1 / 10 ms，1 轮）。
#
# 前置：本机已有
#   - dubbox-transport-http 编译产物（mvn -B -q -DskipTests compile）
#   - experiments/e6-dubbo-perf 以 Dubbo 3.3.8 编译并生成 classpath 文件 target/e6cp.txt
#       mvn -B -q -DskipTests -Ddubbo.version=3.3.8 compile dependency:build-classpath \
#           -Dmdep.outputFile=target/e6cp.txt
#   - experiments/e6-dubbo-perf/certs（./experiments/e6-dubbo-perf/gen_certs.sh 生成，含本机 LAN IP SAN）
#   - 147 上把 JAVA 指到 /usr/lib/jvm/java-21-openjdk-amd64，并把 e6 的 dubbo.version 换回 3.3.8-SNAPSHOT 亦可复用。
#
# 用法：experiments/rtt-proxy/run-topic4.sh [A|B|all]   （默认 all）
set -uo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"

MODE=${1:-all}
JAVA_DIR=${JAVA_HOME:-$HOME/.jenv/versions/25}
JAVA="$JAVA_DIR/bin/java"
DBX_CP="dubbox-transport-http/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes"
DBX_CERTS="$ROOT/dubbox-transport-http/certs"
E6_DIR="$ROOT/experiments/e6-dubbo-perf"
E6_CERTS="$E6_DIR/certs"

[ -f "$E6_DIR/target/e6cp.txt" ] || { echo "missing $E6_DIR/target/e6cp.txt（见脚本头注释）" >&2; exit 2; }
E6_CP="$E6_DIR/target/classes:$(cat "$E6_DIR/target/e6cp.txt")"
[ -f "$E6_CERTS/server.pem" ] || "$E6_DIR/gen_certs.sh" >/dev/null

OUT_DIR="$ROOT/p4-results"
mkdir -p "$OUT_DIR" "$OUT_DIR/logs"
STAMP=$(date +%H%M%S)
OUT="$OUT_DIR/p4.1-local-tls-rtt-$STAMP.txt"
: > "$OUT"
LOG_DIR="$OUT_DIR/logs/topic4-$STAMP"
mkdir -p "$LOG_DIR"

say() { echo "$@" | tee -a "$OUT"; }

DBX_PORT=9700
DUBBO_PORT=50320
PROXY_PORT=9800
PIDS=()
cleanup() { for p in "${PIDS[@]:-}"; do kill "$p" 2>/dev/null || true; done; PIDS=(); }
trap cleanup EXIT

wait_ready() { # file pattern timeout_s
  local f="$1" pat="$2" t="${3:-30}"
  for _ in $(seq 1 $((t * 10))); do
    grep -q "$pat" "$f" 2>/dev/null && return 0
    sleep 0.1
  done
  echo "TIMEOUT waiting $pat in $f" >&2; tail -5 "$f" >&2 || true; return 1
}

# 每条 stats JSON 行前加标签
tag() { # logfile tag...
  local f="$1"; shift
  grep '^{"scenario"' "$f" | sed "s/^/[$*] /" | tee -a "$OUT"
}

run_dubbox() { # port payload tag... [clientPort via CLIENT_PORT env]
  local port="$1" payload="$2"; shift 2
  local cport="${CLIENT_PORT:-$port}"
  local log="$LOG_DIR/dbx-${port}-${payload}.log"
  "$JAVA" -Xms1g -Xmx1g -XX:+UseG1GC \
    -Dkb.seqN="${SEQ_N:-3000}" -Dkb.concPerThread="${CONC_N:-300}" -Dkb.clientPort="$cport" \
    -cp "$DBX_CP" dev.dubbox.transport.KernelBench "$port" \
    "$DBX_CERTS/server.pem" "$DBX_CERTS/server.key" "$DBX_CERTS/ca.pem" "$payload" >"$log" 2>&1
  tag "$log" "$@"
}

start_dubbo_server() { # port ssl(true|false) -> pid via DUBBO_SRV_PID
  local port="$1" ssl="$2"
  local log="$LOG_DIR/dubbo-srv-${port}-${ssl}.log"
  if [ "$ssl" = "true" ]; then
    "$JAVA" -Xms1g -Xmx1g -XX:+UseG1GC -Dport="$port" -De6.ssl=true -De6.certDir="$E6_CERTS" -cp "$E6_CP" \
      dubbox.bench.v1.DubboTripleBenchServer >"$log" 2>&1 &
  else
    "$JAVA" -Xms1g -Xmx1g -XX:+UseG1GC -Dport="$port" -cp "$E6_CP" \
      dubbox.bench.v1.DubboTripleBenchServer >"$log" 2>&1 &
  fi
  DUBBO_SRV_PID=$!
  PIDS+=("$DUBBO_SRV_PID")
  wait_ready "$log" "READY dubbo-triple" 40 || return 1
}

run_dubbo_client() { # port ssl(true|false) payload tag...
  local port="$1" ssl="$2" payload="$3"; shift 3
  local log="$LOG_DIR/dubbo-cli-${port}-${payload}.log"
  if [ "$ssl" = "true" ]; then
    "$JAVA" -Xms1g -Xmx1g -XX:+UseG1GC -De6.ssl=true -De6.certDir="$E6_CERTS" -cp "$E6_CP" \
      dubbox.bench.v1.DubboTripleBenchClient "$port" "${SEQ_N:-3000}" 8 "${CONC_N:-300}" "$payload" \
      >"$log" 2>&1
  else
    "$JAVA" -Xms1g -Xmx1g -XX:+UseG1GC -cp "$E6_CP" \
      dubbox.bench.v1.DubboTripleBenchClient "$port" "${SEQ_N:-3000}" 8 "${CONC_N:-300}" "$payload" \
      >"$log" 2>&1
  fi
  tag "$log" "$@"
}

start_proxy() { # listenPort targetPort rttMs
  local l="$1" t="$2" rtt="$3"
  local log="$LOG_DIR/proxy-${l}-${rtt}.log"
  "$JAVA" "$ROOT/experiments/rtt-proxy/DelayProxy.java" "$l" 127.0.0.1 "$t" "$rtt" >"$log" 2>&1 &
  PROXY_PID=$!
  PIDS+=("$PROXY_PID")
  wait_ready "$log" "READY delay-proxy" 15 || return 1
}

stop_pid() { kill "$1" 2>/dev/null || true; wait "$1" 2>/dev/null || true; }

say "== Topic 4 local run $(date '+%F %T') | JAVA=$("$JAVA" -version 2>&1 | head -1) | AES=$( "$JAVA" -XX:+PrintFlagsFinal -version 2>&1 | awk '/UseAES /{print $4}')"
say "== configs: OUT=$OUT"

# ---------------- A) 同 TLS 公平对照（RTT≈0，3 轮，n=3000 seq / 2400 conc8） ----------------
if [ "$MODE" = "A" ] || [ "$MODE" = "all" ]; then
  say ""
  say "### A) 同 TLS 公平对照（本机 loopback，RTT≈0，3 轮中位口径）SEQ=10000 CONC=8x300"
  SEQ_N=10000; CONC_N=300
  for r in 1 2 3; do
    for payload in 64 262144; do
      run_dubbox "$DBX_PORT" "$payload" "A" "round=$r" "dbx-mtls" "payload=$payload"
      for ssl in false true; do
        start_dubbo_server "$DUBBO_PORT" "$ssl" || { say "[A] dubbo server start failed ssl=$ssl"; continue; }
        run_dubbo_client "$DUBBO_PORT" "$ssl" "$payload" "A" "round=$r" "dubbo-$([ "$ssl" = true ] && echo tls || echo plain)" "payload=$payload"
        stop_pid "$DUBBO_SRV_PID"
      done
    done
  done
fi

# ---------------- B) RTT 扫描（DelayProxy，1 轮） ----------------
if [ "$MODE" = "B" ] || [ "$MODE" = "all" ]; then
  say ""
  say "### B) RTT 扫描（DelayProxy：configured RTT=0.1/1/10 ms；SEQ=1000 CONC=8x50；1 轮）"
  SEQ_N=1000; CONC_N=50
  for rtt in 0.1 1 10; do
    # 64 B，三实现
    start_proxy "$PROXY_PORT" "$DBX_PORT" "$rtt" || continue
    CLIENT_PORT=$PROXY_PORT run_dubbox "$DBX_PORT" 64 "B" "rtt=$rtt" "dbx-mtls" "payload=64"
    stop_pid "$PROXY_PID"
    for ssl in false true; do
      start_dubbo_server "$DUBBO_PORT" "$ssl" || { say "[B] dubbo server start failed ssl=$ssl"; continue; }
      start_proxy "$PROXY_PORT" "$DUBBO_PORT" "$rtt" || { stop_pid "$DUBBO_SRV_PID"; continue; }
      run_dubbo_client "$PROXY_PORT" "$ssl" 64 "B" "rtt=$rtt" "dubbo-$([ "$ssl" = true ] && echo tls || echo plain)" "payload=64"
      stop_pid "$PROXY_PID"; stop_pid "$DUBBO_SRV_PID"
    done
  done
  # 256 KiB，RTT 1 / 10 ms，三实现
  for rtt in 1 10; do
    start_proxy "$PROXY_PORT" "$DBX_PORT" "$rtt" || continue
    CLIENT_PORT=$PROXY_PORT run_dubbox "$DBX_PORT" 262144 "B" "rtt=$rtt" "dbx-mtls" "payload=262144"
    stop_pid "$PROXY_PID"
    for ssl in false true; do
      start_dubbo_server "$DUBBO_PORT" "$ssl" || { say "[B] dubbo server start failed ssl=$ssl"; continue; }
      start_proxy "$PROXY_PORT" "$DUBBO_PORT" "$rtt" || { stop_pid "$DUBBO_SRV_PID"; continue; }
      run_dubbo_client "$PROXY_PORT" "$ssl" 262144 "B" "rtt=$rtt" "dubbo-$([ "$ssl" = true ] && echo tls || echo plain)" "payload=262144"
      stop_pid "$PROXY_PID"; stop_pid "$DUBBO_SRV_PID"
    done
  done
fi

say ""
say "== done: $OUT"