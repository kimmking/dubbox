#!/usr/bin/env bash
# 在 bench-host（32 核 Linux）上跑 E2 变体矩阵（后台执行 + 轮询完成标志），结果同步回 results/bench-host/。
# 变体：3 轮 × {jdk17-base, jdk17-opt, jdk21-opt-vt, jdk21-nio, grpc17, grpc21}，见 matrix.sh。
set -euo pipefail
cd "$(dirname "$0")"
REMOTE=bench-host
RDIR='~/dubbox-exp/e2-perf'

ssh "$REMOTE" 'mkdir -p ~/dubbox-exp/e2-perf'
rsync -az --delete \
  --exclude results --exclude jdk/out --exclude grpc/target --exclude certs \
  ./ "$REMOTE:$RDIR/"

# 远端后台执行矩阵，写 MATRIX_DONE / MATRIX_FAIL 标志
ssh "$REMOTE" "cd $RDIR && rm -f results/MATRIX_DONE results/MATRIX_FAIL && chmod +x matrix.sh && nohup ./matrix.sh > matrix.log 2>&1 < /dev/null &"
echo "[matrix] launched in background on $REMOTE, polling..."

for i in $(seq 1 60); do
  sleep 15
  if ssh "$REMOTE" "test -f $RDIR/results/MATRIX_DONE" 2>/dev/null; then
    echo "[matrix] DONE"; break
  fi
  if ssh "$REMOTE" "test -f $RDIR/results/MATRIX_FAIL" 2>/dev/null; then
    echo "[matrix] FAILED, tail of matrix.log:"; ssh "$REMOTE" "tail -30 $RDIR/matrix.log"; exit 1
  fi
  echo "[poll $i] still running..."
done

ssh "$REMOTE" "test -f $RDIR/results/MATRIX_DONE" || { echo "[matrix] timeout"; ssh "$REMOTE" "tail -20 $RDIR/matrix.log"; exit 1; }

mkdir -p results/bench-host
rsync -az "$REMOTE:$RDIR/results/" results/bench-host/
echo "synced results/bench-host:"
ls -la results/bench-host/round*.jsonl
