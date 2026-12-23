# dubbox-wasm-interceptor

WASM 拦截器原型（可选 artifact，零第三方依赖）：手写 WASM 二进制解析 + 栈式解释器，
通过内核 `Interceptor#onRequest` 钩子按 WASM 模块的决策放行或拒绝调用。

## 用法

```java
WasmModule module = WasmModule.parse(Files.readAllBytes(Path.of("policy.wasm")));
Interceptor ic = new WasmInterceptor("max-body-10", module); // 导出函数 on_call(i32 method, i32 principal, i32 body_len) -> i32
// 0 = 放行；非 0 = DUBBOX_POLICY_DENIED（policy_id = wasm:<name>，fix_hint 带 decision）
```

- 三个 i32 参数：`fnv1a(method)`、`fnv1a(dubbox-principal)`、请求体长度；哈希为 FNV-1a 32 位（`WasmInterceptor.fnv1a`）。
- 解释失败（非法模块 / 不支持指令 / 缺导出 / arity 不匹配）按 `DUBBOX_INTERNAL`（13/500）**失败关闭**。
- 支持的指令子集：`i32.const, local.get/set/tee, i32.add/sub/mul, i32.and/or/xor, eq/ne/lt_s/gt_s/le_s/ge_s, eqz, drop, return, if/else/end, call, nop`；
  解析 section：type(1) / function(3) / export(7) / code(10)（其他 section 忽略）。

## 测试（7）

`WasmInterceptorTest`：常量放行、常量拒绝（`DUBBOX_POLICY_DENIED` 7/403、`policy_id=wasm:deny-all`）、
body 长度阈值（`local.get 2 > 10 ? 1 : 0`：5 放行 / 11 拒绝）、内部函数调用（`call`）、
不支持控制指令（`loop`）失败关闭为 `DUBBOX_INTERNAL`、非法 magic / 缺导出 / arity 不匹配、FNV-1a 稳定性。

## 边界（原型）

- 不支持：内存/表/全局、i64/f32/f64、`loop`/`block`/`br`、陷阱指令、导入函数、多值结果。
- 决策输入仅三个 i32（方法哈希 / principal 哈希 / body 长度），无字符串/内存读取；无 WASI。
- 解释器每次调用递归执行、无燃料计量（gas）与超时保护——生产需换成熟运行时（如 Chicory/Wasmtime）并加限时。
- 与 H2Server 的接线通过 `Interceptor` 钩子约定（内核当前未在 `H2Server`/`GovernedClient` 主路径默认调用拦截器，接入点由宿主装配）。
