#!/usr/bin/env bash
# 主题 19 残余 ③：官方 MCP TS SDK / A2A JS SDK 客户端 ↔ dubbox-agent（McpHttpServer / A2aServer）互操作。
#
# 链路：官方 SDK 客户端（npm）→ dubbox-agent HTTP 端点（JDK HttpServer）→ Dubbox/1 信封调用（mTLS）
#       → 真实 H2Server（OrderDemoServer，仅测试/演示用）。
#
# 前置：本机 Node >= 20、Java 17+（用 JAVA_HOME 指定）、dubbox 已 `mvn -B -DskipTests package` 或已 test-compile。
# 用法：bash experiments/official-agent-interop/run.sh [outDir]
# 输出：<outDir>/mcp-official-sdk.json、<outDir>/a2a-official-sdk.json、<outDir>/summary.json
set -uo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=${1:-"$HERE/results"}
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)

JAVA_HOME=${JAVA_HOME:-"$HOME/.jenv/versions/25.0.3"}
JAVA="$JAVA_HOME/bin/java"
M2=${M2_REPO:-"$HOME/.m2/repository"}
PROTOBUF_JAR="$M2/com/google/protobuf/protobuf-java/4.33.4/protobuf-java-4.33.4.jar"
CP="$ROOT/dubbox-agent/target/classes:$ROOT/dubbox-agent/target/test-classes:$ROOT/dubbox-core/target/classes:$ROOT/dubbox-codec-proto/target/classes:$ROOT/dubbox-transport-http/target/classes:$PROTOBUF_JAR"
CERTS="$ROOT/dubbox-transport-http/certs"
DESC="$ROOT/dubbox-agent/target/test-classes/shop-orders.pb"

if [ ! -x "$JAVA" ]; then echo "missing java at $JAVA (set JAVA_HOME)" >&2; exit 2; fi
if [ ! -f "$DESC" ]; then
  echo "missing $DESC — run: JAVA_HOME=$JAVA_HOME mvn -B -pl dubbox-agent -am test-compile" >&2; exit 2; fi
if [ ! -d "$HERE/node_modules/@modelcontextprotocol/sdk" ] || [ ! -d "$HERE/node_modules/@a2a-js/sdk" ]; then
  (cd "$HERE" && npm install --no-audit --no-fund); fi

free_port() { "$JAVA" -version >/dev/null 2>&1; python3 - <<'PY'
import socket
s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1]); s.close()
PY
}

wait_port() {
  local port=$1 tries=100
  while [ $tries -gt 0 ]; do
    if python3 - "$port" <<'PY' 2>/dev/null
import socket,sys
s=socket.socket(); s.settimeout(0.2)
try:
    s.connect(("127.0.0.1", int(sys.argv[1]))); sys.exit(0)
except Exception:
    sys.exit(1)
PY
    then return 0; fi
    sleep 0.1; tries=$((tries-1))
  done
  return 1
}

KPORT=$(free_port); MPORT=$(free_port); APORT=$(free_port)
PIDS=()
cleanup() { for p in "${PIDS[@]:-}"; do kill "$p" 2>/dev/null || true; done; }
trap cleanup EXIT
echo "ports: kernel=$KPORT mcp=$MPORT a2a=$APORT"

"$JAVA" -cp "$CP" dev.dubbox.agent.OrderDemoServer "$KPORT" \
  "$CERTS/server.pem" "$CERTS/server.key" "$CERTS/ca.pem" "$DESC" > "$OUT/order-demo-server.log" 2>&1 &
PIDS+=($!)
wait_port "$KPORT" || { echo "kernel server did not start" >&2; cat "$OUT/order-demo-server.log" >&2; exit 1; }

"$JAVA" -cp "$CP" dev.dubbox.agent.McpHttpServer \
  --addr "https://127.0.0.1:$KPORT" --ca "$CERTS/ca.pem" --cert "$CERTS/client.pem" --key "$CERTS/client.key" \
  --descriptor "$DESC" --service shop.v1.OrderService \
  --listen "127.0.0.1:$MPORT" --path /mcp > "$OUT/mcp-http-server.log" 2>&1 &
PIDS+=($!)
wait_port "$MPORT" || { echo "mcp-http server did not start" >&2; cat "$OUT/mcp-http-server.log" >&2; exit 1; }

"$JAVA" -cp "$CP" dev.dubbox.agent.A2aServer \
  --addr "https://127.0.0.1:$KPORT" --ca "$CERTS/ca.pem" --cert "$CERTS/client.pem" --key "$CERTS/client.key" \
  --descriptor "$DESC" --service shop.v1.OrderService \
  --listen "127.0.0.1:$APORT" --path /a2a --card-url "http://127.0.0.1:$APORT/a2a" > "$OUT/a2a-server.log" 2>&1 &
PIDS+=($!)
wait_port "$APORT" || { echo "a2a server did not start" >&2; cat "$OUT/a2a-server.log" >&2; exit 1; }

MCP_OK=0; A2A_OK=0
MCP_URL="http://127.0.0.1:$MPORT/mcp" node "$HERE/mcp-probe.mjs" > "$OUT/mcp-official-sdk.json" 2> "$OUT/mcp-probe.err" && MCP_OK=1
A2A_BASE="http://127.0.0.1:$APORT" node "$HERE/a2a-probe.mjs" > "$OUT/a2a-official-sdk.json" 2> "$OUT/a2a-probe.err" && A2A_OK=1

python3 - "$OUT" "$MCP_OK" "$A2A_OK" <<'PY'
import json, sys, os
out, mcp_ok, a2a_ok = sys.argv[1], sys.argv[2] == "1", sys.argv[3] == "1"
def load(p):
    try:
        return json.load(open(p, encoding="utf-8"))
    except Exception as e:
        return {"error": str(e)}
mcp = load(os.path.join(out, "mcp-official-sdk.json"))
a2a = load(os.path.join(out, "a2a-official-sdk.json"))
def passed(doc):
    ch = doc.get("checks") or {}
    return all(v.get("pass") for v in ch.values()) and not doc.get("errors")
summary = {
    "mcp": {"exit_ok": mcp_ok, "all_checks_pass": passed(mcp), "checks": {k: v.get("pass") for k, v in (mcp.get("checks") or {}).items()}, "errors": mcp.get("errors", [])},
    "a2a": {"exit_ok": a2a_ok, "all_checks_pass": passed(a2a), "checks": {k: v.get("pass") for k, v in (a2a.get("checks") or {}).items()}, "errors": a2a.get("errors", [])},
}
summary["pass"] = all(v["exit_ok"] and v["all_checks_pass"] for v in (summary["mcp"], summary["a2a"]))
json.dump(summary, open(os.path.join(out, "summary.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=2)
print(json.dumps(summary, ensure_ascii=False, indent=2))
sys.exit(0 if summary["pass"] else 1)
PY
