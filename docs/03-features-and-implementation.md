# 03 · 功能与实现地图

> 本篇回答"现在有什么、在哪里、行为契约是什么、怎么验证、边界在哪"。  
> 行为规范以 `../spec/dubbox-1.md` 为准；实现数字取自 2026-12-26 的 `main`（spec 0.9 修订后）。

## 3.1 能力总览

| 能力域 | 主要模块 | 状态 | 验证入口 |
|---|---|---|---|
| Dubbox/1 协议规范 0.9 | `spec/` | ✅ 已交付 | `validate.py`（28 用例 + 2 黄金帧 + 4 预算向量 ALL PASS）+ `compliance_check.py`（61/61 covered）；`runner.py` 28/28 |
| 规范↔实现符合性矩阵 | `spec/compliance.json`、`spec/conformance/compliance_check.py` | ✅ 已交付 | `compliance_check.py --list`；`scripts/ci.sh` 步骤 2 |
| 控制面预算令牌签发 / 密钥轮换 | `dubbox-controlplane` | ✅ 已交付（spec 0.8 §5.1/§5.2） | 16 测试 + 端到端封闭演练（`RotationDrillTest`） |
| 规范洁净室复现（中立执行器 22/22） | `spec/conformance/{echo.proto,echo.pb,runner.py}`、`experiments/p12-cleanroom/` | ✅ 已交付（隔离代理；真人复验待做） | `experiments/p12-cleanroom/run.sh`、`SPEC-GAPS.md`（25 条） |
| 官方 MCP/A2A 客户端互操作 | `experiments/official-agent-interop/`（官方 MCP TS SDK 1.32.3 / A2A JS SDK 1.3.0） | ✅ 已交付（各 7/7；修 Agent Card `preferredTransport` 缺陷） | `experiments/official-agent-interop/run.sh`、`../P19-RESULTS.md` §3 |
| 薄内核（信封校验、调用、一次尝试状态机、错误模型） | `dubbox-core` | ✅ 已交付 | `EnvelopeValidatorTest`、`CallTest`、`BudgetTest` |
| Protobuf 编解码与 schema-hash | `dubbox-codec-proto` | ✅ 已交付 | `ProtoTest`、`SchemaHashTest` |
| HTTP/2 传输（服务端 + 客户端 + gRPC 兼容 + 流式 + 流控） | `dubbox-transport-http` | ✅ 已交付 | `ConformanceTest`、`StreamingIntegrationTest`、`DuplexStreamTest`、`FlowControlTest`、`GrpcCompatTest`、`H2HardeningTest` |
| HTTP/2 抗 DoS 限额（并发流/头块/帧率/请求体/入站队列/HPACK 协商） | `dubbox-transport-http` | ✅ 已交付（规范 0.4 / 0.7） | `H2HardeningTest` 11 用例 + `experiments/h2-dos/` 8 类攻击 before/after |
| 客户端直连 TLS/ALPN h2（`H2TlsClient`，绕开 JDK HttpClient） | `dubbox-transport-http` | ✅ 已交付（主题 14；bench-host 复核） | `H2TlsClientTest` 10 用例；`../P14-RESULTS.md`、`../P20-RESULTS.md` §1 |
| 治理执行点（Resolver、3 均衡器、RetryBudget、PolicyCache LKG、QPS 限额、PolicyEngine SPI） | `dubbox-core/gov` | ✅ 已交付 | `BalancerTest`、`RetryBudgetTest`、`PolicyCacheTest`、`GovernedClientTest`、`QpsLimiterTest`、`PolicyEngineTest`、`LocalPolicyEngineTest` |
| xDS delta 客户端（策略 + EDS 端点） | `dubbox-resolver-xds` | ✅ 已交付 | `XdsPolicyClientTest`、`XdsEndpointClientTest` + E5/EDS 演练；真实 istiod 1.24.2 联调（`../P21-RESULTS.md`） |
| 调用账本与遥测（JSONL、异步批量、采样、OTLP HTTP/gRPC、Prometheus） | `dubbox-core/gov`、`dubbox-telemetry-otel`、`dubbox-telemetry-otel-grpc` | ✅ 已交付 | `AsyncCallLedgerTest`、`AsyncSinksTest`、`OtlpHttpTelemetrySinkTest`、`OtlpGrpcTelemetryTest`、`PrometheusTelemetrySinkTest` + bench-host 真实 otelcol 联调 |
| mTLS / SPIFFE principal 注入 | `dubbox-transport-http`、`dubbox-core/gov` | ✅ 已交付 | `GovernanceIntegrationTest` |
| 流式（client-stream / server-stream / bidi / 全双工 / 取消 / deadline） | `dubbox-transport-http`、`dubbox-core`、Go/TS SDK | ✅ 已交付 | `DuplexStreamTest`、conformance 4 个流式用例、Go/TS `ClientStream` |
| 四语言 SDK 与一致性（Java / Go / TS / Rust） | `sdks/go`、`sdks/typescript`、`sdks/rust`、Java 客户端 | ✅ 已交付 | conformance 28 用例；Go 34 PASS + 1 SKIP、TS 40 pass + 1 skipped、Rust 26 pass；四语能力对等表见 `SDK-PARITY.md`；Rust 第二服务端 `dubbox-server`（`runner.py` 28/28） |
| 差分 fuzz 与 wire fuzz | `spec/conformance/wire_fuzz.py`、`scripts/fuzz.sh` | ✅ 已交付 | CI 步骤 7/8；两套 1000 例差分 0 差异 |
| schema registry 与兼容性门禁 | `dubbox-schema-registry`、`spec/registry.json` | ✅ 已交付 | `SchemaRegistryTest` 9 用例；`ci.sh` 步骤 3 |
| Agent 原生（MCP tools / A2A Card / MCP stdio / Streamable HTTP / A2A 任务协议） | `dubbox-agent` | ✅ 已交付 | `AgentViewsTest`、`McpServerTest`、`McpHttpServerTest`、`A2aServerTest`、`DescriptorSchemaTest`（共 37） |
| 迁移桥（Dubbo 2.7 泛化 / Dubbo 3.3 Triple 直连 + 反向入站） | `dubbox-bridge-dubbo`、`dubbox-bridge-dubbo-triple` | ✅ 已交付 | 8 + 33 测试；真实 2.7.18 / 3.3.8 provider 直连 + 真实 3.3.8 consumer 反向 |
| WASM 策略沙箱 | `dubbox-wasm-interceptor` | ✅ 已交付（可选模块，装配接口 `H2Server.interceptor(...)`；主题 17 补 9 处失败关闭 + 恶意模块矩阵 13 + fuzz 2） | `WasmExtendedTest` 14 + `WasmInterceptorTest` 7 + `WasmMalformedModuleTest` 13 + `WasmFuzzTest` 2（共 36） |
| 冷启动 / 体积 / native-image 实验 | `experiments/e7-coldstart` | ✅ 结论已出（含负结论） | `../p10-results/P10-RESULTS.md` |
| HTTP/3 形态 | `dubbox-transport-h3`（仅映射契约） | ⏳ 设计保留，未实现传输 | 规范附录 A（资料性）+ `H3Mapping` 3 测试 |

