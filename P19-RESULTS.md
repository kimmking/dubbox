# P19-RESULTS：生态一致性残余（ProtoJson 官方对照 + 四语对等 + Rust 主线 + 官方 MCP/A2A 客户端互操作）— 2026-12-26

> 结论先行：**主题 19 三项残余全部闭环**：① `ProtoJson`（桥的极简 JSON↔protobuf）与 protobuf 官方 `JsonFormat` 的对照测试落地（7 用例，含 4 项一致 + 3 项已知差异断言）；② 四语 SDK 能力对等表 `SDK-PARITY.md` + Go/TS 预算验签补齐；③ **官方 MCP TS SDK（`@modelcontextprotocol/sdk` 1.32.3）与官方 A2A JS SDK（`@a2a-js/sdk` 1.3.0，v0.3 兼容层）对 `dubbox-agent` 的 `McpHttpServer` / `A2aServer` 互操作，各 7/7 检查通过**，并顺带修掉 1 个真实缺陷（Agent Card 的 `preferredTransport` 声明成 `HTTP+JSON` 而服务端只有 JSON-RPC → 官方 SDK 直接 `No compatible transport found`，见 §3.2）。Rust 条目另见 `rust-sdk-design.md` / `RUST-SERVER-RESULTS.md`。剩余仅 ④ Go/TS 第三服务端（非阻塞）。

## 1. ① ProtoJson 对照官方 JsonFormat

| 项 | 内容 |
|---|---|
| 实现 | `dubbox-bridge-dubbo-triple/src/main/java/dev/dubbox/bridge/triple/ProtoJson.java`（227 行，极简子集；字段名 proto/lowerCamel、bytes=base64、enum=名/号、64 位整数接受字符串、repeated/map、未知字段报错） |
| 参照 | `com.google.protobuf.util.JsonFormat`（protobuf-java-util 4.35.0，**仅 test scope**；`protobuf-java` 在 test scope 覆盖到 4.35.0，compile 仍 4.33.4） |
| 测试 | `ProtoJsonOfficialDiffTest`（**7 用例，全过**）：标量 / 枚举+嵌套+repeated+map / lowerCamel 字段名 / bytes base64 / 未知字段双方都拒 / 输出形态差异断言 / WKT 缺口记录 |
| 用例构造 | 手工构建 `FileDescriptorProto`（`s/i/l/d/bo/by/e/nested/xs/m/a,b(oneof)/camelCase` + map entry + 嵌套 N + 枚举 E）→ `DynamicMessage`；官方 `JsonFormat.parser().merge` 与 `ProtoJson.fromJson` 逐字节比较 |

### 一致项（ProtoJson 解析与官方逐字节相同）

| 特性 | 官方案例 | 结果 |
|---|---|---|
| 标量（string/int32/int64 字符串/double/bool） | `{"s":"hi","i":7,"l":"42","bo":true}` | ✅ 字节相同 |
| 枚举（名称）/嵌套消息/重复/map | `{"e":"E_ONE","nested":{"x":"y"},"xs":["a","b"],"m":{"k1":1,"k2":2}}` | ✅ 字节相同 |
| lowerCamel 字段名 | `{"camelCase":"v"}` | ✅ 官方可接受（ProtoJson 按字段名/JSON 名匹配） |
| bytes=标准 base64 | `{"by":"aGVsbG8="}` | ✅ 字节相同 |
| 未知字段拒绝 | `{"nope":1}` | ✅ 双方均拒绝 |

### 已知差异（量化留档；不阻断桥用途）

| 差异 | 官方 JsonFormat | ProtoJson | 影响 |
|---|---|---|---|
| int64 输出 | 字符串 `"42"` | 数字 `42` | 仅输出形态；桥两侧都是同一 Java 实现，无互操作风险 |
| 默认值 | 默认不打印零值 | 输出已设置字段（含零值） | 同上 |
| 字段名输出 | 始终 lowerCamel | proto 原名 | 同上 |
| well-known types（`@type`/`Timestamp`/`Duration`/`FieldMask`/`Any`） | 支持特殊 JSON 形态 | **未实现** | 桥若需 WKT 需补（登记为已知缺口） |
| 未知字段严格性 | 拒绝（默认） | 拒绝 | 一致 |

> 结论：`ProtoJson` 作为 Triple 桥的「最小子集」定位成立；若未来对外承诺「Dubbox JSON 映射 = protobuf 官方 JSON」，需补 WKT 与输出形态（int64 字符串 / lowerCamel / 默认值省略），工作量约为 ProtoJson 现有行数的 50%。

## 2. ② 四语能力对等表

详见 `SDK-PARITY.md`：Java / Go / TS / Rust 在「调用信封、流式、§4.4 容错读取、RFC 9113 头校验、幂等键、预算令牌验签、wire fuzz 执行器、信封 fuzz runner」上**四语对等**；Go/TS 补 `ParseBudget`/`parseBudget`（+2/+3 测试）后预算验签也补齐；治理链（Resolver/Balancer/RetryBudget/ledger/telemetry）仅 Java 内核，属设计边界（Policy = Out-of-process）豁免。

## 3. ③ 官方 MCP/A2A 客户端互操作（已完成 2026-12-26）

实验目录：`experiments/official-agent-interop/`（`package.json` 固定 `@modelcontextprotocol/sdk@1.32.3`、`@a2a-js/sdk@1.3.0`；`run.sh` 自动起 3 个服务端、跑两个探针、写 `results/*.json`）。

