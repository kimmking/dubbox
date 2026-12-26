#!/usr/bin/env bash
# Dubbox CI 门禁（一条命令跑完全部可执行门禁）：
#   1) spec 夹具自检        python3 spec/conformance/validate.py
#   2) 规范↔实现符合性矩阵 python3 spec/conformance/compliance_check.py（主题 13）
#   3) Java 全量测试        mvn -B test（需 Java 17+）
#   4) schema registry 门禁 verify / lint / check（spec/registry.json ↔ descriptor）
#   5) Go conformance       go test ./...（sdks/go，读共享夹具）
#   6) TS conformance       node --test test/conformance.test.ts（sdks/typescript，读共享夹具）
#   7) wire 差分 fuzz        python3 spec/conformance/wire_fuzz.py run（四语言 java/go/ts/rust；WIRE_FUZZ_N 默认 50，nightly 1000）
#   8) 多方信封差分 fuzz     scripts/fuzz.sh（DUBBOX_FUZZ_COUNT 默认 50，nightly 1000；含 Rust runner）
#   9) Rust SDK              cd sdks/rust && cargo test（conformance 18 + 单元 8；缺 cargo 记 SKIP）
#  10) Rust 服务端           scripts/rust_server_check.sh（dubbox-server × runner.py 28 用例）
#  11) WASM 恶意模块 fuzz    mvn -pl dubbox-wasm-interceptor -Dtest=WasmFuzzTest（固定种子，DUBBOX_WASM_FUZZ 默认 300，nightly 20000）
#
# 用法：scripts/ci.sh [--allow-skip]
#   --allow-skip  工具缺失或版本不满足时记 SKIP 而不是 FAIL（本机缺 Go 1.25+/Node 时用）
# 环境变量：JAVA_HOME / MVN / GO_BIN / NODE_BIN / DUBBOX_FUZZ_COUNT 可覆盖；失败时退出码 1。
set -uo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

ALLOW_SKIP=0
for a in "$@"; do
  case "$a" in
    --allow-skip) ALLOW_SKIP=1 ;;
    *) echo "usage: scripts/ci.sh [--allow-skip]" >&2; exit 2 ;;
  esac
done

MVN=${MVN:-mvn}
GO_BIN=${GO_BIN:-go}
NODE_BIN=${NODE_BIN:-node}
LOG_DIR=$(mktemp -d "${TMPDIR:-/tmp}/dubbox-ci.XXXXXX")
PASS=0; FAIL=0; SKIP=0
declare -a SUMMARY

# 选择 Java 17+：优先 JAVA_HOME，其次 ~/.jenv/versions/21，其次 PATH 里的 java
pick_java() {
  local cand=""
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then cand="$JAVA_HOME"; fi
  if [ -z "$cand" ] && [ -x "$HOME/.jenv/versions/21/bin/java" ]; then cand="$HOME/.jenv/versions/21"; fi
  if [ -z "$cand" ] && [ -x "/usr/lib/jvm/java-21-openjdk-amd64/bin/java" ]; then cand="/usr/lib/jvm/java-21-openjdk-amd64"; fi
  if [ -z "$cand" ] && [ -x "/usr/lib/jvm/java-17-openjdk-amd64/bin/java" ]; then cand="/usr/lib/jvm/java-17-openjdk-amd64"; fi
  if [ -z "$cand" ]; then
    local j; j=$(command -v java || true)
    [ -n "$j" ] && cand=$(cd "$(dirname "$j")/.." && pwd)
  fi
  if [ -z "$cand" ]; then return 1; fi
  local v; v=$("$cand/bin/java" -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+).*/\1/')
  if [ "${v:-0}" -lt 17 ]; then
    if [ -x "$HOME/.jenv/versions/21/bin/java" ]; then cand="$HOME/.jenv/versions/21";
    elif [ -x "/usr/lib/jvm/java-21-openjdk-amd64/bin/java" ]; then cand="/usr/lib/jvm/java-21-openjdk-amd64";
    else return 1; fi
  fi
  echo "$cand"
}

step() {
  local name="$1"; shift
  local log="$LOG_DIR/$(echo "$name" | tr ' /' '__').log"
  echo "==> $name"
  if "$@" >"$log" 2>&1; then
    PASS=$((PASS+1)); SUMMARY+=("PASS  $name"); echo "    PASS"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  $name  (log: $log)"); echo "    FAIL (log: $log)"
    tail -20 "$log" | sed 's/^/    | /'
  fi
}

