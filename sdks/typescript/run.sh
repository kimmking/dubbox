#!/usr/bin/env bash
# TypeScript 侧 Dubbox/1 conformance：先构建 Java 内核，再跑 node --test（测试自行拉起 ConformanceServer）。
set -euo pipefail
cd "$(dirname "$0")/../.."
/opt/homebrew/bin/mvn -q -pl dubbox-transport-http -am package -DskipTests
cd sdks/typescript
exec node --test test/conformance.test.ts
