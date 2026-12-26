# 02 · 设计与架构：每个决定背后的"为什么"

> 本篇到"可评审"的粒度：能画出平面、能列出模块与预算、能定义 wire 与信封，并能说清每个决定的**出发点、放弃的选项、代价与撤回条件**。  
> 规范细节以 `../spec/dubbox-1.md` 为准；实现落点见 [03-features-and-implementation.md](03-features-and-implementation.md)；实测依据见 [04-performance-results.md](04-performance-results.md)。

## 2.1 总览：三平面架构

```
┌──────────────────────────── 契约面 · Schema Plane ────────────────────────────┐
│  .proto（Editions）唯一真源 → schema registry / breaking / lint 门禁           │
│  同一份 schema 派生：强类型 Stub · JSON 映射 · MCP tools · A2A Card · 审计文档   │
│  schema-hash → 写入每次调用的信封                                               │
└───────────────────────────────────┬───────────────────────────────────────────┘
                                    │ descriptor / hash
┌──────────────────────────── 数据面 · Dubbox SDK（薄内核）──────────────────────┐
│  core ≤ 6,000 行：Client / Call / CallContext / Interceptor / 信封校验 /       │
│                   一次尝试状态机 / 3 个均衡器 / RetryBudget / PolicyCache LKG  │
│  codec-proto ≤ 3,000 行：Protobuf 编解码、schema-hash、JSON 映射              │
│  transport-http ≤ 4,000 行：手写 H2 服务端 + JDK HttpClient 客户端            │
│  内置不包含：注册中心 / 配置中心 / 路由规则 / 重试状态机 / 指标后端            │
└───────────┬───────────────────────────────────────────────┬───────────────────┘
            │ Resolver / PolicySource（只读，不在请求热路径） │ TelemetrySink
┌───────────┴──────────── 控制面 · Control Plane（外置）──────┴───────────────────┐
│  xDS delta（DubboxPolicy / ClusterLoadAssignment）· 策略引擎 · 预算签发         │
│  断连时 SDK 按 LKG 策略 fail-static；控制面不承载业务逻辑                       │
└────────────────────────────────────────────────────────────────────────────────┘
┌──────────────────────── 对端 · 任何说 HTTP 语义的调用方 ───────────────────────┐
│  Dubbox 服务 · gRPC 服务 · Connect 服务 · 浏览器 fetch · API 网关 · MCP/A2A Agent │
│  互操作在 wire，契约在 schema；对端无需安装 Dubbox                              │
└────────────────────────────────────────────────────────────────────────────────┘
┌──────────────────────── 观测与审计面 · Observability & Audit ──────────────────┐
│  OpenTelemetry（W3C trace 透传、指标基数纪律） · Call Ledger（元数据 + 哈希）    │
└────────────────────────────────────────────────────────────────────────────────┘
```

四条依赖规则（防止内核重新长成 Dubbo）：

1. `core` 只依赖抽象（`Transport` / `Codec` 接口），不知道实现；
2. 可选模块单向依赖 `core`，`core` 永不反向依赖；
3. 控制面只通过 `PolicySource` 与 `Resolver` 两个接口进入内核，且永远不在请求热路径上；
4. `agent` 模块只读 schema 与调用信封，不拦截热路径。

**为什么是三平面而不是"一个 SDK 全包"？**  
Dubbo 的经验是：一旦治理规则可以写在进程内，它就会不断进入进程内（Filter → Router → Cluster → 自定义 SPI），最终形成每服务一套的"进程内控制面"。把契约、机制、策略拆成三个平面，并在接口上切断反向依赖，才能让"新增治理能力 = 控制面改策略，内核 0 行代码"成为结构性事实而不是口头约定。

## 2.2 模块与行数预算

| 模块（artifact） | 职责 | 预算 | 当前主代码（2026-12-26，spec 0.9） | 依赖纪律 |
|---|---|---|---|---|
| `dubbox-core` | Client / Server / Call / CallContext / Interceptor / 信封校验 / 一次尝试状态机 / 治理执行点 | ≤ 6,000 | 3,167 行 / 52 文件 | 仅 JDK，0 第三方运行时依赖 |
| `dubbox-codec-proto` | Protobuf 编解码、schema-hash、JSON 映射 | ≤ 3,000 | 124 行 / 2 文件 | 仅 `protobuf-java`（设计内唯一例外） |
| `dubbox-transport-http` | 手写 HTTP/2 服务端（帧/HPACK/流控/流式/抗 DoS 限额）、`H2TlsClient` / JDK HttpClient 客户端、`GrpcH2Client` | ≤ 4,000（已超预算，见下） | 5,622 行 / 15 文件 | 仅 JDK，不引入 Netty |
| `dubbox-transport-h3` | 附录 A HTTP/3 映射契约（资料性，无 QUIC/QPACK） | 独立可选 | 98 行 / 1 文件 | 仅 JDK + core |
| `dubbox-controlplane` | 预算令牌签发 / 授权 / 审计 / 密钥轮换（spec 0.8 §5.1/§5.2） | 不计内核预算 | 932 行 / 6 文件 | 仅 JDK + core + transport-http |
| `dubbox-resolver-xds` | delta xDS 客户端（`DubboxPolicy` 与 EDS `ClusterLoadAssignment`） | ≤ 3,000 | 728 行 / 4 文件 | 独立可选依赖（envoy proto / gRPC 仅在此模块） |
| `dubbox-resolver-discovery` | ZooKeeper / Nacos 服务发现端点解析（主题 18 残余） | 独立可选 | 507 行 / 4 文件 | 主代码仅依赖 core；Curator/ZK 仅在此模块 |
| `dubbox-telemetry-otel` | OTLP/HTTP JSON 指标导出 + Prometheus 文本 | ≤ 1,500 | 453 行 / 2 文件 | 仅 JDK HttpClient |
| `dubbox-telemetry-otel-grpc` | OTLP/gRPC `:4317` + `CallRecord` → Span/Log 桥接 | ≤ 1,500 | 619 行 / 4 文件 | 独立可选；唯一带 gRPC 依赖的模块 |
| `dubbox-agent` | descriptor → MCP tools / A2A Agent Card、MCP stdio 与 Streamable HTTP、A2A 任务协议 | ≤ 2,500 | 2,144 行 / 7 文件 | 只读 schema 与信封；无第三方依赖 |
| `dubbox-schema-registry` | descriptor → `schema-hash` 注册、breaking 门禁、注释 lint、CLI | 独立可选 | 656 行 / 3 文件 | 零第三方依赖 |
| `dubbox-bridge-dubbo` | Dubbox/1 JSON → Dubbo 2.7 泛化调用 `$invoke` | 不计内核预算 | 414 行 / 4 文件 | 独立可选；允许被废弃 |
| `dubbox-bridge-dubbo-triple` | 直连 Dubbo 3.3 Triple（gRPC 兼容）桥 + 反向入站桥 + JSON↔protobuf `DynamicMessage` + 错误矩阵 | 不计内核预算 | 1,141 行 / 8 文件 | 主代码唯一新增依赖 `protobuf-java`；**不依赖 Dubbo 客户端 / Netty** |
| `dubbox-wasm-interceptor` | 零依赖 WASM 解析/解释器 + 策略拦截器 | 独立可选 | 1,441 行 / 2 文件 | 零第三方依赖 |
| **合计** | **14 个 Maven 模块**（+根 POM = 15 个 POM；含可选 `dubbox-resolver-discovery`） | 内核 ≤ 20,000 | **18,953 行 Java / 119 文件** | `core + codec + transport` = 9,467 行，预算内 |

