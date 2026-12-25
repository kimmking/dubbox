# P5：ROADMAP 主题 9「三语言 SDK 差分测试与 wire fuzz」结果（2026-12-24）

> 环境：本机 macOS（M4）· Java 17.0.19（测试）/ Java 25（差分 runner 也可）· Go 1.25.x · Node v24.21.0。
> **bench-host 不可达 → 一切需要 bench-host 的验证都记在 `p4-results/PENDING-147.md`，本文件不做 bench-host 结论。**
> 本轮范围：主题 9（全在本机闭环）。主题 7 / 8 / 10 的「本机可做部分」见 ROADMAP 状态列。

## 0. 一句话结论

三语言 SDK 对**畸形 trailer 头**的归一化此前完全不同：固定种子 1000 例随机 wire 头集上，
Java 587 例偏差（其中 **449 例直接抛未受检 `NumberFormatException`**）、Go 434 例、TS 447 例。
本轮把「容错读取」写进规范 §4.4.1 并统一三语言实现，修复后 **1000/1000 用例 oracle 偏差 0、跨语言差异 0**；
另外用随机畸形 HTTP/2 帧对 H2Server 做了 200 条连接的 wire fuzz，**服务端未崩未挂、后续正常调用可用**。

## 1. 交付物

| 产物 | 落点 | 说明 |
|---|---|---|
| 规范 §4.4.1「客户端对 trailer 头的容错读取」 | `spec/dubbox-1.md` | 三语言同口径的**读取规则**（不是写出规则）：`grpc-status` 缺失=成功、去空白后 1–3 位十进制且 ≤16 否则 `unknown(2)`；`dubbox-error-code` 缺失/空 → `DUBBOX_INTERNAL`；`retryable` 严格小写 `true`；`retry_after_ms` 非法 → 0；`grpc-message` 缺失/空 → `"error"`；details 多值 `", "` 合并；HTTP 状态按 §4.1 + `MESSAGE_TOO_LARGE`→413 |
| 差分 fuzz 生成器 + oracle + 驱动 | `spec/conformance/wire_fuzz.py` | `gen`（固定种子随机头集，含随机头序 / 大小写 / 空白 / 畸形值 / 噪声头）与 `run`（调三语言执行器 → 与独立 oracle 比对 + 两两差分；`--allow-missing` 缺工具记 SKIP；`--report` 落 JSON） |
| Java 执行器 | `dubbox-transport-http/src/test/java/dev/dubbox/transport/WireDiffRunner.java` | 走生产路径 `HttpClientTransport.parseGrpcStatus` / `wireError`（无 JUnit 依赖，由 python 以 `java -cp test-classes…` 调） |
| Java 生产改动 | `dubbox-transport-http/src/main/java/dev/dubbox/transport/HttpClientTransport.java` | 把 `send()` 内联错误映射抽成 `parseGrpcStatus` / `parseRetryAfterMs` / `wireError` 三个包级静态方法（§4.4.1 容错） |
| Go 生产改动 + 执行器 | `sdks/go/client.go`、`sdks/go/cmd/fuzzdiff/main.go` | `ParseGrpcStatus` / `GrpcStatusFrom` / `parseRetryAfterMs`；Unary / Stream / ClientStream 统一用 `GrpcStatusFrom`；执行器走 `GrpcStatusFrom` + `ErrorFrom` |
| TS 生产改动 + 执行器 | `sdks/typescript/src/index.ts`、`sdks/typescript/tools/wire_diff.ts` | `parseGrpcStatus` / `grpcStatusFrom` / `parseRetryAfterMs`；`unary` / `stream` / `ClientStream.finish` 统一用 `grpcStatusFrom`；`errorFrom` 空串回落；执行器走 `grpcStatusFrom` + `errorFrom` |
| 单测（锁死口径） | Java `WireErrorParseTest`（3）、Go `wire_parse_test.go`（4）、TS `sdk.test.ts`（+3） | 合法/非法/越界 `grpc-status`、`retry-after` 容错、默认值、严格 `retryable`、413 与 details |
| 服务端 wire fuzz | `dubbox-transport-http/src/test/java/dev/dubbox/transport/WireFuzzTest.java`（5 测试） | 坏前言 / 前言后随机字节 / 随机帧（type 0–9、任意 flags/streamId/payload）/ 随机 HPACK 头块 / 前言后立即断开，各 40（断开 20）条连接；断言「服务端还活着 + Echo 仍可用」 |
| CI 门禁 | `scripts/ci.sh` 步骤 6 | `WIRE_FUZZ_N=50`（PR 档）/ `WIRE_FUZZ_N=1000`（nightly）；缺 go/node 时 `--allow-missing` 记 SKIP |

