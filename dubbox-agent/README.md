# dubbox-agent

Dubbox 的可选模块（白皮书 §6.2，预算 ≤ 2,500 行，实测 main **2,142 行**）：
把同一份 `.proto` descriptor 变成 Agent 能用的能力视图（**生成**），再把 MCP 工具调用翻译成
Dubbox/1 信封调用（**执行**）。MCP / A2A 只是适配层，wire 本体不变（ADR-09）。

依赖只有 JDK + 仓内 `dubbox-core` / `dubbox-codec-proto` / `dubbox-transport-http`，无任何第三方库。

## 1. 生成（build 期）：`AgentGen`

```bash
# protoc --include_source_info --descriptor_set_out=... 产出 descriptor.pb 之后
java -cp dubbox-agent/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes \
  dev.dubbox.agent.AgentGen <descriptor.pb> <serviceFullName> <outDir> [agentCardUrl] [version]
```

产出（全部派生自同一份 descriptor，零手写描述）：

| 文件 | 内容 |
|---|---|
| `mcp-tools.json` | MCP `tools/list` 形态：每个 **unary** 方法 1 个工具；client/server streaming 方法不暴露（计数） |
| `agent-card.json` | A2A Agent Card（v0.3 结构）：skills / capabilities / securitySchemes（mtls）；`preferredTransport=JSONRPC`（与 `A2aServer` 的 JSON-RPC 2.0 端点一致；官方 A2A JS SDK 互操作验证后修正） |

规则：

- **描述 100% 来自 proto 注释**（SourceCodeInfo）：service / method / 每个请求字段缺注释 → lint 失败（exit 1）；
  杀在构建期，视图不会与接口定义漂移。
- 输入 schema：`string|bytes`→string，整数→integer，`double|float`→number，bool→boolean，
  enum→`string` + `enum`，message→object，repeated→array。
- 工具名 = service.method 全名把非字母数字替换为 `_`（例：`shop_v1_OrderService_GetOrder`）。
- `x-dubbox-method` = `/{package}.{Service}/{Method}`；`x-dubbox-method-kind` = `read|write`。

读写判定（决定调用是否必须带 `dubbox-idempotency-key`）：

1. `MethodOptions.idempotency_level` 显式注解优先：`NO_SIDE_EFFECTS` → read，`IDEMPOTENT` → write；
2. 未注解时按命名兜底：`Get/List/Query/Read/Find/Count/Exists/Has/Search/Describe/Lookup/Fetch/Check` → read，
   其余 → write（安全默认）。

## 2. 执行（运行期）：`McpServer`（MCP stdio，JSON-RPC 2.0）

```bash
java -cp ... dev.dubbox.agent.McpServer --addr https://127.0.0.1:9446 \
  --ca ca.pem --cert client.pem --key client.key \
  --descriptor descriptor.pb --service shop.v1.OrderService \
  [--schema-hash hex] [--budget <token>] [--intent id] [--tenant acme] [--deadline-ms 5000]
```

支持 `initialize` / `ping` / `tools/list` / `tools/call`；通知（如 `notifications/initialized`）不产生响应。

`tools/call` 的语义：

- 参数 JSON → 请求消息字节 → 一次 Dubbox 调用（信封带 `dubbox-version/deadline/schema-hash/tenant/intent/budget`）。
- 写方法（kind=write）的 `dubbox-idempotency-key` **由宿主生成**（`mcp-<hex>`），不给模型看，也不让它挑。
- 成功：`{"content":[{"type":"text","text":"<响应 JSON>"}],"isError":false}`。
- Dubbox 错误：`isError=true`，text 为机器可读错误体——
  `{"code":"DUBBOX_BUDGET_EXHAUSTED","grpc":"resource_exhausted","grpc_code":8,"http_status":429,"retryable":false,"retry_after_ms":1000,"fix_hint":"…","details":{…}}`。
- 参数错 / 未知工具：`isError=true`，`code` = `INVALID_ARGS` / `UNKNOWN_TOOL`。

## 3. 执行（运行期）：`McpHttpServer`（MCP Streamable HTTP，2025-06-18）

```bash
java -cp ... dev.dubbox.agent.McpHttpServer --addr https://127.0.0.1:9446 \
  --ca ca.pem --cert client.pem --key client.key \
  --descriptor descriptor.pb --service shop.v1.OrderService \
  [--listen 127.0.0.1:9447] [--path /mcp] [--schema-hash hex] [--budget <token>] [--intent id] [--tenant acme] [--deadline-ms 5000]
```

单一 HTTP 端点（默认 `POST/GET/DELETE /mcp`），JSON-RPC 分发复用 `McpServer`（同一套 tools/call 语义）：

- `POST /mcp`：单条 JSON-RPC 消息。通知/响应（无 `id`）→ `202 Accepted` 无 body；请求（有 `id`）→
  `200`，默认 `application/json`；当 `Accept` 只含 `text/event-stream` 时返回 SSE（`event: message\ndata: <json>\n\n`）。
- 会话：`initialize` 响应头下发 `Mcp-Session-Id`（16 字节随机 hex）；之后每个请求必须携带，
  缺失/未知 → `400` + JSON-RPC error `-32000`；`DELETE /mcp` 带 session id → 终止会话（未知 → `404`）。