> 说明：`dubbox-transport-http3` 在白皮书里是规划中的可选 artifact，当前仓库**没有**该模块；不要把规范中的 h3 描述当成已实现能力。

## 3.2 内核结构（三模块 + 关键类）

### `dubbox-core`（2,788 行）

| 类 / 包 | 职责 |
|---|---|
| `EnvelopeValidator` | 校验 8+2 个信封头，产出 `DubboxException` 对应的 `DUBBOX_*` reason；快路径（deadline / schema-hash 直取） |
| `CallContext` / `Call` / `Client` / `Server` | 一次调用的上下文与状态机；deadline、幂等键、budget、tenant、intent；信封构造 |
| `Budget` | `dubbox-budget` v1 令牌解析、HMAC 验签、`calls/bytes/cost/depth` 扣减 |
| `DubboxException` | 两层错误模型（reason ↔ gRPC code ↔ HTTP 映射 + metadata + fix_hint）；两个限额工厂（`messageTooLarge` / `rateLimited`） |
| `DuplexStreamHandler` / `StreamHandler` / `StreamSink` | 流式生命周期（`onStart/onMessage/onHalfClose/onCancel`）与出站接口（`send/end/endWithError/isCancelled`） |
| `Interceptor` | 4 个钩子：`onRequest/onResponse/onError/onBudgetExhausted` |
| `TelemetrySink` | 只发射、不阻塞热路径的指标接口 |
| `gov/GovernedClient` | 客户端治理执行点：信封构建 → schema hash → 预检 `max_message_bytes` → PolicyEngine → resolver/balancer → transport；重试预算；ledger/telemetry；拦截器链 |
| `gov/Resolver`、`StaticResolver`、`EndpointSet`、`Endpoint` | 端点集抽象与静态解析 |
| `gov/PickFirstBalancer`、`RoundRobinBalancer`、`EwmaLeastLoadedBalancer` | 3 个内置均衡器 |
| `gov/RetryBudget` | 10×1 秒滑动窗口，`retries+1 ≤ calls × ratio`；无锁实现 |
| `gov/PolicyCache`、`PolicySource`、`PolicySnapshot`、`MethodPolicy` | 策略快照、版本单调、LKG 原子落盘/加载 |
| `gov/QpsLimiter` | 方法 × principal 令牌桶，拒绝不排队 |
| `gov/PolicyEngine`、`SnapshotPolicyEngine`、`LocalYamlPolicyEngine`、`OpaPolicyEngine`、`CedarPolicyEngine`、`HttpPolicyEngine` | 策略评估点 SPI 与本地 YAML / OPA / Cedar 适配；默认 fail-closed |
| `gov/CallRecord`、`CallLedger`、`JsonlCallLedger`、`AsyncCallLedger`、`AsyncJsonlCallLedger` | 审计记录（元数据 + payload 哈希，不落原文）；异步批量账本 |
| `gov/JsonlTelemetrySink`、`SamplingJsonlTelemetrySink` | 指标发射（采样；错误类 100% 保留） |
| `gov/SpiffePrincipals` | 从对端证书 SAN URI 取 `spiffe://…` 作为 principal |

### `dubbox-codec-proto`（124 行）

Protobuf 编解码（3 种形态共用消息模型）、`SchemaHash`（descriptor 的 SHA-256 小写 hex）、JSON 映射基础。依赖仅 `protobuf-java`。

### `dubbox-transport-http`（3,959 行）

| 类 | 职责 / 关键实现 |
|---|---|
| `H2Server` | 用 JDK `ServerSocket` + SSLEngine 手写 HTTP/2 服务端：帧解析、HPACK 解码、连接级/流级接收窗口、流状态机、deadline、RST_STREAM 取消、信封校验、策略限额、拦截器钩子、ledger/telemetry；`>16 KiB` 响应分片直写；`≤16 KiB` 热路径 HEADERS+DATA 单次 write；gRPC 兼容 content-type 与 trailers；抗 DoS 限额（SETTINGS `MAX_CONCURRENT_STREAMS=100`、`MAX_HEADER_LIST_SIZE=16384`，`CONTINUATION` 重组，头数量 128 / 头块 16 KiB，RST/PING 每秒 100 帧，默认 4 MiB 单消息不依赖 `PolicySource`，连接级请求体累积 8 MiB，全双工入站队列 256 条） |
| `Hpack` / `Huffman` | HPACK 编解码与 Huffman（12-bit 查表解码）；静态索引响应头（`content-length` 等）；每连接一个 Hpack 实例 |
| `HttpClientTransport` | 客户端：JDK `HttpClient` HTTP/2 + mTLS，按线程绑定连接池（默认 4，`-Ddubbox.http.pool`），prepared request 复用，自定义 `BodySubscriber<byte[]>` 按 content-length 精确分配；`parseGrpcStatus` / `wireError` 容错读取（规范 §4.4.1） |
| `GrpcH2Client` | 轻量 gRPC 兼容 unary 客户端（h2c prior-knowledge、单连接多路复用、复用 `Hpack`、连接级发送窗口、1 GiB 流级接收窗口）；用于 3.3 Triple 桥，>32 KiB 回落 JDK HttpClient |
| `ConformanceServer`、`KernelBench`、`GovernanceBench`、`GovernanceFlagBench`、`RawH2Client` 等 | 一致性服务端与基准/测试脚手架（`RawH2Client` 是原始帧客户端，用于流控/线协议测试） |

## 3.3 协议规范与一致性资产（P-1）