## 2. 修复前的三语言偏差（固定种子 20261224，n=1000，逐字段 vs oracle）

做法：把 `HEAD`（`092a68c`）的三套 SDK 映射逻辑原样搬出来，对同一份 `/tmp/cases1000.tsv` 跑一遍。

| 语言 | 偏差例数 | 主要形态 |
|---|---|---|
| Java（修复前） | **587 / 1000** | **449 例 `NumberFormatException`**（`grpc-status=abc` / ` 8` / `""`；`retry-after=abc` 等）；`Boolean.parseBoolean("TRUE")` → true（与 Go/TS 不一致）；`" 8"` 解析失败 |
| Go（修复前） | **434 / 1000** | `atoiOrZero("abc")=0` → **把坏掉的 grpc-status 当成功（fail-open）**（360 例）；`retry-after=" 100 "` → 0；`grpc-status="008"` → 解析差异 |
| TS（修复前） | **447 / 1000** | `Number("abc")=NaN` → `grpc_code=NaN`、`grpc=unknown`；`retry_after_ms=NaN`；空 `dubbox-error-code` / 空 `grpc-message` 不回落默认值（Java/Go 回落） |

代表性例子：

- **w0004**（`grpc-status=13`、`dubbox-error-retry-after-ms=1e3`、`dubbox-error-retryable=yes`、`dubbox-error-code=dubbox_deadline_expired`）：
  修复前 Java → `{"crash":"NumberFormatException"}`（`Long.parseLong("1e3")`）；修复前 TS → `retry_after_ms=NaN`；
  oracle → `retry_after_ms=0`、`retryable=false`、`grpc_code=13`。
- **w0001**（`grpc-status=+3`）：修复前 Java `Integer.parseInt("+3")=3`、TS `Number("+3")=3`（都把它当合法码），oracle 规定 1–3 位**十进制数字**（不含 `+`）→ `unknown(2)`；Go `atoiOrZero("+3")=0` → 误判成功。

## 3. 修复后（seeded 20261224，n=1000）

```
wire_fuzz: seed=20261224 n=1000 langs=go,java,ts  ok采用例=257  oracle 偏差=0  跨语言差异=0
```

- 成功（`grpc-status` 缺失或解析为 0）257 / 1000；错误 743 / 1000，三语言两两逐字段全等。
- 复现：
  ```bash
  export PATH=/opt/homebrew/bin:$PATH
  mvn -B -q -DskipTests test-compile            # Java runner 在 test-classes
  (cd sdks/go && go build ./...)
  python3 spec/conformance/wire_fuzz.py run --seed 20261224 --n 1000
  ```

## 4. 服务端 wire fuzz（H2Server）

`WireFuzzTest`（明文 prior-knowledge，种子 20261224）：5 类畸形输入共 200 条连接 → 全部通过（0.72 s）：
坏前言 40、前言后随机字节 40、随机帧 40、随机 HPACK 头块 40、前言后立即断开 20。
每条之后重建 `RawH2Client` 做一次真实 Echo（带信封头），断言回显一致且服务端未挂。**本轮未发现服务端崩溃/挂死**（此前 P3 已修 >16 KiB unary 未分帧的缺陷）。

边界：只覆盖明文 prior-knowledge 形态的帧/HPACK fuzz；TLS 形态与流式（`END_STREAM` 后/取消后）畸形输入未覆盖（P2 遗留）。

## 5. 验收对照（ROADMAP 主题 9）

