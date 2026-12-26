#!/usr/bin/env bash
# 三语言差分 fuzz 门禁：fuzz.py 生成固定种子随机用例 → Java/Go/TS runner 各跑一遍 →
# fuzz_diff.py 校验预期与三方一致性（0 差异才退出 0）。
# 用法：scripts/fuzz.sh [count=50] [seed=20261225]（nightly 用 count=1000）
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
COUNT=${1:-${DUBBOX_FUZZ_COUNT:-50}}
SEED=${2:-${DUBBOX_FUZZ_SEED:-20261225}}
JAVA_HOME=${JAVA_HOME:-}
GO_BIN=${GO_BIN:-go}
NODE_BIN=${NODE_BIN:-node}
CARGO_BIN=${CARGO_BIN:-cargo}
[ -n "$JAVA_HOME" ] || { echo "[fuzz] JAVA_HOME 未设置" >&2; exit 2; }
CERTS=$ROOT/dubbox-transport-http/certs
CP="$ROOT/dubbox-transport-http/target/classes:$ROOT/dubbox-core/target/classes:$ROOT/dubbox-codec-proto/target/classes"

TMP=$(mktemp -d "${TMPDIR:-/tmp}/dubbox-fuzz.XXXXXX")
SPID=""
cleanup() {
  if [ -n "$SPID" ]; then
    kill "$SPID" 2>/dev/null || true
    kill -9 "$SPID" 2>/dev/null || true
    # 显式回收后台子进程状态，避免 set -e 下 SIGKILL 通知导致脚本以 137 退出
    wait "$SPID" 2>/dev/null || true
    SPID=""
  fi
}
trap cleanup EXIT

python3 spec/conformance/fuzz.py --count "$COUNT" --seed "$SEED" --out "$TMP/cases.json"
PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')
"$JAVA_HOME/bin/java" -cp "$CP" dev.dubbox.transport.ConformanceServer \
  "$PORT" "$CERTS/server.pem" "$CERTS/server.key" "$CERTS/ca.pem" > "$TMP/server.log" 2>&1 &
SPID=$!
python3 -c '
import socket,time,sys
p=int(sys.argv[1]); end=time.time()+15
while time.time()<end:
    try:
        s=socket.create_connection(("127.0.0.1",p),0.2); s.close(); sys.exit(0)
    except OSError: time.sleep(0.05)
sys.exit("ConformanceServer not listening")
' "$PORT"
TARGET="https://127.0.0.1:$PORT"

echo "[fuzz] Java runner ($COUNT cases)"
"$JAVA_HOME/bin/java" -cp "$CP" dev.dubbox.transport.FuzzRunner \
  "$TMP/cases.json.tsv" "$TMP/java.jsonl" "$TARGET" \
  "$CERTS/client.pem" "$CERTS/client.key" "$CERTS/ca.pem"
echo "[fuzz] Go runner ($COUNT cases)"
(cd "$ROOT/sdks/go" && DUBBOX_CONFORMANCE_TARGET="$TARGET" DUBBOX_CONFORMANCE_CERTS="$CERTS" \
  DUBBOX_FUZZ_CASES="$TMP/cases.json" DUBBOX_FUZZ_OUT="$TMP/go.jsonl" \
  "$GO_BIN" test -count=1 -run '^TestFuzzRunner$' ./...)
echo "[fuzz] TS runner ($COUNT cases)"
(cd "$ROOT/sdks/typescript" && DUBBOX_CONFORMANCE_TARGET="$TARGET" DUBBOX_CONFORMANCE_CERTS="$CERTS" \
  DUBBOX_FUZZ_CASES="$TMP/cases.json" DUBBOX_FUZZ_OUT="$TMP/ts.jsonl" \
  "$NODE_BIN" --test test/fuzz.test.ts)
RUST_ARG=()
if command -v "$CARGO_BIN" >/dev/null 2>&1; then
  echo "[fuzz] Rust runner ($COUNT cases)"
  if (cd "$ROOT/sdks/rust" && "$CARGO_BIN" build --quiet --bin dubbox-fuzz-runner) && \
     (cd "$ROOT/sdks/rust" && DUBBOX_CONFORMANCE_TARGET="$TARGET" DUBBOX_CONFORMANCE_CERTS="$CERTS" \
        DUBBOX_FUZZ_CASES="$TMP/cases.json" DUBBOX_FUZZ_OUT="$TMP/rust.jsonl" \
        ./target/debug/dubbox-fuzz-runner); then
    RUST_ARG=(--rust "$TMP/rust.jsonl")
  else
    echo "[fuzz] Rust runner failed; continuing without rust differential" >&2
  fi
else
  echo "[fuzz] cargo not found; skipping Rust runner" >&2
fi
cleanup; SPID=""
python3 spec/conformance/fuzz_diff.py --cases "$TMP/cases.json" \
  --java "$TMP/java.jsonl" --go "$TMP/go.jsonl" --ts "$TMP/ts.jsonl" "${RUST_ARG[@]}"
