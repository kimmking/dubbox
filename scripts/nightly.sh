#!/usr/bin/env bash
# C2：nightly 自动化入口（CI 全量 1000 例 fuzz + 30 s 长稳 + 影子流量流水线）
#
# 用法：bash scripts/nightly.sh
# 环境变量：
#   SHADOW_ENABLED=1    启用真实影子流量回放（需同时提供 SHADOW_CAPTURE 与 shadow/services.json）
#   SHADOW_CAPTURE=PATH 当日真实抓包 JSONL（业务侧 tap 产出）
#   SHADOW_CONFIG=PATH  默认 shadow/services.json
#   SOAK_DURATION/SOAK_CONCURRENCY  默认 30 / 8
# 产出：nightly-results/nightly-YYYYMMDD.md 与同目录日志文件
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

export JAVA_HOME="${JAVA_HOME:-$HOME/.jenv/versions/25.0.3}"
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH"
# 本机 glances 自带 python3.15 的 jsonschema；追加到 PYTHONPATH（注意环境可能已预设 PYTHONPATH）
for d in /opt/homebrew/Cellar/glances/*/libexec/lib/python*/site-packages; do
  if [ -d "$d" ]; then
    case ":${PYTHONPATH:-}:" in *":$d:"*) ;; *) export PYTHONPATH="${PYTHONPATH:+$PYTHONPATH:}$d" ;; esac
    break
  fi
done

STAMP="$(date +%Y%m%d-%H%M%S)"
OUT="nightly-results/$STAMP"
LOG_DIR="$OUT/logs"
mkdir -p "$LOG_DIR" "$OUT/bin"

# ci.sh 内部直接调用 python3；本机 python3 可能是缺 jsonschema 的 3.13，
# 而 glances 的 site-packages 属于 python3.15。挑一个能 import jsonschema 的解释器，
# 用临时 PATH shim 供 CI 步骤使用，不改动 ci.sh。
PY_OK=""
for cand in "${PYTHON:-python3}" python3 /opt/homebrew/bin/python3.15 /opt/homebrew/bin/python3 /usr/bin/python3; do
  if command -v "$cand" >/dev/null 2>&1 && "$cand" -c "import jsonschema" >/dev/null 2>&1; then
    PY_OK="$(command -v "$cand")"
    break
  fi
done
if [ -n "$PY_OK" ]; then
  ln -sf "$PY_OK" "$OUT/bin/python3"
  export PATH="$OUT/bin:$PATH"
else
  echo "[nightly] 警告：未找到带 jsonschema 的 Python，spec fixture validate.py 将报缺库" >&2
fi
PASS=0; FAIL=0; SKIP=0
declare -a SUMMARY

run_step() {
  local name="$1" log="$LOG_DIR/$2.log"; shift 2
  echo "==> nightly: $name"
  if "$@" >"$log" 2>&1; then
    PASS=$((PASS+1)); SUMMARY+=("PASS  $name"); echo "    PASS"
  else
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  $name  (log: $log)"); echo "    FAIL (log: $log)"
    tail -15 "$log" | sed 's/^/    | /'
  fi
}

skip_step() {
  local name="$1" why="$2"
  SKIP=$((SKIP+1)); SUMMARY+=("SKIP  $name  ($why)"); echo "==> nightly: $name"; echo "    SKIP ($why)"
}

# 1) CI 全量门禁（nightly 提高 fuzz 样本至 1000）
run_step "ci-nightly (fuzz=1000)" ci-nightly env \
  DUBBOX_FUZZ_COUNT="${DUBBOX_FUZZ_COUNT:-1000}" \
  WIRE_FUZZ_N="${WIRE_FUZZ_N:-1000}" \
  bash scripts/ci.sh

# 2) 30 s 内核长稳（B8）
run_step "kernel soak ${SOAK_DURATION:-30}s/${SOAK_CONCURRENCY:-8}" \
  bash scripts/soak.sh "${SOAK_DURATION:-30}" "${SOAK_CONCURRENCY:-8}" "$OUT/soak.jsonl" 256

# 3) 影子流量流水线自测（永远执行，合成样本，非 GA 证据）
run_step "shadow dry-run (synthetic pipeline self-test)" \
  bash scripts/shadow.sh dry-run "$OUT/shadow-dry-run"

# 4) 真实影子流量（仅显式开启且配置/抓包就绪时执行）
if [ "${SHADOW_ENABLED:-0}" = "1" ]; then
  CFG="${SHADOW_CONFIG:-shadow/services.json}"
  CAP="${SHADOW_CAPTURE:-}"
  if [ -z "$CAP" ] || [ ! -f "$CAP" ]; then
    skip_step "shadow real replay" "SHADOW_ENABLED=1 but SHADOW_CAPTURE missing"
  elif ! python3 shadow/shadow.py validate-config --config "$CFG" >"$LOG_DIR/shadow-config.log" 2>&1; then
    FAIL=$((FAIL+1)); SUMMARY+=("FAIL  shadow real config guard  (log: $LOG_DIR/shadow-config.log)")
    echo "==> nightly: shadow real config guard"; echo "    FAIL"
    cat "$LOG_DIR/shadow-config.log" | sed 's/^/    | /'
  else
    run_step "shadow real replay" bash scripts/shadow.sh real "$CAP" "$OUT/shadow-real"
  fi
else
  skip_step "shadow real replay" "SHADOW_ENABLED != 1 (awaiting 3 real services x 14d)"
fi

{
  echo "# Nightly 结果 · $STAMP"
  echo ""
  echo "- 总判定：**$([ "$FAIL" -eq 0 ] && echo PASS || echo FAIL)**（PASS=${PASS} FAIL=${FAIL} SKIP=${SKIP}）"
  echo "- 输出目录：\`$OUT\`"
  echo "- 真实影子流量：$( [ "${SHADOW_ENABLED:-0}" = "1" ] && echo '已启用' || echo '未启用（3 个内部服务 × 14 天仍需业务侧接入）' )"
  echo ""
  echo "| 状态 | 步骤 |"
  echo "|---|---|"
  for s in "${SUMMARY[@]}"; do echo "| ${s%%  *} | ${s#*  } |"; done
  echo ""
  echo "> 复现：\`bash scripts/nightly.sh\`；cron 示例：\`0 2 * * * cd $ROOT && bash scripts/nightly.sh >> nightly-results/cron.log 2>&1\`"
} > "$OUT/nightly.md"

echo
echo "================ NIGHTLY 汇总 ($OUT/nightly.md) ================"
for s in "${SUMMARY[@]}"; do echo "  $s"; done
echo "  PASS=$PASS FAIL=$FAIL SKIP=$SKIP"
[ "$FAIL" -eq 0 ]
