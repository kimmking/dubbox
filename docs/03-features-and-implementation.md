# 03 · 功能与实现地图

> 本篇回答"现在有什么、在哪里、行为契约是什么、怎么验证、边界在哪"。  
> 行为规范以 `../spec/dubbox-1.md` 为准；实现数字取自 2026-12-25 的 `main`（HEAD `69cbc62`）。

## 3.1 能力总览

| 能力域 | 主要模块 | 状态 | 验证入口 |
|---|---|---|---|
| Dubbox/1 协议规范 0.3 | `spec/` | ✅ 已交付 | `python3 spec/conformance/validate.py`（22 用例 + 2 黄金帧 ALL PASS） |
| 薄内核（信封校验、调用、一次尝试状态机、错误模型） | `dubbox-core` | ✅ 已交付 | `EnvelopeValidatorTest`、`CallTest`、`BudgetTest` |
| Protobuf 编解码与 schema-hash | `dubbox-codec-proto` | ✅ 已交付 | `ProtoTest`、`SchemaHashTest` |
| HTTP/2 传输（服务端 + 客户端 + gRPC 兼容 + 流式 + 流控） | `dubbox-transport-http` | ✅ 已交付 | `ConformanceTest`、`StreamingIntegrationTest`、`DuplexStreamTest`、`FlowControlTest`、`GrpcCompatTest` |
| 治理执行点（Resolver、3 均衡器、RetryBudget、PolicyCache LKG、QPS 限额、PolicyEngine SPI） | `dubbox-core/gov` | ✅ 已交付 | `BalancerTest`、`RetryBudgetTest`、`PolicyCacheTest`、`GovernedClientTest`、`QpsLimiterTest`、`PolicyEngineTest`、`LocalPolicyEngineTest` |
| xDS delta 客户端（策略 + EDS 端点） | `dubbox-resolver-xds` | ✅ 已交付 | `XdsPolicyClientTest`、`XdsEndpointClientTest` + E5/EDS 演练 |
| 调用账本与遥测（JSONL、异步批量、采样、OTLP HTTP/gRPC） | `dubbox-core/gov`、`dubbox-telemetry-otel`、`dubbox-telemetry-otel-grpc` | ✅ 已交付 | `AsyncCallLedgerTest`、`AsyncSinksTest`、`OtlpHttpTelemetrySinkTest`、`OtlpGrpcTelemetryTest` + 147 真实 otelcol 联调 |
| mTLS / SPIFFE principal 注入 | `dubbox-transport-http`、`dubbox-core/gov` | ✅ 已交付 | `GovernanceIntegrationTest` |
| 流式（client-stream / server-stream / bidi / 全双工 / 取消 / deadline） | `dubbox-transport-http`、`dubbox-core`、Go/TS SDK | ✅ 已交付 | `DuplexStreamTest`、conformance 4 个流式用例、Go/TS `ClientStream` |
| 三语言 SDK 与一致性（Java / Go / TS） | `sdks/go`、`sdks/typescript`、Java 客户端 | ✅ 已交付 | conformance 22 用例；Go 28 PASS + 1 SKIP、TS 33 pass + 1 skipped |
| 差分 fuzz 与 wire fuzz | `spec/conformance/wire_fuzz.py`、`scripts/fuzz.sh` | ✅ 已交付 | CI 步骤 6/7；两套 1000 例差分 0 差异 |
| schema registry 与兼容性门禁 | `dubbox-schema-registry`、`spec/registry.json` | ✅ 已交付 | `SchemaRegistryTest` 8 用例；`ci.sh` 步骤 3 |
| Agent 原生（MCP tools / A2A Card / MCP stdio / Streamable HTTP / A2A 任务协议） | `dubbox-agent` | ✅ 已交付 | `AgentViewsTest`、`McpServerTest`、`McpHttpServerTest`、`A2aServerTest`、`DescriptorSchemaTest`（共 37） |
| 迁移桥（Dubbo 2.7 泛化 / Dubbo 3.3 Triple 直连） | `dubbox-bridge-dubbo`、`dubbox-bridge-dubbo-triple` | ✅ 已交付 | 8 + 14 测试；真实 2.7.18 / 3.3.8 provider 直连 |
| WASM 策略沙箱 | `dubbox-wasm-interceptor` | ✅ 已交付（可选模块，未默认挂主路径） | `WasmExtendedTest` + `WasmInterceptorTest`（共 21） |
| 冷启动 / 体积 / native-image 实验 | `experiments/e7-coldstart` | ✅ 结论已出（含负结论） | `../p10-results/P10-RESULTS.md` |
| HTTP/3 形态 | — | ⏳ 设计保留，未实现 | 规范标注 h3 可选 |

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

