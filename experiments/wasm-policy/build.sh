#!/usr/bin/env bash
# 重新编译 Rust 策略模块（需要 wasm32-unknown-unknown target；本机用 rustup 装在 /tmp/rustup，可按需改 PATH）。
# 产物复制到 dubbox-wasm-interceptor/src/test/resources/wasm/ 供单测加载（已提交，不要求测试机装 Rust）。
set -euo pipefail
cd "$(dirname "$0")"
RUSTC=${RUSTC:-rustc}
for f in policy_body policy_host; do
  "$RUSTC" --target wasm32-unknown-unknown --crate-type cdylib -C opt-level=s -C panic=abort -o "$f.wasm" "$f.rs"
  cp "$f.wasm" ../../dubbox-wasm-interceptor/src/test/resources/wasm/"$f.wasm"
done
ls -la *.wasm
