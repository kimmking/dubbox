// ROADMAP 主题 8：通过宿主只读 ABI（import 模块 "dubbox"）读取请求上下文的 Rust 策略模块。
// 编译：rustc --target wasm32-unknown-unknown --crate-type cdylib -C opt-level=s -C panic=abort -o policy_host.wasm policy_host.rs
#![no_std]

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    loop {}
}

#[link(wasm_import_module = "dubbox")]
extern "C" {
    fn method_len() -> i32;
    fn principal_len() -> i32;
    fn header_count() -> i32;
}

/// 策略：body_len > 4096 拒绝(1)；无 principal 拒绝(2)；无 method 拒绝(3)；无 header 拒绝(4)；否则放行(0)。
#[no_mangle]
pub extern "C" fn on_call(_method_hash: i32, _principal_hash: i32, body_len: i32) -> i32 {
    if body_len > 4096 {
        return 1;
    }
    if unsafe { principal_len() } == 0 {
        return 2;
    }
    if unsafe { method_len() } == 0 {
        return 3;
    }
    if unsafe { header_count() } == 0 {
        return 4;
    }
    0
}
