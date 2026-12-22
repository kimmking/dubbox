#!/usr/bin/env bash
# E5 一键复现：
#   controlplane 下发 v1 → v2 → 回退 v1；客户端应用 v2、拒绝回退；随后 SIGKILL 控制面，
#   观察 3 秒窗口内调用继续且策略保持 LKG；最后离线重启客户端验证磁盘 LKG。
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p results bin
export PATH="$HOME/go/bin:$PATH"

go build -o bin/controlplane ./cmd/controlplane
go build -o bin/policyclient ./cmd/policyclient

rm -f results/controlplane.log results/client.log results/result.json results/static-restart.json results/static-restart.log results/policy-lkg.bin

./bin/controlplane -addr 127.0.0.1:50061 -step 800ms > results/controlplane.log 2>&1 &
CP=$!
cleanup() { kill -9 "$CP" 2>/dev/null || true; }
trap cleanup EXIT
for _ in $(seq 1 60); do grep -q '^READY' results/controlplane.log 2>/dev/null && break; sleep 0.05; done
grep -q '^READY' results/controlplane.log || { echo "control plane failed to start"; cat results/controlplane.log; exit 1; }

./bin/policyclient -addr 127.0.0.1:50061 -lkg results/policy-lkg.bin -out results/result.json -window 3s > results/client.log 2>&1 &
CL=$!
for _ in $(seq 1 200); do
  if grep -q 'READY_FOR_KILL' results/client.log 2>/dev/null; then break; fi
  if ! kill -0 "$CL" 2>/dev/null; then break; fi
  sleep 0.05
done
if ! grep -q 'READY_FOR_KILL' results/client.log 2>/dev/null; then
  echo "[run.sh] client never reached READY_FOR_KILL"; cat results/client.log
  kill -9 "$CL" 2>/dev/null || true; exit 1
fi

echo "[run.sh] SIGKILL control plane pid=$CP"
kill -9 "$CP" 2>/dev/null || true
wait "$CP" 2>/dev/null || true

set +e
wait "$CL"; CL_RC=$?
./bin/policyclient -mode probe-static -lkg results/policy-lkg.bin -static-out results/static-restart.json > results/static-restart.log 2>&1
SRC=$?
set -e
echo "[run.sh] client exit=$CL_RC static-restart exit=$SRC"

python3 - <<'PY'
import json,sys
r=json.load(open('results/result.json'))
s=json.load(open('results/static-restart.json'))
print("=== E5 summary ===")
print("pre :", json.dumps(r['pre'], ensure_ascii=False))
print("post:", json.dumps(r['post'], ensure_ascii=False))
print("checks:", json.dumps(r['checks'], ensure_ascii=False))
print("run pass:", r['pass'], "| static-restart pass:", s['pass'])
sys.exit(0 if (r['pass'] and s['pass']) else 1)
PY