skip() {
  local name="$1" why="$2"
  SKIP=$((SKIP+1)); SUMMARY+=("SKIP  $name  ($why)"); echo "==> $name"; echo "    SKIP ($why)"
}

if JAVA_HOME_OK=$(pick_java); then
  export JAVA_HOME="$JAVA_HOME_OK"
  export PATH="$JAVA_HOME/bin:$PATH"
  echo "[ci] JAVA_HOME=$JAVA_HOME ($("$JAVA_HOME/bin/java" -version 2>&1 | head -1))"
else
  echo "[ci] 找不到 Java 17+（设置 JAVA_HOME）" >&2
  exit 2
fi
if ! command -v "$MVN" >/dev/null 2>&1; then echo "[ci] 找不到 mvn（设置 MVN）" >&2; exit 2; fi
if [ ! -f dubbox-transport-http/certs/server.pem ]; then
  ./dubbox-transport-http/gen_certs.sh >/dev/null
fi

# 1) spec 夹具自检
if command -v python3 >/dev/null 2>&1; then
  step "spec fixture validate.py" python3 spec/conformance/validate.py
  step "spec compliance matrix (compliance_check.py)" python3 spec/conformance/compliance_check.py
else
  if [ "$ALLOW_SKIP" = 1 ]; then skip "spec fixture validate.py" "python3 不可用"; else FAIL=$((FAIL+1)); SUMMARY+=("FAIL  spec fixture validate.py  (python3 不可用)"); fi
fi

# 2) Java 全量测试
step "java mvn test" "$MVN" -B test

# 3) schema registry 门禁
CP_REG="dubbox-schema-registry/target/classes:dubbox-agent/target/classes:dubbox-codec-proto/target/classes"
reg_gate() {
  "$MVN" -B -q -pl dubbox-schema-registry -am package -DskipTests || return 1
  local J="$JAVA_HOME/bin/java"
  "$J" -cp "$CP_REG" dev.dubbox.registry.RegistryCli verify spec/registry.json dubbox-agent/src/test/resources/shop-orders.pb || return 1
  "$J" -cp "$CP_REG" dev.dubbox.registry.RegistryCli verify spec/registry.json dubbox-agent/src/test/resources/inventory.pb || return 1
  "$J" -cp "$CP_REG" dev.dubbox.registry.RegistryCli verify spec/registry.json spec/conformance/echo.pb || return 1
  "$J" -cp "$CP_REG" dev.dubbox.registry.RegistryCli lint dubbox-agent/src/test/resources/shop-orders.pb || return 1
  "$J" -cp "$CP_REG" dev.dubbox.registry.RegistryCli lint dubbox-agent/src/test/resources/inventory.pb || return 1
  "$J" -cp "$CP_REG" dev.dubbox.registry.RegistryCli lint spec/conformance/echo.pb || return 1
  "$J" -cp "$CP_REG" dev.dubbox.registry.RegistryCli check dubbox-agent/src/test/resources/shop-orders.pb dubbox-agent/src/test/resources/shop-orders.pb || return 1
}
step "schema registry gate (verify/lint/check)" reg_gate

# 4) Go conformance（go.mod 要求 go >= 1.25）
go_ok() {
  command -v "$GO_BIN" >/dev/null 2>&1 || return 1
  local cur req
  cur=$("$GO_BIN" env GOVERSION 2>/dev/null | sed -E 's/^go([0-9]+)\.([0-9]+).*/\1 \2/')
  req=$(grep -E '^go [0-9]+\.[0-9]+' sdks/go/go.mod | awk '{print $2}' | sed -E 's/([0-9]+)\.([0-9]+)/\1 \2/')
  [ -n "$cur" ] || return 1
  awk -v c1="${cur%% *}" -v c2="${cur##* }" -v r1="${req%% *}" -v r2="${req##* }" \
    'BEGIN { exit !((c1 > r1) || (c1 == r1 && c2 >= r2)) }'
}
if go_ok; then
  step "go conformance (sdks/go)" bash -c 'cd sdks/go && "$0" test -count=1 ./...' "$GO_BIN"
else
  if [ "$ALLOW_SKIP" = 1 ]; then
    skip "go conformance (sdks/go)" "go 缺失或版本低于 go.mod 要求"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  go conformance (sdks/go)  (go 缺失或版本低于 go.mod 要求)")
  fi
fi

