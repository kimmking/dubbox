#!/usr/bin/env bash
# B8 长稳压测入口：KernelSoak <durationSec> <concurrency> <out.jsonl> [bodyBytes]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
DURATION="${1:-30}"
CONCURRENCY="${2:-8}"
OUT="${3:-soak-results/soak-$(date +%Y%m%d-%H%M%S).jsonl}"
BODY="${4:-256}"
export JAVA_HOME="${JAVA_HOME:-$HOME/.jenv/versions/25.0.3}"
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH"
mvn -B -q -pl dubbox-transport-http -am -DskipTests compile
CP="dubbox-transport-http/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes"
"$JAVA_HOME/bin/java" -Xmx512m -cp "$CP" dev.dubbox.transport.KernelSoak \
  "$DURATION" "$CONCURRENCY" "$OUT" "$BODY"
