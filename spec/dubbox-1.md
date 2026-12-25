# Dubbox/1 线上协议规范 0.3（草案）

> 状态：**P1.3 阶段 0.3 修订**（2026-12-23）：新增 `DUBBOX_MESSAGE_TOO_LARGE`（策略 `max_message_bytes` 超限，413）与 `DUBBOX_RATE_LIMITED`（策略 `max_qps_per_principal` 超限，429，retryable=true），并定义 §4.5 策略限额的数据面执行语义（此前两字段只解析不执行）。对应白皮书 6.3/6.11 节与 ADR-02/ADR-07。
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
2. 三种形态共享同一套信封头与错误语义；编码差异 MUST NOT 改变错误语义（**状态码不得分叉**——E3 实测 Dubbo Triple JSON 路径 `500` 与 gRPC 码不一致，属反例，Dubbox 服务端 MUST 遵守第 5 节映射表）。
3. 消息帧：Binary 与 gRPC 兼容形态使用 gRPC 帧封装（1 字节压缩标志 + 4 字节大端长度 + 消息字节）；JSON 形态 unary 不加帧前缀，server-stream 使用 SSE（`data:` 行）。
4. 单消息上限默认 **4 MiB**（`DubboxPolicy.max_message_bytes`，超限语义见 §4.5）、单连接并发流上限默认 **100**（抗 DoS 默认值，不受策略放宽）。
5. 传输默认值：mTLS 开启（明文仅限 loopback + 显式 `plaintext-dev`）；TLS 1.3 起；`TCP_NODELAY=true` 固定开启、不可配置。

## 3. 调用信封

信封头名一律小写，值为字符串。处理规则以 E1（50/50 断言）实测为准：

| 头 | 必填性 | 语法 | 违例处理 |
|---|---|---|---|
| `dubbox-version` | MUST | `1`（当前大版本） | 缺失：`INVALID_ARGUMENT` / `DUBBOX_VERSION_REQUIRED`；不支持的大版本：`400` / `DUBBOX_VERSION_UNSUPPORTED` |
| `dubbox-deadline` | MUST | Unix 毫秒绝对时间，10 进制 | 缺失：`DUBBOX_DEADLINE_REQUIRED`；过期：`DEADLINE_EXCEEDED` / `DUBBOX_DEADLINE_EXPIRED`；非整数：`DUBBOX_DEADLINE_INVALID` |
| `dubbox-schema-hash` | MUST | 服务 descriptor 的 SHA-256 小写 hex（64 字符） | 缺失：`DUBBOX_SCHEMA_HASH_REQUIRED`；不一致：`DUBBOX_SCHEMA_MISMATCH`（metadata 带 `expected_hash`/`actual_hash`） |
| `dubbox-idempotency-key` | 写方法 MUST | 非空字符串，建议 ≤128 字符 | 写方法缺失：`DUBBOX_IDEMPOTENCY_KEY_REQUIRED`；同键重复调用 MUST 幂等 |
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
| `DUBBOX_IDEMPOTENCY_KEY_REQUIRED` | `INVALID_ARGUMENT`(3) | 400 | `method` |
| `DUBBOX_UNKNOWN_HEADER` | `INVALID_ARGUMENT`(3) | 400 | `header` |
| `DUBBOX_PRINCIPAL_CLIENT_SUPPLIED` | `PERMISSION_DENIED`(7) | 403 | — |
| `DUBBOX_POLICY_DENIED` | `PERMISSION_DENIED`(7) | 403 | `policy_id`、`fix_hint` |
| `DUBBOX_BUDGET_EXHAUSTED` | `RESOURCE_EXHAUSTED`(8) | 429 | `scope`、`limit`、`retry_after_ms` |
| `DUBBOX_UNKNOWN_METHOD` | `NOT_FOUND`(5) | 404 | `method` |
| `DUBBOX_UNAVAILABLE` | `UNAVAILABLE`(14) | 503 | `method`（可选） |
| `DUBBOX_MESSAGE_TOO_LARGE` | `RESOURCE_EXHAUSTED`(8) | 413 | `limit_bytes`、`actual_bytes` |
| `DUBBOX_RATE_LIMITED` | `RESOURCE_EXHAUSTED`(8) | 429 | `limit_qps`、`retry_after_ms` |
| `DUBBOX_INTERNAL` | `INTERNAL`(13) | 500 | — |
| `DUBBOX_BRIDGE_BAD_REQUEST` | `INVALID_ARGUMENT`(3) | 400 | `backend`、`bridge`（桥端点请求体非法） |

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