> 预算备注：`dubbox-transport-http` 5,622 行超出 4,000 预算——增量来自主题 14 `H2TlsClient`（SSLSocket 直连 + 连接池）、主题 17 抗 DoS/HPACK 协商与流式/取消/长稳压测；内核三模块合计 8,913 行仍 ≤ 20,000 硬预算。预算表此前的"11 个模块 / 14,401 行"为 spec 0.6 时点，已在 `docs/03` §3.12 逐模块对齐。

**为什么有预算而不是"尽量精简"？**  
"轻量级"如果没有数字，就只是口号。Dubbox 把轻量写成 CI 可检查的预算表（单 PR ≤ 800 行、扩展点 ≤ 12、core 传递依赖 = 0、启动 ≤ 200 ms 等），超预算的 PR 要么拆分，要么回到归属表回答"这件事该不该在内核里"。

## 2.3 协议：Dubbox/1 —— 一种 wire，三种形态

**核心立场**：Dubbox/1 不定义帧格式，只定义"在 HTTP 上怎么用"——**路径规则、Content-Type、调用信封、错误体**四件事。治理语义从私有协议字段移到标准 HTTP 头，使网关、代理、MCP Host 无需理解 Dubbox 内部即可读写同一个调用信封。

| 形态 | 路径 | Content-Type | 传输 | 调用形状 |
|---|---|---|---|---|
| Binary（默认） | `POST /dubbox/{package}.{Service}/{Method}` | `application/dubbox+proto` | HTTP/2、HTTP/3 | unary、bidi |
| gRPC 兼容 | `POST /{package}.{Service}/{Method}` | `application/grpc`（含 `+proto` 变体） | HTTP/2（h3 可选） | unary + 四种流 |
| JSON 映射 | `POST /{package}.{Service}/{Method}` | `application/json` | HTTP/1.1、h2、h3 | unary、server-stream（SSE） |

规范性规则要点：

1. `{package}.{Service}` 为 proto fully-qualified service name，`{Method}` 为 PascalCase；服务端 MUST 以 descriptor 为路由唯一真源（不是扫描注册表）——E3 观察到 `ImplBase` + REST 生成器重复登记导致 JSON 全部 500，说明"生成器以 descriptor 为唯一真源"必须写进规范。
2. 三种形态共享同一套信封头与错误语义；编码差异 MUST NOT 改变错误语义（状态码不得分叉）。
3. 消息帧：Binary 与 gRPC 兼容形态使用 gRPC 帧封装（1 字节压缩标志 + 4 字节大端长度 + 消息字节）；JSON 形态 unary 不加帧前缀，server-stream 使用 SSE。
4. 默认上限：单消息 4 MiB（`DubboxPolicy.max_message_bytes`，超限见 §2.6）、单连接并发流 100（抗 DoS 默认值，不受策略放宽）。
5. 传输默认值：mTLS 开启（明文仅限 loopback + 显式 `plaintext-dev`）；TLS 1.3 起；`TCP_NODELAY=true` 固定开启、不可配置。

**为什么走 HTTP 语义而不是新造二进制协议？**  
- 代理、网关、CDN、gRPC 生态天然可穿越；信封头是普通 HTTP 头，grpc-go / connect-go / gRPC-Web 客户端不加改造就能携带（E1 50/50 实测）。
- 浏览器 `fetch` 可直接调用 JSON 形态；调试可以 curl，不需要专用 CLI。
- 传输、流控、连接复用交给成熟的 HTTP/2 栈，Dubbox 只实现必要的服务端/客户端内核（手写 H2 服务端是为了零依赖，而不是为了发明协议）。
- 放弃的选项：自研二进制协议（性能上限略高，但失去生态与可调试性）；仅支持 gRPC（失去 JSON 形态）。撤回条件：若 HTTP/3 生态长期碎片化且无法回落到 h2，重评传输策略（ADR-01）。

## 2.4 调用信封：8 + 2 个头

信封头名一律小写，值为字符串。每个头都有明确的缺失/违例语义：

| 头 | 必填性 | 语法 | 违例处理（reason） |
|---|---|---|---|
| `dubbox-version` | MUST | `1`（当前大版本） | 缺失 `DUBBOX_VERSION_REQUIRED`；不支持 `DUBBOX_VERSION_UNSUPPORTED` |
| `dubbox-deadline` | MUST | Unix 毫秒绝对时间，十进制 | 缺失 `DUBBOX_DEADLINE_REQUIRED`；过期 `DUBBOX_DEADLINE_EXPIRED`；非整数 `DUBBOX_DEADLINE_INVALID` |
| `dubbox-schema-hash` | MUST | 服务 descriptor 的 SHA-256 小写 hex（64 字符） | 缺失 `DUBBOX_SCHEMA_HASH_REQUIRED`；不一致 `DUBBOX_SCHEMA_MISMATCH`（`expected_hash`/`actual_hash`） |
| `dubbox-idempotency-key` | 写方法 MUST | 非空字符串，建议 ≤128 字符 | 缺失 `DUBBOX_IDEMPOTENCY_KEY_REQUIRED`；同键重复 MUST 幂等 |
| `dubbox-budget` | Agent 调用 MUST | 见 §2.6 令牌文法 | 缺失/验签失败/超限见 §2.6 |
| `dubbox-principal` | MUST NOT 由客户端设置 | SPIFFE ID（`spiffe://…`） | 客户端自设 `DUBBOX_PRINCIPAL_CLIENT_SUPPLIED`；只认传输层（mTLS）注入值 |
| `dubbox-tenant` | MAY | 非空字符串 | 网关注入；不作为业务路由依据 |
| `dubbox-intent` | MAY（Agent 建议必填） | 任务/意图 ID | 仅审计与策略 |
| `dubbox-delegation` | MAY | 委派链摘要（Token Exchange / DPoP） | 仅审计 |
| `dubbox-retry-budget` | MAY | 比例（默认 `10%`） | SDK 本地令牌桶执行 |

处理规则：

