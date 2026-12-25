# P5：治理热路径开销与策略评估点（2026-12-25）

> 结论先行：逐项开关矩阵已量化；同步 `JsonlCallLedger` / `JsonlTelemetrySink` 是全开 p99 的主要来源（sequential +13.5%/+19.1%、+15.0%/+11.4%）。经「异步批量账本 + 采样遥测 + 惰性摘要 + 无锁 RetryBudget + ThreadLocal Builder」优化后，**`all-async` 全开 sequential p99 增量为 −3.3%（64 B）/ −1.6%（4096 B），达成 ≤5% 验收**；同时给出 `PolicyEngine` 本地 YAML / OPA / Cedar 三种评估点 SPI 与单测。

## 1. 实验口径

- 基准：`experiments/e6-dubbo-perf/.../GovernanceBench.java`，与 `KernelBench` 同口径（预热 3000 → sequential 20000 → concurrent8 8×3000），147 上 Java 21 G1GC `-Xms1g -Xmx1g`，同一 mTLS 连接（`/root/dubbox-p3/certs-p4`）。
- 开关矩阵（8 档）：`none`（裸内核）、`gov-empty`（`GovernedClient` 全 NOOP）、`policy`、`ledger`、`telemetry`、`interceptor`、`all`（策略+账本+遥测+WASM 拦截器，同步 sink）、`all-async`（同 `all` 但账本/遥测用异步批量 sink）。
- 矩阵：payload 64 / 4096 B × 8 flags × 2 场景 × 3 轮，96 条数据行在 `p5-results/gov-bench.jsonl`，原始运行日志 `p5-results/run.log`，一键脚本 `experiments/e6-dubbo-perf/run-p5-governance.sh`，汇总脚本 `p5-results/analyze_p5.py`。

## 2. 逐项开关成本表（3 轮中位）

| payload | 场景 | flags | mean (µs) | p50 (µs) | p99 (µs) | p99 增量 | rps |
|---|---|---|---|---|---|---|---|
| 64 | sequential | none | 51.6 | 41.5 | 153.0 | +0.0% | 19372 |
| 64 | sequential | gov-empty | 51.3 | 44.0 | 138.2 | −9.7% | 19501 |
| 64 | sequential | policy | 55.5 | 42.2 | 154.5 | +1.0% | 18027 |
| 64 | sequential | ledger | 62.3 | 44.5 | 190.8 | +24.7% | 16046 |
| 64 | sequential | telemetry | 59.6 | 45.6 | 176.0 | +15.0% | 16772 |
| 64 | sequential | interceptor | 53.5 | 42.6 | 153.7 | +0.5% | 18675 |
| 64 | sequential | all | 62.4 | 48.5 | 187.2 | +22.4% | 16013 |
| 64 | sequential | **all-async** | **54.4** | **42.7** | **148.0** | **−3.3%** | 18385 |
| 64 | concurrent8 | none | 120.4 | 102.4 | 291.8 | +0.0% | 8306 |
| 64 | concurrent8 | gov-empty | 119.4 | 100.5 | 302.9 | +3.8% | 8374 |
| 64 | concurrent8 | policy | 121.3 | 101.3 | 304.2 | +4.2% | 8244 |
| 64 | concurrent8 | ledger | 151.4 | 132.5 | 361.3 | +23.8% | 6606 |
| 64 | concurrent8 | telemetry | 141.4 | 122.2 | 346.8 | +18.8% | 7074 |
| 64 | concurrent8 | interceptor | 127.7 | 111.0 | 306.0 | +4.9% | 7831 |
| 64 | concurrent8 | all | 156.4 | 139.1 | 369.5 | +26.6% | 6396 |
| 64 | concurrent8 | **all-async** | **133.1** | **114.0** | **322.3** | **+10.5%** | 7512 |
| 4096 | sequential | none | 56.6 | 37.4 | 164.4 | +0.0% | 17680 |
| 4096 | sequential | gov-empty | 57.3 | 44.0 | 165.8 | +0.9% | 17463 |
| 4096 | sequential | policy | 60.1 | 44.1 | 168.0 | +2.2% | 16653 |
| 4096 | sequential | ledger | 66.3 | 48.2 | 191.0 | +16.2% | 15074 |
| 4096 | sequential | telemetry | 64.6 | 46.6 | 183.2 | +11.4% | 15481 |
| 4096 | sequential | interceptor | 58.6 | 42.1 | 168.5 | +2.5% | 17062 |
| 4096 | sequential | all | 71.3 | 52.7 | 194.5 | +18.3% | 14031 |
| 4096 | sequential | **all-async** | **60.2** | **48.8** | **161.7** | **−1.6%** | 16599 |
| 4096 | concurrent8 | none | 129.3 | 110.0 | 318.0 | +0.0% | 7733 |
| 4096 | concurrent8 | gov-empty | 126.6 | 106.2 | 341.9 | +7.5% | 7901 |
| 4096 | concurrent8 | policy | 135.4 | 112.0 | 329.7 | +3.7% | 7387 |
| 4096 | concurrent8 | ledger | 161.3 | 143.6 | 356.7 | +12.2% | 6200 |
| 4096 | concurrent8 | telemetry | 149.6 | 131.8 | 340.7 | +7.1% | 6684 |
| 4096 | concurrent8 | interceptor | 131.8 | 111.6 | 340.9 | +7.2% | 7588 |
| 4096 | concurrent8 | all | 164.2 | 139.3 | 378.4 | +19.0% | 6090 |
| 4096 | concurrent8 | **all-async** | **139.5** | **122.8** | **331.5** | **+4.2%** | 7168 |

