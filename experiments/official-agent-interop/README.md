# 官方 MCP / A2A 客户端对 dubbox-agent 的互操作（主题 19 残余 ③）

用**官方 TypeScript SDK** 当客户端，验证 `dubbox-agent` 的两个 HTTP 端点不是"只在自己进程里通"：

| 方向 | 客户端 | 服务端 | SDK |
|---|---|---|---|
| MCP Streamable HTTP | `@modelcontextprotocol/sdk` `Client` + `StreamableHTTPClientTransport` | `dubbox-agent` `McpHttpServer`（`POST /mcp`） | 1.32.3 |
| A2A v0.3 JSON-RPC | `@a2a-js/sdk` `ClientFactory` + `JsonRpcTransportFactory` + `DefaultAgentCardResolver`（`legacyCompat`） | `dubbox-agent` `A2aServer`（`GET /.well-known/agent-card.json` + `POST /a2a`） | 1.3.0（v1.0.0 规范实现 + v0.3 兼容层） |

链路：官方 SDK 客户端（Node）→ dubbox-agent HTTP 端点（JDK HttpServer）→ Dubbox/1 信封调用（mTLS）→ 真实 `H2Server`（`OrderDemoServer`，`dubbox-agent/target/test-classes/shop-orders.pb` 的 `shop.v1.OrderService`：`GetOrder` 读 / `CreateOrder` 写 / `Fail` 预算耗尽）。

## 结论

| 项 | 结果 |
|---|---|
| 官方 MCP TS SDK → `McpHttpServer` | ✅ 7/7 检查通过（initialize + `Mcp-Session-Id`、`tools/list` 3 工具、读/写 `tools/call`、失败调用带回机器可读错误体、未知工具 `UNKNOWN_TOOL`、`DELETE /mcp` 关闭会话） |
| 官方 A2A JS SDK → `A2aServer` | ✅ 7/7 检查通过（卡片发现与 v0.3 翻译、按卡片 `preferredTransport` 自动选 JSONRPC 传输、`getAgentCard`、`message/send` 成功/失败、`tasks/get`、终态 `tasks/cancel` 被拒） |
| **发现并修复 1 个真实缺陷** | 见 §2：Agent Card 把 `preferredTransport` 声成 `HTTP+JSON`，而 `/a2a` 实际是 JSON-RPC 2.0 → 官方 SDK 按卡片选 Transport 直接 `No compatible transport found`（**未修前 A2A 互操作不可用**）；修法：`AgentViews.agentCardDoc` 与 E4 Go 生成器/黄金产物改为 `JSONRPC`，新增 `agentCardDeclaresJsonRpcTransportMatchingA2aServer` 防回归 |

## 1. 怎么跑

```bash
# 仓内已 test-compile 过；缺 node_modules 时脚本会自动 npm install
JAVA_HOME="$HOME/.jenv/versions/25.0.3" bash experiments/official-agent-interop/run.sh
# 输出：results/{mcp-official-sdk.json,a2a-official-sdk.json,summary.json} 与三份服务端日志
```

`run.sh` 自动挑 3 个空闲端口起 `OrderDemoServer` + `McpHttpServer` + `A2aServer`，跑完清理进程。

## 2. 发现与修复：Agent Card 的传输声明写错

| 阶段 | 现象 |
|---|---|
| 修复前 | `DefaultAgentCardResolver`（`legacyCompat`）读出 `supportedInterfaces[0].protocolBinding = "HTTP+JSON"`；`ClientFactory` 用 `JsonRpcTransportFactory` 找不到同名传输 → `Error: No compatible transport found, available transports: JSONRPC` |
| 临时强验 | 把绑定改成 `JSONRPC` 后同一 SDK 立刻打通（`sendMessage` 返回 task、artifact 带 `PAID`）→ 服务端 JSON-RPC 实现本身没问题，**错的是卡片声明** |
| 修复 | `AgentViews.agentCardDoc`：`preferredTransport = "JSONRPC"`（A2A v0.3 卡片 `TransportProtocol` 的默认值即 `JSONRPC`）；`experiments/e4-agent/cmd/gen/main.go` 与 `experiments/e4-agent/results/agent-card.json` 同步（黄金对照 `AgentViewsTest.agentCardMatchesE4Golden` 仍逐字段相等） |
| 防回归 | `AgentViewsTest.agentCardDeclaresJsonRpcTransportMatchingA2aServer`（断言 `preferredTransport=JSONRPC` 且 `protocolVersion=0.3.0`） |

> 备注：A2A v1.0 起传输名改为 `protocolBinding`，SDK 的 v0.3 兼容层把 `preferredTransport` 原样带过去做匹配。`A2aServer` 只实现了 JSON-RPC 2.0（`POST /a2a`），没有实现 HTTP+JSON/REST 绑定，所以声明只能是 `JSONRPC`。

## 3. 官方 MCP TS SDK 的 7 项检查（`results/mcp-official-sdk.json`）

| 检查 | 结果 |
|---|---|
| `initialize` 下发 `Mcp-Session-Id` | ✅ |
| `tools/list` 3 个 unary 工具（工具名来自 descriptor，零手写描述） | ✅ |
| `tools/call GetOrder` → `{"orderId":"ord-1",...,"status":"PAID"}` | ✅ |
| `tools/call CreateOrder`（写方法，幂等键宿主生成）→ `CREATED` | ✅ |
| `tools/call Fail` → `isError=true`，text 为 Dubbox 错误体（`code=DUBBOX_BUDGET_EXHAUSTED`、`grpc=resource_exhausted`、`grpc_code=8`、`http_status=429`、`retryable=false`、`retry_after_ms=1000`、`fix_hint`、`details.scope=calls`） | ✅ |
| `tools/call` 未知工具 → `UNKNOWN_TOOL` | ✅ |
| `DELETE /mcp` 关闭会话 | ✅ |

## 4. 官方 A2A JS SDK 的 7 项检查（`results/a2a-official-sdk.json`）

| 检查 | 结果 |
|---|---|
| `/.well-known/agent-card.json` 可发现，v0.3 卡片被 SDK 翻译成 `protocolBinding=JSONRPC, protocolVersion=0.3.0`，3 个 skill | ✅ |
| 不做任何卡片改写，`ClientFactory.createFromUrl` 按卡片自动选中 JSONRPC 传输 | ✅ |
| `getAgentCard()` 与发现结果一致 | ✅ |
| `message/send` `GetOrder` → 完成态 task（state=3）+ artifact 含 `"status":"PAID"` | ✅ |
| `message/send` `Fail` → 失败态 task（state=4）+ 状态消息是 Dubbox 错误体 | ✅ |
| `tasks/get` 按 task id 取回完成态任务 | ✅ |
| 对终态任务 `tasks/cancel` 被服务端拒绝（SDK 抛 `cannot be canceled`） | ✅ |

## 5. 边界

- 官方 SDK 只作**客户端**；不用官方服务端反过来调 Dubbox（未做）。
- MCP 侧只测 Streamable HTTP（`McpHttpServer`）；stdio 适配器用仓内 `McpServerTest` 覆盖，未接官方 stdio 客户端。
- A2A 侧用 `legacyCompat` 走 v0.3 JSON-RPC（`A2aServer` 实现的版本）；A2A v1.0 原生绑定（`protocolBinding` 语义、`tasks/list`、push notification）未实现、未测。
- `node_modules/`、`package-lock.json` 在实验目录内，不随仓库追踪（按需 `npm install`）。