### `dubbox-transport-http`（3,692 行）

| 类 | 职责 / 关键实现 |
|---|---|
| `H2Server` | 用 JDK `ServerSocket` + SSLEngine 手写 HTTP/2 服务端：帧解析、HPACK 解码、连接级/流级接收窗口、流状态机、deadline、RST_STREAM 取消、信封校验、策略限额、拦截器钩子、ledger/telemetry；`>16 KiB` 响应分片直写；`≤16 KiB` 热路径 HEADERS+DATA 单次 write；gRPC 兼容 content-type 与 trailers |
| `Hpack` / `Huffman` | HPACK 编解码与 Huffman（12-bit 查表解码）；静态索引响应头（`content-length` 等）；每连接一个 Hpack 实例 |
| `HttpClientTransport` | 客户端：JDK `HttpClient` HTTP/2 + mTLS，按线程绑定连接池（默认 4，`-Ddubbox.http.pool`），prepared request 复用，自定义 `BodySubscriber<byte[]>` 按 content-length 精确分配；`parseGrpcStatus` / `wireError` 容错读取（规范 §4.4.1） |
| `GrpcH2Client` | 轻量 gRPC 兼容 unary 客户端（h2c prior-knowledge、单连接多路复用、复用 `Hpack`、连接级发送窗口、1 GiB 流级接收窗口）；用于 3.3 Triple 桥，>32 KiB 回落 JDK HttpClient |
| `ConformanceServer`、`KernelBench`、`GovernanceBench`、`GovernanceFlagBench`、`RawH2Client` 等 | 一致性服务端与基准/测试脚手架（`RawH2Client` 是原始帧客户端，用于流控/线协议测试） |

## 3.3 协议规范与一致性资产（P-1）

| 资产 | 内容 |
|---|---|
| `spec/dubbox-1.md` | 规范 0.3：范围、三种形态、8+2 信封头、两层错误模型与 18 条 reason 注册表、策略限额执行语义（§4.5）、预算令牌文法、幂等/重试/安全默认、gRPC/Connect 互操作与迁移桥要求、conformance 说明、变更记录 |
| `spec/schema/envelope-headers.schema.json` | 信封头集 JSON Schema（draft 2020-12） |
| `spec/schema/error-body.schema.json` | 错误体 JSON Schema（reason ↔ 基础码 ↔ HTTP 联动） |
| `spec/conformance/cases.json` | 22 个规范性用例：unary 成功、写+幂等重放、6 类信封违例、策略拒绝、预算超限重复、预算/策略限额（413 / 429）、bridge 坏请求、流式 4 用例（client-stream / full-duplex / cancel / deadline）、wire 控制字符拒绝（`wire_ctrl_char_rejected`）等 |
| `spec/conformance/golden/` | 2 个黄金帧：68 字节 unary gRPC 帧逐字节比对 |
| `spec/conformance/validate.py` | 夹具自检（含 `accept_stream`、`client_reject` 契约） |
| `spec/conformance/wire_fuzz.py` / `fuzz.py` / `fuzz_diff.py` | 固定种子差分 fuzz 生成器 / 运行器 / 三语言 diff |
| `spec/registry.json` | schema registry：登记 `shop.v1.OrderService`、`inventory.v1.InventoryService` 的 `schema-hash` 与方法签名 |
| `scripts/ci.sh` | 7 步门禁：spec 夹具 → Java 全量测试 → registry 门禁 → Go conformance → TS conformance → wire fuzz → 信封差分 fuzz |

