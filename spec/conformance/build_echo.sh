#!/usr/bin/env bash
# 从 spec/conformance/proto/ 构建一致性契约 descriptor set（echo.pb）并打印 schema-hash。
# 配方（与 shop-orders.pb / inventory.pb 一致，protoc 4.33.4 逐字节复现 939d5ccd…）：
#   protoc --proto_path=spec/conformance/proto --include_source_info \
#          --descriptor_set_out=spec/conformance/echo.pb dubbox/conformance/v1/echo.proto
# schema-hash = echo.pb 整份 FileDescriptorSet 字节的 SHA-256 小写 hex（spec §3）。
# protoc 查找顺序：$PROTOC → PATH → ~/.m2/repository/com/google/protobuf/protoc/*/protoc-*-osx-*.exe。
# 找不到 protoc 时输出 SKIP 并以退出码 3 结束（CI 记 SKIP，不判 FAIL）。
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
OUT="$HERE/echo.pb"
SRC="dubbox/conformance/v1/echo.proto"

PROTOC_BIN=""
for c in "${PROTOC:-}" protoc; do
  if [ -n "$c" ] && command -v "$c" >/dev/null 2>&1; then PROTOC_BIN="$c"; break; fi
done
if [ -z "$PROTOC_BIN" ] && [ -d "$HOME/.m2/repository/com/google/protobuf/protoc" ]; then
  for f in "$HOME"/.m2/repository/com/google/protobuf/protoc/*/protoc-*-osx-*.exe \
           "$HOME"/.m2/repository/com/google/protobuf/protoc/*/protoc-*-linux-*.exe; do
    if [ -f "$f" ]; then
      cp "$f" "$HERE/.protoc.bin" && chmod +x "$HERE/.protoc.bin" && PROTOC_BIN="$HERE/.protoc.bin" && break
    fi
  done
fi
if [ -z "$PROTOC_BIN" ]; then
  echo "SKIP: protoc not found (set PROTOC=...)"; exit 3
fi

mkdir -p "$(dirname "$OUT")"
"$PROTOC_BIN" --proto_path="$HERE/proto" --include_source_info --descriptor_set_out="$OUT" "$SRC"
HASH=$(shasum -a 256 "$OUT" | awk '{print $1}')
rm -f "$HERE/.protoc.bin"
echo "echo.pb bytes=$(wc -c < "$OUT" | tr -d ' ') schema_hash=$HASH"