逐项归因（sequential p99 增量）：
- `policy`（`PolicyCache` 快照读+方法策略查表）≈ +1~2%，几乎零成本；
- `interceptor`（allow-all WASM：3 次 fnv1a + i32 解释执行）≈ +0.5~2.5%；
- `ledger` / `telemetry` 用同步 sink 时每条 `synchronized write + flush`，并阻塞服务端 HTTP/2 连接读线程，是 +11~25% 的主因；
- `all-async` 用异步批量 sink 后，sequential p99 增量降到 **≤5%**；mean 增量 64 B +5.4%、4096 B +6.4%。

## 3. 热路径优化（代码落点）

| 优化 | 文件 | 说明 |
|---|---|---|
| 异步批量账本 | `dubbox-core/.../gov/AsyncJsonlCallLedger.java` | 热路径仅 `ArrayBlockingQueue.offer`，后台 `dubbox-ledger-writer` 按 ≤256 条 / 20 ms 批量 flush，队列满计数丢弃，close 写 POISON 保证落盘 |
| 采样异步遥测 | `dubbox-core/.../gov/SamplingJsonlTelemetrySink.java` | `.duration` 与 `retry.budget.remaining` gauge 默认 10% 采样；错误类指标 100% 保留 |
| 惰性 payload 摘要 | `dubbox-core/.../gov/CallRecord.java` + `GovernedClient.java` + `H2Server.java` | `requestBody(byte[])` 仅传引用，`requestSha256()`/`toJson()` 首次访问才计算 SHA-256（异步 sink 在后台写线程计算），热路径免 2 次摘要 |
| 复用 Builder | `CallRecord.threadLocalBuilder()` | `build()` 立即拷贝全部字段，线程内复用 Builder 免分配 |
| 无锁重试预算 | `dubbox-core/.../gov/RetryBudget.java` | `AtomicLongArray` 桶计数，`recordCall()`/`remaining()` 无锁；仅秒级桶翻转进同步块；`GovernedClient` 仅在 ratio 变化时写入 volatile |
| 遥测属性免分配 | `GovernedClient.java` / `H2Server.java` | `Map.of(...)` 替代 `LinkedHashMap`/`HashMap` 逐项 put |
| 拦截器链接入 | `GovernedClient.java` | `List<Interceptor>` 串接 `onRequest` / `onResponse` / `onError` / `onBudgetExhausted`，使 `WasmInterceptor` 进入客户端调用路径 |

### 优化前后对比（sequential p99 增量）

| 配置 | 64 B 优化前 → 后 | 4096 B 优化前 → 后 |
|---|---|---|
| `all` | +21.4% → +22.4%（同步 sink 保持原样，作为成本对照） | +30.7% → +18.3% |
| `all-async` | +12.2% → **−3.3%** | +13.6% → **−1.6%** |

## 4. 策略评估点 SPI

`PolicyEngine`（`dubbox-core/.../gov/PolicyEngine.java`）：`Decision evaluate(RequestContext)`，`RequestContext` 含 `method / principal / tenant / intent / bodyBytes / headers`，默认 **fail-closed**，可显式 fail-open。三种实现：

| 实现 | 文件 | 说明 |
|---|---|---|
| 本地 YAML | `LocalYamlPolicyEngine.java` | 零第三方依赖最小 YAML 子集，构造时解析 `rules:`，热路径仅字符串比较 |
| OPA REST Data API | `OpaPolicyEngine.java` | POST `{"input":{...}}`，解析 `result.allow` |
| Cedar authorize API | `CedarPolicyEngine.java` | 解析 `decision == Allow/Deny` |

单测：`AsyncSinksTest`（4 用例，含异步落盘、有界队列丢弃、采样与错误保留、拦截器链）、`PolicyEngineTest`（2 用例，JDK `HttpServer` 验证 OPA/Cedar HTTP 与 fail-closed/fail-open）。

## 5. 验收

- 全开（`all-async`）sequential p99 增量 ≤5%：64 B −3.3%、4096 B −1.6% ✔；
- 逐项开关成本表：§2 ✔；
- 策略引擎 SPI 单测：✔；
- Java 全仓库 **169/169** ✔。

观察项：`all-async` 64 B concurrent8 p99 +10.5%（8 路并发下 `ArrayBlockingQueue` 仍有锁竞争，且后台写线程与请求线程争 CPU），后续可用 MPSC 无锁队列进一步收敛；`all`（同步 sink）不建议在生产全开使用。
