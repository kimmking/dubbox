// ROADMAP 主题 8：真实 Rust 策略模块（no_std，wasm32-unknown-unknown, cdylib）。
// 编译：rustc --target wasm32-unknown-unknown --crate-type cdylib -C opt-level=s -C panic=abort -o policy_body.wasm policy_body.rs
#![no_std]

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    loop {}
}

/// 策略：body_len > 4096 拒绝(1)；负长度拒绝(2)；否则放行(0)。
#[no_mangle]
pub extern "C" fn on_call(_method_hash: i32, _principal_hash: i32, body_len: i32) -> i32 {
    if body_len < 0 {
        return 2;
    }
    if body_len > 4096 {
        return 1;
    }
    0
}