> 规范当前 **0.9**；0.5 洁净室契约、0.6 A 组设计决策、0.7 B 类工程残余、0.8 控制面签发/轮换、0.9 WASM 宿主 ABI 附录 B。

| 资产 | 内容 |
|---|---|
| `spec/dubbox-1.md` | 规范 0.9：范围、三种形态、信封头与固定判定优先级（§3 规则 5）、两层错误模型与 21 条 reason 注册表、策略限额执行语义（§4.5，含 GA-03 统一容差）、§2 抗 DoS 默认限额（0.4）、§5 预算令牌 `v1;…;exp=…;kid=…;sig=HMAC-SHA256`（±30s、fail-closed、`DUBBOX_BUDGET_INVALID`）、§6.1 幂等重放契约（`dubbox-idempotent-replay`、`DUBBOX_IDEMPOTENCY_CONFLICT`）、写方法注解 `@dubbox: method-kind=write`、固定 schema-hash 口径（整份 FileDescriptorSet 字节 SHA-256）、§8 覆盖边界与验证锚点、资料性附录 A HTTP/3、gRPC/Connect 互操作与迁移桥要求；0.7–0.9 修订（HPACK 动态表/头合法性/入站队列/进程限额、§5.1/§5.2 控制面签发与密钥轮换、附录 B WASM 宿主 ABI）、变更记录 |
| `spec/schema/envelope-headers.schema.json` | 信封头集 JSON Schema（draft 2020-12） |
| `spec/schema/error-body.schema.json` | 错误体 JSON Schema（reason ↔ 基础码 ↔ HTTP 联动） |
| `spec/conformance/cases.json` | 28 个规范性用例：unary 成功、写+幂等重放、6 类信封违例、策略拒绝、预算超限重复、预算/策略限额（413 / 429）、bridge 坏请求、流式 4 用例（client-stream / full-duplex / cancel / deadline）、wire 控制字符拒绝（`wire_ctrl_char_rejected`），0.6 新增判定优先级 2 例、预算验签/过期 2 例、幂等重放/冲突 2 例（`idempotent_replay_ok` / `idempotency_conflict`）；0.5 补齐执行器字段，0.6 对齐预算令牌新文法与 `IdempotentWrite` |
| `spec/conformance/proto/dubbox/conformance/v1/echo.proto` + `echo.pb` + `build_echo.sh` | 唯一规范契约 descriptor set（`echo.pb` 6,425 B，schema-hash `8a43d88a…`，已登记 `registry.json`）；0.6 新增 `IdempotentWrite` 与 `@dubbox: method-kind=write` 注解 |
| `spec/conformance/golden/` | 2 个黄金帧（68 字节 unary gRPC 帧逐字节比对）+ `budget-vectors.json`（0.6：固定测试密钥 `kid=k1` 的 valid / expired / bad_signature / unknown_kid 向量） |
| `spec/conformance/validate.py` | 夹具自检（含 `accept_stream`、`client_reject` 契约与 0.6 预算令牌向量重算；需 `jsonschema`） |
| `spec/conformance/runner.py` | 仅 Python 标准库的中立执行器（HTTP/2 + HPACK/Huffman + 流控），对 Java 参考实现 **28/28 PASS**（0.6 新增优先级、预算负向量、幂等重放/冲突）；0.5 时点对洁净室 Node server 22/22 |
| `spec/compliance.json` + `spec/conformance/compliance_check.py` | 规范↔实现符合性矩阵（61 条，覆盖规范全部 52 行 MUST/MUST NOT；spec 0.8 后 61/61 covered，C37–C61）与门禁脚本 |
| `spec/conformance/wire_fuzz.py` / `fuzz.py` / `fuzz_diff.py` | 固定种子差分 fuzz 生成器 / 运行器 / 三语言 diff；0.6 起 fuzz 合法 `dubbox-budget` 使用固定测试密钥签发并含 `budget_invalid` 变异 |
| `spec/registry.json` | schema registry：登记 `shop.v1.OrderService`、`inventory.v1.InventoryService` 与 Echo 服务的 `schema-hash` 与方法签名 |
| `scripts/ci.sh` | 11 步门禁：spec 夹具 → 符合性矩阵 → Java 全量测试 → registry 门禁 → Go → TS → wire fuzz（四语）→ 信封 fuzz（四语）→ Rust SDK → Rust 服务端 → WASM 恶意模块 fuzz |

**规范先行的工作方式**：任何语言实现都必须通过同一份 `cases.json`；规范改动必须同步夹具与 Schema，且以规范为准修订夹具。P12 洁净室（隔离代理仅读 `spec/`，用 Node 标准库实现 `experiments/p12-cleanroom/server.mjs`）通过中立 `runner.py` 22/22，并产出 25 条规范缺口（16 已修 / 4 文档待修 / 5 需设计决策，见 `../experiments/p12-cleanroom/SPEC-GAPS.md`）；真正"未参与设计的工程师 1 天内写出互通 server"仍需真人复验（GA-24，见 05 文档）。

## 3.4 治理与可观测（P1）

- **mTLS + SPIFFE**：服务端 `setNeedClientAuth(true)`，TLS 1.3 + ALPN h2；`SpiffePrincipals` 从对端证书 SAN URI 取 `spiffe://…`；应用层自设 `dubbox-principal` 被 `DUBBOX_PRINCIPAL_CLIENT_SUPPLIED` 拒绝；集成测试断言 handler 看到的 principal 与 Call Ledger 落值一致。
- **RetryBudget**：`10 × 1s` 滑动窗口，默认 ratio 10%，策略可覆盖；仅对 `error.retryable() && （安全方法或带幂等键的写） && grpc 码在策略 retryableCodes` 重试；全抖动退避且受 deadline 约束。
- **PolicyCache LKG**：版本严格递增、stale 拒绝计数；属性格式原子写盘；重启加载；损坏回落默认。
- **xDS delta 客户端**（`dubbox-resolver-xds`）：
  - 策略：ADS `DeltaAggregatedResources`，resource `default`，type `dubbox.policy.v1.DubboxPolicy`，ACK/NACK error_detail；实测 v1→v2 热更新、stale NACK、LKG 落盘/重启恢复、`kill -9` 控制面后 fail-static 与后台重连。
  - 端点：`type.googleapis.com/envoy.config.endpoint.v3.ClusterLoadAssignment` → `EndpointSet`（zone / 权重 / 健康映射），`removed_resources` 清空端点（下线语义，不保留 LKG），可直接驱动 `GovernedClient`。