**规范先行的工作方式**：任何语言实现都必须通过同一份 `cases.json`；规范改动必须同步夹具与 Schema，且以规范为准修订夹具。剩余退出条件"未参与设计的工程师 1 天内写出互通 server"仍待真实验证（见 05 文档）。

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
- **真实联调**：147 上 `otel/opentelemetry-collector-contrib:0.116.1` 收到 20 指标点 / 4 spans / 4 logs，`metrics_failed_exports=0`、`traces_failed_exports=0`。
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
| Java | `dubbox-core` / `dubbox-transport-http` | JDK（+ codec 的 protobuf-java） | unary、流式服务端、GovernedClient 治理链、拦截器；**Java 客户端暂无公开 streaming API**（P3 已记录边界） |
| Go | `sdks/go` | 仅标准库（`crypto/tls` + `net/http` HTTP/2），`go.mod` 无 require | `Unary`、`Stream`、`NewStream/NewStreamContext`（`Send/CloseSend/Recv/Cancel/Close/GrpcCode`）；零依赖错误映射；`DUBBOX_CONFORMANCE_TARGET` 跨主机模式；`cmd/fuzzdiff` |
| TypeScript | `sdks/typescript` | `node:http2`（零第三方） | `unary`、`stream`、`newStream`（`ClientStream.send/end/cancel/recv/response`）；跨主机开关；`tools/wire_diff.ts` |

三语言共同遵守的读取口径（规范 §4.4.1）：畸形 `grpc-status` → `unknown(2)`、非法 `retry_after_ms` → 0、`retryable` 严格小写 `true`、空 `dubbox-error-code` → `DUBBOX_INTERNAL`、空 `grpc-message` → `"error"`、details 同名多值合并、`MESSAGE_TOO_LARGE` → HTTP 413；**不得抛未受检异常**。

差分测试资产（两套互补，均固定种子、可复现）：

1. **信封差分 fuzz**（`spec/conformance/fuzz.py` + `scripts/fuzz.sh`）：1000 例固定种子，`ok=645, error=355, diffs=0`；修复前发现 HTTP/2 头值控制字符/非 ASCII 三语言口径分叉（RFC 9113 §8.2.1 严格 ASCII：仅 `0x09` 与 `0x20–0x7e`），固化为 `cases.json` 第 22 用例 `wire_ctrl_char_rejected`。
2. **wire 差分 fuzz**（`spec/conformance/wire_fuzz.py`）：1000 例固定种子（20261224），修复前 Java 587/1000 偏差（449 例 `NumberFormatException`）、Go 434/1000（360 例 fail-open）、TS 447/1000；修复后 oracle 偏差 0、跨语言差异 0；H2Server 服务端 wire fuzz 200 条畸形连接不崩不挂。

CI 门禁 6/7 步：PR 默认 50 例，nightly `WIRE_FUZZ_N=1000` / `DUBBOX_FUZZ_COUNT=1000`。

## 3.7 Schema registry 与 Agent 生态（P2）

### `dubbox-schema-registry`（621 行）

descriptor set → `schema-hash` 注册/校验；方法签名漂移检测；breaking 门禁（方法删除、streaming 变化、类型变化、字段删除/编号/名称/类型/repeated 变化、枚举值删除）；注释 lint（service / method / 字段必填）；`RegistryCli` 提供 `verify` / `lint` / `check` 子命令；零第三方依赖（复用 agent 的 descriptor 解析）。`spec/registry.json` 登记两个示例服务。边界：文件型 JSON，不含服务发现/签名/权限；`reserved`、oneof 语义、packed 编码变化未覆盖。