1. **未知 `dubbox-*` 头 MUST 拒绝**（`DUBBOX_UNKNOWN_HEADER`）——拼写错误静默变空语义是安全默认值的反面（E1 C5 实测拒绝路径）；非 `dubbox-` 前缀的未知头 MUST 忽略。
2. `dubbox-principal` 只由传输层写入；应用层自设 MUST 拒绝；缺省 mTLS 时该头 MUST 不存在。**为什么？** 身份头可伪造 = 授权可绕过；把它在 API 层面做成"应用代码想设也设不了"，比在运行时检查更可靠。
3. `traceparent` / `tracestate` 按 W3C Trace Context 透传，不另造追踪头。
4. 对 gRPC / Connect / gRPC-Web 客户端，信封头 MUST 表现为普通 HTTP 头（E1 证据）；存量服务端（如 Dubbo Triple）MAY 忽略全部 `dubbox-*` 头（迁移按端点能力声明，不混淆）。

**为什么 deadline 必填而不是像 gRPC 那样默认无限等待？**  
无限等待把故障传播成资源泄漏：调用方挂住、连接与流占满。Dubbox 把 deadline 设为信封必填项，缺失直接拒绝——把"必须考虑超时"从口头约定变成协议约束。服务端同时接受 gRPC 客户端只带的 `grpc-timeout`，并换算为绝对时间、与 `dubbox-deadline` 取更严格者，保证 gRPC 对端可用。

## 2.5 错误模型：两层编码 + 面向人与模型的错误体

**两层编码**：

- **基础码**：gRPC 状态码 0–16（trailer `grpc-status` / Connect code），保证 gRPC 生态兼容；
- **语义 reason**：`google.rpc.ErrorInfo.reason` 携带 `DUBBOX_*` 字符串，`metadata` 携带机器可读字段；
- **每个错误 MUST 携带**：`retryable`（bool）、`retry_after_ms`（int ≥ 0）、`fix_hint`（人/模型可读的下一步建议）。

**为什么要有 `fix_hint` 与 `retryable`？**  
E4 实测：本地 35B 级模型拿到 `DUBBOX_BUDGET_EXHAUSTED` + `retryable:false` + `fix_hint` 后，正确停止重试并解释限额；只给裸错误串时模型无法给出"向谁申请、能否重试"。错误体是给运维和模型看的 API，不只是给程序解析的状态码。

### gRPC 基础码 ↔ HTTP 映射（JSON 形态）

采用 Google 标准映射，**禁止 JSON 路径另设 500 兜底**（E3 反例：Dubbo 3.3 Triple 同一异常 gRPC 码 2 而 JSON 返回 HTTP 500 + `{"status":"500"}`，同一错误语义分叉）：

`OK→200`；`CANCELLED→499`；`UNKNOWN→500`；`INVALID_ARGUMENT→400`；`DEADLINE_EXCEEDED→504`；`NOT_FOUND→404`；`ALREADY_EXISTS→409`；`PERMISSION_DENIED→403`；`RESOURCE_EXHAUSTED→429`；`FAILED_PRECONDITION→400`；`ABORTED→409`；`OUT_OF_RANGE→400`；`UNIMPLEMENTED→501`；`INTERNAL→500`；`UNAVAILABLE→503`；`DATA_LOSS→500`；`UNAUTHENTICATED→401`。

### Dubbox 语义 reason 注册表（0.3，18 条）

| reason | 基础 gRPC 码 | HTTP（JSON） | metadata 必带 |
|---|---|---|---|
| `DUBBOX_VERSION_REQUIRED` | `INVALID_ARGUMENT`(3) | 400 | — |
| `DUBBOX_VERSION_UNSUPPORTED` | 3 | 400 | `version` |
| `DUBBOX_DEADLINE_REQUIRED` | 3 | 400 | — |
| `DUBBOX_DEADLINE_INVALID` | 3 | 400 | `value` |
| `DUBBOX_DEADLINE_EXPIRED` | `DEADLINE_EXCEEDED`(4) | 504 | `deadline_ms` |
| `DUBBOX_SCHEMA_HASH_REQUIRED` | 3 | 400 | — |
| `DUBBOX_SCHEMA_MISMATCH` | 3 | 400 | `expected_hash`、`actual_hash` |
| `DUBBOX_IDEMPOTENCY_KEY_REQUIRED` | 3 | 400 | `method` |
| `DUBBOX_UNKNOWN_HEADER` | 3 | 400 | `header` |
| `DUBBOX_PRINCIPAL_CLIENT_SUPPLIED` | `PERMISSION_DENIED`(7) | 403 | — |
| `DUBBOX_POLICY_DENIED` | 7 | 403 | `policy_id`、`fix_hint` |
| `DUBBOX_BUDGET_EXHAUSTED` | `RESOURCE_EXHAUSTED`(8) | 429 | `scope`、`limit`、`retry_after_ms` |
| `DUBBOX_UNKNOWN_METHOD` | `NOT_FOUND`(5) | 404 | `method` |
| `DUBBOX_UNAVAILABLE` | `UNAVAILABLE`(14) | 503 | `method`（可选） |
| `DUBBOX_MESSAGE_TOO_LARGE` | 8 | 413 | `limit_bytes`、`actual_bytes` |
| `DUBBOX_RATE_LIMITED` | 8 | 429 | `limit_qps`、`retry_after_ms` |
| `DUBBOX_INTERNAL` | `INTERNAL`(13) | 500 | — |
| `DUBBOX_BRIDGE_BAD_REQUEST` | 3 | 400 | `backend`、`bridge` |

承载位置：

- gRPC/Connect 形态：错误经 trailers（或 trailers-only）承载；**trailers-only 时 `grpc-status`/`grpc-message` 与 `ErrorInfo` 摘要 MUST 出现在响应头**——E3 实测 Go 客户端只读 Trailer 会得到空值。
- JSON 形态：HTTP 状态码按映射，body 为错误体 JSON（`code / grpc / grpc_code / message / retryable / retry_after_ms / fix_hint / details`）。
- 禁止裸错误串：任何形态 MUST 至少可解析出 `code`、`grpc`、`retryable`、`fix_hint`。

**客户端容错读取（规范 §4.4.1，主题 9 差分 fuzz 增补）**：线对端不一定干净。SDK MUST 归一化且不得抛未受检异常——`grpc-status` 缺失=成功、存在时必须是 1–3 位 ASCII 十进制且 ≤16 否则按 `unknown(2)`；`dubbox-error-code` 缺失/空 → `DUBBOX_INTERNAL`；`retryable` 仅严格小写 `true` 为真；`retry_after_ms` 非法 → 0；`grpc-message` 缺失/空 → `"error"`；同名多值 details 用 `", "` 合并；HTTP 状态按映射 + `MESSAGE_TOO_LARGE`→413。  
这条规则来自实测：1000 例固定种子差分 fuzz 中，修复前 Java 587 例偏差（449 例直接抛 `NumberFormatException`）、Go 434 例（其中 360 例把坏 `grpc-status` 当成功，fail-open）、TS 447 例；统一后 1000/1000 零差异（详见 04 文档 §4.12 与 `../p9-results/P9-RESULTS.md`）。

## 2.6 预算令牌与策略限额

### 预算令牌（`dubbox-budget`）