- **策略限额**：`DUBBOX_MESSAGE_TOO_LARGE`（8/413）、`DUBBOX_RATE_LIMITED`（8/429）及判定顺序；客户端预检 + 服务端执行；`PolicyLimitsIntegrationTest` 实测 64 放行/65 拒、10 qps 第 11 拒（`retry_after_ms=100`）退避 150 ms 后恢复、指标发射。
- **Call Ledger**：双端记录 method / principal / tenant / intent / delegation_sha256 / schema_hash / budget_id / attempts / endpoint / status / grpc_code / latency_us / request_bytes / request_sha256 / policy_id；**不落 payload 原文**。
- **OTel 指标**：`rpc.dubbox.client.duration`、`rpc.dubbox.server.duration`、`rpc.dubbox.retry.budget.remaining`、`rpc.dubbox.budget.exhausted`、`rpc.dubbox.policy.denied`、`rpc.dubbox.rate.limited`、`rpc.dubbox.message.too.large`；属性 `rpc.method`、`status`、`rpc.grpc.status_code`；可选 OTLP/HTTP JSON 与 OTLP/gRPC 导出。
- **真实联调**：bench-host 上 `otel/opentelemetry-collector-contrib:0.116.1` 收到 20 指标点 / 4 spans / 4 logs，`metrics_failed_exports=0`、`traces_failed_exports=0`。
- **离线影子流量演练**：`experiments/shadow-drill/` 主服务同步返回 + 同请求异步镜像到影子 Dubbox（启用 `max_message_bytes=256` + Ledger）；15 s × 100 QPS 实测 1,501 请求，主 1,501 成功，影子 1,469 成功 + 32 次 413（预期 2% 超限），0 不一致、0 镜像错误。

## 3.5 流式、流控与大包（P3）

- **大包响应路径**：服务端 `>16 KiB` 按 `hdr9 + body[off,n]` 分片直写（不再整包拷贝进临时缓冲），`≤16 KiB` 保持 HEADERS+DATA 单帧单 write；客户端自定义 `BodySubscriber<byte[]>` 首包按 `content-length` 精确分配、`onNext` 直接拷贝；`Hpack.responseHeaders(content-length)` 静态索引拼装。
- **HTTP/2 发送流控**：连接级 + 流级窗口（初始 65535，`WINDOW_UPDATE` 增量，`SETTINGS_INITIAL_WINDOW_SIZE` 对已开流生效）；每流 `OutStream` 队列 + `ready` 轮转 + 惰性写线程（单次持锁 ≤8 帧 / 128 KiB）；流级背压水位 1 MiB；接收窗口初始 1 MiB 并按 DATA payload 记账补回。`FlowControlTest` 4 用例（流窗口为 0 后恢复、连接窗口跨流上限与恢复、轮转交错、小响应插队）。
- **全双工与取消/超时**：`DuplexStreamHandler` 生命周期 + `StreamState` 状态机 + 入站事件队列；`RST_STREAM(CANCEL)` 标记取消、中断 handler、触发 `onCancel`、取消 deadline 定时器、回收流与出站队列；取消后 `send` 抛 `IOException`、不再写 trailers；`grpc-timeout`（H/M/S/m/u/n，1–8 位）与 `dubbox-deadline` 取更严格者，缺失时按 `grpc-timeout` 补齐 deadline；到期发 `DEADLINE_EXCEEDED(4)` trailers 并中断；服务端提前结束且客户端未半关闭时发 `RST_STREAM(NO_ERROR)`。
- **gRPC 兼容互操作**：请求 `content-type` 以 `application/grpc` 开头时响应同型 content-type；unary 成功为 `HEADERS + DATA + trailers(grpc-status: 0)`；错误 trailers-only 亦带 gRPC content-type。真实 **gRPC-Java 1.66.0** 与 **gRPC-Go 1.66.0** 对 256 KiB / 1 MiB / 4 MiB × unary / client-stream / server-stream / full-duplex + 250 ms deadline 全部 PASS。
- **流式吞吐**：与 grpc-java 1.66.0 同客户端同轮对照，4 KiB 93.8%、64 KiB 92.0%、1 MiB 102.8%（MB/s 中位）；取消资源释放实测 1.9–3 ms（验收 ≤100 ms）。

## 3.6 多语言 SDK 与差分测试（P2 / P9）

| 语言 | 位置 | 依赖 | 能力 |
|---|---|---|---|
| Java | `dubbox-core` / `dubbox-transport-http` | JDK（+ codec 的 protobuf-java） | unary、流式服务端、GovernedClient 治理链、拦截器；**B4 已补齐公开 streaming API**（`ClientStream` / `StreamClient` / `H2ClientStream`，h2c + TLS ALPN h2，`JavaClientStreamTest` 5 用例） |
| Go | `sdks/go` | 仅标准库（`crypto/tls` + `net/http` HTTP/2），`go.mod` 无 require | `Unary`、`Stream`、`NewStream/NewStreamContext`（`Send/CloseSend/Recv/Cancel/Close/GrpcCode`）；零依赖错误映射；`DUBBOX_CONFORMANCE_TARGET` 跨主机模式；`cmd/fuzzdiff` |
| TypeScript | `sdks/typescript` | `node:http2`（零第三方） | `unary`、`stream`、`newStream`（`ClientStream.send/end/cancel/recv/response`）；跨主机开关；`tools/wire_diff.ts` |
| Rust | `sdks/rust` | `h2 0.4` + `tokio` + `rustls 0.23`（SDK 侧依赖；`Cargo.lock` 随仓库） | `unary`、`stream`、`new_stream`（`send/close_send/recv/response_headers/grpc_code/cancel/close`）、`call`；`budget::parse`（HMAC-SHA256 验签，golden 向量逐字节）；`dubbox-wire-diff` / `dubbox-fuzz-runner`；conformance 18 + 单元 8 |

四语言共同遵守的读取口径（规范 §4.4.1）：畸形 `grpc-status` → `unknown(2)`、非法 `retry_after_ms` → 0、`retryable` 严格小写 `true`、空 `dubbox-error-code` → `DUBBOX_INTERNAL`、空 `grpc-message` → `"error"`、details 同名多值合并、`MESSAGE_TOO_LARGE` → HTTP 413；**不得抛未受检异常**。

差分测试资产（两套互补，均固定种子、可复现）：

