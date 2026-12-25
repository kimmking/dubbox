# P8：WASM 策略沙箱生产化（ROADMAP 主题 8）结果 — 2026-12-25

> 结论先行：**四项验收全部达成**（本机 Apple M4 / Zulu JDK 25.0.3）。
> ① 解释器补齐控制流与线性内存：`block/loop/if/else/br/br_if/br_table`、线性内存（memory/data 段 +
> load/store + memory.size/grow）、`i64`、`global`、导入函数表 + 宿主只读 ABI；解析期一次预扫描建跳转表并
> 校验全部指令（不支持即拒绝）。② 每次 invoke 燃料预算（默认 100,000 步，可配）+ 调用深度上限 64，死循环模块
> 被燃料截断并**失败关闭**为 `DUBBOX_INTERNAL`。③ **真实 Rust `wasm32-unknown-unknown` 策略模块**互操作通过
> （`policy_body.wasm` 按 body_len 放行/拒绝；`policy_host.wasm` 通过 `dubbox.*` 导入读 method/principal/header）。
> ④ `WasmModule.parseCached` 按模块 SHA-256 缓存解析结果。**单次判定 < 1 µs**：合成最短路径 75.8 ns、
> Rust 策略 93.2 ns、走宿主 ABI 的 Rust 策略 211.3 ns。新增 **14** 个测试（模块 7 → **21**，全绿）。

## 1. 交付物

| 文件 | 说明 |
|---|---|
| `dubbox-wasm-interceptor/.../WasmModule.java`（262 → 1240 行） | 解析 + 编译 + 栈式解释器：type/import/function/memory/global/export/code/data 段；i32/i64；控制流/内存/数值指令集；燃料预算；宿主 ABI 导入；`parseCached`（SHA-256，有界 64 条）；`moduleHash` |
| `dubbox-wasm-interceptor/.../WasmInterceptor.java` | `RequestHostView`（宿主只读视图：method/principal/header 懒编码，按字节读）；`WasmInterceptor.load(name, wasm)` 走缓存；失败关闭不变 |
| `experiments/wasm-policy/` | 真实 Rust 策略模块源码 `policy_body.rs` / `policy_host.rs` + `build.sh`（`-C opt-level=s -C panic=abort --crate-type cdylib`）+ `WasmBench.java` |
| `dubbox-wasm-interceptor/src/test/resources/wasm/*.wasm` | 已编译的 Rust 模块（322 B / 575 B），测试机不要求 Rust 工具链 |
| `WasmExtendedTest`（14 新测试） | 见 §3 |
| 依赖 | 仍 **0 第三方依赖**（仅 JDK），主代码行 322 → 1379（可选模块，不在内核 20,000 行预算内） |

## 2. 要回答的三个问题

| 问题 | 结论 |
|---|---|
| 不引第三方依赖如何补齐控制流与线性内存？ | 单遍预扫描（parse 时）：为每个函数建 `blockEnd / ifFalseJump / elseJump / afterBlockType / blockArity` 跳转表并**校验全部指令**，运行时只做数组查表 + 块栈（block/loop/if 帧：kind/start/end/spAtEntry/arity）；线性内存为 `byte[]`（上限 256 页 = 16 MiB），data 段 parse 时落地，`memory.grow` 用 `Arrays.copyOf`。i32 用符号扩展 long 存栈，i64 原生 long。**不支持即解析期拒绝**（f32/f64、table/call_indirect、bulk-memory/reference-types、多值块） |
| 宿主 ABI 如何暴露 headers/principal/policy（只读视图 vs 拷贝）？ | 选**只读视图、不拷贝**：`import "dubbox"` 提供 `method_len/method_byte`、`principal_len/principal_byte`、`header_count/header_len/header_byte` 字节级读取（host 侧 `RequestHostView` 懒编码，`header` 行格式 `name:value`，name 小写、按 name 排序；越界返回 -1）。guest 想缓存可自行读入自己内存；不压入整包可避免大 body 拷贝。其它 import → 运行时陷阱（失败关闭）。实测走 ABI 的 Rust 模块 211 ns vs 仅用三参数哈希的 93 ns |
| gas 计量与 AOT 缓存如何做？ | gas = 每步指令递减的 `fuel`（每次 invoke 重新计数，默认 100,000，`parse(wasm, maxSteps)` 可配），超限抛 `FuelExhaustedException` → `DUBBOX_INTERNAL`（失败关闭）；另有调用深度上限 64。缓存 = `parseCached` 以 SHA-256 为 key 缓存「解析 + 跳转表预编译」产物（`ConcurrentHashMap`，上限 64 条，满则清空），相同字节返回同一实例；每次 invoke 不再扫描指令 |

## 3. 测试（模块 21，全绿；新增 14）

`WasmExtendedTest`（14）：

