# Dubbox/1 线上协议规范 0.9（草案）

> 状态：**0.9 修订（2026-12-26，主题 17 WASM 拦截器宿主 ABI 与恶意模块健壮性）**：新增**资料性附录 B**（WASM 拦截器宿主 ABI 与失败关闭要求），不改动第 2–7 节规范性语义、不新增 conformance 用例；恶意/畸形模块必须失败关闭的实测矩阵见 `P17-RESULTS.md`。
> **0.8 修订（2026-12-26，主题 16 控制面）**：新增 §5.1 控制面签发端点契约（请求/响应/授权/审计/签名口径）与 §5.2 密钥轮换与吊销（多 `kid` 并存、≥24h 重叠窗口、吊销后 `cause=unknown_kid`）；`Budget.canonical/sign` 成为控制面与数据面共用口径；参考实现 `dubbox-controlplane`（HTTP 端点 + `BudgetIssuer` + `KeyRing` + `ControlPlaneMain` CLI）。
> **0.7 修订（2026-12-26 夜，B 类工程残余收口）**：§2 规则 5 补齐 HPACK 动态表上限随 `SETTINGS_HEADER_TABLE_SIZE` 协商（默认 4096，越权更新 → `GOAWAY(COMPRESSION_ERROR)`）、RFC 9113 §8.2 请求头合法性全量校验（违例 → `GOAWAY(PROTOCOL_ERROR)`）、入站队列字节上限（默认 8 MiB）、拒绝流不补发流级 `WINDOW_UPDATE`、进程级连接/全局流/线程限额（部署配置项）。
> **0.6 修订（2026-12-26）**：关闭 A 组设计决策——预算令牌 HMAC-SHA256 / `kid` / `exp` / 30s 偏差与 `DUBBOX_BUDGET_INVALID`（GA-16）；写方法 descriptor 注释注解 `@dubbox: method-kind=write`（GA-19）；gRPC 形态响应 `:status` 恒 200（GA-21）；信封多违规判定固定优先级（GA-22）；幂等重放契约与 `DUBBOX_IDEMPOTENCY_CONFLICT`（GA-23）；限流重试容差统一为 `1..ceil(1000/limit_qps)`（GA-03）；§8 覆盖边界声明与验证锚点表（GA-01/GA-25）；资料性附录 A HTTP/3 映射。`cases.json` 22 → 28 个规范性用例；真人洁净室复验（GA-24）记为排期项，不阻塞 0.6。
> 历史：**0.5（主题 12，2026-12-26）**：规范洁净室复现（隔离实现者仅读 `spec/`，用 Node 标准库实现 server，中立 `runner.py` 22/22 全过）。固定 `dubbox-schema-hash` 口径与 Echo 契约 `echo.proto`/`echo.pb`；澄清错误 trailer 头名（`dubbox-error-fix-hint`）与 `retry_after_ms` 双位置写出、成功流末尾 trailers、`grpc-timeout` 与 `dubbox-deadline` 取更严、`DUBBOX_SIMULATED` 注册、`message_too_large` 的 `actual_bytes` 原始请求体口径、§8 Echo 演示端点与 runner 契约；缺口与处置见 `experiments/p12-cleanroom/SPEC-GAPS.md`。**主题 11（2026-12-25）0.4 修订**：§2 规则 4 补全「默认 4 MiB 单消息上限不受策略源装配约束」与「并发流上限服务端强制（`RST_STREAM(REFUSED_STREAM)`）」，新增 §2 规则 5「抗 DoS 默认限额」；**P1.3 阶段 0.3 修订**（2026-12-23）：新增 `DUBBOX_MESSAGE_TOO_LARGE` 与 `DUBBOX_RATE_LIMITED`，并定义 §4.5 策略限额的数据面执行语义。对应白皮书 6.3/6.11 节与 ADR-02/ADR-07。
> 本文中的 **MUST / MUST NOT / SHOULD / MAY** 依 RFC 2119 解释。
> 规范性配套：`schema/`（信封头与错误体 JSON Schema）、`conformance/`（与语言无关的一致性夹具）。

---

## 1. 范围与设计立场

Dubbox/1 **不定义帧格式**，只定义「在 HTTP 上怎么用」：路径规则、Content-Type、调用信封、错误体，四件事。治理语义从私有协议字段移到标准 HTTP 头，使网关、代理、MCP Host 无需理解 Dubbox 内部即可读写同一个调用信封。

设计约束（来自白皮书，本规范落实）：

- ADR-02：信封头对 gRPC 生态是普通 HTTP 头，任何 grpc-* / Connect / gRPC-Web 客户端不加改造即可携带。
- ADR-07：零依赖不等于性能妥协；`TCP_NODELAY=true` 为固定默认值（E2 实测根因修复）。
- 6.11：Agent 语义适配在边缘（生成 MCP/A2A 视图），预算在数据面执行；SDK 只校验与扣减，不签发预算。

**术语**：*信封（envelope）* 指一组 `dubbox-*` HTTP 头；*形态（form）* 指同一语义下的编码/路径组合；*descriptor* 指由 `.proto` 编译出的服务描述及其哈希；*调用方* 指发起请求的一端，*服务端* 指接收请求的一端。

## 2. 传输与形态

| 形态 | 路径 | Content-Type | 传输 | 调用形状 |
|---|---|---|---|---|
| Binary（默认） | `POST /dubbox/{package}.{Service}/{Method}` | `application/dubbox+proto` | HTTP/2、HTTP/3 | unary、bidi |
| gRPC 兼容 | `POST /{package}.{Service}/{Method}` | `application/grpc`（含 `+proto` 变体） | HTTP/2（h3 可选） | unary + 四种流 |
| JSON 映射 | `POST /{package}.{Service}/{Method}` | `application/json` | HTTP/1.1、h2、h3 | unary、server-stream（SSE） |

规范性规则：

1. `{package}.{Service}` 为 proto fully-qualified service name，`{Method}` 为 PascalCase 方法名；服务端 MUST 以 descriptor（而非扫描/注册表）为路由唯一真源。
2. 三种形态共享同一套信封头与错误语义；编码差异 MUST NOT 改变错误语义（**状态码不得分叉**——E3 实测 Dubbo Triple JSON 路径 `500` 与 gRPC 码不一致，属反例，Dubbox 服务端 MUST 遵守第 5 节映射表）。0.6 明确（GA-21）：**gRPC 兼容形态的成功与错误响应 HTTP `:status` MUST 恒为 `200`**，错误只由 trailers / trailers-only 承载（§4.4）；HTTP 状态码（§4.1）仅在 JSON 映射形态作为错误状态承载（及客户端映射层投影）。
3. 消息帧：Binary 与 gRPC 兼容形态使用 gRPC 帧封装（1 字节压缩标志 + 4 字节大端长度 + 消息字节）；JSON 形态 unary 不加帧前缀，server-stream 使用 SSE（`data:` 行）。
4. 单消息上限默认 **4 MiB**（`DubboxPolicy.max_message_bytes`，超限语义见 §4.5；**未装配策略源时同样生效**）、单连接并发流上限默认 **100**（抗 DoS 默认值，不受策略放宽；服务端 MUST 在 `SETTINGS_MAX_CONCURRENT_STREAMS` 宣告并在超限时以 `RST_STREAM(REFUSED_STREAM)` 拒绝新流，不得为其分配状态或启动 handler 线程）。
5. **抗 DoS 默认限额**（服务端 MUST 强制执行，行为可观察）：
   - `SETTINGS_MAX_HEADER_LIST_SIZE = 16384`（按每字段 `len(name)+len(value)+32` 累加）与头数量上限 128；超限 → `GOAWAY(ENHANCE_YOUR_CALM)`；
   - `SETTINGS_HEADER_TABLE_SIZE = 4096`（HPACK 动态表上限）；动态表大小更新 MUST NOT 超过对端宣告上限，超限 → `GOAWAY(COMPRESSION_ERROR)`；
   - 请求头字段 MUST 符合 RFC 9113 §8.2（全小写 token 名、无控制字符、伪头顺序与禁连接头、`te` 仅允许 `trailers`），违例 → `GOAWAY(PROTOCOL_ERROR)`；
   - 头块（HPACK 压缩后）累计超过 16384 字节 → `GOAWAY(ENHANCE_YOUR_CALM)`；头块解码失败/截断 → `GOAWAY(COMPRESSION_ERROR)`；
   - `HEADERS` 未带 `END_HEADERS` 时 MUST 按 RFC 9113 §6.10 用同一流上的 `CONTINUATION` 重组头块（其他帧/其他流插入为协议错误）；
   - 每连接每秒 `RST_STREAM` 与非 ACK `PING` 均不得超过 100 帧，超限 → `GOAWAY(ENHANCE_YOUR_CALM)`；
   - 未完成请求体在同一连接上的累积上限 8 MiB（超限对超限流 `RST_STREAM(ENHANCE_YOUR_CALM)` 并丢弃状态）；超出单消息 4 MiB 上限的请求体不累积进内存（仍以 `DUBBOX_MESSAGE_TOO_LARGE` 的 `actual_bytes` 报告实收长度）；
   - 全双工/客户端流入站消息队列上限 256 条且 8 MiB 字节（默认），超限 → `RST_STREAM(ENHANCE_YOUR_CALM)` 并取消该流；
   - 被 `RST_STREAM(REFUSED_STREAM)` 拒绝的流 MUST NOT 补发流级 `WINDOW_UPDATE`。
   - 进程级连接数 / 全局活跃流 / 平台线程数为部署配置项（参考实现默认 1000 / 4096 / 512），超限连接直接关闭并计入拒绝计数。