1. **信封差分 fuzz**（`spec/conformance/fuzz.py` + `scripts/fuzz.sh`）：1000 例固定种子，`ok=645, error=355, diffs=0`；修复前发现 HTTP/2 头值控制字符/非 ASCII 三语言口径分叉（RFC 9113 §8.2.1 严格 ASCII：仅 `0x09` 与 `0x20–0x7e`），固化为 `cases.json` 第 22 用例 `wire_ctrl_char_rejected`。**Rust runner 已接入**（`scripts/fuzz.sh` 自动追加 `--rust`；200 例 `diffs=0`）。
2. **wire 差分 fuzz**（`spec/conformance/wire_fuzz.py`）：1000 例固定种子（20261224），修复前 Java 587/1000 偏差（449 例 `NumberFormatException`）、Go 434/1000（360 例 fail-open）、TS 447/1000；修复后 oracle 偏差 0、跨语言差异 0；**四语言（java/go/ts/rust）60 例 `oracle 偏差=0 跨语言差异=0`**；H2Server 服务端 wire fuzz 200 条畸形连接不崩不挂。

CI 门禁 11 步（fuzz 为步骤 7/8，Rust SDK 步骤 9，Rust 服务端步骤 10，WASM fuzz 步骤 11）：PR 默认 50 例，nightly `WIRE_FUZZ_N=1000` / `DUBBOX_FUZZ_COUNT=1000`。

## 3.7 Schema registry 与 Agent 生态（P2）

### `dubbox-schema-registry`（621 行）

descriptor set → `schema-hash` 注册/校验；方法签名漂移检测；breaking 门禁（方法删除、streaming 变化、类型变化、字段删除/编号/名称/类型/repeated 变化、枚举值删除）；注释 lint（service / method / 字段必填）；`RegistryCli` 提供 `verify` / `lint` / `check` 子命令；零第三方依赖（复用 agent 的 descriptor 解析）。`spec/registry.json` 登记两个示例服务。边界：文件型 JSON，不含服务发现/签名/权限；`reserved`、oneof 语义、packed 编码变化未覆盖。

### `dubbox-agent`（2,144 行，预算 ≤2,500）

| 组件 | 职责 |
|---|---|
| `DescriptorSchema` | `FileDescriptorSet` → service/method/field + `SourceCodeInfo` 注释（不依赖 protobuf-java） |
| `AgentViews` | 每个 unary 方法生成 1 个 MCP tool；流式跳过并计数；注释 lint（缺注释阻断）；工具名 `shop_v1_OrderService_GetOrder`、`x-dubbox-method=/shop.v1.OrderService/GetOrder`、`x-dubbox-method-kind` 标注 read/write |
| `AgentGen` CLI | descriptor → `mcp-tools.json` + `agent-card.json`（与 E4 Go 实验产物 canonical JSON 一致，仅多 `x-dubbox-method-kind`） |
| `McpServer` | MCP stdio JSON-RPC 2.0：`initialize` / `ping` / `tools/list` / `tools/call` → 内核信封调用；写方法由宿主生成 `dubbox-idempotency-key` |
| `McpHttpServer` | MCP Streamable HTTP（2025-06-18）：POST JSON / SSE、`Mcp-Session-Id`、通知 202、GET 405、批量 400、DELETE 终止 |
| `A2aServer` | A2A Agent Card、`message/send`、`message/stream`(SSE)、`tasks/get`、`tasks/cancel`、Task 状态机 |
| `Json` | 最小 JSON 解析与输出（pretty / compact / canonical） |

边界：只暴露 unary；参数映射仅标量 / 枚举 / repeated 标量（无嵌套 message、无 float/double）；枚举按声明顺序编号；不提供 MCP resources/prompts。Agent Card `preferredTransport=JSONRPC`（A2aServer 走 JSON-RPC 2.0；官方 A2A JS SDK 互操作后修正，`../P19-RESULTS.md` §3）。

## 3.8 迁移桥（P2.8 / P7）

### `dubbox-bridge-dubbo`（2.7 泛化桥，414 行）

Dubbox/1 JSON 请求 → Dubbo 2.7.18 `GenericService.$invoke`；后端异常补全为结构化错误体（timeout/transport → `DUBBOX_UNAVAILABLE` 14/503 retryable，biz → `DUBBOX_INTERNAL` 13/500），桥端点非法请求 → `DUBBOX_BRIDGE_BAD_REQUEST`（3/400）。8 个测试，含真实 Dubbo 2.7.18 provider 直连。已知边界：只做 Dubbox→Dubbo 2.7 方向；若主机网卡地址异常（如变为 169.254.x.x）Dubbo 2.7 导出会超时，这是环境问题而非代码回归（已在 05 文档说明）。

### `dubbox-bridge-dubbo-triple`（3.3 直连桥，1,067 行）

| 文件 | 职责 |
|---|---|
| `TripleBridge` | `Handler`，挂 `H2Server.registerBridge`；JSON → protobuf `DynamicMessage`，调用下游 gRPC 兼容 Triple |
| `ProtoSchema` | `.protoset` → `FileDescriptorSet` 服务/方法解析 |
| `ProtoJson` | JSON ↔ `DynamicMessage`（标量 / bytes / int64 / repeated / map / enum；含无转义快路径） |
| `GrpcTripleClient` / `GrpcH2Client` | h2c 轻量客户端（use 内核 `GrpcH2Client`；https 回落 JDK HttpClient） |
| `TripleErrors` | 16 条错误码矩阵（见下表） |
| `TripleBridgeServer` | CLI |

**错误矩阵（对真实 Dubbo 3.3.8 Triple 实测校准）**：

| 下游 grpc-status / 条件 | DUBBOX reason | grpc / http | retryable | details.cause |
|---|---|---|---|---|
| 3 INVALID_ARGUMENT | `DUBBOX_BRIDGE_BAD_REQUEST` | 3 / 400 | false | invalid_argument |
| 4 DEADLINE_EXCEEDED；本地 `grpc-timeout` 到期 | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | timeout |
| 5 NOT_FOUND、12 UNIMPLEMENTED | `DUBBOX_UNKNOWN_METHOD` | 5 / 404 | false | unknown_method |
| 7 PERMISSION_DENIED、16 UNAUTHENTICATED | `DUBBOX_POLICY_DENIED` | 7 / 403 | false | denied / unauthenticated |
| 8 RESOURCE_EXHAUSTED | `DUBBOX_RATE_LIMITED` | 8 / 429 | true（100ms） | resource_exhausted |
| 2 UNKNOWN（Dubbo 3.3 业务异常）、13 INTERNAL | `DUBBOX_INTERNAL` | 13 / 500 | false | biz |
| 14 UNAVAILABLE、连接失败 / GOAWAY / RST_STREAM | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | transport |
| 1 CANCELLED | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | cancelled |
| 6/9/10/11/15 等未归类 | `DUBBOX_INTERNAL` | 13 / 500 | false | grpc_<n> |
| 坏响应（非 gRPC 帧 / 压缩标志） | `DUBBOX_INTERNAL` | 13 / 500 | false | bad_response |

