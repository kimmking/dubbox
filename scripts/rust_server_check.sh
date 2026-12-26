#!/usr/bin/env bash
# Rust 服务端（sdks/rust/src/bin/server.rs）对中立执行器 runner.py 的 conformance 验证：
#   1) 编译 dubbox-server（cargo，可离线；CARGO_BIN 可覆盖）
#   2) 起明文 h2c 服务端（随机端口，主端口 + bridge 端口）
#   3) runner.py 跑 28 用例，全过退出 0；否则非 0 并打印失败摘要
# 用法：bash scripts/rust_server_check.sh
# 环境变量：CARGO_BIN（默认 cargo）、JAVA_HOME 不需要（明文模式无 TLS）。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
CARGO_BIN="${CARGO_BIN:-cargo}"
command -v "$CARGO_BIN" >/dev/null 2>&1 || { echo "[rust-server] cargo 不可用" >&2; exit 2; }
(cd sdks/rust && "$CARGO_BIN" build --quiet --bin dubbox-server) || { echo "[rust-server] cargo build 失败" >&2; exit 1; }

# 随机空闲端口（同一 host 两端口）
PORTS=$(python3 - "$ROOT" <<'PY'
import socket, sys
s1 = socket.socket(); s1.bind(("127.0.0.1", 0)); p1 = s1.getsockname()[1]
s2 = socket.socket(); s2.bind(("127.0.0.1", 0)); p2 = s2.getsockname()[1]
print(p1, p2)
PY
)
PORT="${PORTS%% *}"; BRIDGE="${PORTS##* }"

BIN="$ROOT/sdks/rust/target/debug/dubbox-server"
OUT="$(mktemp "${TMPDIR:-/tmp}/dubbox-rustsrv.XXXXXX")"
SRV_PID=""
cleanup() {
  if [ -n "$SRV_PID" ]; then kill "$SRV_PID" 2>/dev/null || true; wait "$SRV_PID" 2>/dev/null || true; fi
  rm -f "$OUT"
}
trap cleanup EXIT

"$BIN" --port "$PORT" --bridge-port "$BRIDGE" > "$OUT" 2>&1 &
SRV_PID=$!
# 等监听就绪（READY 行或 TCP 可连）
python3 - "$PORT" <<'PY'
import socket, sys, time
p = int(sys.argv[1]); end = time.time() + 15
while time.time() < end:
    try:
        s = socket.create_connection(("127.0.0.1", p), 0.3); s.close(); sys.exit(0)
    except OSError:
        time.sleep(0.05)
sys.exit("Rust server not listening in 15s")
PY

python3 spec/conformance/runner.py --port "$PORT" --bridge-port "$BRIDGE" --json "$OUT.json" > "$OUT" 2>&1
RC=$?
if [ "$RC" -eq 0 ]; then
  tail -2 "$OUT"
else
  echo "[rust-server] FAIL (rc=$RC)"; grep -E "FAIL|runner:" "$OUT" | head -12
fi
rm -f "$OUT.json"
exit "$RC"