### `dubbox-agent`（2,142 行，预算 ≤2,500）

| 组件 | 职责 |
|---|---|
| `DescriptorSchema` | `FileDescriptorSet` → service/method/field + `SourceCodeInfo` 注释（不依赖 protobuf-java） |
| `AgentViews` | 每个 unary 方法生成 1 个 MCP tool；流式跳过并计数；注释 lint（缺注释阻断）；工具名 `shop_v1_OrderService_GetOrder`、`x-dubbox-method=/shop.v1.OrderService/GetOrder`、`x-dubbox-method-kind` 标注 read/write |
| `AgentGen` CLI | descriptor → `mcp-tools.json` + `agent-card.json`（与 E4 Go 实验产物 canonical JSON 一致，仅多 `x-dubbox-method-kind`） |
| `McpServer` | MCP stdio JSON-RPC 2.0：`initialize` / `ping` / `tools/list` / `tools/call` → 内核信封调用；写方法由宿主生成 `dubbox-idempotency-key` |
| `McpHttpServer` | MCP Streamable HTTP（2025-06-18）：POST JSON / SSE、`Mcp-Session-Id`、通知 202、GET 405、批量 400、DELETE 终止 |
| `A2aServer` | A2A Agent Card、`message/send`、`message/stream`(SSE)、`tasks/get`、`tasks/cancel`、Task 状态机 |
| `Json` | 最小 JSON 解析与输出（pretty / compact / canonical） |

边界：只暴露 unary；参数映射仅标量 / 枚举 / repeated 标量（无嵌套 message、无 float/double）；枚举按声明顺序编号；不提供 MCP resources/prompts。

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

已实测直连真实 Dubbo 3.3.8 Triple provider：echo、空消息、业务异常（grpc 2 UNKNOWN → `DUBBOX_INTERNAL`）、未知方法（12 → `DUBBOX_UNKNOWN_METHOD`）、mTLS H2Server 桥端到端。已知 Dubbo 3.3 行为：未知方法/未知服务均为 `12 UNIMPLEMENTED`；`grpc-message` 百分号编码；trailers-only 错误在响应头即可见。

边界：`GrpcH2Client` 为原型级（仅明文 h2c、unary、单连接；单请求 >32 KiB 回落 JDK HttpClient；响应单消息 >1 GiB、CONTINUATION、压缩响应不支持）；JSON↔protobuf 为 proto3 常规字段子集（无 Any / oneof 特判 / proto2 group / 扩展）；未做反向桥（Dubbo→Dubbox）与注册中心发现；TLS 后端路径走 JDK HttpClient，未压测。

## 3.9 WASM 策略沙箱（P2.9 / P8，`dubbox-wasm-interceptor`，1,379 行）

- 零第三方依赖的解析/编译/栈式解释器；**解析期一次预扫描**建立跳转表（`blockEnd / ifFalseJump / elseJump / afterBlockType / blockArity`）并校验全部指令，不支持即拒绝（fail-closed）。
- 指令集：`block/loop/if/else/br/br_if/br_table/return/call/select`、线性内存（data 段 + i32/i64 load/store + memory.size/grow，上限 256 页 = 16 MiB）、`i64`、`global`、符号扩展、无符号比较/乘除移位。
- 宿主只读 ABI：`import "dubbox"` 提供 `method_len/method_byte`、`principal_len/principal_byte`、`header_count/header_len/header_byte`（按字节读、不拷贝进 guest 内存；越界 -1）；未知 import → 陷阱 → `DUBBOX_INTERNAL`。
- 燃料预算：每次 invoke 重新计数，默认 100,000 步（可配），超限 `FuelExhaustedException` → `DUBBOX_INTERNAL`（失败关闭）；调用深度上限 64。
- 缓存：`parseCached` 按模块 SHA-256 缓存解析产物（有界 64 条）。
- 互操作：真实 Rust `wasm32-unknown-unknown` 策略模块 2 个（`policy_body.wasm` 322 B、`policy_host.wasm` 575 B，源码在 `experiments/wasm-policy/`）allow/deny + 宿主 ABI 判定通过。
- 性能：单次判定 75.8 ns（合成）/ 93.2 ns（Rust 策略）/ 211.3 ns（宿主 ABI）——满足 <1 µs。
- 边界：不支持 f32/f64、table/`call_indirect`、SIMD/atomics、多值块、bulk-memory/reference-types、start 段（解析期拒绝）；线性内存/global 是模块实例状态，策略模块必须无状态；未测 TinyGo；`H2Server.interceptor(...)` 钩子已提供，但内核主路径**尚未默认接入**拦截器。

