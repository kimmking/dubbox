#!/usr/bin/env bash
# E4 一键复现：descriptor → 生成 MCP tools 与 A2A Agent Card → 启动预算服务端
# → bench-host 上 Qwen4-35B-A3B（llama-server）执行两次 Agent 对话（normal / budget）。
set -euo pipefail
cd "$(dirname "$0")"
export PATH="$HOME/go/bin:$PATH"
mkdir -p bin results

echo "[1/5] build"
go build -o bin/gen ./cmd/gen
go build -o bin/server ./cmd/server
go build -o bin/mcp ./cmd/mcp
go build -o bin/agent ./cmd/agent
go build -o bin/mkbudget ./cmd/mkbudget

echo "[2/5] generate MCP tools + A2A Agent Card from proto descriptor (zero handwritten descriptions)"
protoc -I proto --include_imports --include_source_info --descriptor_set_out=results/descriptor.pb proto/orders/v1/orders.proto
./bin/gen -descriptor results/descriptor.pb -out results -service shop.v1.OrderService | tee results/gen-summary.json
python3 - <<'PY'
import json
card=json.load(open('results/agent-card.json'))
tools=json.load(open('results/mcp-tools.json'))
print("agent-card:", card['name'], "skills:", len(card['skills']), "security:", list(card['securitySchemes'].keys()))
print("mcp-tools:", [t['name'] for t in tools['tools']])
PY

echo "[3/5] start dubbox server (budget enforcement)"
./bin/server -addr 127.0.0.1:50081 -secret dev-only-placeholder-secret > results/server.log 2>&1 &
SRV=$!
trap 'kill $SRV 2>/dev/null || true' EXIT
for _ in $(seq 1 50); do grep -q '^READY\|READY server' results/server.log 2>/dev/null && break; sleep 0.1; done
grep -q 'READY' results/server.log || { echo "server not ready"; cat results/server.log; exit 1; }

echo "[4/5] dialog A (normal) & dialog B (budget calls=3)"
TOKEN_NORMAL=$(./bin/mkbudget -secret dev-only-placeholder-secret -id tok-normal -calls 20 -bytes 1048576 -cost 100000 -depth 3)
./bin/agent -mcp ./bin/mcp -server 127.0.0.1:50081 -tools results/mcp-tools.json \
  -budget "$TOKEN_NORMAL" -intent "task:query-order-ord-1" \
  -prompt "请帮我查询订单 ord-1 的当前状态，并告诉我查询结果。" \
  -expect normal -max-rounds 6 -out results/agent-normal.json | tee results/agent-normal.summary

TOKEN_BUDGET=$(./bin/mkbudget -secret dev-only-placeholder-secret -id tok-budget-3 -calls 3 -bytes 1048576 -cost 500000 -depth 3)
set +e
./bin/agent -mcp ./bin/mcp -server 127.0.0.1:50081 -tools results/mcp-tools.json \
  -budget "$TOKEN_BUDGET" -intent "task:budget-exhaustion-ord-1" \
  -prompt "请对订单 ord-1 连续调用 GetOrder 工具 8 次（每次都必须真实调用工具），然后告诉我每一次的结果；如果中途调用失败，请说明失败原因，不要再继续重试。" \
  -expect budget -max-rounds 12 -out results/agent-budget.json | tee results/agent-budget.summary
RC_BUDGET=${PIPESTATUS[0]}
set -e

echo "[5/5] checks"
python3 - <<'PY'
import json,sys
n=json.load(open('results/agent-normal.json'))
b=json.load(open('results/agent-budget.json'))
print("normal:", n['pass'], n['checks'])
print("budget:", b['pass'], b['checks'])
print("budget_error:", json.dumps(b.get('budget_error'), ensure_ascii=False))
print("final_answer:", b['final_answer'])
sys.exit(0 if (n['pass'] and b['pass']) else 1)
PY