6. 传输默认值：mTLS 开启（明文仅限 loopback + 显式 `plaintext-dev`）；TLS 1.3 起；`TCP_NODELAY=true` 固定开启、不可配置。

## 3. 调用信封

信封头名一律小写，值为字符串。处理规则以 E1（50/50 断言）实测为准：

| 头 | 必填性 | 语法 | 违例处理 |
|---|---|---|---|
| `dubbox-version` | MUST | `1`（当前大版本） | 缺失：`INVALID_ARGUMENT` / `DUBBOX_VERSION_REQUIRED`；不支持的大版本：`400` / `DUBBOX_VERSION_UNSUPPORTED` |
| `dubbox-deadline` | MUST | Unix 毫秒绝对时间，10 进制；若同时携带 gRPC 兼容头 `grpc-timeout`（数字+单位 `H/M/S/m/u/n`），有效截止时间取二者更早者（0.5 澄清，GA-13） | 缺失：`DUBBOX_DEADLINE_REQUIRED`；过期：`DEADLINE_EXCEEDED` / `DUBBOX_DEADLINE_EXPIRED`；非整数：`DUBBOX_DEADLINE_INVALID` |
| `dubbox-schema-hash` | MUST | 服务 descriptor 的 SHA-256 小写 hex（64 字符）；**口径自 0.5 起固定**：对包含该服务的整份 FileDescriptorSet 字节取 SHA-256（即 `protoc --proto_path=<root> --include_source_info --descriptor_set_out=<out>.pb <path>.proto` 的产物字节；同一 descriptor set 内多服务共享同一 hash）。规范配套契约：`conformance/echo.proto` → `conformance/echo.pb`（复现命令 `conformance/build_echo.sh`，hash `8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc`，已登记 `spec/registry.json` 并纳入 CI verify 门禁） | 缺失：`DUBBOX_SCHEMA_HASH_REQUIRED`；不一致：`DUBBOX_SCHEMA_MISMATCH`（metadata 带 `expected_hash`/`actual_hash`） |
| `dubbox-idempotency-key` | 写方法 MUST | 非空字符串，建议 ≤128 字符 | 写方法缺失：`DUBBOX_IDEMPOTENCY_KEY_REQUIRED`；同键重复调用 MUST 幂等（0.6 重放/冲突契约见 §6.1） |
| `dubbox-budget` | Agent 调用 MUST | 见第 5 节令牌文法 | 缺失、验签失败、超限见第 5 节 |
| `dubbox-principal` | MUST NOT 由客户端设置 | SPIFFE ID（`spiffe://…`） | 客户端自设：`DUBBOX_PRINCIPAL_CLIENT_SUPPLIED`；服务端只认传输层（mTLS）注入值 |
| `dubbox-tenant` | MAY | 非空字符串 | 网关注入；服务端不作为业务路由依据 |
| `dubbox-intent` | MAY（Agent 建议必填） | 任务/意图 ID | 仅审计与策略，不参与业务路由 |
| `dubbox-delegation` | MAY | 委派链摘要（Token Exchange / DPoP） | 仅审计 |
| `dubbox-retry-budget` | MAY | 比例（默认 `10%`） | SDK 本地令牌桶执行 |

处理规则：

1. **未知 `dubbox-*` 头 MUST 拒绝**（`INVALID_ARGUMENT` / `DUBBOX_UNKNOWN_HEADER`，metadata 带 `header` 名）——拼写错误静默变空语义是安全默认值的反面（E1 C5 实测拒绝路径）。非 `dubbox-` 前缀的未知头 MUST 忽略。
2. `dubbox-principal` 只由传输层写入；任何应用层自设 MUST 拒绝。缺省 mTLS 时该头 MUST 不存在。
3. `traceparent`/`tracestate` 按 W3C Trace Context 透传，Dubbox 不另造追踪头。
4. 对 gRPC / Connect / gRPC-Web 客户端，信封头 MUST 表现为普通 HTTP 头：不破坏任何既有客户端（E1 50/50 证据）；存量服务端（未实现信封校验，如 Dubbo Triple）MAY 忽略全部 `dubbox-*` 头，见第 7 节迁移。
5. **多违规判定优先级**（0.6，GA-22）：同一请求存在多个信封违规时，服务端 MUST 按以下固定顺序判定并只返回首个违规：`dubbox-principal` 客户端自设 → 未知 `dubbox-*` 头 → `dubbox-version` 缺失/不支持 → `dubbox-deadline` 缺失/非法/过期 → `dubbox-schema-hash` 缺失/不一致 → 写方法缺 `dubbox-idempotency-key`。信封校验通过后依次执行预算令牌验签（§5）、拦截器、策略 `deny`、`max_message_bytes`、`max_qps_per_principal` 与 handler（§4.5 第 3 条）；夹具只断言表内首个违规的 reason，不依赖实现内部检查顺序。

## 4. 错误模型

错误体采用 `google.rpc.Status` 结构（gRPC 状态码 0–16 全兼容），两层编码：

- **基础码**：gRPC 状态码（trailer `grpc-status` / Connect code），保证 gRPC 生态兼容。
- **语义 reason**：`google.rpc.ErrorInfo.reason` 携带 `DUBBOX_*` 字符串；`metadata` 携带机器可读字段。
- **每个错误 MUST 携带**：`retryable`（bool）、`retry_after_ms`（int ≥ 0，不可重试时为 0）、`fix_hint`（人/模型可读的下一步建议）。错误体是给运维和模型看的 API（E4 实测：模型凭 `fix_hint` 与 `retryable:false` 正确停止重试）。

### 4.1 gRPC 基础码 ↔ HTTP 状态映射（JSON 形态）

采用 Google 标准 gRPC↔HTTP 映射；Dubbox 服务端 MUST 用同一映射，禁止 JSON 路径另设 `500` 兜底（E3 反例）：