- `GET /mcp` → `405` + `Allow: POST, DELETE`（不提供服务端主动推送流）；批量数组 → `400`（2025-06-18 已移除批量）。
- 零第三方依赖：JDK `com.sun.net.httpserver.HttpServer` + 固定线程池（daemon）。

## 4. 执行（运行期）：`A2aServer`（A2A 任务协议，v0.3 JSON-RPC over HTTP）

```bash
java -cp ... dev.dubbox.agent.A2aServer --addr https://127.0.0.1:9446 \
  --ca ca.pem --cert client.pem --key client.key \
  --descriptor descriptor.pb --service shop.v1.OrderService \
  [--listen 127.0.0.1:9448] [--path /a2a] [--card-url https://host/a2a] [--version 0.1.0] \
  [--schema-hash hex] [--budget <token>] [--intent id] [--tenant acme] [--deadline-ms 5000]
```

- `GET /.well-known/agent-card.json`：`AgentViews.agentCardDoc` 生成的 Agent Card（skills = unary 方法，零手写描述）。
- `POST /a2a`：JSON-RPC 2.0：
  - `message/send`：`params.message.parts` 的 `data` part（或 JSON 文本 part）给 `{"skill":"<tool 名>","arguments":{…}}`
    → 经 `McpServer.callTool` 映射一次 Dubbox/1 信封调用 → 返回 Task：
    成功 `status.state=completed` + `artifacts[0].parts[0].text`（响应 JSON）；失败 `status.state=failed` +
    `status.message`（机器可读错误体，含 `code/grpc/retryable/retry_after_ms/fix_hint/details`）。
  - `message/stream`：SSE 生命周期事件 `status-update(working, final=false)` →（成功时）`artifact-update` →
    `status-update(completed|failed, final=true)`。
  - `tasks/get`：按 task id 查询（不存在 → `-32001`）。
  - `tasks/cancel`：仅 `submitted|working|input-required` 可取消；终态 → `-32002`。
  - 参数不合法（无 `skill` / 文本非 JSON）→ `-32602`；未知方法 → `-32601`。
- 任务 id `task-<hex>`、contextId `ctx-<hex>`、messageId `msg-<hex>`、artifactId `art-<hex>`；任务状态在内存
  （单进程原型，持久化/多副本留给控制面）。零第三方依赖（JDK HttpServer）。

## 实测（2026-12-23，Mac 本机；原始输出 `p2-results/p2.3-agent.txt`、`p2-results/p2.5-mcp-http.txt`、`p2-results/p2.6-a2a.txt`）

- `mvn -pl dubbox-agent test`：**38 个测试**（`McpServerTest` 10 + `AgentViewsTest` 9 + `DescriptorSchemaTest` 4 +
  `McpHttpServerTest` 7 + `A2aServerTest` 8）；全 reactor 140 个测试全过。
- Streamable HTTP 端到端（`McpHttpServerTest` 7）：initialize 下发 `Mcp-Session-Id` → 无/错 session 400 →
  tools/list 3 工具 → tools/call 读（`PAID`）/写（`CREATED`，幂等键宿主生成）→ `Accept: text/event-stream` 返回 SSE →
  通知 202 → GET 405 / 批量 400 → DELETE 终止会话（重复 DELETE 404）。
- 与 `experiments/e4-agent`（E4 Go 实验）产物**语义相等**：剔除新增的 `x-dubbox-method-kind` 后，
  `mcp-tools.json` 与 `agent-card.json` 的 canonical JSON 完全相同。
- 真实 `H2Server` + mTLS 端到端：`initialize` → `tools/list`（3 个工具）→
  `GetOrder` 返回 `PAID` / `CreateOrder` 返回 `CREATED`（写方法幂等键由宿主生成）/ `Fail` 返回 `DUBBOX_BUDGET_EXHAUSTED`。

## 边界（0.1 范围）

- 只有 unary 方法 → 工具（流式方法跳过）；一个进程一个 service。
- 参数映射只支持标量 / 枚举 / repeated 标量；嵌套 message 参数与 float/double 暂不支持。
- 枚举编码按声明顺序编号（未解析显式值号）。
- 只做 MCP 的 tools 原语（无 resources/prompts）；传输支持 stdio 与 Streamable HTTP（POST JSON / SSE，无 GET 服务端推送流）。
- A2A 支持 Agent Card + 任务协议（message/send、message/stream、tasks/get、tasks/cancel）；无 push notification、
  无多轮 input-required 交互、任务状态仅在内存。
- `x-dubbox-*` 是 Dubbox 扩展字段，不属于 MCP / A2A 规范。

## 测试夹具

`src/test/resources/{shop-orders.pb,inventory.pb}` 由 `gen_fixture.sh`（protoc 34.1.0）从
`src/test/proto/{orders,inventory}/**` 生成。`shop-orders.pb` 与 E4 实验的 `orders.proto` 同源，
用于逐字段对照；`inventory.pb` 覆盖 `idempotency_level` 注解、枚举与 repeated 字段。