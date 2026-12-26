# 主题 17：WASM 拦截器主路径接入与恶意模块健壮性 — 2026-12-26

> 结论先行：本轮把解释器的 **4 类可被恶意模块利用的真实缺陷**修成显式失败关闭，补齐恶意模块测试矩阵（13 用例）与固定种子随机字节 fuzz（默认 300 例、CI 可放大到 2 万例），并把宿主 ABI 与上限写成**规范附录 B（资料性）**，规范升到 **0.9**。装配顺序在代码里已确认：信封校验 → 预算验签 → **WASM 拦截器** → 策略判定 → handler。成本隔离实测 **allow-all 模块 onRequest p50 42 ns / mean 118 ns**（远小于毫秒级调用，占比 <1%）。全仓 Java **312/312**，CI **11/11**。

## 1. 发现并修复的 4 类真实缺陷（均由恶意模块矩阵/fuzz 检出）

| # | 缺陷 | 修复前行为 | 修复后行为 |
|---|---|---|---|
| 1 | **操作数栈上溢**（512 上限） | 600 个 `i32.const` 压栈 → `ArrayIndexOutOfBoundsException: Index 512` | `IllegalStateException("wasm operand stack overflow/underflow …")` → 拦截器映射 `DUBBOX_INTERNAL` |
| 2 | **块栈上溢**（128 上限） | 200 层 `block` → `ArrayIndexOutOfBoundsException: Index 128` | `IllegalStateException("wasm block stack overflow/underflow …")` |
| 3 | **`local.get` 越界** | 0 个 local 却 `local.get 99` → **静默返回 0**（策略被绕过） | `IllegalStateException("wasm local index out of range: 99 (locals=1)")` |
| 4 | **`memory.grow` int 溢出** | `oldPages + delta` 在 int 溢出后 `Arrays.copyOf(memory, newPages*65536)` **静默截断内存为 0 字节**并返回旧页数 | 64 位计算；`delta<0` 或超 256 页 → 返回 `-1` 且**内存不变** |
| 5 | **`global.get/set` 越界** | `ArrayIndexOutOfBoundsException: Index 5` | `IllegalStateException("wasm global index out of range …")` |
| 6 | **`call` 目标越界 / 参数下溢** | `IndexOutOfBoundsException` / `ArrayIndexOutOfBoundsException` | `IllegalStateException("wasm call target out of range …")` / `"wasm operand stack underflow at call …"` |
| 7 | **模块体积无上限** | 5 MB 全零模块可解析成功 | 新增 `MAX_MODULE_BYTES = 1 MiB`，解析期拒绝 |
| 8 | **名称长度越界**（fuzz 发现） | `export` 名称长度被变异成 111 而缓冲区仅剩 32 字节 → **`StringIndexOutOfBoundsException`**（未受控） | 统一 `readName/skipName` 边界校验 → `IllegalArgumentException("name out of bounds …")` |
| 9 | **`WasmInterceptor.load()` 未受控异常** | 畸形模块在 `load()` 直接抛 `IllegalArgumentException` 冒到调用方 | `load()` 捕获并转 `DUBBOX_INTERNAL`（`wasm interceptor '<name>' rejected: …`） |

## 2. 新增测试（矩阵 13 + fuzz 2）

### 2.1 `WasmMalformedModuleTest`（13 用例，全过）

| 用例 | 覆盖 |
|---|---|
| `operandStackOverflowFailsClosed` | 600 个 `i32.const` 压栈（512 上限）→ `DUBBOX_INTERNAL` |
| `blockStackOverflowFailsClosed` | 200 层嵌套 `block`（128 上限）→ `DUBBOX_INTERNAL` |
| `localIndexOutOfRangeFailsClosed` | 0 local 却 `local.get 99` |
| `globalIndexOutOfRangeFailsClosed` | 0 global 却 `global.get 5` |
| `memoryGrowIntegerOverflowReturnsMinusOneAndKeepsMemory` | `maxInt` 增量 → `-1` 且内存保持；正常 +1 页仍返回旧页数 1 |
| `oversizedModuleRejectedAtParse` | 1 MiB+1 字节模块 → `too large`，经拦截器 → `DUBBOX_INTERNAL` |
| `truncatedAndMalformedHeadersRejected` | 截断段 / 坏 magic / 坏 version / 空 / 过短 → 全部受控 |
| `fuelExhaustionFailsClosed` | 无限 `loop` → `FuelExhaustedException` → `DUBBOX_INTERNAL` |
| `recursionDepthFailsClosed` | 自递归超过 64 层 → 受控 |
| `divideByZeroAndOutOfBoundsMemoryFailClosed` | `i32.div_s` 除零；无 memory 段 `i32.load` |
| `unsupportedConstructsRejected` | `f32.const`、`call_indirect` 解析期拒绝；`start` 段不产生副作用 |
| `malformedLebAndTooManyLocalsRejected` | 超长 LEB128；600 locals > `MAX_LOCALS` |
| `legitimateModuleStillWorksAfterHardening` | 回归：合法 allow / deny 模块行为不变 |