## 3.10 测试矩阵与当前门禁状态

| 层 | 规模 / 状态（2026-12-25，HEAD `69cbc62`） |
|---|---|
| 规范夹具 | 22 用例 + 2 黄金帧，ALL PASS |
| Java 单元/集成测试 | **218 / 218**（11 个模块 `mvn -B test` BUILD SUCCESS；Java 17 与 Java 21 运行时均通过） |
| Go SDK | **28 PASS + 1 SKIP**（fuzz 未设环境变量时 Skip）；conformance 与 4 个新增用例全绿 |
| TypeScript SDK | **33 pass + 1 skipped**；conformance + sdk + fuzz |
| CI 门禁 | `scripts/ci.sh` **7/7 PASS**（spec、Java、registry、Go、TS、wire fuzz、信封 fuzz） |
| 外部互操作 | gRPC-Java 1.66.0 / gRPC-Go 1.66.0 全 PASS；真实 Dubbo 3.3.8 Triple provider、Dubbo 2.7.18 provider 直连；真实 otelcol 0.116.1 端到端 |
| 基准/实验 | `experiments/` 各目录带 `run.sh` 与原始结果；数字见 04 文档 |
| 当前 147 状态 | 147 不可达；需 147 的验证项记 `pending`（清单见 05 文档 §5.5 与 `../p4-results/PENDING-147.md`） |

## 3.11 能力边界与已知未完成

1. **HTTP/3**：规范与白皮书保留 h3 形态，未实现独立 artifact。
2. **Java 客户端流式 API**：流式吞吐对照使用 gRPC-Java 客户端驱动两侧服务端；Dubbox Java 客户端尚无公开 streaming API（Go/TS 有 `ClientStream`）。
3. **P-1 退出条件**："未参与设计的工程师 1 天内依据规范写出互通 server"尚未做真实人员验证。
4. **真实 Envoy / Istio 控制面联调**：仅用进程内/自写 Go 假控制面验证了 delta xDS 协议语义；真实 Istio 联调环境阻塞（无 Docker/k8s）。
5. **3 个内部服务 2 周真实影子流量**：只做了离线等效演练（1,501 请求 0 不一致）。
6. **147 pending 项**：TripleBridge 147 对照（P6）、native-image Linux/x86 复核（P7）、Go/TS 跨主机 conformance、E6 v2 刷新、流式吞吐复测等（见 05 文档）。
7. **规范未定项**：HTTP/3 信封头细节、`dubbox-budget` HMAC 参数（0.2 已定语法，控面规范待定）、预算令牌签发端点（属控制面规范）。
8. **桥的方向**：迁移桥只有 Dubbox→Dubbo 方向；Dubbo→Dubbox 反向未做。
9. **可观测范围**：OTLP HTTP/gRPC 指标与 CallRecord Span/Log 已有；未接真实 Prometheus 等后端，未做长稳压测。
10. **无治理策略源时**：`KernelBench` 走 `policySource == null` 路径，不解析额外信封字段/不做哈希/不写 JSON——性能数据代表"裸内核"，治理全开成本见 04 文档 §4.9。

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