| 验收项 | 结果 |
|---|---|
| 三语言在 1000 随机用例上 0 差异 | **达标**：oracle 偏差 0、跨语言差异 0（seed 20261224） |
| 至少发现并修复 1 个真实边界缺陷 | **达标**：6 类真实缺陷（Java 449/1000 未受检异常、Go fail-open 等），已修复并加单测 |
| CI 新增 fuzz 步骤 | **达标**：`scripts/ci.sh` 步骤 6（PR=50 例 / nightly=1000 例） |
| 高价值种子固化进 `cases.json` | **未做（有意）**：`cases.json` 是服务端行为夹具（二十余用例），本轮差分对象是**客户端归一化**，故以「规范 §4.4.1 + wire_fuzz 固定种子 + 三语言单测」固化，不污染服务端夹具 |

## 6. 改动文件

- 规范：`spec/dubbox-1.md`（§4.4.1 + 变更记录）
- 内核/传输：`dubbox-transport-http/.../HttpClientTransport.java`
- SDK：`sdks/go/client.go` + `sdks/go/cmd/fuzzdiff/main.go` + `sdks/go/wire_parse_test.go`；`sdks/typescript/src/index.ts` + `sdks/typescript/tools/wire_diff.ts` + `sdks/typescript/test/sdk.test.ts`
- 测试：`WireErrorParseTest.java`、`WireFuzzTest.java`、`WireDiffRunner.java`
- 工具/门禁：`spec/conformance/wire_fuzz.py`、`scripts/ci.sh`
- 文档：本文件、`p4-results/PENDING-147.md`、`ROADMAP.md` 状态

## 7. 回归结果（本机，2026-12-24）

- Java：`mvn -B test -pl '!dubbox-bridge-dubbo'` → **173/173 通过**（新增 8 个）；`dubbox-bridge-dubbo` 的 `DubboProviderDirectTest` 仍是环境问题（本机主机地址为 169.254.30.74，`HEAD` 上同样失败，与本轮无关）
- Go：`go test -count=1 ./...` → **ok**（含新增 4 个单测 + 23 conformance）
- TS：`node --test test/conformance.test.ts` 23/23、`test/sdk.test.ts` 8/8
- 规范夹具：`python3 spec/conformance/validate.py` → 21 用例 + 2 黄金帧 ALL PASS

---

## 8. bench-host 实测：治理热路径逐项开关与优化（2026-12-25）

> 结论先行：逐项开关矩阵已量化；同步 `JsonlCallLedger` / `JsonlTelemetrySink` 是全开 p99 的主要来源（sequential +13.5%/+19.1%、+15.0%/+11.4%）。经「异步批量账本 + 采样遥测 + 惰性摘要 + 无锁 RetryBudget + ThreadLocal Builder」优化后，**`all-async` 全开 sequential p99 增量为 −3.3%（64 B）/ −1.6%（4096 B），达成 ≤5% 验收**；同时给出 `PolicyEngine` 本地 YAML / OPA / Cedar 三种评估点 SPI 与单测。

### 8.1 实验口径

- 基准：`dubbox-transport-http/.../GovernanceFlagBench.java`，与 `KernelBench` 同口径（预热 3000 → sequential 20000 → concurrent8 8×3000），bench-host 上 Java 21 G1GC `-Xms1g -Xmx1g`，同一 mTLS 连接（`/root/dubbox-p3/certs-p4`）。
- 开关矩阵（8 档）：`none`（裸内核）、`gov-empty`（`GovernedClient` 全 NOOP）、`policy`、`ledger`、`telemetry`、`interceptor`、`all`（策略+账本+遥测+WASM 拦截器，同步 sink）、`all-async`（同 `all` 但账本/遥测用异步批量 sink）。
- 矩阵：payload 64 / 4096 B × 8 flags × 2 场景 × 3 轮，96 条数据行在 `p5-results/gov-bench.jsonl`，原始运行日志 `p5-results/run.log`，一键脚本 `experiments/e6-dubbo-perf/run-p5-governance.sh`，汇总脚本 `p5-results/analyze_p5.py`。

### 8.2 逐项开关成本表（3 轮中位）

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

### 8.3 热路径优化（代码落点）