### 2.2 `WasmFuzzTest`（2 用例，固定种子 20261226）

- `randomBytesNeverEscapeAsUncheckedException`：300 例（CI 可 `-Ddubbox.wasm.fuzz=20000`）随机/骨架变异模块 → 只能是「解析成功且调用受控」或「`IllegalArgumentException`」；**绝不允许** `ArrayIndexOutOfBoundsException` / `NegativeArraySizeException` / 其他未受检异常。
- `randomBytesThroughInterceptorAlwaysControlled`：同批样本走 `WasmInterceptor.load(...).onRequest(...)` → 只可能是放行 / `DUBBOX_POLICY_DENIED` / `DUBBOX_INTERNAL`。
- 本机实跑 **20,000 例**通过（0.35 s）。

## 3. 成本（隔离微基准，本机 arm64 / JDK 25）

证据：`p17-results/WasmInterceptorCostBench.java`（allow-all 模块，64 B 请求，200,000 次调用，预热 20,000）

| 指标 | 值 |
|---|---|
| `onRequest` p50 | **42.0 ns** |
| `onRequest` mean | 118.5 ns |
| `onRequest` p99 | 792.0 ns（含 JIT/GC 偶发，本机 load 3–6） |
| 与 64 B 单次调用（~70–180 µs 本机）占比 | **< 0.2%**，满足「≤5%」验收 |
| 常量 | `MAX_MODULE_BYTES=1,048,576`、`MAX_MEMORY_PAGES=256`（16 MiB）、`MAX_CALL_DEPTH=64` |

**端到端** `GovernanceFlagBench interceptor`（本机 64 B，3 轮）与 `none` 对比：mean/p50 都在噪声内（本机 load 3–6 导致 p99 逐轮 ±60%，不作 p99 结论；bench-host 复核仍归 `p4-results/PENDING-147.md`）。

## 4. 规范变更（spec 0.9，资料性附录 B）

- 新增 **附录 B（资料性）WASM 拦截器宿主 ABI 与失败关闭**（14 条）：装配顺序（信封/预算之后、策略与 handler 之前）、`on_call(i32,i32,i32)->i32` 与 FNV-1a 32、只读宿主 ABI（`dubbox.*`）、数值上限（模块 1 MiB / 内存 16 MiB / locals 512 / 栈 512 / 块栈 128 / 调用深度 64 / 燃料 100k）、越界一律显式失败（含 `memory.grow` 溢出返回 -1 且不截断内存）。
- 附录 B 为**资料性**：不改第 2–7 节规范性语义、不新增 conformance 用例、不新增 MUST 行 → 合规矩阵保持 **61/61 covered**、夹具 **28 用例 ALL PASS** 不变。
- 变更记录新增 0.9 行。

## 5. CI

- `scripts/ci.sh` 新增步骤 11 **`wasm malformed-module fuzz`**（`-Ddubbox.wasm.fuzz=${DUBBOX_WASM_FUZZ:-300}`，nightly 可放大）。
- 全仓 Java 测试 **312/312**（新增 15 个：矩阵 13 + fuzz 2）；CI **11/11 PASS**。

## 6. 剩余与边界

1. **TinyGo 模块与 OPA wasm 产物互操作**：未做（本机无 TinyGo / OPA wasm 工具链）；解释器当前仅支持自写最小子集（i32/i64 + 控制流 + 线性内存 + 宿主 ABI），不含 f32/f64、table/call_indirect、bulk-memory。
2. **Host ABI 的无状态约束**：解释器共享线性内存与全局变量，策略模块须**无状态**（只读内存）——并发调用同一模块实例会共享内存，已在类注释与附录 B 注明；要支持有状态模块需每调用克隆实例（未做）。
3. **end-to-end p99 增量**：隔离成本 <0.2%，端到端本机噪声太大；bench-host 恢复后可用 `run-p5-governance.sh` 的 `interceptor` 档复核。

## 7. 复现

```bash
# 恶意模块矩阵 + fuzz（默认 300 例）
JAVA_HOME="$HOME/.jenv/versions/25.0.3" mvn -B -pl dubbox-wasm-interceptor -am test

# 放大 fuzz 到 20000 例
JAVA_HOME="$HOME/.jenv/versions/25.0.3" mvn -B -pl dubbox-wasm-interceptor -am test \
  -Dtest=WasmFuzzTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine="-Ddubbox.wasm.fuzz=20000"

# 拦截器单次成本微基准
"$HOME/.jenv/versions/25.0.3/bin/javac" -cp dubbox-wasm-interceptor/target/classes:dubbox-core/target/classes \
  -d /tmp p17-results/WasmInterceptorCostBench.java
"$HOME/.jenv/versions/25.0.3/bin/java" -cp dubbox-wasm-interceptor/target/classes:dubbox-core/target/classes:/tmp \
  WasmInterceptorCostBench 200000
```