# 5) TS conformance（需要 node >= 22.6 以直接运行 .ts）
ts_ok() {
  command -v "$NODE_BIN" >/dev/null 2>&1 || return 1
  local v; v=$("$NODE_BIN" -v 2>/dev/null | sed -E 's/^v([0-9]+)\.([0-9]+).*/\1 \2/')
  awk -v c1="${v%% *}" -v c2="${v##* }" 'BEGIN { exit !((c1 > 22) || (c1 == 22 && c2 >= 6)) }'
}
if ts_ok; then
  step "ts conformance (sdks/typescript)" bash -c 'cd sdks/typescript && "$0" --test test/conformance.test.ts' "$NODE_BIN"
else
  if [ "$ALLOW_SKIP" = 1 ]; then
    skip "ts conformance (sdks/typescript)" "node 缺失或版本 < 22.6"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  ts conformance (sdks/typescript)  (node 缺失或版本 < 22.6)")
  fi
fi

# 6) 三语言 wire 差分 fuzz（主题 9）
if command -v python3 >/dev/null 2>&1; then
  step "wire fuzz differential (java/go/ts/rust)" env GO_BIN="$GO_BIN" NODE_BIN="$NODE_BIN" \
    python3 spec/conformance/wire_fuzz.py run --seed "${WIRE_FUZZ_SEED:-20261224}" \
    --n "${WIRE_FUZZ_N:-50}" --allow-missing
else
  if [ "$ALLOW_SKIP" = 1 ]; then
    skip "wire fuzz differential (java/go/ts/rust)" "python3 不可用"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  wire fuzz differential (java/go/ts/rust)  (python3 不可用)")
  fi
fi

# 7) 多方信封差分 fuzz（PR 50 例；nightly 通过 DUBBOX_FUZZ_COUNT=1000 扩展）
if go_ok && ts_ok && command -v python3 >/dev/null 2>&1; then
  step "differential fuzz (java/go/ts/rust)" bash -c 'cd "$1" && GO_BIN="$2" NODE_BIN="$3" scripts/fuzz.sh' _ "$ROOT" "$GO_BIN" "$NODE_BIN"
else
  if [ "$ALLOW_SKIP" = 1 ]; then
    skip "differential fuzz (java/go/ts/rust)" "go/node/python3 不可用或版本不满足"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  differential fuzz (java/go/ts/rust)  (工具链缺失)")
  fi
fi

# 8) Rust SDK（第四语言实现：conformance + 单元；cargo 缺失时 SKIP）
CARGO_BIN=${CARGO_BIN:-cargo}
if command -v "$CARGO_BIN" >/dev/null 2>&1; then
  step "rust sdk (sdks/rust)" bash -c 'cd "$1/sdks/rust" && JAVA_HOME="$2" "$3" test --quiet' _ "$ROOT" "$JAVA_HOME" "$CARGO_BIN"
else
  if [ "$ALLOW_SKIP" = 1 ]; then
    skip "rust sdk (sdks/rust)" "cargo 不可用"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  rust sdk (sdks/rust)  (cargo 不可用)")
  fi
fi

# 9) Rust 服务端（第四语言的服务端实现，对中立 runner.py 28 用例；cargo 缺失时 SKIP）
if command -v "$CARGO_BIN" >/dev/null 2>&1; then
  step "rust server conformance (runner.py)" bash "$ROOT/scripts/rust_server_check.sh"
else
  if [ "$ALLOW_SKIP" = 1 ]; then
    skip "rust server conformance (runner.py)" "cargo 不可用"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  rust server conformance (runner.py)  (cargo 不可用)")
  fi
fi

# 10) WASM 恶意/畸形模块 fuzz（固定种子；DUBBOX_WASM_FUZZ 默认 300，nightly 放大）
WASM_FUZZ=${DUBBOX_WASM_FUZZ:-300}
if command -v "$MVN" >/dev/null 2>&1; then
  step "wasm malformed-module fuzz" bash -c 'cd "$1" && JAVA_HOME="$2" "$3" -B -q -pl dubbox-wasm-interceptor -am test -Dtest=WasmFuzzTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine="-Ddubbox.wasm.fuzz=$4"' \
    _ "$ROOT" "$JAVA_HOME" "$MVN" "$WASM_FUZZ"
else
  if [ "$ALLOW_SKIP" = 1 ]; then
    skip "wasm malformed-module fuzz" "mvn 不可用"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  wasm malformed-module fuzz  (mvn 不可用)")
  fi
fi

echo
echo "================ CI 汇总 ================"
for s in "${SUMMARY[@]}"; do echo "  $s"; done
echo "  PASS=$PASS FAIL=$FAIL SKIP=$SKIP"
[ "$FAIL" -eq 0 ] && { echo "  CI PASS"; exit 0; } || { echo "  CI FAIL"; exit 1; }