`OK→200`；`CANCELLED→499`；`UNKNOWN→500`；`INVALID_ARGUMENT→400`；`DEADLINE_EXCEEDED→504`；`NOT_FOUND→404`；`ALREADY_EXISTS→409`；`PERMISSION_DENIED→403`；`RESOURCE_EXHAUSTED→429`；`FAILED_PRECONDITION→400`；`ABORTED→409`；`OUT_OF_RANGE→400`；`UNIMPLEMENTED→501`；`INTERNAL→500`；`UNAVAILABLE→503`；`DATA_LOSS→500`；`UNAUTHENTICATED→401`。

### 4.2 Dubbox 语义 reason 注册表（0.3）

| reason | 基础 gRPC 码 | HTTP（JSON 形态） | metadata 必带 |
|---|---|---|---|
| `DUBBOX_VERSION_REQUIRED` | `INVALID_ARGUMENT`(3) | 400 | — |
| `DUBBOX_VERSION_UNSUPPORTED` | `INVALID_ARGUMENT`(3) | 400 | `version` |
| `DUBBOX_DEADLINE_REQUIRED` | `INVALID_ARGUMENT`(3) | 400 | — |
| `DUBBOX_DEADLINE_INVALID` | `INVALID_ARGUMENT`(3) | 400 | `value` |
| `DUBBOX_DEADLINE_EXPIRED` | `DEADLINE_EXCEEDED`(4) | 504 | `deadline_ms` |
| `DUBBOX_SCHEMA_HASH_REQUIRED` | `INVALID_ARGUMENT`(3) | 400 | — |
| `DUBBOX_SCHEMA_MISMATCH` | `INVALID_ARGUMENT`(3) | 400 | `expected_hash`、`actual_hash` |
| `DUBBOX_IDEMPOTENCY_KEY_REQUIRED` | `INVALID_ARGUMENT`(3) | 400 | `method`（全限定方法名，无前导 `/`，如 `shop.v1.OrderService/CreateOrder`——0.5 明确，洁净室 GA-05） |
| `DUBBOX_UNKNOWN_HEADER` | `INVALID_ARGUMENT`(3) | 400 | `header` |
| `DUBBOX_PRINCIPAL_CLIENT_SUPPLIED` | `PERMISSION_DENIED`(7) | 403 | — |
| `DUBBOX_POLICY_DENIED` | `PERMISSION_DENIED`(7) | 403 | `policy_id`、`fix_hint` |
| `DUBBOX_BUDGET_EXHAUSTED` | `RESOURCE_EXHAUSTED`(8) | 429 | `scope`、`limit`、`retry_after_ms` |
| `DUBBOX_BUDGET_INVALID` | `INVALID_ARGUMENT`(3) | 400 | `cause`（`malformed` / `unknown_kid` / `bad_signature` / `expired`）、`token_id`（可解析时） |
| `DUBBOX_IDEMPOTENCY_CONFLICT` | `ALREADY_EXISTS`(6) | 409 | `method`（全限定方法名，无前导 `/`）、`key` |
| `DUBBOX_UNKNOWN_METHOD` | `NOT_FOUND`(5) | 404 | `method`（全限定方法名，无前导 `/`） |
| `DUBBOX_UNAVAILABLE` | `UNAVAILABLE`(14) | 503 | `method`（可选） |
| `DUBBOX_MESSAGE_TOO_LARGE` | `RESOURCE_EXHAUSTED`(8) | 413 | `limit_bytes`、`actual_bytes` |
| `DUBBOX_RATE_LIMITED` | `RESOURCE_EXHAUSTED`(8) | 429 | `limit_qps`、`retry_after_ms` |
| `DUBBOX_INTERNAL` | `INTERNAL`(13) | 500 | — |
| `DUBBOX_BRIDGE_BAD_REQUEST` | `INVALID_ARGUMENT`(3) | 400 | `backend`、`bridge`（桥端点请求体非法） |
| `DUBBOX_SIMULATED` | `UNKNOWN`(2) | 500 | —（一致性演示端点 `Passthrough` 固定返回：`message="simulated backend failure"`、`retryable=false`、`retry_after_ms=0`；0.5 增补，GA-09） |

白皮书 6.3 的三个语义码（`DUBBOX_BUDGET_EXHAUSTED`/`DUBBOX_POLICY_DENIED`/`DUBBOX_SCHEMA_MISMATCH`）对应上表后三行的特殊映射；信封违例统一落在 `INVALID_ARGUMENT` + 具体 reason（E1 实现即此形态）。

### 4.3 错误体 JSON 形态（normative projection）

```json
{
  "code": "DUBBOX_BUDGET_EXHAUSTED",
  "grpc": "resource_exhausted",
  "grpc_code": 8,
  "message": "budget calls exhausted",
  "retryable": false,
  "retry_after_ms": 1000,
  "fix_hint": "Do not retry; request a new budget token from the control plane.",
  "details": { "scope": "calls", "limit": "3", "policy_id": "budget:tok-budget-3" }
}
```

约束：`code` 取上表 reason；`grpc` 为小写 gRPC 码名；`details` 对应 ErrorInfo metadata；三种形态下**同一错误必须产出同一 `code`/`grpc`/`details`**，仅承载位置不同（gRPC 形态放 trailers + ErrorInfo；JSON 形态放 HTTP 状态码 + JSON 体）。

### 4.4 承载位置

- gRPC/Connect 形态：错误经 trailers（或 trailers-only 响应）承载；**trailers-only 时 `grpc-status`/`grpc-message` 与 `ErrorInfo` 摘要 MUST 出现在响应头**（E3 实测 Go 客户端只读 Trailer 会拿到空值，Dubbox 实现必须在两种位置语义一致）。
- JSON 形态：HTTP 状态码按 4.3 映射，body 为错误体 JSON。
- 禁止「裸错误串」：任何形态的 MUST 至少可解析出 `code`、`grpc`、`retryable`、`fix_hint`。
- 成功流式响应（0.5 澄清，GA-14）：unary / server-stream / client-stream / bidi 成功响应均以 trailing HEADERS 结束并携带 `grpc-status: 0`（DATA 帧不以 END_STREAM 代替成功 trailers），与 errors trailers-only 形态对称；`runner.py` 以此为流完成判据。
- gRPC 形态错误写出口径（0.5 澄清，GA-07/GA-08；0.6 关闭 GA-21）：trailers/trailers-only 头名为 `grpc-status`、`grpc-message`、`dubbox-error-code`、`dubbox-error-retryable`、`dubbox-error-retry-after-ms`、`dubbox-error-fix-hint`、`dubbox-error-details-<key>`；`DUBBOX_RATE_LIMITED` 与 `DUBBOX_BUDGET_EXHAUSTED` 同时把 `retry_after_ms` 写入顶层头与 details（同值，字符串化）；`fix_hint` 写入 `dubbox-error-fix-hint`；**gRPC 兼容形态的成功与错误响应 `:status` MUST 恒为 `200`**（trailers-only 措辞下即 HTTP 状态码不承载错误语义；HTTP 状态码由 §4.1 在 JSON 形态与客户端映射层投影）。

**4.4.1 客户端对 trailer 头的容错读取（0.3 增补，三语言 SDK 同口径）**

线对端不一定干净：头值可能畸形、大小写不一、缺省。SDK MUST 按下表归一化，**不得抛未受检异常**（主题 9 差分 fuzz 校验）：