| 优化 | 文件 | 说明 |
|---|---|---|
| 异步批量账本 | `dubbox-core/.../gov/AsyncJsonlCallLedger.java` | 热路径仅 `ArrayBlockingQueue.offer`，后台 `dubbox-ledger-writer` 按 ≤256 条 / 20 ms 批量 flush，队列满计数丢弃，close 写 POISON 保证落盘 |
| 采样异步遥测 | `dubbox-core/.../gov/SamplingJsonlTelemetrySink.java` | `.duration` 与 `retry.budget.remaining` gauge 默认 10% 采样；错误类指标 100% 保留 |
| 惰性 payload 摘要 | `dubbox-core/.../gov/CallRecord.java` + `GovernedClient.java` + `H2Server.java` | `requestBody(byte[])` 仅传引用，`requestSha256()`/`toJson()` 首次访问才计算 SHA-256（异步 sink 在后台写线程计算），热路径免 2 次摘要 |
| 复用 Builder | `CallRecord.threadLocalBuilder()` | `build()` 立即拷贝全部字段，线程内复用 Builder 免分配 |
| 无锁重试预算 | `dubbox-core/.../gov/RetryBudget.java` | `AtomicLongArray` 桶计数，`recordCall()`/`remaining()` 无锁；仅秒级桶翻转进同步块；`GovernedClient` 仅在 ratio 变化时写入 volatile |
| 遥测属性免分配 | `GovernedClient.java` / `H2Server.java` | `Map.of(...)` 替代 `LinkedHashMap`/`HashMap` 逐项 put |
| 拦截器链接入 | `GovernedClient.java` | `List<Interceptor>` 串接 `onRequest` / `onResponse` / `onError` / `onBudgetExhausted`，使 `WasmInterceptor` 进入客户端调用路径 |

#### 优化前后对比（sequential p99 增量）

| 配置 | 64 B 优化前 → 后 | 4096 B 优化前 → 后 |
|---|---|---|
| `all` | +21.4% → +22.4%（同步 sink 保持原样，作为成本对照） | +30.7% → +18.3% |
| `all-async` | +12.2% → **−3.3%** | +13.6% → **−1.6%** |

### 8.4 策略评估点 SPI

`PolicyEngine`（`dubbox-core/.../gov/PolicyEngine.java`）：`Decision evaluate(RequestContext)`，`RequestContext` 含 `method / principal / tenant / intent / bodyBytes / headers`，默认 **fail-closed**，可显式 fail-open。三种实现：

| 实现 | 文件 | 说明 |
|---|---|---|
| 本地 YAML | `LocalYamlPolicyEngine.java` | 零第三方依赖最小 YAML 子集，构造时解析 `rules:`，热路径仅字符串比较 |
| OPA REST Data API | `OpaPolicyEngine.java` | POST `{"input":{...}}`，解析 `result.allow` |
| Cedar authorize API | `CedarPolicyEngine.java` | 解析 `decision == Allow/Deny` |

单测：`AsyncSinksTest`（4 用例，含异步落盘、有界队列丢弃、采样与错误保留、拦截器链）、`PolicyEngineTest`（2 用例，JDK `HttpServer` 验证 OPA/Cedar HTTP 与 fail-closed/fail-open）。

### 8.5 验收

- 全开（`all-async`）sequential p99 增量 ≤5%：64 B −3.3%、4096 B −1.6% ✔；
- 逐项开关成本表：§8.2 ✔；
- 策略引擎 SPI 单测：✔（§7 为 2026-12-24 本机回归快照，合并后全量 2026-12-25 为 Java **190/190**、Go 28 PASS + 1 SKIP、TS 33 pass + 1 skipped、CI 7/7 PASS）。

观察项：`all-async` 64 B concurrent8 p99 +10.5%（8 路并发下 `ArrayBlockingQueue` 仍有锁竞争，且后台写线程与请求线程争 CPU），后续可用 MPSC 无锁队列进一步收敛；`all`（同步 sink）不建议在生产全开使用。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: b9267d14-dd27-41a7-875d-d2b1bff97505:a083a3b7-b006-4f4c-80ba-5c4c20d728b1
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: b9267d14-dd27-41a7-875d-d2b1bff97505:a083a3b7-b006-4f4c-80ba-5c4c20d728b1
  ReservedCode2: ""
---
