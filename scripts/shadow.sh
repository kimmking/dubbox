#!/usr/bin/env bash
# C 类影子流量统一入口：
#   bash scripts/shadow.sh dry-run [out_dir]
#   bash scripts/shadow.sh real <capture.jsonl> <out_dir>
#   bash scripts/shadow.sh validate-config [config.json]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
MODE="${1:-dry-run}"
PY="${PYTHON:-python3}"

case "$MODE" in
  dry-run)
    OUT="${2:-shadow-results/dry-run}"
    "$PY" shadow/shadow.py dry-run \
      --config "${SHADOW_CONFIG:-shadow/services.example.json}" --out "$OUT"
    ;;
  real)
    CAPTURE="${2:?usage: scripts/shadow.sh real <capture.jsonl> <out_dir>}"
    OUT="${3:?usage: scripts/shadow.sh real <capture.jsonl> <out_dir>}"
    CFG="${SHADOW_CONFIG:-shadow/services.json}"
    "$PY" shadow/shadow.py validate-config --config "$CFG"
    "$PY" shadow/shadow.py record --config "$CFG" --input "$CAPTURE" --out "$OUT"
    "$PY" shadow/shadow.py replay --config "$CFG" --recordings "$OUT/recordings.jsonl" --out "$OUT"
    "$PY" shadow/shadow.py report --config "$CFG" --replays "$OUT/replays.jsonl" --out "$OUT"
    ;;
  validate-config)
    "$PY" shadow/shadow.py validate-config --config "${2:-shadow/services.json}"
    ;;
  *)
    echo "usage: scripts/shadow.sh {dry-run|real|validate-config} ..." >&2
    exit 2
    ;;
esac