```
dubbox-budget = "v1" ";" "id=" token-id ";" "calls=" 1*DIGIT ";" "bytes=" 1*DIGIT ";"
                "cost=" 1*DIGIT ";" "depth=" 1*DIGIT ";" "sig=" 64*HEXDIG
sig = HMAC-SHA256(控制面密钥, 前述字段规范序列化)
```

1. **签发只发生在控制面/网关；数据面（SDK/服务端）MUST 校验并扣减，MUST NOT 签发**。为什么？如果 SDK 能签发，预算就不是预算，而是建议；把签发权上收到控制面，Agent 只能感知限额、不能绕过。
2. `calls / bytes / cost / depth` 任一超限 → `DUBBOX_BUDGET_EXHAUSTED`（429 / grpc 8），metadata 必带 `scope`、`limit`、`retry_after_ms`，`fix_hint` 必填；`retryable` 为 `false`（重试不会恢复预算），`retry_after_ms` 指向新令牌/配额窗口。
3. `depth` 在信封中逐跳递减，减至 0 后的再调用拒绝；跨服务环路检测属控制面职责（基于 trace 图），不塞进单进程 SDK。
4. E4 实测中，`calls=3` 的令牌第 4–8 次调用稳定返回上述错误体，模型正确停止重试——这验证了"预算在数据面执行 + 错误体面向模型"的设计。

### 策略限额的数据面执行语义（规范 0.3 引入 §4.5，0.4–0.9 沿用）

控制面 `DubboxPolicy` 的两个限额字段从 0.3 起必须由数据面执行：

1. **`max_message_bytes`**（默认 4 MiB）：服务端在解码/调用 handler 之前检查请求体长度，超限 → `DUBBOX_MESSAGE_TOO_LARGE`（8 / 413 / `retryable=false`），metadata 必带 `limit_bytes`、`actual_bytes`，`fix_hint` 必填；客户端 SHOULD 发送前同口径预检（省一次往返）。
2. **`max_qps_per_principal`**（方法级 × 每 principal，0 = 不限）：令牌桶容量 = 配额、补充速率 = 配额/秒；超限 → `DUBBOX_RATE_LIMITED`（8 / 429 / `retryable=true`），metadata 带 `limit_qps`、`retry_after_ms`（补足 1 个令牌所需毫秒数，向上取整，≥1）。**配额是拒绝而不是排队**——不得阻塞调用等待令牌（阻塞会把限流变成雪崩）。
3. **判定顺序（先廉价后昂贵）**：信封校验 → 方法 `deny` → `max_message_bytes` → `max_qps_per_principal` → handler。不同错误对应不同客户端行为：`POLICY_DENIED` / `MESSAGE_TOO_LARGE` 不重试；`RATE_LIMITED` 是否重试取决于 `retryable` 与策略 `retryable_codes`（预算作者权）。
4. 限额只在装配 `PolicySource`（xDS / 静态缓存）时生效；计数键的 principal 只取传输层注入值，不可被 `dubbox-principal` 头伪造。

**为什么把限额做成"拒绝 + 明确 retry_after_ms"而不是排队？**  
排队会让调用方的 deadline 先到、错误码变成 `DEADLINE_EXCEEDED`，丢失"被限流"这一语义；拒绝 + `retry_after_ms` 让调用方（包括 Agent）能做出正确决策。

## 2.7 契约层：schema 是产品

Dubbox 不把 IDL 当作"生成代码的输入"，而是产品本身：一份 `.proto` 同时是接口定义、类型约束、文档、安全白名单、工具描述和审计依据。围绕它建立五道机制：

| 机制 | 产物 | 为什么 |
|---|---|---|
| 强类型 Stub | Java / Go / TS 编译期生成，无运行时代理、无反射调用 | 删除"动态类实例化"攻击面：反序列化目标类型由 descriptor 静态决定，不存在 allowlist 匹配引擎 |
| JSON 映射 | 同一 descriptor 派生字段名与 JSON 形态，curl / 浏览器可用 | 不需要第二份手写 schema |
| MCP tools | 每个 unary 方法 1 个 tool；`description` 来自 proto 注释；字段生成 JSON Schema | 能力描述与接口定义永不漂移；缺注释 lint 阻断 |
| A2A Agent Card | 服务能力、技能、输入输出与鉴权要求直接从服务定义派生 | 同上 |
| 审计与变更文档 | 字段级 diff、数据分类视图、兼容性报告；registry 中的 `schema-hash` 进入 Call Ledger | 变更可追溯，防止字段号复用与静默破坏 |

硬性约束：公共方法与字段必须有注释（lint 阻断）；数据分类用扩展注解标注；字段号永不复用；破坏性变更由 CI 阻断（`dubbox-schema-registry` 的 `verify`/`lint`/`check` 门禁，`spec/registry.json` 登记服务与 `schema-hash`）。

**为什么用 `schema-hash` 强校验？**  
E1 实测：客户端与服务端 descriptor 不一致时，若不做哈希校验，最可能的结果是"能解析但语义错"或"序列化字段错位"。`DUBBOX_SCHEMA_MISMATCH` 在调用开始前就失败（metadata 带 `expected_hash`/`actual_hash`），比运行期出现奇怪业务错误便宜得多。对 gRPC 存量和迁移桥端点，信封校验可按端点能力声明，不会阻断迁移。

## 2.8 编程模型：只有五个概念

| 概念 | 语义 | 设计约束 |
|---|---|---|
| `Client` | schema 生成的服务客户端 | builder 显式装配 transport / resolver / codec；无 classpath 扫描 |
| `CallContext` | 一次调用的信封：deadline、幂等键、租户、预算、授权元数据 | 不可变；deadline 必填；设置 `principal` 或 `schema-hash` 的 API 不存在 |
| `Call` | 一次进行中的调用：结果、取消句柄、流式消息 | 同步（虚拟线程）/ 异步二选一；取消幂等 |
| `Interceptor` | 客户端与服务端共用的钩子：发起前、收到响应、出错、流消息 | 只能读写 CallContext 与元数据，不能改变语义（如不能改 deadline 之外的策略） |
| `Server` | 从 schema 生成的服务端基类 | 线程模型交给虚拟线程或事件循环；无 Spring 依赖、无注解扫描 |

两个细节：

1. 写方法如果没有幂等键且未在 schema 中标注安全（`option (dubbox.safe) = true;`），调用在客户端就直接失败——把"重试安全"从口头约定变成类型约束。
2. `principal` 只由传输层写入，应用代码想设也设不了；`schema-hash` 只由 codegen 写入——把"不该由业务决定的字段"在 API 层面消灭。

（当前实现状态：Java 客户端使用 `CallContext` / `GovernedClient` 的构造器装配与 `Interceptor` 链；`principal = spiffe://…` 由 mTLS 传输层注入；`schema-hash` 由 `SchemaHash` 计算，`GovernedClient`/`H2Server` 校验。具体落点见 03 文档。）

## 2.9 治理外置：SDK 只做执行点

Dubbo 的治理链是 `Cluster → Directory → RouterChain → LoadBalance → Filter`，每一环都是 SPI，可在进程内组合出任意行为。Dubbox 把这台"进程内控制面"整体删掉，换成一张极小的表：

