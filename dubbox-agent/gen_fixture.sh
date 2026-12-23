#!/usr/bin/env bash
# 重新生成 dubbox-agent 的测试夹具 descriptor（需要 protoc，仅测试用）：
#   src/test/proto/**/*.proto → src/test/resources/{shop-orders.pb,inventory.pb}
# 已提交的 .pb 是 protoc 34.1.0 的产物；没有 protoc 也能直接跑 mvn test。
set -euo pipefail
cd "$(dirname "$0")"
PROTOC="${PROTOC:-protoc}"
$PROTOC -I src/test/proto --include_source_info --include_imports \
  --descriptor_set_out=src/test/resources/shop-orders.pb orders/v1/orders.proto
$PROTOC -I src/test/proto --include_source_info --include_imports \
  --descriptor_set_out=src/test/resources/inventory.pb inventory/v1/inventory.proto
echo "regenerated: src/test/resources/shop-orders.pb src/test/resources/inventory.pb"