已实测直连真实 Dubbo 3.3.8 Triple provider：echo、空消息、业务异常（grpc 2 UNKNOWN → `DUBBOX_INTERNAL`）、未知方法（12 → `DUBBOX_UNKNOWN_METHOD`）、mTLS H2Server 桥端到端；反向：真实 Dubbo 3.3.8 consumer（`ReferenceConfig<BridgeEcho>` 经 `tri://`）调 Dubbox `H2Server` 7 用例（`../P18-RESULTS.md`）。已知 Dubbo 3.3 行为：未知方法/未知服务均为 `12 UNIMPLEMENTED`；`grpc-message` 百分号编码；trailers-only 错误在响应头即可见。

边界：`GrpcH2Client` 为原型级（h2c 或 TLS+ALPN h2、unary、单连接；单请求 >32 KiB 回落 JDK HttpClient；响应单消息 >1 GiB、CONTINUATION、压缩响应不支持）；JSON↔protobuf 为 proto3 常规字段子集（无 Any / oneof 特判 / proto2 group / 扩展，WKT 未支持）；反向桥 `TripleInboundBridge` 仅 unary；注册中心发现（ZK/Nacos）未做。

## 3.9 WASM 策略沙箱（P2.9 / P8 / 主题 17，`dubbox-wasm-interceptor`，1,441 行）

- 零第三方依赖的解析/编译/栈式解释器；**解析期一次预扫描**建立跳转表（`blockEnd / ifFalseJump / elseJump / afterBlockType / blockArity`）并校验全部指令，不支持即拒绝（fail-closed）。
- 指令集：`block/loop/if/else/br/br_if/br_table/return/call/select`、线性内存（data 段 + i32/i64 load/store + memory.size/grow，上限 256 页 = 16 MiB）、`i64`、`global`、符号扩展、无符号比较/乘除移位。
- 宿主只读 ABI：`import "dubbox"` 提供 `method_len/method_byte`、`principal_len/principal_byte`、`header_count/header_len/header_byte`（按字节读、不拷贝进 guest 内存；越界 -1）；未知 import → 陷阱 → `DUBBOX_INTERNAL`。
- 燃料预算：每次 invoke 重新计数，默认 100,000 步（可配），超限 `FuelExhaustedException` → `DUBBOX_INTERNAL`（失败关闭）；调用深度上限 64。
- 缓存：`parseCached` 按模块 SHA-256 缓存解析产物（有界 64 条）。
- 互操作：真实 Rust `wasm32-unknown-unknown` 策略模块 2 个（`policy_body.wasm` 322 B、`policy_host.wasm` 575 B，源码在 `experiments/wasm-policy/`）allow/deny + 宿主 ABI 判定通过。
- 性能：单次判定 75.8 ns（合成）/ 93.2 ns（Rust 策略）/ 211.3 ns（宿主 ABI）——满足 <1 µs。
- 边界：不支持 f32/f64、table/`call_indirect`、SIMD/atomics、多值块、bulk-memory/reference-types、start 段（解析期拒绝）；线性内存/global 是模块实例状态，策略模块必须无状态；未测 TinyGo；`H2Server.interceptor(...)` 钩子由 `GovernanceFlagBench interceptor` 装配验证（单一 `Interceptor` 实例），内核未默认装配拦截器（零开销路径保持）。

## 3.10 测试矩阵与当前门禁状态

| 层 | 规模 / 状态（2026-12-26，spec 0.9 / 主题 14–19 收尾） |
|---|---|
| 规范夹具 | 28 用例 + 2 黄金帧 + 4 预算向量 + 控制面 API schema 自检，ALL PASS；符合性矩阵 **61/61 covered** PASS（52 行 MUST 全覆盖）；`runner.py` 28/28 PASS |
| 洁净室 | 隔离代理 Node 标准库 server `runner.py` **22/22 PASS**（0.5 时点）；Java 参考实现同 runner 22/22 PASS；`SPEC-GAPS.md` 25 条 |
| Java 单元/集成测试 | **364 / 364**（14 个 Maven 子模块 + 根 POM，`mvn -B test` 全 BUILD SUCCESS；Zulu JDK 25.0.3 实跑；本地 3 个真实 ZK/Nacos 用例 skip，bench-host 全绿） |
| Go SDK | **34 PASS + 1 SKIP**（fuzz 未设环境变量时 Skip）；conformance 含 0.6 新增 6 用例全绿 |
| TypeScript SDK | **40 pass + 1 skipped**（conformance 28 + sdk 9 + budget 3 + fuzz skip 1；`node --test test/*.test.ts`） |
| Rust SDK | **26 pass**（conformance 18 + 单元 8；`cargo test`，自拉 Java `ConformanceServer`） |
| Rust 服务端 | **28/28 PASS**（`dubbox-server` × 中立 `runner.py`，明文 h2c；Rust 客户端对其 mTLS 18/18） |
| Go SDK（预算补齐） | 新增 `ParseBudget`（2 测试）；Go 测试 34 PASS + 1 SKIP |
| CI 门禁 | `scripts/ci.sh` **11/11 PASS**（含 nightly fuzz=1000）；`scripts/nightly.sh` **3 PASS + 1 SKIP**（CI 11/11 + 30 s soak + shadow dry-run；真实影子流量 SKIP 待业务环境） |
| 外部互操作 | gRPC-Java 1.66.0 / gRPC-Go 1.66.0 全 PASS（含 4 MiB）；真实 Dubbo 3.3.8 Triple provider + consumer 双向、Dubbo 2.7.18 provider 直连；真实 otelcol 0.116.1 端到端；真实 Istio 1.24.2（istiod delta ADS/EDS）；官方 MCP TS SDK 1.32.3 / A2A JS SDK 1.3.0 各 7/7 |
| 基准/实验 | `experiments/` 各目录带 `run.sh` 与原始结果；数字见 04 文档 |
| 当前 bench-host 状态 | 2026-12-26 已恢复并完成全部复核（`../P20-RESULTS.md`、`../P21-RESULTS.md`）；仅真实影子流量（P9/P10）仍待业务侧 |