| 机制 | 内核做什么 | 控制面做什么 | 内核明确不做 |
|---|---|---|---|
| Resolver | 缓存 `EndpointSet`（地址、区域、权重、健康），按 watch 增量更新 | 计算端点集：拓扑、健康、区域、数据标签、schema 版本 | 不计算端点、不做服务注册、不内嵌注册中心客户端 |
| Balancer | 仅 3 个内置：`pick_first`、`round_robin`、`ewma_least_loaded` | 选择算法与参数 | 不做灰度比例、区域亲和、业务标签路由 |
| Retry | 本地令牌桶 + 全抖动退避；仅对安全方法或带幂等键的调用生效 | 给出 retry budget 比例与可重试状态码集合 | 不做"固定重试 N 次"、默认不做 hedging、不重试非幂等写 |
| PolicyCache | last-known-good 缓存；版本单调递增，回退版本直接拒绝 | 通过 xDS delta 下发 `DubboxPolicy`（typed proto） | 不做规则引擎、不落盘业务逻辑、不热加载脚本 |
| 无控制面模式 | 静态文件：端点表 + 一份默认策略 | — | 不支持动态路由；想动态就接控制面，而不是往 SDK 里塞配置 |

**重试预算语义**（写死在一句话里）：客户端在 10 秒窗口内用于重试的调用数，不超过总调用数的 10%，且只对可重试状态码生效。它替代"重试 3 次"——后者在单点看似稳妥，在全链路故障时正是重试风暴的放大器。

**为什么控制面失联要 fail-static 而不是 fail-open？**  
E5 实测场景：`SIGKILL` 控制面后 3 秒窗口内 60/60 判定仍按 v2（放行 30 / 拒绝 30），重启后仅凭磁盘 LKG 恢复。如果失联就"全允许"，那攻击者只需打掉控制面即可绕过授权；如果失联就"全拒绝"，一次控制面抖动会变成全站故障。**last-known-good + 版本严格递增 + stale NACK** 是两者之间唯一可运营的平衡点。

**为什么只保留 3 个均衡器？**  
负载特征千差万别，但"选择算法"属于控制面可下发参数、内核只做**执行点**的范畴。每多一个均衡器 SPI，就多一条在进程内做流量治理的路径，最终会长回 Dubbo 的 Router/Cluster 链。3 个覆盖了"单点直连 / 均匀轮转 / 慢节点感知"的最小集合，其余靠控制面权重组。

## 2.10 扩展模型：≤ 12 个，显式装配

| 扩展点 | 内置实现 | 为什么必须可替换 | 约束 |
|---|---|---|---|
| Transport | http2（JDK 服务端手写 + JDK HttpClient 客户端）、http3（可选，规划中） | 环境不同：UDS、QUIC、测试用 in-process | 只搬字节与流，不懂业务 |
| Codec | protobuf、json | schema 演进与调试 | 只 2 个内置；第三方 codec 需 ADR |
| Resolver | static、dns、xds | 端点来源不同 | 只产出 `EndpointSet` |
| Balancer（3 个） | pick_first、round_robin、ewma_least_loaded | 负载特征不同 | 仅 3 个，新增需删旧 |
| Interceptor | telemetry、authz-check、compression、wasm-policy | 横切关注点 | 4 个钩子；不能改变策略语义 |
| CredentialProvider | mTLS、JWT | 身份凭据来源 | 只提供凭证，不决定授权 |
| PolicySource | static、xds | 策略来源 | 只读；不能写回 |
| TelemetrySink | otel | 可观测后端 | 只发射；不阻塞热路径 |
| SchemaProvider | embedded descriptor、registry | descriptor 来源 | 只读；按 hash 校验 |

- **显式装配**：所有扩展在 builder 上被显式传入；没有 `ServiceLoader` 自动发现、没有 classpath 扫描、没有隐式激活链。
- **无字符串 key**：选哪个实现是类型，而不是 `url.getParameter("loadbalance")`。
- **无运行时代码生成**：没有 `@Adaptive` 字节码生成、没有动态代理缓存，AOT / native-image 天然友好（P10 实测中未出现反射配置困难，主要瓶颈另有原因）。
- **每个扩展点自带一致性测试套件**：新实现先过同一套 conformance 才能被装配。
- **预算红线**：扩展点总数 ≤ 12；到上限时新增一个必须删除一个，并经 ADR 记录理由。

## 2.11 配置与启动：两层，类型化，可追溯

- 只有两层来源：**配置文件 + 环境变量**（12-factor 覆盖）。动态策略不叫"配置"，它属于 `PolicySource`，不参与配置合并。
- 未知键直接启动失败（不静默忽略）；默认值变更是破坏性变更，等同改 API，必须走大版本。
- 来源可追溯：启动打印 effective config 表，每个键标注胜出来源（`file` / `env`）与是否默认值填充。
- 启动不做事：不扫描 classpath、不阻塞 DNS、不预建连接池、不初始化指标注册表；目标 ≤ 200 ms 可服务。
- 实测：bench-host 上 2–3 ms 启动到 READY（对照 Dubbo 3.3 437–453 ms）；本机 JVM G1 进程内 93 ms / wall 142 ms、Serial 93.5 ms / wall 155 ms（见 04 文档 §4.11）。

**为什么把配置限死在两层？**  
6 层合并 + 动态配置 + 3 层 Scope 的直接副作用是"没人能说清一个值最终为什么是这个值"。两层 + 显式打印来源，是能把配置当作可运维对象的最小机制。

## 2.12 安全默认值

| 默认值 | 取值 | 理由 / 实测依据 |
|---|---|---|
| 传输加密 | mTLS 默认开启；明文仅 loopback + 显式 `plaintext-dev` | "默认安全"而不是"记得开 TLS"；实测中 Dubbox 即使含 mTLS 仍比 Dubbo 明文快，性能不是借口 |
| 身份注入 | `dubbox-principal` 只由 TLS 层写入（SPIFFE SAN URI）；客户端自设 → 拒绝 | 杜绝身份头伪造；与 SPIFFE 工作负载身份对齐 |
| 反序列化 | 仅 schema 声明类型；未知 `dubbox-*` 头拒绝 | 不存在动态类实例化攻击面，不需要 allowlist 匹配引擎 |
| 资源上限 | 单消息 4 MiB、单连接 100 条并发流（策略可收紧） | 默认值本身就是第一道防 DoS 闸门 |
| TLS 算法 | TLS 1.3 起；套件可配置，为后量子 KEM 留敏捷切换路径 | 密码学迁移是十年尺度工程；实测 AES-256-GCM 默认最好，ChaCha20 慢 ~2×，AES-128 无收益 |
| 传输小包 | `TCP_NODELAY=true` 固定开启、不可配置 | E2 实测冷启动 40 ms 根因：Java Socket 默认 Nagle × Linux 延迟 ACK；修复后冷首调 49.7 ms → 6.05–7.36 ms |
| 审计 | Call Ledger 记录元数据；payload 默认不落盘，只存分类与哈希 | 可追溯但不过度收集；数据分类来自 schema 注解 |

