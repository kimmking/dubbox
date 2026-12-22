#!/usr/bin/env bash
# E1 一键复现：编译 → 启动 grpc-go(:50051) 与 connect-go(:50052) → 跑 probe → 保存结果。
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p results bin
export PATH="$HOME/go/bin:$PATH"

echo "[1/4] build server & probe"
go build -o bin/server ./cmd/server
go build -o bin/probe ./cmd/probe

echo "[2/4] start server"
./bin/server > results/server.log 2>&1 &
SRV=$!
trap 'kill $SRV 2>/dev/null || true' EXIT
for i in $(seq 1 50); do
  if grep -q '^READY' results/server.log 2>/dev/null; then break; fi
  sleep 0.1
done
grep '^READY' results/server.log || { echo "server did not start"; cat results/server.log; exit 1; }

echo "[3/4] run probe (4 client modes)"
set +e
./bin/probe -grpc 127.0.0.1:50051 -connect 127.0.0.1:50052 -out results | tee results/probe-stdout.txt
RC=${PIPESTATUS[0]}
set -e
sleep 0.2
kill $SRV 2>/dev/null || true
wait $SRV 2>/dev/null || true

echo "[4/4] probe exit=$RC; outputs:"
ls -la results/
exit $RC