| 头 | 规则 |
|---|---|
| `grpc-status` | 缺失 = 成功（trailers-only 语义，得 0）。存在时去前后空白后必须是 1–3 位十进制数字（ASCII `0-9`，允许前导 0）且 ≤16，取该值；否则按 `unknown`（2）处理 |
| `dubbox-error-code` | 缺失或空串 → `DUBBOX_INTERNAL`；否则原样保留 |
| `dubbox-error-retryable` | 仅严格等于小写 `true` 时为 true；其余（`TRUE`、`1`、` true`、缺失）→ false |
| `dubbox-error-retry-after-ms` | 去前后空白后为 ≤18 位十进制数字（允许前导 0）→ 该值；否则（负数、小数、科学计数、溢出、垃圾）→ 0 |
| `grpc-message` | 缺失或空串 → `"error"` |
| `dubbox-error-details-<key>` | 去掉前缀取 `key`；同名多值以 `", "` 合并 |
| HTTP 状态 | `code=DUBBOX_MESSAGE_TOO_LARGE` → 413；否则按 §4.1 由 gRPC 码映射；非法码（已归一为 2）→ 500 |

注：本表只约束**读**（规范化投影）；上述畸形值不在服务端写出集合内（服务端必须写合规值，见 §4.4 第一条）。

### 4.5 控制面策略限额的执行语义（0.3）

控制面 `DubboxPolicy` 的两个限额字段在 0.3 起**必须由数据面执行**（0.1/0.2 只解析与持久化）：

1. **`max_message_bytes`**（单条消息字节上限，默认 4 MiB）：服务端 MUST 在解码/调用 handler 之前检查请求体长度，超限 → `DUBBOX_MESSAGE_TOO_LARGE`（`RESOURCE_EXHAUSTED`(8) / HTTP 413 / `retryable=false`），metadata MUST 带 `limit_bytes`、`actual_bytes`，`fix_hint` 必填（"拆分消息或由控制面提高上限"）。客户端 SHOULD 在发送前做同口径预检，省一次网络往返。0.5 澄清（GA-04）：`actual_bytes` 按 HTTP 请求体实收原始字节计（不含 HTTP/2 帧头，也不扣除 5 字节 gRPC 前缀；度量夹具直接发送的 5 MiB 零字节体即 `5242880`），超限块必须丢弃而不累积进内存，并在观察 END_STREAM/RST 得到完整实收长度后返回错误。
2. **`max_qps_per_principal`**（方法级、每 principal 每秒请求配额；0 = 不限）：令牌桶容量 = 配额、补充速率 = 配额/秒；超限 → `DUBBOX_RATE_LIMITED`（`RESOURCE_EXHAUSTED`(8) / HTTP 429 / `retryable=true`），metadata MUST 带 `limit_qps`、`retry_after_ms`（补足 1 个令牌所需毫秒数，向上取整，≥1）。**配额是拒绝而不是排队**：不得阻塞调用等待令牌。0.5 澄清（GA-03），0.6 统一（GA-03 关闭）：空桶时 `retry_after_ms = ceil(1000 / limit_qps)`（`limit_qps=50` 为 20 ms）；顺序调用期间若已有部分补充，执行器 MUST 让顶层 `dubbox-error-retry-after-ms` 头与 details `retry_after_ms` 同值且落在 `1..ceil(1000 / limit_qps)` 闭区间（`limit_qps=50` 即 `1..20`），不得要求固定值 20。无 principal 的明文一致性场景使用统一匿名计数键（GA-20）。
3. **判定顺序**（先廉价后昂贵，0.6 对齐 GA-22）：信封校验（§3 规则 5 优先级）→ 预算令牌验签（§5，`DUBBOX_BUDGET_INVALID`）→ 方法 `deny` → `max_message_bytes` → `max_qps_per_principal` → handler（拦截器挂接点在信封通过后、`deny` 之前）。三者的客户端行为不同：`DUBBOX_POLICY_DENIED` 与 `DUBBOX_MESSAGE_TOO_LARGE` 不重试；`DUBBOX_RATE_LIMITED` 是否自动重试取决于 `retryable` 与策略 `retryable_codes`（预算作者权，客户端不擅自重试）。
4. 策略快照限额（`DubboxPolicy.max_message_bytes` 收紧值、`max_qps_per_principal`）在装配了 `PolicySource`（xDS / 静态缓存）时生效；未装配策略源时默认单消息上限 4 MiB 仍然生效（§2 规则 4），两者取更严者。`max_qps_per_principal` 的计数键是「方法 × principal」，principal 只取传输层注入值（§3），不可被 `dubbox-principal` 头伪造。

## 5. 预算令牌（`dubbox-budget`）

文法（0.6，GA-16 关闭；字段顺序固定、全部必填）：

```
dubbox-budget = "v1;id=" token-id ";calls=" 1*DIGIT ";bytes=" 1*DIGIT ";cost=" 1*DIGIT
                ";depth=" 1*DIGIT ";exp=" 1*DIGIT ";kid=" key-id ";sig=" 64HEXDIG
token-id = 1*128 非空可打印 ASCII（不含 ";"）
key-id   = 1*32 (ALPHA / DIGIT / "." / "_" / "-")
sig      = 小写 hex(HMAC-SHA256(密钥[kid], "sig=" 之前的整个 ASCII 序列化串))
```

字段语义：`id` 令牌标识（≤128 字符）；`calls` 调用次数上限、`bytes` 累计请求字节上限、`cost` 成本单位上限、`depth` 允许递归深度；`exp` 过期 Unix 秒；`kid` 密钥标识；`sig` 签名。规范序列化串为 `v1;id=…;calls=…;bytes=…;cost=…;depth=…;exp=…;kid=…`（不含 `;sig=` 及签名值）。测试固定向量：密钥 32 字节 `000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f`、`kid=k1`，正/负向量见 `conformance/golden/budget-vectors.json`（`validate.py` 用同表重算 HMAC 并断言 `cause`）。

规则：

1. 签发只发生在控制面/网关；数据面（SDK/服务端）MUST 校验签名并扣减，MUST NOT 签发。密钥分发、轮换与吊销由控制面负责，数据面只读 `kid → 密钥` 映射；实现建议每 `kid` 随机 ≥32 字节并支持并存多 `kid`（非规范性建议）。
2. 验签规则（0.6，GA-16）：服务端 MUST 按 `kid` 查密钥校验 HMAC-SHA256（常量时间比较）并检查 `exp`：允许 ≤30s 时钟偏差（`now > exp + 30` 才判过期）。任一失败 → `DUBBOX_BUDGET_INVALID`（`INVALID_ARGUMENT`(3) / HTTP 400 / `retryable=false`），metadata MUST 带 `cause`（`malformed` | `unknown_kid` | `bad_signature` | `expired`）及可解析时的 `token_id`，`fix_hint` 必填（"Request a fresh dubbox-budget token from the control plane; do not edit or reuse expired tokens."）。字段缺失/顺序错误/数字非法/`kid` 或 `sig` 字面非法 → `cause=malformed`；`kid` 不在服务端密钥表（含服务端未配置任何密钥）→ `cause=unknown_kid` 且 MUST fail-closed；签名不符 → `cause=bad_signature`；过期 → `cause=expired`。数据面 MUST NOT 在验签失败时调用 handler。
3. `calls`（调用数）、`bytes`（累计请求字节）、`cost`（成本单位）、`depth`（允许的递归深度）任一超限 → `DUBBOX_BUDGET_EXHAUSTED`（429/`RESOURCE_EXHAUSTED`），metadata MUST 带 `scope`（`calls|bytes|cost|depth`）、`limit`、`retry_after_ms`，且 `fix_hint` 必填。
4. `depth` 在信封中**逐跳递减**；减至 0 后的再调用 MUST 拒绝（scope=depth）。跨服务调用环的全局检测属控制面职责（trace 图），不在单进程 SDK 内实现。
5. 扣减在数据面完成；`retryable` 语义：预算超限 MUST 为 `false`（重试不会恢复预算），`retry_after_ms` 指向新令牌/配额窗口。
6. （0.5 澄清，0.6 GA-15/GA-16/GA-17 收口）Echo 演示端点的预算错误 `details.policy_id` 取 `budget:<token-id>`，`retry_after_ms` 固定 1000；`Budget` 始终拒绝，`BudgetCalls` 按「端点 × 令牌 id」在进程内计数（`calls=N` 前 N 次成功，其后稳定拒绝）；`ConformanceServer` 配置固定测试密钥 `kid=k1`，夹具携带合法令牌（`exp=4102444800`）或针对性负向量（`bad_signature` / `expired`）。令牌计数作用域（"端点 × 令牌 id"）仅用于一致性演示端点；生产跨副本扣减作用域仍属控制面/存储设计（主题 16 后续）。