## 3.11 能力边界与已知未完成

1. **HTTP/3**：spec 0.7 附录 A 仍为资料性；已交付独立 artifact `dubbox-transport-h3`（`H3Mapping` 固化 ALPN/头校验/0-RTT 幂等键契约，3 测试），**不含 QUIC/QPACK 传输实现**（0 第三方运行时依赖）。
2. **Java 客户端流式 API**：已补齐公开 `ClientStream` / `StreamClient` 与 `H2ClientStream`（`HttpClientTransport implements StreamClient`），覆盖 client-stream / server-stream / full-duplex / cancel，与 Go/TS `ClientStream` 对等；`JavaClientStreamTest` 5 用例。
3. **P-1 退出条件**：隔离代理洁净室（仅授予 `spec/`，Node 标准库）已 22/22 通过并产出规范缺口清单；"未参与设计的工程师 1 天内依据规范写出互通 server"尚未做**真实人员**验证（GA-24）。
4. **真实 Envoy / Istio 控制面联调（2026-12-26 已联调）**：在 bench-host 上起 kind + Istio 1.24.2 minimal，实测 `XdsEndpointClient` 连真实 istiod（delta ADS :15010）可拿到 EDS 端点；修两处口径（EDS 资源名=Istio cluster 名 `outbound|8080||<svc>.<ns>.svc.cluster.local`；`system_version_info` 为非数字时间戳串 → 保留原串续传而非 `Long.parseLong`）。**Istio 不能下发自定义 `DubboxPolicy`**（订阅返回 `removed=[default]`）；E5 四项演练用 Go 控制面通过（见 `../P21-RESULTS.md`）。
5. **3 个内部服务 2 周真实影子流量**：已交付可执行脚手架 `shadow/`（配置守卫、脱敏、回放、差分、门槛、报告模板）与 `scripts/nightly.sh`；`--dry-run` 120 条显式合成样本全链路自测 PASS（含负向门槛检测），**真实业务流量仍待业务侧接入，未伪造数据**（见 `../shadow/README.md`）。
6. **bench-host 复核已完成（2026-12-26）**：P3/P6/P7/P11/P12/P13 + 主题 14/15 复核见 `../P20-RESULTS.md`，P8 真实 Istio 见 `../P21-RESULTS.md`；仅 P9/P10 真实影子流量待业务侧。
7. **规范未定/待实现**：spec 0.9 已关闭 A 组决策、B 类限额/头合法性、主题 16 控制面签发端点/密钥轮换（`dubbox-controlplane`）、主题 17 WASM 宿主 ABI（附录 B）；仍待：跨副本预算扣减存储（Redis/DB 等外部存储，属部署细节）、HTTP/3 传输实现（附录 A 仅资料性）、GA-24 真人洁净室复验排期（见 `../experiments/p12-cleanroom/SPEC-GAPS.md`）。
8. **桥的方向**：已补齐反向桥 `TripleInboundBridge`（Dubbo 3.3 Triple / gRPC 兼容消费端 → Dubbox `Handler`），真实 Dubbo 3.3.8 consumer 直连验证 7 用例；ZK/Nacos 发现集成与流式反向桥未做。
9. **可观测范围**：OTLP HTTP/gRPC 指标与 CallRecord Span/Log 已有；新增 `PrometheusTelemetrySink`（Prometheus 0.0.4 文本 + `/metrics` 端点，有界序列 4096）；已做 30 s 本机长稳压测（1,826,637 调用 0 错误，见 `../soak-results/SOAK-RESULTS.md`），小时级/真实负载长稳未做。
10. **无治理策略源时**：`KernelBench` 走 `policySource == null` 路径，不解析额外信封字段/不做哈希/不写 JSON——性能数据代表"裸内核"，治理全开成本见 04 文档 §4.9。
11. **HTTP/2 抗 DoS 残余（spec 0.7 已闭环）**：HPACK 动态表随 `SETTINGS_HEADER_TABLE_SIZE` 协商（默认 4096，越权更新 `GOAWAY(COMPRESSION_ERROR)`）；RFC 9113 §8.2 头合法性全量校验；入站队列 256 条 + 8 MiB 双上限；拒绝流不补流级 `WINDOW_UPDATE`；进程级连接/全局流/平台线程限额可配置（默认 1000/4096/512）。仅剩真实跨机/生产负载下的阈值校准（见 `../BC-RESULTS.md`）。

## 3.12 模块与代码规模统计（2026-12-26，spec 0.9 修订后）

> 口径：行数按 `wc -l`（含空行与注释）；Java 主代码 = 各模块 `src/main/java/**/*.java`，测试 = `src/test/java/**/*.java`；测试用例数取 `mvn -B test` 的 Surefire 统计（364，非 `@Test` 文本出现次数；本地 3 个依赖真实 ZK/Nacos 的用例 skip）。实验代码统计扩展名 `*.java/*.go/*.py/*.sh/*.mjs/*.rs`，排除 `build/`、`target/`、`node_modules/`。

### 3.12.1 Maven 模块（14 个子模块 + 根聚合 POM，共 15 个 `pom.xml`）

