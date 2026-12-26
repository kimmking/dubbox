# 四语 SDK 能力对等表（主题 19 残余 ②，2026-12-26）

> 结论先行：**四种客户端（Java / Go / TypeScript / Rust）在「信封调用 + 流式 + 错误归一化 + 预算令牌验签 + 两套 fuzz 夹具」上已对等**；差异集中在治理平面（重试预算、策略引擎、账本/遥测）——只在 Java 内核的 `GovernedClient` 里，三个语言 SDK 均未实现（属 Kernel 能力，不是 SDK 缺项，按设计「策略外置」本就不要求每个 SDK 复刻）。下表给出可核对锚点与缺口处置。

## 1. 能力矩阵

| 能力 | Java（内核） | Go `sdks/go` | TS `sdks/typescript` | Rust `sdks/rust` | 结论 |
|---|---|---|---|---|---|
| 信封调用（自动补 `version`/`deadline`/`schema-hash`） | ✅ `GovernedClient.call` / `ConformanceTest` | ✅ `Client.Call` | ✅ `DubboxClient.call` | ✅ `Client::call` | 四语对等 |
| 原始 unary（头集原样发） | ✅ `HttpClientTransport.send` | ✅ `Client.Unary` | ✅ `DubboxClient.unary` | ✅ `Client::unary` | 四语对等 |
| server-stream / bidi（一次性发帧） | ✅ `HttpClientTransport.newStream` | ✅ `Client.Stream` | ✅ `DubboxClient.stream` | ✅ `Client::stream` | 四语对等 |
| 全双工 / 客户端流（`send`/半关闭/`recv`/`cancel`/`response_headers`/`grpc_code`） | ✅ `H2ClientStream` | ✅ `ClientStream` | ✅ `ClientStream` | ✅ `ClientStream` | 四语对等 |
| 错误两层模型（`code`/`grpc`/`grpc_code`/`http_status`/`retryable`/`retry_after_ms`/`fix_hint`/`details`） | ✅ `DubboxException` | ✅ `DubboxError` + `ErrorFrom` | ✅ `DubboxError` + `errorFrom` | ✅ `DubboxError` + `error_from` | 四语对等 |
| §4.4 容错读取（畸形 `grpc-status`→2、非法 `retry_after_ms`→0、仅小写 `true`、空 code→`DUBBOX_INTERNAL`、空 msg→`"error"`、details 同名合并、`MESSAGE_TOO_LARGE`→413） | ✅ `wireError` | ✅ `GrpcStatusFrom`/`ErrorFrom` | ✅ `grpcStatusFrom`/`errorFrom` | ✅ `grpc_status_from`/`error_from` | 四语对等（`wire_fuzz.py` 四语差分 0 偏差） |
| 头值校验（RFC 9113 §8.2.1：仅 `0x09` 与 `0x20–0x7e`，`wire_ctrl_char_rejected`） | ✅ `wireError`/`HttpClientTransport` | ✅ `validateHeaderValues` | ✅ `checkHeaders` | ✅ `validate_headers` | 四语对等 |
| 预算令牌验签（HMAC-SHA256，`cause` 四类，与 `budget-vectors.json` 逐字节） | ✅ `Budget.parse`（服务端 + 客户端） | ✅ `ParseBudget` | ✅ `parseBudget` | ✅ `budget::parse` | **四语对等**（Go/TS 已补齐，见 §2 #1） |
| 预算令牌签发（控制面） | ✅ `dubbox-controlplane`（`BudgetIssuer`） | — | — | — | 控制面单实现（非 SDK 职责） |
| 幂等键（写方法） | ✅ `CallContext.idempotencyKey` | ✅ `CallOptions.IdempotencyKey` | ✅ `CallOptions.idempotencyKey` | ✅ `CallOptions.idempotency_key` | 四语对等 |
| 契约签名/描述自动填充 | ❌ 未实现（schema 走 `SchemaRegistry`） | ❌ 未实现 | ❌ 未实现 | ❌ 未实现 | 四语未做，无差异（非 GA 门槛） |
| 重试预算（10% 滑动窗口 + 全抖动退避） | ✅ `GovernedClient` + `RetryBudget` | ❌ 未实现（只读 `retryable`/`retryAfterMs` 由调用方决定） | ❌ 同左 | ❌ 同左 | **仅 Java 内核**；按设计重试在客户端/调用方，Go/TS/Rust 暴露字段不自作重试（豁免，见 §2 #3） |
| 治理链（Resolver/Balancer/PolicyCache/PolicyEngine/ledger/telemetry） | ✅ `GovernedClient` + `xDS` | ❌ 未实现 | ❌ 未实现 | ❌ 未实现 | **仅 Java 内核**（策略外置，SDK 不做） |
| 跨主机 conformance（`DUBBOX_CONFORMANCE_TARGET`） | —（服务端） | ✅ | ✅ | ✅ | 三 SDK 对等 |
| wire fuzz 执行器 | ✅ `WireDiffRunner` | ✅ `cmd/fuzzdiff` | ✅ `tools/wire_diff.ts` | ✅ `dubbox-wire-diff` | 四语对等 |
| 信封 fuzz runner | ✅ `FuzzRunner` | ✅ `TestFuzzRunner` | ✅ `test/fuzz.test.ts` | ✅ `dubbox-fuzz-runner` | 四语对等 |
| conformance 测试数 | 服务端 28 用例 | 34 PASS + 1 SKIP | 40 pass + 1 skipped | 26 pass（18+8） | 四语共读 `cases.json` 28 用例 |