### 5.1 控制面签发端点（0.8，主题 16）

签发只发生在控制面；本节约定签发接口的**契约与审计**（数据面仍只验签，§5 规则 1）。参考实现 `dubbox-controlplane`（HTTP 端点 + `BudgetIssuer`），规范不规定传输细节，但要求以下语义：

1. **请求**：`POST /v1/budget/issue`，JSON 对象字段 `principal`（全限定 SPIFFE 标识）、`id`（令牌标识，1..128 安全字符）、`calls`、`bytes`、`cost`（均为 1..18 位十进制正整数）、`depth`（非负整数）、`ttl_seconds`（正数）；`exp = now + ttl_seconds`（Unix 秒）。
2. **授权**：MUST 先授权后签发；未登记的 `principal`、超过配置上限的 `calls`/`bytes`/`cost`/`depth`/`ttl_seconds` 一律拒绝（fail-closed）。参考实现默认全部拒绝，需显式登记允许前缀或全名（`IssuePolicy`）。
3. **响应**：成功 `200` 返回 `token`（§5 文法）、`token_id`、`kid`、`exp`、`canonical`（即 `sig=` 之前的规范序列化串，便于客户端核对）；失败返回 `code` + `reason`：`CP_ISSUE_DENIED`（403）、`CP_ISSUE_INVALID`（400）、`CP_NO_ACTIVE_KEY`（503，无当前签发密钥时 MUST 拒绝签发）。
4. **签名口径**：`sig = HMAC-SHA256(密钥[kid], canonical)` 小写 hex，`canonical` 与 §5 文法完全一致（控制面签发与数据面验签共用同一函数：`Budget.canonical` / `Budget.sign` / `Budget.parse`）。
5. **审计**：每次签发与拒绝 MUST 记录审计条目（`ts_ms`、`action`、`principal`、`token_id`、`kid`、`ok`、`error`、`reason`）；审计 MUST NOT 记录令牌原文与密钥材料（只记 `token_id`/`kid`）。
6. **鉴权**：配置管理令牌时，除健康检查外的控制面端点 MUST 校验 `Authorization: Bearer <token>`（常量时间比较）；控制面默认只监听回环地址。

### 5.2 密钥轮换与吊销（0.8，主题 16）

1. **多 `kid` 并存**：数据面 MUST 支持按 `kid` 查表并存多个验签密钥；轮换后旧 `kid` 在重叠保留窗口内继续验签（规范建议 ≥24h，参考实现 `KeyRing.RETENTION_SECONDS = 24h`）。
2. **轮换**：`POST /v1/keys/rotate {"kid"}` 生成 ≥32 字节随机密钥并设为当前签发用 `kid`；旧 `kid` 保留在验签集合（仅不再签发）。
3. **吊销**：`POST /v1/keys/retire {"kid"}` 从验签集合移除该 `kid`；此后携带该 `kid` 的令牌在数据面 MUST 回落到 `DUBBOX_BUDGET_INVALID` 且 `cause=unknown_kid`（fail-closed，§4.2）。
4. **查询**：`GET /v1/keys` 返回 `active` 与 `kids` 列表，MUST NOT 返回密钥材料；`GET /v1/audit` 返回 NDJSON 审计。
5. **密钥存储**：生产密钥由密钥管理系统下发；参考实现内存持有（或 0600 权限文件，`KeyRing.save/load`），数据面只接收 `kid → 密钥` 映射（`H2Server.budgetKeys`），不依赖控制面在线。
6. **演练**：轮换不得导致在途令牌失效——重叠窗口内旧令牌可验；吊销后旧令牌 MUST 被拒且新令牌仍可验（见 `RotationDrillTest` / `ControlPlaneMain rotate-demo`）。

## 6. 幂等、重试与安全默认

1. **写调用**（生成、修改、删除语义的方法，由 descriptor 注释注解 `@dubbox: method-kind=write` 声明，默认 read；见 §8 与 `SchemaRegistry.writeMethods`）缺 `dubbox-idempotency-key` 时服务端 MUST 拒绝（`DUBBOX_IDEMPOTENCY_KEY_REQUIRED`），且该调用不参与任何自动重试。
2. `dubbox-retry-budget` 缺省 10%；重试只允许幂等调用或带幂等键的写调用。
3. `dubbox-principal` 仅由传输层注入；`dubbox-tenant`/`dubbox-delegation` 由网关注入，服务端 MUST 记录 Ledger（元数据 + 分类 + 哈希，不落 payload 原文）。
4. 反序列化只认 schema 声明类型；不存在动态类型实例化。

### 6.1 幂等重放契约（0.6，GA-23 关闭）

写方法在同键重复调用时按以下契约执行（适用于三种形态；`dubbox-idempotent-replay` 为响应头，不在 §3 请求信封头表内）：

1. **作用域键**：存储键 MUST 至少包含 `principal`、`tenant`（缺省为空）、全限定 `method` 与 `dubbox-idempotency-key`（规范拼法 `principal|tenant|method|key`）；不同 principal/方法即使用相同 key 也不得串用重放结果。
2. **载荷指纹**：`fingerprint = SHA-256(原始请求体字节)`（不解析、不含传输帧前缀；gRPC 形态取 gRPC 帧内消息字节）。
3. **重放**：同作用域键且指纹一致、存在首个成功结果时，服务端 MUST 直接返回该成功结果（不再执行 handler），并在 unary 响应初始 HEADERS（gRPC 形态）或 HTTP 响应头（JSON 形态）携带 `dubbox-idempotent-replay: true`；首个成功响应 MUST NOT 携带该头。
4. **冲突**：同作用域键但指纹不同 → 服务端 MUST 返回 `DUBBOX_IDEMPOTENCY_CONFLICT`（`ALREADY_EXISTS`(6) / HTTP 409 / `retryable=false`），metadata MUST 带 `method`（无前导 `/`）与 `key`，`fix_hint` 必填（"Use a new dubbox-idempotency-key for a different request payload."）。
5. **失败不缓存**：handler 抛出错误/非成功响应 MUST NOT 写入重放存储；同键后续重试应正常执行。
6. **并发同键**：首个请求在途时，后到同键请求 SHOULD 等待首个结果（single-flight）；首个失败则后到者可执行。
7. **存储边界**：0.6 参考实现为单实例进程内存储，默认 TTL 24h、条目上限 4096（淘汰最旧成功项）；跨副本共享存储（Redis/DB 等）属部署与控制面职责，不在内核强制。
8. **夹具语义**：`Echo/IdempotentWrite` 为写方法演示端点；`cases.json` 的 `idempotent_replay_ok`（首次无 replay 头、第二次 `replay=true`）与 `idempotency_conflict`（同键不同 payload → 6/409）由 Go/TS conformance 与 `runner.py` 断言。

## 7. 与 gRPC / Connect / 存量服务的互操作