**为什么把 `TCP_NODELAY` 设为不可配置？**  
它不是调优项，是正确性默认值：关闭会让任何"新建连接 + 小包首调"多等 40 ms（开发/测试/冷启动场景最敏感），而几乎没有场景需要 Nagle。grpc-netty 默认开启，零依赖 transport 必须对齐。

## 2.13 可观测性：原生 OTel，带基数纪律

不内嵌 Prometheus 端点、不自建 registry。Dubbox 只按 OpenTelemetry 语义约定发射，导出后端由用户选择。核心指标集合刻意保持小：

- `rpc.dubbox.client.duration`、`rpc.dubbox.server.duration`（直方图 / 导出端按 gauge 输出）
- `rpc.dubbox.retry.budget.remaining`、`rpc.dubbox.budget.exhausted`
- `rpc.dubbox.policy.denied`、`rpc.dubbox.rate.limited`、`rpc.dubbox.message.too.large`

默认维度只含 service、method（受控集合）、status code、peer.zone；**tenant、user、参数值默认不进指标标签**——它们属于 Call Ledger，而不是时序库。日志结构化并与 trace 关联，默认 5% 采样（错误类指标 100% 保留，见 P5 优化）。

实现分两层：

- `dubbox-telemetry-otel`：OTLP/HTTP JSON（`/v1/metrics`，仅 JDK HttpClient，0 第三方依赖）；emit 入队无锁，后台 daemon 线程按 `flushIntervalMs` 批量导出，有界缓冲（默认 10,000 点）与失败计数，不重试、不反噬数据面。
- `dubbox-telemetry-otel-grpc`：OTLP/gRPC `:4317` gauge + `CallRecord` → Span/Log 桥接（traceId 由 `request_sha256` 前 32 hex 派生、spanId 确定性派生，client/server 同 trace，log 与 span 关联）。bench-host 上对真实 `otel/opentelemetry-collector-contrib:0.116.1` 端到端联调：20 指标点 / 4 spans / 4 logs，0 失败导出。

**为什么基线指标只有这几个？**  
P5 治理热路径实测显示：同步 telemetry sink 是 p99 主因（sequential +11~25%）。把指标集合做小、维度做受控、默认采样、异步批量导出，是让"可观测"不反噬延迟的前提。

## 2.14 Agent 原生：适配在边缘，语义在信封

Dubbox 不为 Agent 发明新协议，也不把 MCP / A2A 写进 wire 本体。只做三件事：

1. **生成**：编译/schema 发布时从同一份 descriptor 生成 MCP tools 与 A2A Agent Card；工具描述来自 proto 注释，lint 保证质量；能力描述与接口定义永不漂移。流式方法不自动变工具（避免把长连接/游标语义硬塞进一次 tool_call），而 A2A Card 用 `capabilities.streaming=true` 宣告能力。
2. **执行**：在数据面执行预算与深度——校验 `dubbox-budget` 签名与余额；超 `calls / bytes / cost / depth` 任一立即拒绝；预算令牌只由控制面/网关签发。
3. **审计**：Call Ledger 记录 principal、委派链摘要、intent、schema-hash、预算消耗、结果码；payload 只存分类与哈希，不存原文。

- **无状态优先**：服务端无会话；流式用 h2/h3 流或 SSE；可恢复性靠请求里的显式游标，而不是靠负载均衡把同一客户端钉在同一实例上。
- **防循环**：递归深度在信封中逐跳递减；跨服务环路检测属控制面（基于 trace 图下发熔断策略），不塞进进程内 SDK。
- **写方法幂等键由宿主生成**：MCP 适配器为写方法生成 `dubbox-idempotency-key`，不暴露给模型，避免模型伪造/复用键。

**为什么 Agent 适配不写进 wire？**  
MCP / A2A 规范仍在快速演进（P2 实现期间 MCP 已从 stdio 到 Streamable HTTP）。把适配层放在可选模块 `dubbox-agent`，信封里的 `budget / intent / delegation` 是 Dubbox 自有语义，不随外部协议摆动；若未来 MCP 成为所有调用的唯一入口，可把适配层前置而不改内核（ADR-09 撤回条件）。

## 2.15 多语言：规范先行，实现要薄

- **规范先行**：`spec/dubbox-1.md` 是规范性文档，配一套与语言无关的 conformance 夹具（用例、黄金字节、头部校验、错误体、流控边界），任何实现必须全过。
- **首发三语言**：Java 17（最低基线；推荐 Java 21 运行时启用虚拟线程）、Go（零第三方依赖，标准库 `crypto/tls` + `net/http` HTTP/2）、TypeScript（零依赖 `node:http2`）。
- **每语言 ≤ 2 人月维护成本**是"薄"的度量；做不到说明规范里塞了不该塞的东西。
- **WASM 拦截器**：第三方扩展以 wasm 模块在进程内沙箱运行（可选模块 `dubbox-wasm-interceptor`，零第三方依赖的解释器 + 燃料预算 + 只读宿主 ABI），解决"扩展点不敢开放给第三方"与"开放后又不敢用"的两难。

**为什么三语言共用一套夹具而不是"各自测各自的"？**  
P9 差分 fuzz 的实测说明了原因：三语言对畸形 trailer 头的行为此前完全不同（Java 抛异常、Go fail-open、TS NaN）。只有共享夹具 + 同输入差分，才能让"同一份规范，任何语言行为一致"成为可验证事实。

## 2.16 与 Dubbo 的关系：并存、桥接、迁移，不兼容

Dubbox 不承诺 `dubbo://` 与 hessian2 兼容——那等于把 L1/L5 两层债务原样继承。它与 Dubbo 的关系是"同一条 HTTP 语义上的两代实现"：

| 步骤 | 动作 | 说明 |
|---|---|---|
| STEP 01 | 新服务先上 Dubbox | 新服务用 gRPC 兼容形态暴露；Dubbo 3.3 消费方通过 Triple 直接调用，无需改协议 |
| STEP 02 | 存量 Dubbo 服务切 Triple | Dubbo 3.3 服务切到 `tri`，即可被 Dubbox 客户端以 gRPC 兼容形态访问；信封头对旧服务是普通 HTTP 头（E1/E3 实测） |
| STEP 03 | 网关双跑对比 | 入口按比例镜像流量到两套实现，对比结果码、延迟与 payload 哈希；差异进 Ledger |
| STEP 04 | 下线旧栈 | 确认无 `dubbo://` 流量后移除 bridge 与旧协议配置 |

两种桥（都在独立可选模块，不进入 core）：

