# dubbox-wasm-interceptor

WASM 拦截器（可选 artifact，零第三方依赖；ROADMAP 主题 8 生产化）：手写 WASM 二进制解析 + 编译型跳转表 +
栈式解释器，通过内核 `Interceptor#onRequest` 钩子按 WASM 模块的决策放行或拒绝调用。

## 用法

```java
WasmModule module = WasmModule.parseCached(Files.readAllBytes(Path.of("policy.wasm"))); // 按 SHA-256 缓存
Interceptor ic = new WasmInterceptor("max-body-4096", module); // 导出 on_call(i32 methodHash, i32 principalHash, i32 bodyLen) -> i32
// 0 = 放行；非 0 = DUBBOX_POLICY_DENIED（policy_id = wasm:<name>，fix_hint 带 decision）
```

- 三个 i32 参数：`fnv1a(method)`、`fnv1a(dubbox-principal)`、请求体长度；哈希为 FNV-1a 32 位（`WasmInterceptor.fnv1a`）。
- 解释失败（非法模块 / 不支持指令 / 缺导出 / arity 不匹配 / 陷阱 / 燃料耗尽 / 未知导入）按
  `DUBBOX_INTERNAL`（13/500）**失败关闭**。

## 宿主只读 ABI（import 模块名 `dubbox`）

不把请求上下文拷贝进 guest 线性内存；WASM 按需逐字节读取（`WasmInterceptor.RequestHostView` 懒编码 UTF-8）：

| 导入函数 | 语义 |
|---|---|
| `method_len() -> i32` / `method_byte(i) -> i32` | 方法路径 UTF-8 字节长度 / 第 i 字节（越界 -1） |
| `principal_len() -> i32` / `principal_byte(i) -> i32` | `dubbox-principal` 头（mTLS 注入）字节长度 / 第 i 字节（越界 -1） |
| `header_count() -> i32` | 头个数（按 name 排序） |
| `header_len(i) -> i32` | 第 i 个头 `name:value`（name 小写，UTF-8）字节数；越界 -1 |
| `header_byte(i, pos) -> i32` | 第 i 个头第 pos 字节；越界 -1 |

其它 import 模块/名字 → 运行时陷阱（失败关闭）。

## 支持的指令集

- **值类型**：i32、i64（栈内统一 long；i32 按符号扩展存放）。
- **控制流**：`block` / `loop` / `if` / `else` / `end` / `br` / `br_if` / `br_table` / `return` / `call` / `nop` / `unreachable`。
  块类型仅 `0x40`（void）/ `0x7f`（i32）/ `0x7e`（i64）单结果；多值块（type index）不支持。
- **变量**：`local.get/set/tee`、`global.get/set`（global 段常量初值）。
- **内存**：memory(5) 段 + data(11) 段初始化；`i32/i64.load|store`、`load8/16/32`、`store8/16/32`（memarg align+offset）；
  `memory.size`、`memory.grow`；线性内存上限 256 页（16 MiB）；越界/除零/unreachable 为陷阱。
- **数值**：i32/i64 比较（含无符号）、加减乘、div/rem（s/u）、位运算、移位、循环移位、clz/ctz/popcnt、
  `select`、`wrap` / `extend_i32_s|u`、`i32.extend8_s/16_s`、`i64.extend8_s/16_s/32_s`。
- **解析期校验**：一次扫描建立 `if/else/end`、`block/loop` 跳转表并校验所有指令——不支持指令在
  `parse` 即拒绝（fail-closed）；每次 `invoke` 不再重新扫描。
- **燃料预算（gas）**：每次 `invoke` 默认 100,000 步（`WasmModule.DEFAULT_MAX_STEPS`，`parse(wasm, maxSteps)` 可配），
  超限抛 `WasmModule.FuelExhaustedException`（死循环被截断）→ 拦截器映射为 `DUBBOX_INTERNAL`。
  调用深度上限 64（防宿主栈溢出）。
- **缓存**：`WasmModule.parseCached(byte[])` 按模块 SHA-256（`WasmModule.moduleHash`）缓存解析+编译结果（有界 64 条）；
  `WasmInterceptor.load(name, wasm)` 走同一缓存。

不支持（解析即拒绝）：f32/f64 及浮点转换、table / `call_indirect`、SIMD / atomics、多值块类型、
bulk-memory / reference-types 指令（`0xFC` 前缀）、start 段。语义边界：线性内存与 global 是模块实例状态，
并发调用共享（策略模块应保持无状态只读内存）。

## 测试（21）

- `WasmInterceptorTest`（7，原型测试保留）：常量放行/拒绝、body 长度阈值、内部函数调用、
  不支持指令解析期拒绝 + 死循环燃料截断失败关闭、非法模块/缺导出/arity、FNV-1a 稳定性。
- `WasmExtendedTest`（14）：loop+br_if 求和（block+br 带值）、br_table 分派、内存 data/load/store、
  越界陷阱 + memory.size/grow、i64 算术/比较/wrap/extend、符号扩展、select、global 状态、
  燃料预算（自定义 500 步）、未知导入失败关闭、SHA-256 缓存复用（同字节同实例）、
  宿主只读 ABI（method/principal/header 字节读取 + 越界 -1）、
  **真实 Rust `wasm32-unknown-unknown` 策略模块**（`policy_body.wasm` 按 body_len 放行/拒绝；
  `policy_host.wasm` 通过 `dubbox.principal_len()/method_len()/header_count()` 导入做决策）。

真实 Rust 模块源码与产物：`experiments/wasm-policy/`（`policy_body.rs` / `policy_host.rs` / `build.sh`），
产物已复制到 `src/test/resources/wasm/`（测试机不需要 Rust 工具链）。

## 性能（本机 Apple M4 / Zulu JDK 25.0.3）

`WasmBench`（`experiments/wasm-policy/WasmBench.java`，预热 20 万次后 100 万次/项）：

| 场景 | mean | p50 | p99 |
|---|---|---|---|
| 合成常量放行（3× fnv1a + 解释器最短路径） | 75.8 ns | 83 ns | 125 ns |
| Rust `policy_body.wasm` 放行（body=64B） | 93.2 ns | 83 ns | 250 ns |
| Rust `policy_host.wasm`（走宿主 ABI 导入） | 211.3 ns | 208 ns | 375 ns |

验收「单次判定 < 1 µs」✔（最慢的 host-ABI Rust 策略 0.21 µs）。