| 用例 | 覆盖 |
|---|---|
| `loopWithBrIfComputesSum` | block + loop + br_if + br：1..100 求和 = 5050（边界 0、1） |
| `blockWithResultAndBrCarriesValue` | block(result i32) + br 0 带结果值跳出 |
| `brTableDispatchesToLabelsAndDefault` | br_table 标签 0/1 与默认分支 |
| `memoryDataSegmentLoadsAndStoresRoundTrip` | memory 段 + data 段初始化 + `i32.load8_u` / `i32.store` / `i32.load` |
| `memoryOutOfBoundsAndGrowAndSize` | 越界陷阱 + `memory.size`（1 页）+ `memory.grow(1)` 返回旧页数并可用 |
| `i64ArithmeticComparisonsAndConversions` | i64.mul、i64.extend_i32_s + i64.const(-1) + i64.eq、i32.wrap_i64、i64.lt_u（无符号） |
| `signExtensionAndSelectOps` | `i32.extend8_s/16_s`、`select` |
| `globalGetSetState` | global 段可变 global 的 get/set 跨调用状态 |
| `infiniteLoopIsTruncatedByFuelBudget` | 死循环模块：自定义 500 步 → `FuelExhaustedException`；默认 100k 步 + 拦截器 → `DUBBOX_INTERNAL`（fix_hint 含 fuel） |
| `unknownImportFailsClosed` | 未知导入 `env.mystery` → 陷阱 → `DUBBOX_INTERNAL` |
| `moduleCacheReusesParsedInstanceBySha256` | `parseCached` 同字节同实例、不同字节不同实例、SHA-256 64 hex；`WasmInterceptor.load` 同缓存 |
| `hostAbiExposesReadOnlyRequestView` | 6 个 `dubbox.*` 导入函数：method/principal/header 长度与字节、越界 -1、空请求 |
| `realRustPolicyModuleAllowsAndDeniesByBodyLength` | **真实 Rust** `policy_body.wasm`（rustc 1.100.0 wasm32-unknown-unknown）：body 64 → 放行；4097 → `DUBBOX_POLICY_DENIED`（decision=1）；负长度 → 2 |
| `realRustPolicyModuleCallsHostAbiImports` | **真实 Rust** `policy_host.wasm`：`dubbox.principal_len()/method_len()/header_count()` → 放行 / 无 principal（2）/ 无 method（3）/ 超限（1） |

`WasmInterceptorTest` 原有 7 个保持通过（其中「不支持 loop」的旧用例改为：不支持指令 `f32.const` 解析期拒绝 +
死循环燃料截断失败关闭）。

## 4. 性能：单次判定 < 1 µs（本机 M4 / Zulu JDK 25.0.3）

`experiments/wasm-policy/WasmBench.java`：预热 200k 次 → 测 1,000,000 次/项（原始输出 `p8-results/wasm-bench.txt`）。

| 场景 | mean | p50 | p99 | 验收 |
|---|---|---|---|---|
| 合成常量放行（3× fnv1a + 解释器最短路径） | 75.8 ns | 83 ns | 125 ns | < 1 µs ✔ |
| Rust `policy_body.wasm` 放行（body=64B） | 93.2 ns | 83 ns | 250 ns | < 1 µs ✔ |
| Rust `policy_host.wasm`（走宿主 ABI 导入） | 211.3 ns | 208 ns | 375 ns | < 1 µs ✔ |

热路径要点：解析/编译一次完成（跳转表 + 指令校验），每次 invoke 只做 ThreadLocal scratch（按调用深度分槽的
locals/stack/块栈，避免每调用分配）、3 次 FNV-1a、少量数组查表；`RequestHostView` 的字节编码懒触发
（不用宿主 ABI 的模块完全不触发）。

真实 Rust 模块（`rustc 1.100.0 --target wasm32-unknown-unknown --crate-type cdylib -C opt-level=s -C panic=abort`）：
`policy_body.wasm` 322 B、`policy_host.wasm` 575 B（含 3 个 `dubbox.*` 函数导入、block/br_if/call 控制流；
注意 rustc 把 call 索引编码成 5 字节填充 uleb、函数只有 `select` 等 i32 指令）。本机用 rustup 官方 toolchain +
`wasm32-unknown-unknown` target 编译（`build.sh`；测试机不需要）。

## 5. 验收对照

| 验收项 | 结果 |
|---|---|
| 能加载真实 Rust/TinyGo 策略模块并做 allow/deny 判定 | ✔ 真实 Rust（wasm32-unknown-unknown）2 个模块，allow / deny / 宿主 ABI 决策（未测 TinyGo：Rust 已覆盖，见 §6） |
| 单次判定 < 1 µs（3 次 fnv1a + 简单比较路径） | ✔ 75.8–211.3 ns |
| 死循环模块被预算截断 | ✔ `FuelExhaustedException` → `DUBBOX_INTERNAL`（默认 100k 步，可配） |
| 新增 10+ 测试 | ✔ 14 个新测试（模块 21 全绿） |

## 6. 边界与遗留

- 不支持：f32/f64 及浮点转换、table/`call_indirect`、SIMD/atomics、多值块类型、bulk-memory/reference-types 指令、start 段（解析期拒绝）。
- 线性内存/global 是模块实例状态：`WasmModule` 解析产物并发共享，策略模块必须无状态（只读内存），否则需调用方串行化。
- Rust 模块默认 target feature 含 bulk-memory/sign-ext 等；本策略模块实际只用到 i32 比较/select/block/br_if/call（已被支持与测试覆盖）；更大模块可能触发未支持指令 → 解析期拒绝（fail-closed）。
- TinyGo 未测（工具链未安装；ROADMAP 写「TinyGo / Rust」，Rust 已闭环）；bench-host 复核无新增项（纯本机 CPU 测试）。
- 燃料按 step 计（非精确 gas 定价）；无 AOT 代码生成（只做解析+跳转表缓存）。

## 7. 复现

```bash
# 单测（21）
mvn -o -pl dubbox-wasm-interceptor -am test
# 重新编译 Rust 策略模块（可选；需要 wasm32-unknown-unknown target）
experiments/wasm-policy/build.sh
# 性能
CP=dubbox-wasm-interceptor/target/classes:dubbox-core/target/classes
javac -cp "$CP" -d /tmp/wasmbench experiments/wasm-policy/WasmBench.java
java -cp "/tmp/wasmbench:$CP" dev.dubbox.wasm.WasmBench \
  experiments/wasm-policy/policy_body.wasm experiments/wasm-policy/policy_host.wasm
```