1. 信封头是普通 HTTP 头：gRPC、Connect、gRPC-Web、Envoy、grpcurl MUST NOT 因其报错（E1 50/50，四种模式）。
2. **迁移桥（bridge）规范**（E3 条件的规范化）：
   - 桥 MUST 将后端错误补全为结构化错误体（`ErrorInfo` + `retryable`/`retry_after_ms`/`fix_hint`）——trailers-only 的裸 `grpc-message` 文本不合格；
   - 桥 MUST 统一 JSON 与 gRPC 的状态码映射（消灭 E3 观察到的 `500` 分叉）；
   - 从 descriptor 生成的多形态端点 MUST 禁止同一方法重复登记映射（E3 `ImplBase` 歧义反例：生成器以 descriptor 为唯一真源，一个方法一条映射）。
3. 存量调用方（不带信封头）调用迁移桥 MUST 可通（E3 T2）；但 Dubbox 原生服务端对缺失必填头 MUST 拒绝——两种行为按端点能力声明，不混淆。
4. 桥端点自身收到的请求体非法（无法解析 / 缺方法名 / 参数类型长度不匹配）时 MUST 返回 `DUBBOX_BRIDGE_BAD_REQUEST`（`INVALID_ARGUMENT` 3 / 400，retryable=false），不得透传后端异常。0.5 澄清（GA-18）：metadata `backend` 取目标服务全限定名（如 `dubbox.conformance.v1.Echo`），`bridge` 取请求路径。

## 8. Conformance（一致性）

一致性夹具位于 `conformance/`，与语言无关：

- `cases.json`：28 个规范性用例（E1 信封/错误模型 + E4 预算超限 + 0.3 策略限额 + P2 流式 + P3 取消/超时 + 迁移桥 + fuzz 回归 + 0.6 判定优先级 2 例、预算验签/过期 2 例、幂等重放/冲突 2 例），每个用例含请求头集、期望基础码、期望 reason 与必带 metadata；用例数由 `validate.py` 与 `compliance_check.py` 一起校验（不得与规范正文漂移）。
- `proto/dubbox/conformance/v1/echo.proto` + `echo.pb`：一致性契约 descriptor set（唯一规范契约，所有用例共用；`build_echo.sh` 复现，hash 已登记 `registry.json`）；0.6 增加 `IdempotentWrite` 与 `@dubbox: method-kind=write` 注解（hash `8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc`）。
- `golden/`：unary gRPC 帧黄金字节（帧前缀 + 消息 hex）与 `budget-vectors.json`（GA-16 固定密钥/`kid=k1` 的 valid / expired / bad_signature / unknown_kid 令牌向量及期望 `cause`）。
- `validate.py`：可执行校验器——用 `schema/` 校验每个用例的请求头集与期望错误体，重算黄金帧与预算令牌向量，全绿输出 PASS。
- `runner.py`：仅依赖 Python 标准库的中立执行器（手写 HTTP/2 prior-knowledge 客户端 + HPACK/Huffman + 接收侧流控）；用法 `python3 runner.py --port <native> [--bridge-port <bridge>] [--host 127.0.0.1] [--json <out>]`。目标服务端必须暴露原生端口（完整信封校验）与可选迁移桥端口（接受无信封存量请求，§7.3），均为 loopback 明文 h2c（0.5 澄清，GA-18）。28 个用例均驱动 gRPC binary 形态（含 0.6 幂等重放/冲突、信封优先级、预算负向量）；Binary / JSON / Connect / gRPC-Web 与 §2 抗 DoS 帧率限额不在 runner 覆盖范围（GA-01 覆盖边界见 §8.1）。
- **Echo 演示端点语义**（`echo.proto` 注释与 `runner.py` 断言的规范化，GA-10/GA-11/GA-12/GA-13/GA-20）：server 对消息体不透明，除 `Collect` 外逐字节回显。
  - `Echo`/`Create`：unary 回显；`Create` 为写方法（descriptor 注释 `@dubbox: method-kind=write`），缺 `dubbox-idempotency-key` → `DUBBOX_IDEMPOTENCY_KEY_REQUIRED`（`details.method` 无前导 `/`，GA-05）。`IdempotentWrite`（0.6，GA-23）同为写方法：同键同 payload 重放首个成功结果并带响应头 `dubbox-idempotent-replay: true`，同键不同 payload → `DUBBOX_IDEMPOTENCY_CONFLICT`（`details.method` 为 `dubbox.conformance.v1.Echo/IdempotentWrite`、`details.key` 回显请求键）。
  - 写方法注解（0.6，GA-19 关闭）：写方法 MUST 通过 descriptor 前导注释中独立一行的 `@dubbox: method-kind=write` 声明（`SourceCodeInfo` leading comments 逐行精确匹配；无注解默认 read）；`SchemaRegistry.writeMethods` 由 descriptor 计算写方法集合，`lint` 拒绝任何其他 `@dubbox: method-kind=...` 拼写（或残留 `@dubbox` 自造注解）。测试专用头 `x-dubbox-method-kind` 不是规范信封头，服务端 MUST 忽略它（不得据此改变方法类型判定；仅夹具/测试端用它选择演示端点）。
  - `Deny`：策略拒绝，`policy_id="pol-deny-pii-region"`；`RateLimit`：`max_qps_per_principal=50` 每 principal 令牌桶；`TooLarge`：`max_message_bytes=4 MiB`；`Budget`：固定预算耗尽；`BudgetCalls`：按令牌 id 计数（见 §5 第 6 条）；`Passthrough`：固定 `DUBBOX_SIMULATED`（`UNKNOWN`(2)/500）。
  - `StreamN`：回 3 条与请求相同的消息；`Hang`：不发不结束，等待 `RST_STREAM` 取消或 deadline 到期；`Slow`：默认 2 s 后回 1 字节 `0x01`，若 `grpc-timeout`/`dubbox-deadline` 更早到期则只发 `grpc-status: 4` trailers-only；`Collect`：客户端半关闭后回 ASCII `count=<N>;bytes=<M>`，`<M>` 为各消息 payload 字节数之和（不含每消息 5 字节 gRPC 帧前缀）；`Chat`：收完所有请求帧后半关闭逐条回显（half-duplex）；`ChatDuplex`：每收一条立即回显（增量交错）。
  - `StreamStats`：unary 回 ASCII `active=<活跃请求流数>;cancelled=<累计 RST_STREAM(CANCEL=8) 流数>`；计数为进程内，包含当前 `StreamStats` 请求自身，流关闭时递减活跃数/累加取消数（GA-11）。

### 8.1 覆盖边界声明（0.6，GA-01 / GA-25）

| 范围 | 规范条款 | 0.6 验证锚点 | 状态 |
|---|---|---|---|
| 信封头 / 错误模型 / 判定优先级（gRPC binary） | §3、§4.1–§4.4、§4.5 第 3 条 | `validate.py` + `runner.py`（28 用例）+ Go/TS conformance | 覆盖 |
| 预算令牌文法 / 验签 / 过期 / 预算超限 | §5 | `golden/budget-vectors.json` + `validate.py` + `BudgetTest` + Go/TS conformance（`budget_invalid_signature` / `budget_expired` / `budget_calls_exhausted`） | 覆盖 |
| 写方法注解 / 幂等重放 / 冲突 | §3、§6、§6.1、§8 | `SchemaRegistryTest` + `IdempotencyStoreTest` + Go/TS conformance（`idempotent_replay_ok` / `idempotency_conflict`）+ `runner.py` | 覆盖 |
| 流式语义 / deadline / 取消 / 迁移桥 | §2 规则 3、§4.4、§7 | `StreamingIntegrationTest` + `runner.py` 流式用例 + Go/TS conformance | 覆盖 |
| 抗 DoS 默认限额（§2 规则 5） | §2 规则 4/5 | `H2HardeningTest`（Java 集成）与 P11 结果记录 | 仅 Java 集成，不在跨语言夹具 |
| Binary 形态路径 / Content-Type | §2 表 | `ConformanceTest` + `HttpClientTransport` 测试 | 仅 Java 集成 |
| JSON 映射形态 | §2 表、§4.1、§4.3 | `GrpcCompatTest` / `TripleBridgeTest` 与 E3 实验记录 | 部分覆盖（无 runner 形态矩阵） |
| Connect / gRPC-Web 互操作 | §7 第 1 条 | E1 互通矩阵实测记录（50/50） | 实验结果，非自动门禁 |
| 策略源 xDS / 控制面 | §4.5 第 4 条（策略执行） | P1.2 / P1.3 实验结果（`p1-results/`） | 实验验证，不在 28 夹具 |
| HTTP/3 传输映射 | 附录 A（资料性） | 无（0.6 不纳入 conformance） | 设计映射，未验证 |