图例：✅ = 已实现有测试；❌ = 未实现；— = 不适用。

## 2. 缺口与处置（按「是否阻断 GA」分级）

| # | 缺口 | 影响 | 处置 |
|---|---|---|---|
| 1 | ~~Go/TS 无预算令牌验签~~ | — | **已关闭（2026-12-26）**：新增 `sdks/go/budget.go`（`ParseBudget`/`BudgetCanonical`/`BudgetSign`）与 `sdks/typescript/src/budget.ts`（`parseBudget`/`budgetCanonical`/`budgetSign`），各带 golden 向量逐字节 + 4 类 `cause` 负向测试（Go 2 测试、TS 3 测试，均通过） |
| 2 | **Go/TS/Rust 无治理链（Resolver/Balancer/RetryBudget/ledger/telemetry）** | 设计如此（白皮书法则「Policy = Out-of-process / 策略外置」，治理在控制面与网关，不要求每语言 Sdk 复刻） | **书面豁免**：SDK 只做信封/错误/流式/预算头/幂等键；需要治理的调用走 Java `GovernedClient` 或网关 |
| 3 | **无跨语 SDK 的「客户端主动重试」** | 仅 Java `GovernedClient` 自动重试；三 SDK 只给 `retryable`/`retryAfterMs` 由调用方决定 | **设计如此**（重试属调用方/工作流，见 spec §6.2）——豁免 |
| 4 | **四语未做 schema-hash 自动计算** | 需用户传入 `schemaHash`（各语一致） | 登记为观察项（不阻断） |
| 5 | **HTTP/3 / Connect / gRPC-Web 形态仅在 Java 内核与 E1 实验验证** | SDK 只覆盖 gRPC 兼容形态（`application/dubbox+proto`） | 登记为 P2 范围声明（spec §8.1 覆盖边界已声明） |

## 3. 核对方法

| 项 | 命令 / 锚点 |
|---|---|
| Java | `dubbox-core/src/main/java/dev/dubbox/core/{CallContext,Budget,DubboxException}.java`、`dubbox-core/src/main/java/dev/dubbox/core/gov/GovernedClient.java`、`dubbox-transport-http/src/main/java/dev/dubbox/transport/{HttpClientTransport,H2ClientStream}.java` |
| Go | `sdks/go/client.go`（`Client.{Unary,Stream,NewStreamContext,Call}`、`ClientStream`、`ErrorFrom`、`ParseGrpcStatus`） |
| TS | `sdks/typescript/src/index.ts`（`DubboxClient.{unary,stream,newStream,call}`、`ClientStream`、`errorFrom`、`grpcStatusFrom`） |
| Rust | `sdks/rust/src/lib.rs`（`Client::{unary,stream,call,new_stream}`、`ClientStream`、`error_from`、`parse_grpc_status`）、`sdks/rust/src/budget.rs` |
| Go budget | `sdks/go/budget.go`、`sdks/go/budget_test.go`（golden 逐字节 + 4 cause） |
| TS budget | `sdks/typescript/src/budget.ts`、`sdks/typescript/test/budget.test.ts`（golden 逐字节 + 4 cause） |
| 测试数 | Java 332/332；Go `go test ./...` 34 PASS + 1 SKIP（+2 budget）；TS `node --test` 40 pass + 1 skipped（+3 budget）；Rust `cargo test` 26 pass |

## 4. 结论与建议

- **GA 门槛角度**：四语在「调用信封 + 流式 + 错误归一化 + 幂等键 + 预算令牌验签 + 两套 fuzz」上**已全部对等**；治理链（Resolver/Balancer/RetryBudget/ledger/telemetry）仅 Java 内核、三 SDK 不做属设计边界（Policy = Out-of-process，sdk 只做信封）。
- **剩余可选**：schema-hash 自动计算（四语一致未做）、HTTP/3 形态（仅附录 A 契约 + Java `dubbox-transport-h3` 模块登记）。
- 本表与 `ROADMAP-NEXT.md` 主题 19 残余项对应：② 的结论即本表；① `ProtoJson` 官方对照（`ProtoJsonOfficialDiffTest` 7 用例）与 ③ 官方 MCP/A2A 客户端互操作（`experiments/official-agent-interop/`，各 7/7 通过）均已闭环，见 `P19-RESULTS.md`。