1. **`max_message_bytes`**（单条消息字节上限，默认 4 MiB）：服务端 MUST 在解码/调用 handler 之前检查请求体长度，超限 → `DUBBOX_MESSAGE_TOO_LARGE`（`RESOURCE_EXHAUSTED`(8) / HTTP 413 / `retryable=false`），metadata MUST 带 `limit_bytes`、`actual_bytes`，`fix_hint` 必填（"拆分消息或由控制面提高上限"）。客户端 SHOULD 在发送前做同口径预检，省一次网络往返。
2. **`max_qps_per_principal`**（方法级、每 principal 每秒请求配额；0 = 不限）：令牌桶容量 = 配额、补充速率 = 配额/秒；超限 → `DUBBOX_RATE_LIMITED`（`RESOURCE_EXHAUSTED`(8) / HTTP 429 / `retryable=true`），metadata MUST 带 `limit_qps`、`retry_after_ms`（补足 1 个令牌所需毫秒数，向上取整，≥1）。**配额是拒绝而不是排队**：不得阻塞调用等待令牌。
3. **判定顺序**（先廉价后昂贵）：信封校验 → 方法 `deny` → `max_message_bytes` → `max_qps_per_principal` → handler。三者的客户端行为不同：`DUBBOX_POLICY_DENIED` 与 `DUBBOX_MESSAGE_TOO_LARGE` 不重试；`DUBBOX_RATE_LIMITED` 是否自动重试取决于 `retryable` 与策略 `retryable_codes`（预算作者权，客户端不擅自重试）。
4. 限额只在装配了 `PolicySource`（xDS / 静态缓存）时生效；`max_qps_per_principal` 的计数键是「方法 × principal」，principal 只取传输层注入值（§3），不可被 `dubbox-principal` 头伪造。

## 5. 预算令牌（`dubbox-budget`）

文法（E4 实现即此形态）：

```
dubbox-budget = "v1" ";" "id=" token-id ";" "calls=" 1*DIGIT ";" "bytes=" 1*DIGIT ";"
                "cost=" 1*DIGIT ";" "depth=" 1*DIGIT ";" "sig=" 64*HEXDIG
sig = HMAC-SHA256(控制面密钥, 前述字段规范序列化)
```

规则：

1. 签发只发生在控制面/网关；数据面（SDK/服务端）MUST 校验签名并扣减，MUST NOT 签发。
2. `calls`（调用数）、`bytes`（累计请求字节）、`cost`（成本单位）、`depth`（允许的递归深度）任一超限 → `DUBBOX_BUDGET_EXHAUSTED`（429/`RESOURCE_EXHAUSTED`），metadata MUST 带 `scope`（`calls|bytes|cost|depth`）、`limit`、`retry_after_ms`，且 `fix_hint` 必填。
3. `depth` 在信封中**逐跳递减**；减至 0 后的再调用 MUST 拒绝（scope=depth）。跨服务调用环的全局检测属控制面职责（trace 图），不在单进程 SDK 内实现。
4. 扣减在数据面完成；`retryable` 语义：预算超限 MUST 为 `false`（重试不会恢复预算），`retry_after_ms` 指向新令牌/配额窗口。

## 6. 幂等、重试与安全默认

1. **写调用**（生成、修改、删除语义的方法，由 descriptor 注解声明）缺 `dubbox-idempotency-key` 时服务端 MUST 拒绝（`DUBBOX_IDEMPOTENCY_KEY_REQUIRED`），且该调用不参与任何自动重试。
2. `dubbox-retry-budget` 缺省 10%；重试只允许幂等调用或带幂等键的写调用。
3. `dubbox-principal` 仅由传输层注入；`dubbox-tenant`/`dubbox-delegation` 由网关注入，服务端 MUST 记录 Ledger（元数据 + 分类 + 哈希，不落 payload 原文）。
4. 反序列化只认 schema 声明类型；不存在动态类型实例化。