### 8.2 验证锚点说明

- `scripts/ci.sh` 8 步门禁：`validate.py` → `compliance_check.py` → `mvn -B test`（全部 Java 模块）→ schema registry verify/lint/check → Go conformance → TS conformance → wire fuzz → envelope differential fuzz。
- 真实人员洁净室复验（白皮书 P-1 退出条件，GA-24）0.6 仍为排期项：0.5 已由隔离代理复现 22/22；0.6 新增 6 用例与 §6.1/§5 契约须在下一轮真人复验中重测（不阻塞 0.6 冻结）。

**P-1 退出条件**（白皮书 8.3）：一个未参与设计的工程师，1 天内能依据本规范与夹具写出可互通的 server。0.1 草案完成后以真实人员实测验证；任何夹具与规范不一致以规范为准并修订夹具。0.5 已由隔离代理洁净室（仅授予 `spec/`，Node 标准库）在数小时内实现并 22/22 通过，但代理不等同于真实未参与工程师，真实人员复验仍待做（GA-24 排期项；见 `experiments/p12-cleanroom/SPEC-GAPS.md`）。

## 9. 变更记录

| 版本 | 日期 | 说明 |
|---|---|---|
| 0.1 | 2026-12-22 | 首个草案：三种形态、10 个信封头、两层错误模型（gRPC 码 + DUBBOX_* reason）、预算令牌 v1、安全默认、conformance 夹具与 JSON Schema。吸收 E1（互通矩阵）、E3（桥接三条件）、E4（预算错误体实测）结论 |
| 0.2 | 2026-12-22 | P1 首个迭代：新增 `DUBBOX_UNAVAILABLE`（14/503，retryable=true，客户端无健康端点或建连失败）；`DUBBOX_POLICY_DENIED` metadata 补 `fix_hint`；明确 mTLS `dubbox-principal` 由传输层从对端证书 SPIFFE SAN URI 注入 |
| 0.3 + | 2026-12-24 | 主题 9（三语言差分 fuzz）增补 §4.4.1「客户端对 trailer 头的容错读取」：grpc-status 非法 → unknown(2)、retry_after_ms 非法 → 0、retryable 严格小写 `true`、空串回落默认；SDK 不得抛未受检异常 |
| 0.3 | 2026-12-23 | P1.3：新增 `DUBBOX_MESSAGE_TOO_LARGE`（8/413，`limit_bytes`/`actual_bytes`）与 `DUBBOX_RATE_LIMITED`（8/429，retryable=true，`limit_qps`/`retry_after_ms`）；§4.5 定义 `max_message_bytes` / `max_qps_per_principal` 的数据面执行语义与判定顺序；夹具补 2 用例（共 17）。P2.8 增补：§4.2 注册 `DUBBOX_BRIDGE_BAD_REQUEST`（3/400，桥端点请求体非法），§7.2 第 4 条明确桥端点错误口径 |
| 0.4 | 2026-12-25 | 主题 11（HTTP/2 攻击面与资源耗尽）：§2 规则 4 明确 4 MiB 默认上限不依赖策略源、并发流上限服务端强制（`RST_STREAM(REFUSED_STREAM)`）；新增 §2 规则 5 抗 DoS 默认限额（`SETTINGS_MAX_HEADER_LIST_SIZE` / 头数量 / 头块字节 / CONTINUATION 重组 / RST 与 PING 每秒 100 帧 / 连接级请求体累积 8 MiB / 全双工入站队列 256）；§8 用例数 14 → 22 与夹具对齐 |
| 0.5 | 2026-12-26 | 主题 12（洁净室复现）：固定 `dubbox-schema-hash` 为整份 FileDescriptorSet 字节 SHA-256，补 Echo `echo.proto`/`echo.pb` 与 `build_echo.sh`；`cases.json` 补全执行字段与 reject 用例 `endpoint`（GA-02 关闭）；新增中立 `runner.py` 并修复其 SETTINGS 帧长度（GA-06）；§3 `grpc-timeout` 取更严（GA-13）；§4.2 注册 `DUBBOX_SIMULATED`（GA-09）；§4.4 明确 `dubbox-error-fix-hint`、`retry_after_ms` 双写、成功流 trailers（GA-07/08/14）；§4.5 明确 `actual_bytes` 原始请求体口径与限流重试容差（GA-04/03）；§5 明确夹具预算 `policy_id`/计数作用域（GA-15/17）；§7.4 明确桥错误 metadata 取值（GA-18）；§8 规范化 Echo 演示端点语义、`StreamStats`/`Collect` 口径与 runner CLI 契约（GA-10/11/12/18/19/20）；缺口与设计决策清单见 `experiments/p12-cleanroom/SPEC-GAPS.md` |
| 0.9 | 2026-12-26 | 主题 17：新增资料性附录 B「WASM 拦截器宿主 ABI 与失败关闭」——装配顺序（信封/预算之后、策略与 handler 之前）、`on_call(i32,i32,i32)->i32` 与 FNV-1a 32、只读宿主 ABI（`dubbox.*`）、数值上限（模块 1 MiB / 内存 16 MiB / locals 512 / 栈 512 / 块栈 128 / 调用深度 64 / 燃料 100k）、恶意模块必须失败关闭（含 `memory.grow` 溢出返回 -1 且不截断内存）；non-normative，不改第 2–7 节语义与用例数 |
| 0.8 | 2026-12-26 | 主题 16 控制面：新增 §5.1 签发端点契约（请求字段/授权 fail-closed/`CP_*` 错误码/审计不落令牌原文与密钥/管理令牌鉴权）与 §5.2 密钥轮换（多 `kid` 并存、≥24h 重叠窗口、吊销后 `cause=unknown_kid`、`/v1/keys` 不返回密钥材料）；`Budget.canonical`/`sign` 与数据面 `Budget.parse` 共用签名口径；参考实现 `dubbox-controlplane`（`BudgetIssuer`/`KeyRing`/`ControlPlaneServer`/`ControlPlaneMain`）；符合性矩阵 52 → 61 条（C53–C61） |
| 0.7 | 2026-12-26 夜 | B 类工程残余收口（F6 与抗 DoS 残余）：§2 规则 5 新增 `SETTINGS_HEADER_TABLE_SIZE = 4096` 与动态表更新越权 `GOAWAY(COMPRESSION_ERROR)`、RFC 9113 §8.2 头合法性 `GOAWAY(PROTOCOL_ERROR)`、入站队列 256 条且 8 MiB 双上限、拒绝流不补 `WINDOW_UPDATE`、进程级连接/全局流/线程可配置限额；附录 A HTTP/3 映射固化为独立 artifact `dubbox-transport-h3`（资料性，不含 QUIC/QPACK 实现） |
| 0.6 | 2026-12-26 晚 | A 组设计决策收口：§2/§4.4 gRPC 形态 `:status` 恒 200（GA-21 关闭）；§3 规则 5 多违规判定固定优先级（GA-22）；§4.2 注册 `DUBBOX_BUDGET_INVALID`（3/400，`cause`/`token_id`）与 `DUBBOX_IDEMPOTENCY_CONFLICT`（6/409，`method`/`key`）；§4.5 限流重试容差统一为 `1..ceil(1000/limit_qps)` 且头与 details 同值（GA-03 关闭）、判定顺序补预算验签；§5 预算令牌改为 `v1;…;exp=…;kid=…;sig=HMAC-SHA256`，30s 时钟偏差、fail-closed 与 `golden/budget-vectors.json`（GA-16 关闭）；§6.1 幂等重放契约（作用域键、SHA-256 指纹、`dubbox-idempotent-replay: true`、冲突 6/409、失败不缓存、single-flight、TTL 24h，GA-23 关闭）；§8 写方法 descriptor 注释注解 `@dubbox: method-kind=write` 与 `x-dubbox-method-kind` 忽略（GA-19 关闭）、覆盖边界声明与验证锚点（GA-01/GA-25）、`cases.json` 22 → 28、Echo 新增 `IdempotentWrite`（hash 变为 `8a43d88a…`）；新增资料性附录 A HTTP/3 映射；GA-24 真人复验记排期项 |