### 3.1 结果总览（`results/summary.json`：`pass=true`）

| 方向 | 客户端 | 服务端 | 检查数 | 结果 |
|---|---|---|---|---|
| MCP Streamable HTTP | 官方 `@modelcontextprotocol/sdk` `Client` + `StreamableHTTPClientTransport` | `dubbox-agent` `McpHttpServer`（`POST /mcp`） | 7 | ✅ 7/7 |
| A2A v0.3 JSON-RPC | 官方 `@a2a-js/sdk` `ClientFactory` + `JsonRpcTransportFactory` + `DefaultAgentCardResolver`（`legacyCompat`） | `dubbox-agent` `A2aServer`（`/.well-known/agent-card.json` + `POST /a2a`） | 7 | ✅ 7/7 |

客户端与端点之间链路：官方 SDK（Node）→ `dubbox-agent` HTTP 端点（JDK HttpServer）→ Dubbox/1 信封调用（mTLS）→ 真实 `H2Server`（`OrderDemoServer`，`shop.v1.OrderService`：`GetOrder` 读 / `CreateOrder` 写 / `Fail` 预算耗尽）。

MCP 7 项：`initialize` 下发 `Mcp-Session-Id`、`tools/list` 3 个 unary 工具、`tools/call GetOrder`→`PAID`、`CreateOrder`（写，幂等键宿主生成）→`CREATED`、`Fail`→`isError=true` 且 text 为机器可读错误体（`DUBBOX_BUDGET_EXHAUSTED` / `grpc=resource_exhausted` / `grpc_code=8` / `http_status=429` / `retryable=false` / `retry_after_ms=1000` / `fix_hint` / `details.scope=calls`）、未知工具→`UNKNOWN_TOOL`、`DELETE /mcp` 关闭会话。

A2A 7 项：`/.well-known/agent-card.json` 可发现且被 SDK 翻译为 `protocolBinding=JSONRPC, protocolVersion=0.3.0` + 3 skills、**不做任何卡片改写由 `ClientFactory.createFromUrl` 按卡片自动选中 JSONRPC 传输**、`getAgentCard()`、`message/send GetOrder`→完成态 task（state=3）+ artifact 含 `"status":"PAID"`、`message/send Fail`→失败态 task（state=4）+ 状态消息为 Dubbox 错误体、`tasks/get`、终态 `tasks/cancel` 被拒。

### 3.2 发现并修复的真实缺陷：Agent Card 的传输声明

| 阶段 | 现象 |
|---|---|
| 修复前 | `DefaultAgentCardResolver`（`legacyCompat`）读出 `protocolBinding="HTTP+JSON"`；`ClientFactory` 只有 `JsonRpcTransportFactory` → `Error: No compatible transport found, available transports: JSONRPC` |
| 定位 | 临时把绑定改成 `JSONRPC` 后同一 SDK 立刻打通（`sendMessage` 返回 task、artifact 带 `PAID`）→ 服务端 JSON-RPC 实现没问题，**错的是卡片声明**（`AgentViews.agentCardDoc` 写死 `"HTTP+JSON"`，而 `A2aServer` 的 `/a2a` 只实现了 JSON-RPC 2.0） |
| 修复 | `AgentViews.agentCardDoc`：`preferredTransport = "JSONRPC"`；`experiments/e4-agent/cmd/gen/main.go` 与 `experiments/e4-agent/results/agent-card.json` 同步（`AgentViewsTest.agentCardMatchesE4Golden` 仍逐字段相等） |
| 防回归 | 新增 `AgentViewsTest.agentCardDeclaresJsonRpcTransportMatchingA2aServer` |

A2A v1.0 起传输名改为 `protocolBinding`，SDK 的 v0.3 兼容层把 `preferredTransport` 原样带过去做匹配；A2A v0.3 卡片 `TransportProtocol` 默认值即 `JSONRPC`。

## 4. 复现

```bash
cd /Users/kimmking/git/apache/dubbox
# ① ProtoJson 官方对照
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH" \
  mvn -B -pl dubbox-bridge-dubbo-triple -am test -Dtest=ProtoJsonOfficialDiffTest -Dsurefire.failIfNoSpecifiedTests=false
# ③ 官方 MCP/A2A 客户端互操作（缺 node_modules 时脚本自动 npm install）
JAVA_HOME="$HOME/.jenv/versions/25.0.3" bash experiments/official-agent-interop/run.sh
# 输出 experiments/official-agent-interop/results/{mcp-official-sdk.json,a2a-official-sdk.json,summary.json}
```

## 5. 边界

- `protobuf-java-util` 4.35.0 仅 test scope；`protobuf-java` compile 仍 4.33.4（test 类路径 4.35.0）——主产物不含 util 依赖。
- 对照只用 `JsonFormat` 默认 parser/printer 配置（未测 `includingDefaultValueFields` / `preservingProtoFieldNames` 等变体）。
- 未引入 protobuf 官方 conformance 套件（其 JSON 用例集为 C++ 驱动，移植成本高）；本轮用 7 个自建对照用例覆盖主要映射点。
- 官方 SDK 只作**客户端**；MCP 侧只测 Streamable HTTP（stdio 由仓内 `McpServerTest` 覆盖）；A2A 侧走 v0.3 JSON-RPC（`A2aServer` 实现的版本），v1.0 原生绑定（`tasks/list`、push notification）未实现未测；`node_modules/` 不随仓库追踪。
