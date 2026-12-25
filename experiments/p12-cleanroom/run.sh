#!/usr/bin/env bash
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../.." && pwd)"
PORT="${PORT:-19588}"
BRIDGE="${BRIDGE:-19589}"
node "$DIR/server.mjs" --port "$PORT" --bridge-port "$BRIDGE" &
PID=$!
cleanup() {
  kill "$PID" 2>/dev/null || true
  wait "$PID" 2>/dev/null || true
}
trap cleanup EXIT
for _ in $(seq 1 50); do
  if node -e "const n=require('net');const s=n.connect($PORT,'127.0.0.1');s.on('connect',()=>{s.end();process.exit(0)});s.on('error',()=>process.exit(1))" 2>/dev/null; then
    break
  fi
  sleep 0.1
done
python3 "$ROOT/spec/conformance/runner.py" --port "$PORT" --bridge-port "$BRIDGE" --json "$DIR/results.json"