## 附录 A（资料性）HTTP/3 映射

本附录给出 Dubbox/1 在 QUIC/HTTP/3 上的映射约定，供传输实现参考；0.6 **不纳入** conformance 夹具与 `runner.py`（runner 仅覆盖 HTTP/2 h2c），不改变第 2–7 节的规范性语义：

1. **ALPN 与连接**：ALPN 为 `h3`（草案阶段实现可额外接受 `h3-29`）；每个请求占用一条双向 QUIC 流，请求 HEADERS → 可选 DATA → 响应 HEADERS/DATA/TRAILERS 的语义与 HTTP/2 相同；`TCP_NODELAY` 不适用（QUIC 天然无队头阻塞）。
2. **路径与形态**：完全沿用 §2 表三条路径规则与 Content-Type；gRPC 兼容形态继续使用 gRPC 帧封装，JSON 形态 server-stream 使用 HTTP/3 DATA 上的 SSE 等价语义。
3. **信封头与错误**：§3 的 `dubbox-*` 头原样作为 HTTP/3 请求头字段（QPACK 压缩，不新增头名）；§4 错误语义与 §4.1 HTTP 状态码映射不变（gRPC 形态 `:status` 仍恒 200，错误在 trailers；JSON 形态使用 §4.1 状态码）；`grpc-timeout` 与 `dubbox-deadline` 取更严的规则不变。
4. **预算与幂等**：§5 令牌与 §6.1 幂等契约不变；0-RTT 写请求必须携带 `dubbox-idempotency-key`（重放安全由幂等存储与 §6.1 契约保证），服务端可对无幂等键的 0-RTT 写请求拒绝。
5. **抗 DoS 限额**：§2 规则 5 中 HTTP/2 专有项（SETTINGS/HPACK 头块/CONTINUATION/PING 帧率/RST_STREAM 帧率）映射为 QUIC 等价保护（QPACK 动态表上限、每条流头块大小上限、连接级流数上限、stateless reset 速率限制），数值由传输实现声明；当前实现未启用 HTTP/3。
6. **演进**：收集真实 h3 实现对 `:status 200`、trailers-only、QPACK 头块上限的互通数据后，再决定是否升级为规范性条款并补 conformance 覆盖。

## 附录 B（资料性）WASM 拦截器宿主 ABI 与失败关闭

本附录记录策略拦截器（可选装配）的 WASM 宿主约定，供实现互操作与安全审计参考；**不纳入** conformance 夹具（第 8 节），实现可选择不装配拦截器。全部条款都是「装配拦截器时的实现约定」，不影响第 2–7 节的协议语义。

### B.1 装配与判定顺序

1. 服务端拦截器在**信封校验与预算验签之后、策略判定（`PolicySource` / `PolicyEngine`）与业务 handler 之前**执行（`H2Server` 的 `interceptor(...)` 钩子；实现位置见 `dubbox-transport-http`）。
2. 拦截器只做「放行 / 拒绝」二值判定：`onRequest` 抛 `DUBBOX_POLICY_DENIED` 即拒绝（`policy_id = wasm:<name>`）；抛 `DUBBOX_INTERNAL` 表示拦截器自身失败，按**失败关闭**处理。
3. 拦截器**不得**改变信封头、预算或路由；`onResponse` 只可替换响应体。

### B.2 入口与宿主 ABI

4. **导出函数**：拦截器调用模块导出 `on_call(i32, i32, i32) -> i32`，入参依次为 `fnv1a(method)`、`fnv1a(principal)`、`body.length`；返回值 **0 = 放行、非 0 = 拒绝**。
5. **哈希**：`fnv1a` 为 FNV-1a 32 位（`offset=0x811c9dc5`、`prime=0x01000193`，按 UTF-8 字节），跨语言稳定。
6. **只读宿主视图**（import 模块名 `dubbox`，不把整包拷贝进 guest 线性内存）：
   `method_len() -> i32`、`method_byte(i) -> i32`、`principal_len()`、`principal_byte(i)`、
   `header_count()`、`header_len(i)`（越界返回 -1）、`header_byte(i, pos)`（越界返回 -1）。
   头行格式为 `name:value`（name 小写、UTF-8）。
7. 未知导入、导入类型不匹配 → 解析期拒绝（失败关闭）。

### B.3 资源上限与失败关闭（对抗恶意/畸形模块）

8. **解析期即拒绝**下列输入（不得进入执行）：坏 magic / 非 1 版本 / 截断段 / 段长度越界 /
   名称长度越界 / 不支持的指令（f32/f64、`call_indirect`、SIMD、atomics、bulk-memory、多值块类型）/
   语法错误（未闭合 block、`else` 不对应 `if`、函数体不以 `end` 结尾）。
9. **数值上限**：模块字节 **≤ 1 MiB**（`MAX_MODULE_BYTES`）；线性内存 **≤ 16 MiB**（256 页，`MAX_MEMORY_PAGES`）；
   局部变量 **≤ 512**（`MAX_LOCALS`）；操作数栈 **512**（`STACK_SIZE`）；块栈 **128**（`BLOCK_STACK_SIZE`）；
   调用深度 **≤ 64**（`MAX_CALL_DEPTH`）。
10. **燃料预算**：每次 `invoke` 指令步数上限**默认 100,000**（`DEFAULT_MAX_STEPS`，可配）；超限 → 失败关闭（`FuelExhaustedException`）。
11. **越界一律显式失败**：局部变量 / 全局变量 / `call` 目标索引越界、操作数栈/块栈上溢下溢、
    线性内存访问越界、整数除零、`memory.grow` 溢出（负增量或超过页上限）——**必须**抛出受控异常并被
    拦截器映射为 `DUBBOX_INTERNAL`；**不得**抛 `ArrayIndexOutOfBoundsException` 等未受检异常、
    **不得**静默返回错误值（如 `local.get` 越界返回 0、`memory.grow` 溢出把内存截断为 0）。
12. **`memory.grow` 溢出语义**：增量用 64 位计算；`delta < 0` 或 `oldPages + delta > MAX_MEMORY_PAGES` →
    返回 `-1` 且**内存保持不变**（不增长、不截断）。

### B.4 验证与证据

13. 恶意模块矩阵（13 用例）与固定种子 fuzz（默认 300 例，CI 可放大）见
    `dubbox-wasm-interceptor/src/test/java/dev/dubbox/wasm/WasmMalformedModuleTest.java` 与 `WasmFuzzTest.java`；
    CI 步骤 `wasm fuzz (malformed modules)` 保证任何变异字节输入只产出「解析成功」或「受控拒绝」两类结果。
14. 成本：装配拦截器后 64 B 热路径增量见 `P17-RESULTS.md` 成本表（allow-all 模块 ≈ +0.5–2.5% p99）。