- `dubbox-bridge-dubbo`：JSON 请求 → Dubbo 2.7 `GenericService.$invoke`，后端异常补全为结构化错误体（timeout/transport → `DUBBOX_UNAVAILABLE` 14/503 retryable，biz → `DUBBOX_INTERNAL` 13/500），新增 `DUBBOX_BRIDGE_BAD_REQUEST`（3/400）。适合存量 2.7。
- `dubbox-bridge-dubbo-triple`：直连 Dubbo 3.3 Triple（gRPC 兼容线格式）——schema 驱动 JSON↔protobuf `DynamicMessage` + h2c 轻量客户端 `GrpcH2Client` + 16 条结构化错误矩阵。**不依赖 Dubbo 客户端 / Netty**（唯一新增依赖 `protobuf-java`）——ROADMAP 原先预估需要 Dubbo 3.3 triple client（Netty 4.2），实测证明 gRPC 兼容线格式 + 自己的 H2 客户端即可直连。

**E3 实测暴露的 Dubbo 3.3 迁移陷阱（文档必须保留的事实）**：

1. `DubboBootstrap.await()` 是阻塞到停机的，`start().await()` 之后不会执行 READY 打印；
2. 继承 `GreeterImplBase` + REST 默认映射会触发 `AMBIGUOUS_MAPPING`（JSON 全部 HTTP 500），需按 Dubbo 3.3 stub 模式 `implements Greeter`；
3. 错误体是 trailers-only 的 `grpc-status/grpc-message`（放在响应头），且没有 `ErrorInfo` 结构化字段；
4. 同一异常 JSON 路径返回 HTTP 500 + `{"status":"500"}`，与 gRPC 码分叉——迁移桥必须统一映射。

## 2.17 十个关键决定（ADR 摘要）

| 编号 | 决定 | 放弃的选项 | 代价 | 撤回条件 |
|---|---|---|---|---|
| ADR-01 | 不新造线协议，定义"HTTP 上的用法"，三种形态（Binary / gRPC / JSON） | 自研二进制协议；仅 gRPC | 头部与文本解析开销；依赖 HTTP 栈能力 | 若 HTTP/3 生态长期碎片化且无法回落到 h2，重评 |
| ADR-02 | 必须与 gRPC wire 双向互通 | "更好的私有协议" | 受 gRPC 语义约束（错误码、trailer） | 不撤回：继承生态的入场券 |
| ADR-03 | 治理外置；内核无 Router / Cluster / Directory | SDK 内置七层治理 | 依赖控制面；小团队要接受静态模式 | 若目标用户完全没有控制面且拒绝外部依赖，可讨论"最小静态策略" |
| ADR-04 | 禁止运行时代码生成、classpath 扫描、字符串 key 配置 | SPI + `@Adaptive` 动态装配 | 失去"改配置不重启换实现"的便利 | 不撤回：动态性由控制面承担 |
| ADR-05 | 仅支持 Protobuf（Editions）+ JSON 映射 | hessian2 / 多序列化 SPI | 存量 hessian 服务不能直连 | 若出现不可替代的行业标准编码，以适配器形态加入 |
| ADR-06 | 默认 mTLS、默认有 deadline、写调用需幂等键才允许自动重试 | 兼容旧默认（明文、无 deadline、重试 N 次） | 迁移初期成本；旧客户端需改造 | 不撤回：A5 的底线 |
| ADR-07 | Java 17 最低基线；Java 21 推荐运行时（虚拟线程）；core 零运行时传递依赖；不依赖 Spring；`TCP_NODELAY=true` | Java 8；Spring 全家桶集成 | 排除锁在 Java 8 的存量用户 | 不撤回；Spring 集成以独立 optional 模块提供 |
| ADR-08 | 扩展点上限 12，进一需删一；预算写进 CI | 开放 SPI 生态、来者不拒 | 抑制第三方扩展早期热情 | 允许用 ADR 提高上限，但必须有删除配额对冲 |
| ADR-09 | Agent 走适配层（生成 MCP/A2A 视图），不写入 wire | 把 MCP/A2A 直接作为 Dubbox 协议 | 受 MCP/A2A 规范演进影响 | 若 MCP 成为所有调用唯一入口，可把适配层前置 |
| ADR-10 | 兼容窗口：wire 2 个大版本，API 1 个大版本；不承诺内部 SPI 兼容 | 无限向后兼容 | 每个大版本都有迁移工作 | 不撤回：防止复利的唯一机制 |

## 2.18 反臃肿宪法

**预算与门禁**（写入 CI / PR 规则）：

| 规则 | 阈值 | 门禁 | 违规处理 |
|---|---|---|---|
| 扩展点预算 | ≤ 12 | 扩展注册表计数进入 CI | 阻断合并；需 ADR 并删除一个旧扩展点 |
| 内核代码行 | ≤ 20,000 | cloc 门禁 | 移出核心或拆分；不允许"先合进来再说" |
| 单 PR 规模 | ≤ 800 行（不含测试） | PR 检查 | 要求拆分并附设计说明 |
| 运行时依赖 | core 传递依赖 = 0 | maven-enforcer + jdeps 白名单 | 阻断合并 |
| 配置项数量 | ≤ 40 | 配置 schema 清单 | 新增需设计评审 |
| 兼容矩阵 | wire ≤ 2 大版本；API ≤ 1 大版本 | Release 检查单 | 禁止新增"兼容别名协议" |
| 启动与包体 | 启动 ≤ 200 ms；core jar ≤ 500 KB | CI 基准 | 回归即阻断发布 |
| 删除配额 | 每个大版本删除 ≥ 5% 公开 API 或代码 | 版本 diff 统计 | 未达标须在 Release note 说明 |
| 新特性默认关闭 | 默认值不变 | 配置评审 | 默认开启视为破坏性变更，走大版本 |
| 无主模块日落 | 90 天无维护 | 模块清单巡检 | 标记 deprecated，两个 minor 后移除 |
| 依赖安全 | CVE 响应 ≤ 7 天 | SCA 扫描 | 阻断发布 |

**「进内核三问」**（全部回答"不能"才有资格进内核评审）：

1. **控制面能做吗？**——策略、路由、灰度、限流、熔断、预算签发、全局环路检测。能 → 不进内核。
2. **入口 / 网关能做吗？**——鉴权终止、入口限流、外部协议转换、Agent 工具暴露、南北向缓存。能 → 不进网关。
3. **调用方或工作流能做吗？**——重试状态机、补偿、Saga、长事务、编排。能 → 不进内核。

**删除机制**：删除配额（每个大版本 ≥ 5%）；日落政策；禁止兼容别名长期双轨；ADR 公开归档（记录"为什么当时不加"）；禁止隐式激活。

## 2.19 实测驱动的设计修正（实现阶段回写）

设计不是一次成稿。以下是 P0–P10 实测后发现必须写回设计/规范的内容：