## 7. 与 gRPC / Connect / 存量服务的互操作

1. 信封头是普通 HTTP 头：gRPC、Connect、gRPC-Web、Envoy、grpcurl MUST NOT 因其报错（E1 50/50，四种模式）。
2. **迁移桥（bridge）规范**（E3 条件的规范化）：
   - 桥 MUST 将后端错误补全为结构化错误体（`ErrorInfo` + `retryable`/`retry_after_ms`/`fix_hint`）——trailers-only 的裸 `grpc-message` 文本不合格；
   - 桥 MUST 统一 JSON 与 gRPC 的状态码映射（消灭 E3 观察到的 `500` 分叉）；
   - 从 descriptor 生成的多形态端点 MUST 禁止同一方法重复登记映射（E3 `ImplBase` 歧义反例：生成器以 descriptor 为唯一真源，一个方法一条映射）。
3. 存量调用方（不带信封头）调用迁移桥 MUST 可通（E3 T2）；但 Dubbox 原生服务端对缺失必填头 MUST 拒绝——两种行为按端点能力声明，不混淆。
4. 桥端点自身收到的请求体非法（无法解析 / 缺方法名 / 参数类型长度不匹配）时 MUST 返回 `DUBBOX_BRIDGE_BAD_REQUEST`（`INVALID_ARGUMENT` 3 / 400，retryable=false），不得透传后端异常。

## 8. Conformance（一致性）

一致性夹具位于 `conformance/`，与语言无关：

- `cases.json`：14 个规范性用例（E1 全部 13 用例 + E4 预算超限），每个用例含请求头集、期望基础码、期望 reason 与必带 metadata。
- `golden/`：unary gRPC 帧黄金字节（帧前缀 + 消息 hex）。
- `validate.py`：可执行校验器——用 `schema/` 校验每个用例的请求头集与期望错误体，重算黄金帧，全绿输出 PASS。

**P-1 退出条件**（白皮书 8.3）：一个未参与设计的工程师，1 天内能依据本规范与夹具写出可互通的 server。0.1 草案完成后以真实人员实测验证；任何夹具与规范不一致以规范为准并修订夹具。

## 9. 变更记录

| 版本 | 日期 | 说明 |
|---|---|---|
| 0.1 | 2026-12-22 | 首个草案：三种形态、10 个信封头、两层错误模型（gRPC 码 + DUBBOX_* reason）、预算令牌 v1、安全默认、conformance 夹具与 JSON Schema。吸收 E1（互通矩阵）、E3（桥接三条件）、E4（预算错误体实测）结论 |
| 0.2 | 2026-12-22 | P1 首个迭代：新增 `DUBBOX_UNAVAILABLE`（14/503，retryable=true，客户端无健康端点或建连失败）；`DUBBOX_POLICY_DENIED` metadata 补 `fix_hint`；明确 mTLS `dubbox-principal` 由传输层从对端证书 SPIFFE SAN URI 注入 |
| 0.3 + | 2026-12-24 | 主题 9（三语言差分 fuzz）增补 §4.4.1「客户端对 trailer 头的容错读取」：grpc-status 非法 → unknown(2)、retry_after_ms 非法 → 0、retryable 严格小写 `true`、空串回落默认；SDK 不得抛未受检异常 |
| 0.3 | 2026-12-23 | P1.3：新增 `DUBBOX_MESSAGE_TOO_LARGE`（8/413，`limit_bytes`/`actual_bytes`）与 `DUBBOX_RATE_LIMITED`（8/429，retryable=true，`limit_qps`/`retry_after_ms`）；§4.5 定义 `max_message_bytes` / `max_qps_per_principal` 的数据面执行语义与判定顺序；夹具补 2 用例（共 17）。P2.8 增补：§4.2 注册 `DUBBOX_BRIDGE_BAD_REQUEST`（3/400，桥端点请求体非法），§7.2 第 4 条明确桥端点错误口径 |