| 模块 | 主代码行 / 文件 | 测试行 / 文件 | 测试用例 | 备注 |
|---|---:|---:|---:|---|
| `dubbox-core` | 3,594 / 55 | 1,519 / 15 | 87 | 薄内核 + 治理执行点 + 幂等存储 + `ClientStream`/`StreamClient` + `Budget.canonical/sign` + `BudgetStore`/`InMemoryBudgetStore`/`RedisBudgetStore`，仅 JDK |
| `dubbox-codec-proto` | 124 / 2 | 50 / 2 | 5 | 唯一设计内依赖 protobuf-java |
| `dubbox-transport-http` | 5,749 / 15 | 3,644 / 19 | 99 | H2 服务端/客户端/流控/抗 DoS/HPACK 协商/流客户端/长稳压测 + `preConnect()` + `budgetStore` + `registerStreamBridge` |
| `dubbox-transport-h3` | 98 / 1 | 57 / 1 | 3 | 附录 A 映射契约（资料性，无 QUIC/QPACK） |
| `dubbox-controlplane` | 1,159 / 7 | 603 / 5 | 21 | 预算令牌签发/授权/审计/密钥轮换（主题 16）+ `KmsEnvelope`（AES-GCM 封装）+ 审计落盘 + 可选 TLS + 限流 |
| `dubbox-resolver-xds` | 728 / 4 | 414 / 2 | 4 | delta xDS 策略 + EDS（含真实 istiod 版本串兼容，P8） |
| `dubbox-resolver-discovery` | 507 / 4 | 467 / 4 | 9 | **新增可选模块**：`NacosResolver` + `ZooKeeperResolver`（主题 18 残余；真实 Nacos/ZK 验证，本机 3 用例 skip） |
| `dubbox-telemetry-otel` | 453 / 2 | 232 / 2 | 7 | OTLP/HTTP JSON + Prometheus 文本导出 |
| `dubbox-telemetry-otel-grpc` | 619 / 4 | 271 / 1 | 5 | OTLP/gRPC + Span/Log |
| `dubbox-agent` | 2,144 / 7 | 1,022 / 6 | 38 | MCP / A2A（含官方 SDK 互操作后 Agent Card 传输声明修正） |
| `dubbox-schema-registry` | 656 / 3 | 260 / 1 | 9 | registry / breaking / lint / 写方法注解 |
| `dubbox-bridge-dubbo` | 414 / 4 | 240 / 2 | 8 | Dubbo 2.7 泛化桥 |
| `dubbox-bridge-dubbo-triple` | 1,196 / 9 | 1,313 / 9 | 38 | Dubbo 3.3 Triple 直连桥 + 反向入站桥（unary + server-stream）+ ProtoJson 官方对照 + 经 ZK 注册表发现的 consumer |
| `dubbox-wasm-interceptor` | 1,514 / 2 | 1,171 / 4 | 38 | 零依赖 WASM 解释器 + 恶意模块矩阵/fuzz（主题 17）+ `newInstance()` 实例隔离 + `invoke3` 零分配热路径 |
| **合计** | **18,953 / 119** | **11,205 / 73** | **364** | 内核三模块（core + codec-proto + transport-http）= **9,467 行**（预算 ≤ 20,000） |

### 3.12.2 其他资产

| 资产 | 规模 | 说明 |
|---|---|---|
| `sdks/go` | 9 个 `.go` 文件 / 1,954 行 | 源码含 `client.go`、`budget.go`、`cmd/fuzzdiff/main.go`；测试含 conformance/budget/stub/wire_parse/fuzz |
| `sdks/typescript` | 7 个 `.ts` 文件 / 1,242 行 | 源码 `src/index.ts` + `src/budget.ts` + `tools/wire_diff.ts`；测试含 conformance/budget/fuzz/sdk；另 `package.json`、`run.sh` |
| `sdks/rust` | 10 个 `.rs` 文件 / 3,032 行 | 源码 2,232 行（`lib.rs` 786 + `budget.rs` 161 + `bin/wire_diff.rs` 63 + `bin/fuzz_runner.rs` 272 + `bin/server.rs` 950）；测试 800 行（conformance 626 + sdk 171）；`Cargo.toml` 40 + `Cargo.lock` 随仓库 + `README.md` 87 |
| `spec/` | 17 个文本/代码文件 / 4,796 行 | 含 `dubbox-1.md` 0.9、`compliance.json` 61 条、`cases.json` 28 用例、schema/golden 与 conformance 脚本；另有二进制 `echo.pb` 与 golden hex |
| `scripts/` | 6 个文件 | `ci.sh`、`fuzz.sh`、`soak.sh`、`shadow.sh`、`nightly.sh`、`rust_server_check.sh` |
| `shadow/` | 4 个文件 | C 类影子流量脚手架（`shadow.py` / `services.example.json` / `README.md` / `REPORT-TEMPLATE.md`） |
| `experiments/` | 88 个代码文件 / 11,493 行，18 个目录 | 典型：`e1-interop` 2,131、`e2-perf` 1,729、`e4-agent` 1,471、`e5-xds` 1,209、`p3-grpc-interop` 859、`p12-cleanroom` 795、`h2-dos` 611；新增 `istio-xds`（真实 Istio 联调脚本）、`official-agent-interop`（官方 MCP/A2A SDK 探针） |
| 文档 | `docs/*.md` 6 篇 / 1,766 行（≈ 26,500 汉字）；根 `README.md` 122 行 | 另有 `docs/index.html`、根 `index.html` |

### 3.12.3 复核命令

```bash
# 模块主代码 / 测试行数与文件数（合计 119 / 18,953、73 / 11,205）
find dubbox-*/src/main/java -name '*.java' | wc -l
find dubbox-*/src/main/java -name '*.java' | xargs wc -l | tail -1
find dubbox-*/src/test/java -name '*.java' | wc -l
find dubbox-*/src/test/java -name '*.java' | xargs wc -l | tail -1

# 模块数（14 个子模块 + 根 POM = 15）与测试用例数（364）
find . -maxdepth 2 -name pom.xml | wc -l
JAVA_HOME="$HOME/.jenv/versions/25.0.3" mvn -B test   # Surefire: Java 364/364

# SDK / spec / 实验 / 文档
find sdks/go -name '*.go' | xargs wc -l | tail -1
find sdks/typescript -name '*.ts' | xargs wc -l | tail -1
find sdks/rust -name '*.rs' -not -path '*/target/*' | xargs wc -l | tail -1
find spec -type f \( -name '*.md' -o -name '*.json' -o -name '*.py' -o -name '*.proto' -o -name '*.sh' \) | wc -l
find experiments -type f \( -name '*.java' -o -name '*.go' -o -name '*.py' -o -name '*.sh' -o -name '*.mjs' -o -name '*.rs' \) \
  -not -path '*/target/*' -not -path '*/build/*' -not -path '*/node_modules/*' | xargs wc -l | tail -1
wc -l docs/*.md README.md
```

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 741809d9-b0da-4747-9907-f3fd0203e4e7:789c592b-64dd-4bb6-aa74-a34240deec49
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 741809d9-b0da-4747-9907-f3fd0203e4e7:789c592b-64dd-4bb6-aa74-a34240deec49
  ReservedCode2: ""
---