| 来源 | 实测发现 | 对设计的修正 |
|---|---|---|
| E2 | 冷启动首调 49.7 ms 的根因是服务端 Nagle × Linux 40 ms 延迟 ACK；`TCP_NODELAY=true` 后 6.05–7.36 ms | 写入安全默认值表，固定不可配置 |
| E2 | 并发 p50/吞吐差距经 NIO 对照否证与 I/O 模型有关（+165 行、p99 恶化 36%） | 否决 NIO 事件循环预算；差距归入内核优化（池化、HPACK、写路径合并） |
| E2 | Java 17 基线达标；Java 21 虚拟线程并发 p50 −19%、吞吐 +16% | Java 17 最低基线 + Java 21 推荐运行时 |
| E1 | 未知 `dubbox-*` 头必须拒绝；`dubbox-principal` 客户端自设拒绝 | 信封规则写入规范 §3 与 conformance 用例 |
| E3 | Dubbo 3.3 错误体无 `ErrorInfo`、JSON 状态码分叉、`ImplBase` 映射歧义 | 规范 §4.1/§4.4/§7.2：统一状态码映射、trailers-only 摘要进响应头、禁止生成器重复登记 |
| E4 | 预算超限必须带 `scope/limit/retry_after_ms/fix_hint` 且 `retryable=false` | 写入规范 §4.2/§5 与 error-body JSON Schema |
| P0.2 | 服务端单连接 8 路并发 p99 348 µs 受 JDK HttpClient 单连接多路复用上限影响 | 默认客户端连接池 `pool=4`（每连接 2 路并发），`-Ddubbox.http.pool` 可调；p99 282.1 µs |
| P3 / E6 v2 | 32 KiB 首调失败：unary 响应 >16 KiB 未分帧（HTTP/2 默认 max frame 16384） | `H2Server` 按 16 KiB 分片、仅末帧 `END_STREAM`；`≤16 KiB` 保持单帧单写热路径 |
| P3 | 256 KiB sequential mean 比 Dubbo 明文慢 8%：JFR 显示 60.1% TLS/crypto、23.5% JDK HttpClient，服务端自有代码 5.5% | 修正验收口径为"同 TLS 同网络不高于 Dubbo 同轮"；后续方向为 `H2TlsClient` 替换 JDK HttpClient |
| P3 | gRPC-Java/Go 对 `content-length`、`grpc-status`、流控窗口的要求比 JDK HttpClient 严格 | 请求 `content-type: application/grpc` 时回应同型 content-type + trailers(grpc-status)；实现连接/流级发送窗口与轮转调度 |
| P5 | 同步 ledger / telemetry sink 是治理 p99 主因（sequential +11~25%） | 异步批量账本、采样遥测、惰性 SHA-256、ThreadLocal Builder、无锁 RetryBudget；`all-async` sequential p99 增量 ≤5% |
| P7 | Dubbo 3.3 Triple 业务异常是 `grpc-status 2 UNKNOWN`，未知方法 12 UNIMPLEMENTED，trailers-only 头 | 桥错误矩阵 16 条；`GrpcH2Client` h2c 客户端（不引入 Dubbo/Netty） |
| P8 | 恶意 WASM 模块可死循环 | 每次 invoke 燃料预算（默认 100k 步）+ 调用深度 64；超限失败关闭 `DUBBOX_INTERNAL`；只读宿主 ABI |
| P9 | 畸形 trailer 头三语言行为完全不同（Java 449/1000 抛异常、Go fail-open） | 规范 §4.4.1 客户端容错读取 + 三语言统一 + wire fuzz CI 门禁 |
| P10 | native-image 大包退化 +330%（平台无 AES-GCM 硬件加速，`-XX:-UseAES` 对照 +4.1×） | **负结论**：mTLS + 大包场景不建议 native-image；jlink 只省体积 |
| P11 | HTTP/2 服务端无并发流/头块/速率限额，8 类 DoS 攻击全部无拦截 | 规范 §2 新增抗 DoS 默认限额（0.4）；`H2Server` 强制 100 并发流、16 KiB 头块/头列表、128 头、RST/PING 100 帧/秒、默认 4 MiB 单消息（不依赖 `PolicySource`） |
| P12 | 仅凭 `spec/` 可实现互通 server，但暴露 25 条规范缺口/歧义（含 runner 5 字节 SETTINGS 帧缺陷） | 规范 0.5 固定 schema-hash 口径（整份 FileDescriptorSet 字节 SHA-256）、Echo 契约、错误 trailer 与流式语义；中立 `runner.py` 22/22；5 项设计决策留清单 |
| P13 | 规范 MUST 条款无到实现的映射，存在「规范写了但未实现」与「实现了但没测试」 | `spec/compliance.json` ↔ `compliance_check.py` CI 门禁；P12 后 36/36 covered，spec 0.8 扩至 **61 条 / 61/61 covered**（C37–C48 + 主题 16 的 C53–C61） |
| 主题 14 | 客户端 JDK HttpClient 占 23.5% 线程栈、单连接写锁在 8/16 线程封顶 ~3.4k rps | 新增 `H2TlsClient`（SSLSocket TLSv1.3+ALPN h2+mTLS、按线程 4 连接池、小请求合并写、连接/流发送窗口）；bench-host 4 场景全胜（64 B mean −61%、256 KiB mean −26.4%） |
| 主题 15 | 治理异步账本逐条入队 96–153 ns/rec 且丢 1.9万–25万条 | 每线程 64 条本地聚合 → 一次整批入队（85–99 ns/rec、零丢弃、`written+dropped` 守恒）；bench-host seq p99 +3.0% 达标、conc8 +9.8% 记残留 |
| 主题 16 | 预算令牌没有签发方与轮换口径 | spec 0.8 §5.1/§5.2 签发端点契约 + 密钥轮换/吊销；`dubbox-controlplane` 932 行参考实现 + 端到端轮换演练；矩阵扩至 61/61 |
| 主题 17 | 恶意 WASM 模块可致未受检异常（栈溢出 / local 越界静默返回 0 / memory.grow 截断） | 9 处缺陷全部改显式失败关闭 + 恶意矩阵 13 + fuzz 2（2 万例）+ spec 0.9 附录 B（宿主 ABI 与上限）；allow-all p50 42 ns |
| 主题 18 | 反向互操作只覆盖 Dubbox→Dubbo | `TripleInboundBridge` + 真实 Dubbo 3.3.8 consumer（`tri://`）7 用例；`GrpcH2Client` 补 TLS/ALPN h2（≤32 KiB 轻量、>32 KiB 回落 JDK） |
| 主题 19 | 官方 MCP/A2A 客户端对端未验证 | 官方 MCP TS SDK 1.32.3 / A2A JS SDK 1.3.0 各 7/7；修 Agent Card `preferredTransport` 声明（HTTP+JSON → JSONRPC） |
| P14 / P8 | 真实 istiod delta ADS/EDS 与自定义 `DubboxPolicy` | 真实 istiod 下发 EDS 通（修 2 处口径：cluster 名与时间戳版本串）；Istio 不能下发自定义 `DubboxPolicy` → 需独立控制面 |

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 741809d9-b0da-4747-9907-f3fd0203e4e7:9ee6f139-4a64-4f0e-92e7-664b91368379
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 741809d9-b0da-4747-9907-f3fd0203e4e7:9ee6f139-4a64-4f0e-92e7-664b91368379
  ReservedCode2: ""
---
