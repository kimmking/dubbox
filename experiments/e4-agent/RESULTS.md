# E4 Agent 原生：结论

**通过。** 从一份 `.proto` descriptor 自动生成 3 个 MCP tools 与 A2A Agent Card（0 条手写描述、0 条手写 schema），接 bench-host 上 `llama-server`（Qwen4-35B-A3B，OpenAI 兼容接口）跑通两次真实对话：正常查询走完「MCP tools/list → LLM tool_call → MCP tools/call → Dubbox 信封调用」拿到 `PAID`；预算 `calls=3` 的对话中第 4–8 次调用稳定返回机器可读的 `DUBBOX_BUDGET_EXHAUSTED`（429 / `RESOURCE_EXHAUSTED`，`details.scope=calls, limit=3, retry_after_ms=1000`，`retryable=false`），模型在回答里正确说明错误码、限额 3 次与 fix_hint，并停止重试。

## 通过标准对照（白皮书 8.1）

| 通过标准 | 实测 |
|---|---|
| 零手写工具描述 | `cmd/gen` 只读 `FileDescriptorSet`：方法描述 = proto 方法注释、字段描述 = proto 字段注释；任一公共方法/字段缺注释即 lint 失败（已用 `--include_source_info` 验证）。生成结果：3 个工具（unary），2 个流式方法按规则不暴露为工具；`handwritten_descriptions: 0` |
| 接一个 LLM 执行工具调用 | bench-host `llama-server`（Qwen4-35B-A3B，:8082，OpenAI `/v1/chat/completions` + `tools`）；对话 A：1 次 `shop_v1_OrderService_GetOrder({"orderId":"ord-1"})` → 返回 `PAID`，模型回答「已支付」；全程 2 轮 |
| 超限稳定返回 `DUBBOX_BUDGET_EXHAUSTED` 并可被模型正确理解 | 对话 B（`calls=3`）：前 3 次成功、第 4–8 次均拒绝；工具结果 `isError=true`，载荷 `{"code":"DUBBOX_BUDGET_EXHAUSTED","grpc":"resource_exhausted","details":{"scope":"calls","limit":"3","retry_after_ms":"1000","policy_id":"budget:tok-budget-3"},"fix_hint":"Do not retry this call; ...","retryable":false}`；模型最终回答逐条列出 1–3 成功、4–8 失败、限额 3 次、错误码与 fix_hint |

## 测了什么

```
proto/orders/v1/orders.proto ──protoc──▶ descriptor.pb ──bin/gen──▶ results/mcp-tools.json      (MCP tools/list)
                                                                    └▶ results/agent-card.json   (A2A Agent Card, mTLS)
bin/agent (MCP Host) ◀─stdio JSON-RPC──▶ bin/mcp (MCP server, 生成的 tools)
      │                                           │  gRPC + 调用信封（version/deadline/schema-hash/intent/budget/idempotency）
      ▼                                           ▼
llama-server :8082 (Qwen4-35B-A3B)          bin/server :50081（预算校验 + 扣减；HMAC 令牌由 bin/mkbudget 模拟控制面签发）
```

| 组件 | 行数 | 说明 |
|---|---|---|
| `cmd/gen`（proto → tools + card） | 283 | descriptor + SourceCodeInfo 解析；注释缺失 lint 阻断 |
| `cmd/mcp`（MCP stdio server） | 324 | JSON-RPC 2.0：`initialize` / `tools/list` / `tools/call`；写方法由宿主侧生成 `dubbox-idempotency-key`（不暴露给模型） |
| `cmd/server`（数据面） | 232 | connect-go（gRPC 协议）；信封校验 + 预算扣减；超限映射 `RESOURCE_EXHAUSTED` + `ErrorInfo` |
| `internal/budget` | 148 | `v1;id=…;calls=…;bytes=…;cost=…;depth=…;sig=<HMAC-SHA256>` 签发/验签/扣减 |
| `cmd/agent`（MCP Host + LLM loop） | 404 | 把 MCP tools 转 OpenAI function 定义；回灌工具结果/错误体；断言 |
| `cmd/mkbudget` | 20 | 模拟控制面签发令牌（数据面不签发，符合设计） |

## 生成产物示例（全部来自 proto 注释）

```json
{ "name": "shop_v1_OrderService_GetOrder",
  "x-dubbox-method": "/shop.v1.OrderService/GetOrder",
  "description": "读取一笔订单。只读方法（safe），不要求幂等键。",
  "inputSchema": { "type": "object", "properties": { "orderId": { "type": "string", "description": "订单号。" } }, "additionalProperties": false } }
```

Agent Card：`name=shop.v1.OrderService`、`description` 来自 service 注释、`skills` 3 项、`capabilities.streaming=true`（proto 含流式方法）、`securitySchemes={mtls: mutualTLS}`、`protocolVersion=0.3.0`。

## 关键观察

1. **一份 schema，三个视图（gRPC / MCP / A2A）**：MCP tools 与 Agent Card 都从同一份 descriptor 派生，没有第二份需要同步的手写定义；方法/字段注释成为 tool/skill 描述与 JSON Schema 的 `description`，注释缺失直接让构建失败（本次 proto 注释一次性通过 lint）。
2. **预算在数据面执行，Agent 只能感知不能绕过**：令牌由控制面（`mkbudget`）签发，MCP server 只透传 `dubbox-budget`；第 4 次起数据面直接拒绝，MCP 侧没有重试逻辑，模型收到 `retryable:false` 与 `fix_hint` 后停止调用。
3. **错误体是给模型看的 API**：模型在回答里完整复述了 `DUBBOX_BUDGET_EXHAUSTED`、`limit 3`、`retry_after_ms 1000`、`fix_hint`；对比只返回裸错误串，模型无法给出「向谁申请、能否重试」。
4. **模型措辞仍需应用层校验**：对话 B 中模型标题写了「8 次调用已全部真实执行」，但其后明细与结论正确（3 成功、5 被拒）；说明错误体可被理解，但「声称已做」不等于账本事实——Call Ledger 与结果校验必须由宿主/平台承担，不能只信模型总结。
5. **流式方法不自动变工具**：`WatchOrders`（server-stream）与 `Chat`（bidi）被 gen 跳过并计数，避免把长连接/游标语义硬塞进一次 tool_call；A2A Card 以 `capabilities.streaming=true` 宣告能力。

## 边界与未验证项

- 对话用 bench-host 上本地 Qwen4-35B-A3B（`llama-server`，温度 0，2 轮完成）；只跑了 1 次 normal + 1 次 budget，未做多模型/多轮稳定性统计；
- 预算扣减为单进程内存账本（`Tracker`），未落 Call Ledger/持久化，重启即清零；`cost`、`bytes`、`depth` 三种 scope 已实现但只实测了 `calls`（`depth=0` 拒绝路径仅代码覆盖，本报告不宣称实测）；
- MCP server 用 stdio + 预生成 `mcp-tools.json`；未走 Streamable HTTP、未实现 MCP 资源/提示词能力；
- A2A 仅生成 Agent Card（v0.3 结构），未实现 A2A 任务协议（message/send、任务状态机）；
- `x-dubbox-*` 扩展字段不属于 MCP/A2A 规范，仅作实验元数据。
