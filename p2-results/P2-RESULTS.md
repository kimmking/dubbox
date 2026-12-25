# P2 生态测试结果（第一批 SDK + 第二批 dubbox-agent）

日期：2026-12-23 · 第一批范围：Go SDK + 三语言 conformance + 跨主机集成 + 内核性能回归；
第二批：`dubbox-agent`（MCP tools / A2A Agent Card 生成 + MCP stdio 适配器）。
环境：bench-host（Linux x86_64，32 核，Java 21.0.13 / Java 17.0.x、Maven 3.8.7 + surefire 3.2.5、go1.27.5）；
Mac（arm64，node v24.21.0、go1.25.5、protoc 34.1.0）。

## 1. 交付物

| 产物 | 落点 | 规模 |
|---|---|---|
| Go SDK（零第三方依赖） | `sdks/go/client.go` | 243 行（`crypto/tls` + `net/http` HTTP/2，`go.mod` 37 B 无 require） |
| Go conformance（共享夹具） | `sdks/go/conformance_test.go` | 393 行（读 `spec/conformance/cases.json`） |
| Go 单元测试 | `sdks/go/client_test.go` + `stub_test.go` | 139 + 46 行（手写 header map 合成响应，无 mock 框架） |
| TS 单元测试 | `sdks/typescript/test/sdk.test.ts` | 103 行（错误映射 / 信封构建 / 映射表完整性） |
| TS conformance 跨主机开关 | `sdks/typescript/test/conformance.test.ts` | `DUBBOX_CONFORMANCE_TARGET` / `DUBBOX_CONFORMANCE_CERTS` |
| Go/TS 跨主机模式 | 两 SDK 同接口 | 外部服务端时不本地 spawn，复用 `ConformanceServer` |
| 文档 | `sdks/go/README.md`、`sdks/typescript/README.md`、`spec/README.md`、`index.html` | Go API/错误模型/复现；三语言进度表；spec 目录；白皮书 P2 行 |
| 原始输出 | 本目录 | `ts-conformance.txt`、`go-conformance-147.txt`、`crosshost-conformance.txt`、`p2.2-bench-147.txt`、`p2r{1,2,3}-grpc21-grpc-java.jsonl` |

## 2. Java 内核回归（bench-host，双运行时）

`mvn test` 全 reactor **70 用例 0 失败**，Java 21 总耗时 4.140 s（预算 ≤ 3 min）；
Java 17 经 surefire `-Djvm=/usr/lib/jvm/java-17-openjdk-amd64/bin/java` 跑同一批 class 亦全绿。

| 模块 | 用例 | 明细 |
|---|---|---|
| dubbox-core | 40 | Budget 4 / Call 2 / EnvelopeValidator 11 / Balancer 4 / GovernedClient 8 / PolicyCache 4 / QpsLimiter 4 / RetryBudget 3 |
| dubbox-codec-proto | 5 | Proto 3 / SchemaHash 2 |
| dubbox-transport-http | 18（P2.7 后 22：+Streaming 4） | Conformance 10 / Governance 5 / PolicyLimits 3 |
| dubbox-resolver-xds | 3 | XdsEndpointClient 2 / XdsPolicyClient 1 |
| dubbox-telemetry-otel | 4 | OtlpHttpTelemetrySink 4 |

## 3. Go SDK 验证

**bench-host（go1.27.5 linux/amd64，本地 spawn 服务端）**：`go vet ./...` 无告警；
`go test -count=1 -v ./...` → `ok dubbox.local/sdks/go 1.288s`，0 FAIL：

- 单元 8/8 PASS（0.00 s 级）：错误映射（429+retryable+details、413 语义覆盖、缺状态回落 internal）、成功无 grpc-status、映射表 0–16 完整、信封组装（读无幂等键/写有）、黄金帧字节等价。
- 网络层 conformance 7 组 PASS（0.04–0.23 s/组，真实 mTLS HTTP/2）：unary GET、写 + 幂等键重放、信封 6 类拒绝、消息超限、按 principal 限流、三类服务端错误（policy_denied / budget_exhausted / grpc 码透传）、未知方法 → 合计 15 用例执行。
- 4 个用例显式 SKIP（与 TS 侧同一批）：`server_stream_ok` / `bidi_chat_ok` / `budget_calls_exhausted_repeat` / `legacy_no_envelope`。

**Mac（go1.25.5 darwin/arm64，跨主机模式）**：`DUBBOX_CONFORMANCE_TARGET=https://127.0.0.1:19446`（ssh -L 隧道 → bench-host:9446）
+ `DUBBOX_CONFORMANCE_CERTS`（bench-host 同源 CA/客户端证书）→ vet 无告警，15 用例全 PASS，`ok 2.981s`（每用例真实跨机往返）。

## 4. TypeScript SDK 验证（Mac，node v24.21.0）

- 单元 `node --test test/sdk.test.ts`：**5/5 PASS**（修一处断言笔误：`DubboxError.toString()` 带 JS 标准的 name 前缀，message 口径断言改 `e.message`，与 Go `err.Error()` 一致）。
- conformance 本地（spawn 本地 ConformanceServer）：**15 pass + 4 N/A，0 fail，0.88 s**。
- conformance 跨主机（隧道 → bench-host）：**15 pass + 4 N/A，0 fail，2.27 s**。

## 5. 三语言 conformance 对照（P2 退出条件：全绿 ✅）

| 语言 | 用例集 | 结果 | 模式 |
|---|---|---|---|
| Java | `ConformanceTest` 10（mvn 内） | ✅ 双运行时 | 进程内 |
| TypeScript | 15 执行 + 4 N/A（同一 `cases.json`） | ✅ | 本地 spawn + 跨主机 target |
| Go | 15 执行 + 4 Skip（同一 `cases.json`） | ✅ | bench-host 本地 spawn + Mac 跨主机 target |

断言口径三语言一致：trailers-only 错误 H2 `:status` 恒 200、`http_status` 由 SDK 映射层核验
（413 语义覆盖）、`grpc-message` 即 `fix_hint`、details 夹具字段存在且相等（允许服务端多带）、
method 去前导 `/`。

## 6. KernelBench 性能回归（bench-host，Java 21 + G1GC，3 轮 × n=20000/24000）

复现与原始数据见 `p2.2-bench-147.txt` + `p2r{1,2,3}-grpc21-grpc-java.jsonl`。
grpc-java 同轮对照：e2-perf harness（Netty + mTLS，grpc21 tag，`SEQ_N=20000` 与 Dubbox 对齐）。

| 指标（µs，p99 中位） | Dubbox | grpc-java 同轮 | Δ |
|---|---|---|---|
| sequential | **140.5**（142.2 / 128.5 / 140.5） | 197.2（197.2 / 181.3 / 208.9） | **−28.8%** |
| concurrent8 | **290.6**（280.4 / 292.1 / 290.6） | 328.6（369.2 / 328.6 / 289.4） | **−11.6%** |

- 6 组配对全部 ≤ grpc +10%（配对最差 r3 conc8 +0.4%，仍在阈值内）；目标线 203 / 302 µs 双达标。
- `startup_ms` 2–3（≤ 200 ms）；grpc `cold_first_call` 中位 5.85 ms（无硬门槛，参考）。
- **与 P0.2 基线（141.2 / 282.1）一致：P1 治理与 P2 SDK 未引入延迟回归。**
- **吞吐口径说明（如实记录）**：grpc concurrent8 rps ~69k–73k vs Dubbox ~8.4k–9.0k——两侧 bench
  客户端并发模型不同（grpc 客户端 8 线程在途 ≈8；Dubbox KernelBench concurrent8 由 Little 定律
  `rps × mean ≈ 1` 可知在途 ≈1，8 worker 经连接池轮转，本质串行复用），该口径吞吐不可直接对比，
  本阶段验收口径为 p99。吞吐优化（多连接池 + 流水线客户端）列入内核后续项。

## 7. 边界与后续

- 4 个 N/A 用例（流式 ×2 / budget repeat / legacy bridge）三语言同口径如实声明，等内核流式与
  数据面 repeat 语义落地后转正。
- Dubbo 迁移 bridge、schema registry 与 CI 门禁、WASM 拦截器原型、外部服务接入（P2 退出条件 10 个）
  不在本批次。
- grpc 对照仅在 bench-host 单机同轮执行；多机压测与 OTel Collector / Envoy 联调属 P1 收尾项。

---

# 第二批：dubbox-agent（MCP / A2A 适配层）

日期：2026-12-23（Mac 本机）· 原始输出 `p2.3-agent.txt` + `p2.3-mcp-tools.json` + `p2.3-agent-card.json`

## 8. 交付物

| 产物 | 落点 | 行数 | 职责 |
|---|---|---|---|
| descriptor 解析（含 SourceCodeInfo 注释） | `dubbox-agent/.../DescriptorSchema.java` | 350 | `FileDescriptorSet` → service/method/field + 注释（无 protobuf-java 依赖） |
| 生成器（MCP tools + A2A Agent Card） | `AgentViews.java` | 209 | 每个 unary 方法 1 tool、流式跳过并计数、注释 lint |
| MCP stdio 服务端 | `McpServer.java` | 408 | JSON-RPC 2.0：initialize / ping / tools/list / tools/call → 内核信封调用 |
| 最小 JSON | `Json.java` | 266 | 解析 + 输出（pretty / compact / canonical） |
| CLI | `AgentGen.java` | 54 | descriptor → `mcp-tools.json` + `agent-card.json` |
| 测试 + 夹具 | `src/test/**` + `gen_fixture.sh` | 1,800 总（含夹具脚本） | 22 个测试 |
| 文档 | `dubbox-agent/README.md` | — | 用法 / 规则 / 边界 |

模块 main 合计 **1,287 行**（白皮书 §6.2 预算 ≤ 2,500）✔；依赖仅有 core / codec-proto / transport-http + JDK，无第三方。

## 9. 实测

| 项 | 结果 |
|---|---|
| `mvn -pl dubbox-agent test` | **22/22 通过**（`McpServerTest` 10、`AgentViewsTest` 8、`DescriptorSchemaTest` 4） |
| 全 reactor `mvn test` | **92/92 通过**（原 70 + 22），BUILD SUCCESS |
| 生成（AgentGen CLI） | shop.v1.OrderService → 3 tools + 3 skills + 2 streaming skipped + `handwritten_descriptions: 0`，lint ok |
| 与 E4 Go 实验产物对照 | 剔除新增 `x-dubbox-method-kind` 后，`mcp-tools.json` 与 `agent-card.json` canonical JSON **完全相等** |
| MCP stdio CLI 冒烟（真实 H2Server + mTLS） | initialize → tools/list(3) → GetOrder=`PAID` → CreateOrder=`CREATED`（写方法幂等键宿主生成）→ Fail=`DUBBOX_BUDGET_EXHAUSTED`（grpc 8 / http 429 / retryable=false / retry_after_ms=1000 / details.scope=calls） |
| 注解判定 | `NO_SIDE_EFFECTS` → read、`IDEMPOTENT` → write（注解优先于命名约定）；未注解按命名兜底 |

口径与 E4 实验一致：工具名 `shop_v1_OrderService_GetOrder`、`x-dubbox-method=/shop.v1.OrderService/GetOrder`、
inputSchema 的 `description` 全部来自 proto 注释。Java 版新增 `x-dubbox-method-kind`（read|write）供 MCP 适配器
决定是否生成 `dubbox-idempotency-key`。

## 10. 边界与后续

- 只 exposed unary 方法；参数映射仅标量 / 枚举 / repeated 标量（无嵌套 message、无 float/double）；枚举按声明顺序编号。
- 仅 MCP tools 原语 + stdio（无 resources/prompts、无 Streamable HTTP）；A2A 只做 Agent Card（无任务协议）。
- 下一步：MCP Streamable HTTP 传输、A2A 任务协议、Dubbo 迁移 bridge、schema registry 与 CI 门禁。

## 11. P2.4 schema registry 与 CI 门禁（2026-12-23，本机 macOS + Java 21）

**交付**

| 产物 | 落点 | 说明 |
|---|---|---|
| schema registry 模块 | `dubbox-schema-registry/`（`SchemaRegistry` / `Compat` / `RegistryCli`，8 个测试） | descriptor set → `schema-hash`（SHA-256，与内核 `SchemaHash` 同口径）注册/校验；方法签名漂移检测；breaking 门禁（方法删除/streaming 变化/类型变化；字段删除/编号/名称/类型/repeated 变化；枚举值删除）；注释 lint（service / method / 字段必填）；零第三方依赖（复用 `dubbox-agent` 的 descriptor 解析与最小 JSON） |
| 注册表 | `spec/registry.json` | 登记 `shop.v1.OrderService`（`939d5ccd…b273d`）与 `inventory.v1.InventoryService`（`2c4e7d0e…4fbc7`），含方法与 streaming 标志 |
| CI 门禁 | `scripts/ci.sh` | 一条命令：spec 夹具 `validate.py` → `mvn -B test` → registry `verify`/`lint`/`check` → Go conformance → TS conformance；`--allow-skip` 允许工具缺失记 SKIP；失败退出码 1 |
| 原始输出 | `p2-results/p2.4-schema-registry.txt` | CI 汇总（PASS=4 / FAIL=0 / SKIP=1：本机 go 1.20 < go.mod 要求的 1.25，Go conformance 需在 bench-host 上跑）+ `RegistryCli list` |

**实测**

- `mvn -B -pl dubbox-schema-registry -am test`：`SchemaRegistryTest` 8/8 通过（注册持久化、未注册/hash_mismatch、方法签名漂移、lint 正反例、compat breaking 规则、自比较无变更、CLI 全子命令退出码）。
- `scripts/ci.sh --allow-skip`：spec 夹具 PASS、Java 全量 PASS、registry 门禁 PASS、TS conformance PASS、Go conformance SKIP（本机 Go 版本不足）。
- 全 reactor：100 个测试（原 92 + registry 8；加入 P2.5/P2.6 与 P1.5 后为 120，见 §12）。

**边界**

- 注册表是文件型 JSON，不含服务发现/签名/权限；多副本同步留给控制面。
- 兼容性规则覆盖方法/字段/枚举的常见 breaking，不含 `reserved`、oneof 语义、packed 编码变化（oneof 成员按普通字段处理）。
- Go conformance 在 bench-host（go 1.27.5）上验证；本机 Go 1.20 不满足 `go.mod` 的 `go 1.25`。

## 12. P2.5 MCP Streamable HTTP + P2.6 A2A 任务协议（2026-12-23，本机 macOS + Java 21）

**交付**

| 产物 | 落点 | 说明 |
|---|---|---|
| MCP Streamable HTTP（2025-06-18） | `dubbox-agent/.../McpHttpServer.java`（280 行，JDK `HttpServer`，零第三方依赖） | `POST` JSON 响应 / `Accept: text/event-stream` 时 SSE 响应；`initialize` 下发 `Mcp-Session-Id`，后续请求必须带（缺失/未知 → 400）；通知（无 id）→ 202 空体；`GET` → 405；JSON 批量数组 → 400；`DELETE` 终止会话（重复 DELETE → 404）；7 个测试（`McpHttpServerTest`） |
| A2A 任务协议 v0.3 | `dubbox-agent/.../A2aServer.java`（517 行，JDK `HttpServer`） | `GET /.well-known/agent-card.json`（Agent Card）；`POST /a2a` JSON-RPC：`message/send`（data part 或 JSON text part `{"skill":...,"arguments":{...}}`，调用 `McpServer.callTool` 复用工具层）、`message/stream`（SSE：Task 状态生命周期事件 + artifact）、`tasks/get`（未知 id → `-32001`）、`tasks/cancel`（终态 → `-32002`，仅 submitted/working/input-required 可取消）；Task 状态机 submitted → working → completed / failed / canceled；参数错 `-32602`、未知方法 `-32601`；8 个测试（`A2aServerTest`） |
| 复用改动 | `McpServer.callTool(name, args)` 公开；`DescriptorSchema.parseAll` / `serviceNamesOf` 公开 | A2A 直接复用 MCP 工具层与 descriptor 解析，不重复实现 |
| 原始输出 | `p2-results/p2.5-mcp-http.txt`（29 测试）、`p2-results/p2.6-a2a.txt`（37 测试） | `mvn -pl dubbox-agent test` |

**实测**

- `McpHttpServerTest` 7/7：session 必需（无/错 session → 400）→ `tools/list` 3 工具 → `tools/call` 读（`PAID`）/写（`CREATED`，幂等键宿主生成）→ SSE 响应 → 通知 202 → GET 405 / 批量 400 → DELETE 终止（重复 404）。
- `A2aServerTest` 8/8：Agent Card 位于 `/.well-known/agent-card.json`；data part 完成 task 并带 artifact；text part 调写方法；失败调用 → task `failed` 带错误体；未知 skill → task `failed` `unknown_tool`；非法 message → JSON-RPC 错误；`tasks/get` 未知 id `-32001` 与终态 `tasks/cancel` `-32002`；`message/stream` 返回 SSE 生命周期事件。
- 全 reactor：`mvn -B clean test` **120/120 通过**（core 40 + codec 5 + transport 18 + resolver-xds 3 + telemetry-otel 4 + telemetry-otel-grpc 5 + agent 37 + schema-registry 8），Java 21（P2.7 加入流式测试后为 124，见 §13）。

**边界**

- 会话与任务状态在内存（单进程原型），持久化/多副本留给控制面；无鉴权（沿用 mTLS 或前置网关）。
- `message/stream` 的 SSE 事件是单次调用完成后的状态序列（非增量 token 流）；A2A 仅暴露 MCP tools 对应的 skill，无 push notification / webhook。
- §10 中「无 Streamable HTTP / 无任务协议」两项已由本节闭环；P2 剩余：Go/TS SDK 流式支持、Dubbo 迁移 bridge、WASM 拦截器原型。

## 13. P2.7 Go/TS SDK 流式支持 + 迁移桥端点 + 预算重复语义（2026-12-23，本机 macOS + bench-host）

原 4 个 N/A/SKIP 用例（`server_stream_ok` / `bidi_chat_ok` / `budget_calls_exhausted` / `legacy_no_envelope`）全部转绿。

**交付**

| 产物 | 落点 | 说明 |
|---|---|---|
| 内核流式接口 | `dubbox-core/.../StreamHandler.java` + `StreamSink.java`（25 行） | `handle(CallContext, byte[] body, StreamSink sink)`；`sink.send(msg)` 写一条消息，`sink.end()` 写 trailers（grpc-status 0） |
| H2Server 流式 | `dubbox-transport-http/.../H2Server.java` | `registerStream(method, StreamHandler)`：HEADERS（无 END_STREAM）→ 每条消息一个 gRPC 帧（>16 KiB 分片）DATA → trailers；流开始前错误走 trailers-only，流中错误走 trailers（`grpc-status`/`grpc-message`/`dubbox-error-*`，不带 `:status` 伪头）；`registerBridge(method, handler)`：迁移桥端点跳过信封校验（spec §7.3），原生端点仍拒绝 |
| ConformanceServer 路由 | `dubbox-transport-http/.../ConformanceServer.java` | `Echo/StreamN`（回 3 条消息）、`Echo/Chat`（按 gRPC 帧逐条回显）、`Echo/BudgetCalls`（按 token id 计数，calls=3 前 3 次成功、第 4 次起 `DUBBOX_BUDGET_EXHAUSTED`，字段同 `error_budget_exhausted`）、第 5 个启动参数为 bridge 端口（独立 H2Server，注册 `Echo/Echo` 桥端点） |
| Java 测试 | `dubbox-transport-http/.../StreamingIntegrationTest.java`（4 测试） | server-stream 3 帧、bidi 3 帧回显、budget calls 前 3 成功第 4–8 拒绝（grpc 8 / `DUBBOX_BUDGET_EXHAUSTED` / `policy_id=budget:tok-budget-3`）、bridge 无信封通过而原生端点 `DUBBOX_VERSION_REQUIRED` |
| Go SDK 流式 | `sdks/go/client.go`（`StreamResult` + `Client.Stream`） | 多帧请求（每帧 5B gRPC 前缀）一次写出，读回全部消息帧；trailers 的 `grpc-status` 合并进 `Headers` |
| TS SDK 流式 | `sdks/typescript/src/index.ts`（`StreamResult` + `stream()`） | node:http2 `response`/`trailers`/`data` 事件，帧拆解同 Go |
| conformance 用例 | `sdks/go/conformance_test.go`、`sdks/typescript/test/conformance.test.ts` | 4 个 Skip 改为真测试（含原生端点拒绝空信封的反向断言） |
| 原始输出 | `p2-results/p2.7-ts-conformance.txt`、`p2-results/p2.7-go-conformance-147.txt` | TS 19/19（0 skip）；Go 19/19（0 skip，bench-host go1.27.5） |

**实测**

- Java：`mvn -B clean test` **124/124 通过**（core 40 + codec 5 + transport 22 + resolver-xds 3 + telemetry-otel 4 + telemetry-otel-grpc 5 + agent 37 + schema-registry 8），Java 21 与 Java 17 运行时均全过；transport-http 由 18 → 22（+`StreamingIntegrationTest` 4）。
- TS：`JAVA_HOME=~/.jenv/versions/21 node --test test/conformance.test.ts` → **19/19 pass，0 fail，0 skipped**（原 15 执行 + 4 skip）。
- Go（bench-host，go1.27.5）：`go test -v ./...` → **19 PASS，0 SKIP**（`TestServerStreamOK`、`TestBidiChatOK`、`TestBudgetCallsExhaustedRepeat`、`TestLegacyNoEnvelope` 全过）。
- `scripts/ci.sh --allow-skip`：spec 夹具 / Java 全量 / registry 门禁 / TS conformance PASS，Go conformance 本机 SKIP（本机 go 1.20 < go.mod 1.25，bench-host 上已验证）。

**边界**

- 内核 bidi 为 half-duplex：客户端多帧一次写出并结束请求流，服务端收齐后逐条回写；不做增量交错/背压。
- 流式发送不做 HTTP/2 发送窗口管理（忽略 WINDOW_UPDATE）：单次流响应总量应 < 64 KiB 初始窗口；大响应需先补流控。
- `Echo/BudgetCalls` 的计数在 ConformanceServer 进程内存（按 token id），仅用于夹具语义验证；内核预算执行点仍按单次请求校验签名与单次扣减。
- bridge 端点是独立端口 + 独立 H2Server（按端点能力声明），不是路径前缀；`legacy_no_envelope` 在外部目标模式下需 `DUBBOX_CONFORMANCE_BRIDGE_TARGET`（Go）/ 同环境变量（TS）。

## 14. P2.8 Dubbo 迁移 bridge（2026-12-23，本机 macOS + Java 21，离线 m2）

**交付**

| 产物 | 落点 | 说明 |
|---|---|---|
| 迁移桥模块 | `dubbox-bridge-dubbo/`（主代码 414 行：`DubboBridge` 105 + `DubboErrors` 56 + `DubboBridgeServer` 50 + `MiniJson` 203） | `DubboBridge implements Handler`：JSON 请求 `{"method","args","types"}` → `GenericService.$invoke(method, types, args)`（`types` 缺省按值类型推断）→ `{"result":<json>}`；`DubboErrors`：timeout → `DUBBOX_UNAVAILABLE`(14/503,retryable,retry_after_ms=100)、biz → `DUBBOX_INTERNAL`(13/500)、transport → `DUBBOX_UNAVAILABLE`、其他 → `DUBBOX_INTERNAL`，details 带 `backend=dubbo`/`method`/`cause`/`rpc_code`/`error_class`；`DubboBridgeServer`：mTLS H2Server 桥端点 + Dubbo 2.7 直连泛化引用（`ReferenceConfig` generic=true，可直连 `dubbo://host:port` 或走注册中心） |
| 规范增补 | `spec/dubbox-1.md` §4.2/§7.2/§9、`spec/schema/error-body.schema.json`、`spec/conformance/validate.py` | 新增 `DUBBOX_BRIDGE_BAD_REQUEST`（`invalid_argument` 3/400，retryable=false，桥端点请求体非法）；§7.2 第 4 条明确桥端点自身错误口径；`validate.py` 17 用例 + 2 黄金帧 ALL PASS |
| 测试 | `DubboBridgeTest` 7 + `DubboProviderDirectTest` 1 | mock `GenericService` 层：显式 types、类型推断、timeout/biz/transport 映射、5 种非法请求体、真实 mTLS H2Server 桥端点无信封端到端；真实 Dubbo 2.7.18 provider（内嵌 `ServiceConfig` export + `dubbo://127.0.0.1:<port>` 直连、`RegistryConfig.NO_AVAILABLE`）经桥调用返回 `{"result":"hello dubbo"}` |
| 依赖 | `dubbox-bridge-dubbo/pom.xml` | `org.apache.dubbo:dubbo:2.7.18`（netty 4.1.66 / javassist 3.23 / gson 2.8.5 / spring 5.2.8 等，仅本模块）；surefire 配 `--add-opens java.base/{java.lang,java.util,java.lang.reflect,java.net,java.math}=ALL-UNNAMED`（Dubbo 2.7 javassist 代理在 JDK 17+ 必需） |

**实测**

- `mvn -B -o -pl dubbox-bridge-dubbo test`：**8/8 通过**（`DubboBridgeTest` 7 + `DubboProviderDirectTest` 1；真实 Dubbo provider 调用 ~1 s）。
- `python3 spec/conformance/validate.py`：17 用例 + 2 黄金帧 ALL PASS（新增 reason 已入 schema 枚举与 REGISTRY）。
- 全 reactor：`mvn -B clean test` **132/132**（原 124 + bridge 8）。

**边界**

- 方向只做 Dubbox/1 → Dubbo（调用存量 provider）；反向（Dubbo 客户端 → Dubbox 服务）未做。
- 泛化调用 JSON 参数（标量 / Map / List），不做 proto↔POJO 字段映射；注册中心发现（ZK/Nacos）与 Dubbo 3.x（triple）未验证。
- 桥端点是独立端口 + 独立 H2Server（`registerBridge`，跳过信封校验）；`DubboBridgeServer` 仅原型 CLI，无配置/优雅下线。

## 15. P2.9 WASM 拦截器原型（2026-12-23，本机 macOS + Java 21）

**交付**

| 产物 | 落点 | 说明 |
|---|---|---|
| WASM 解析 + 解释器 | `dubbox-wasm-interceptor/`（主代码 322 行：`WasmModule` 262 + `WasmInterceptor` 60） | 手写解析 magic/version 与 type(1)/function(3)/export(7)/code(10) section；栈式解释器支持 i32 子集：`i32.const, local.get/set/tee, add/sub/mul, and/or/xor, eq/ne/lt_s/gt_s/le_s/ge_s, eqz, drop, return, if/else/end, call, nop`；不支持 loop/block/br、内存/表/全局、i64/浮点、导入（遇到即抛错） |
| 拦截器 | `WasmInterceptor implements Interceptor` | `onRequest` 把请求压成 3 个 i32（`fnv1a(method)`、`fnv1a(dubbox-principal)`、body 长度）调用导出 `on_call`；返回 0 放行，非 0 → `DUBBOX_POLICY_DENIED`（7/403，`policy_id=wasm:<name>`，fix_hint 带 decision）；解释失败 → `DUBBOX_INTERNAL`（13/500，失败关闭） |
| 测试 | `WasmInterceptorTest`（7 测试） | 常量放行/拒绝、body 长度阈值（`local.get 2 > 10 ? 1 : 0`：5 放行 / 11 拒绝）、内部函数 `call`、`loop` 不支持 → 失败关闭、非法 magic/缺导出/arity 不匹配、FNV-1a 稳定性 |

**实测**

- `mvn -B -o -pl dubbox-wasm-interceptor -am test`：**7/7 通过**（0.095 s，零第三方依赖）。
- 全 reactor：`mvn -B clean test` **139/139**（原 132 + wasm 7）。

**边界**

- 原型：无内存/WASI/字符串读取、无燃料计量与超时、无 `loop/block/br`；生产需换成熟运行时（Chicory/Wasmtime）并加限时。
- 内核 `H2Server` / `GovernedClient` 主路径尚未默认调用 `Interceptor`，接入点由宿主装配（`Interceptor` 接口已存在）。

## 16. P2.10 性能复测（2026-12-23，bench-host，P2.5–P2.9 合入后）

**结论：无回归，并发 p99 略优于历史基线。**

| 基线（p99 中位数） | sequential | concurrent8 |
|---|---|---|
| P0.2（bench-host） | 141.2 µs | 282.1 µs |
| P1 治理后（bench-host） | 137.6 µs | 267.8 µs |
| P2.2（bench-host，本轮之前） | 140.5 µs | 290.6 µs |
| **P2.10 本次（bench-host，8 轮）** | **140.3 µs** | **265.45 µs** |
| 本次 vs P2.2 | −0.1% | −8.6% |

- 原始输出：`p2-results/p2.10-bench-147.txt`（8 轮，含每轮 mean/p50/p99/rps；第 7–8 轮已停 `dubbox-otelcol` 容器，结果在噪声内）。
- 本次 median：seq mean 48.25 µs / rps 20,731；conc8 mean 111.15 µs / rps 8,998；启动 2–3 ms。
- 热路径分析：P2.7–P2.9 仅在 `H2Server.handleRequest` 增加 `route.bridge()` 布尔判断与 `route.stream() != null` 分支（unary 不分配 `StreamSink`）；`registerStream`/`registerBridge` 只影响每条连接建路由表，不在每请求路径。
- 未优化项：本次未改代码（不需要）；若后续追求并发 p99 进一步下降，可评估 `H2Server` 读循环缓冲复用与线程绑定策略（不属本轮范围）。

## 17. P2.11 与 Dubbo 3.3 branch 性能对照（2026-12-23，bench-host）

**结论：同机同轮同消息体，Dubbox（含 TLS1.3 mTLS）比 Dubbo 3.3 Triple（明文）更快；差距是保守下限。**

| 指标（3 轮中位数） | Dubbox（mTLS） | Dubbo 3.3 branch（明文） | 差距 |
|---|---|---|---|
| sequential mean | 45.6 µs | 83.7 µs | −45.5%（快 1.84×） |
| sequential p99 | 137.9 µs | 317.1 µs | −56.5%（快 2.30×） |
| concurrent8 mean | 112.8 µs | 158.1 µs | −28.7% |
| concurrent8 p99 | 269.7 µs | 403.3 µs | −33.1%（快 1.50×） |
| sequential rps | 21,919 | 11,943 | +83.5% |
| concurrent8 rps | 8,864 | 6,326 | +40.1% |
| 启动到 READY | 2–4 ms | 441–454 ms | ~150× |

- 被测：Dubbox `main`（`d14197a`）`H2Server` + `HttpClientTransport` vs 本地 `~/git/apache/dubbo` 分支 `3.3` HEAD `4a3c652f29`（3.3.8-SNAPSHOT）`ProtocolConfig(TRIPLE)` + `ReferenceConfig` 直连 `tri://127.0.0.1:<port>`（`retries=0`）；Java 21.0.13、`-Xms1g -Xmx1g -XX:+UseG1GC`、bench-host 32 核。
- 方法：预热 3000 → sequential 20000 → concurrent8 24000（8×3000），各端独立 JVM，3 轮取中位；消息 64 B payload 回显（wire ≈68 B）。
- 口径：Dubbox 是 TLS1.3+mTLS，Dubbo 3.3 为默认明文；两端均含各自原生客户端栈（JDK HttpClient vs Netty 4.2）。因此对比对 Dubbox 不利，仍全面领先。
- 实验与复现：`experiments/e6-dubbo-perf/`（`RESULTS.md`、`src/`、`results/147-3rounds.txt`）；原始输出另存 `p2-results/p2.11-dubbo33-bench-147.txt`。
- 边界：本地 3.3 分支落后 `origin/3.3` 24 提交（以错误处理/连接清理为主）；仅测 64 B unary 小包，大包/流式/带治理未覆盖。
- 后续（2026-12-24）：本地 3.3 已快进到 `origin/3.3` `0d6665ec23`（+52 提交），补测四档 payload 并修复大响应分帧缺陷，见 §18。

## 18. P2.12 E6 v2：Dubbo 3.3 origin/3.3 最新 + 四档 payload（2026-12-24，bench-host）

**结论：基线刷新后 64 B 结论不变（Dubbox 含 mTLS 仍领先 34%–57%）；≤32 KiB Dubbox 领先；256 KiB sequential mean/p50 Dubbo 反超。扩展大包时修复 H2Server unary 响应 >16 KiB 未分帧缺陷。**

- 基线：Dubbo 3.3 `origin/3.3` 最新 `0d6665ec23`（3.3.8-SNAPSHOT，较 §17 的 `4a3c652f29` +52 提交；构建需 JDK 21，JVM 11 下 spotless 报 `No enum constant Modifier.SEALED`）；Dubbox `main` + 分帧修复。
- 方法：3 轮 × 4 档 payload（64 B / 4 KiB / 32 KiB / 256 KiB），同轮连续测四档；每档预热 3000 → sequential 20000 → concurrent8 24000（8×3000）；各端独立 JVM，Java 21.0.13、`-Xms1g -Xmx1g -XX:+UseG1GC`、bench-host 32 核；Dubbox mTLS vs Dubbo 明文。
- 结果（3 轮中位数，µs）：

| payload | 场景 | Dubbox mean / p99 | Dubbo mean / p99 | mean 差距 | p99 差距 |
|---|---|---|---|---|---|
| 64 B | sequential | **48.8 / 145.5** | 87.5 / 336.1 | −44.2% | −56.7% |
| 64 B | concurrent8 | **109.1 / 284.1** | 173.0 / 432.0 | −36.9% | −34.2% |
| 4 KiB | sequential | **53.8 / 147.2** | 86.8 / 349.7 | −38.0% | −57.9% |
| 4 KiB | concurrent8 | **123.9 / 323.3** | 152.5 / 407.6 | −18.8% | −20.7% |
| 32 KiB | sequential | **100.4 / 190.4** | 116.9 / 387.3 | −14.1% | −50.8% |
| 32 KiB | concurrent8 | **247.6 / 675.3** | 334.0 / 1039.8 | −25.9% | −35.1% |
| 256 KiB | sequential | 487.2 / **800.0** | **417.3** / 841.4 | +16.8%（Dubbox 慢） | −4.9% |
| 256 KiB | concurrent8 | **1270.9 / 2783.6** | 1348.4 / 3990.2 | −5.7% | −30.2% |

- 分位细节：32 KiB sequential p50 90.1 vs 80.4 µs（Dubbox 慢 12.1%）；256 KiB sequential p50 462.9 vs 371.0 µs（+24.8%）、concurrent8 p50 1303.6 vs 1164.7 µs（+11.9%）。
- 启动到 READY：Dubbox 2–3 ms vs Dubbo 437–453 ms。
- 与 §17 对照：64 B 两端同向 +5%~7%（同机同轮负载差异），相对差距不变 → 52 个提交不含本基准路径吞吐改动。
- **缺陷修复（代码）**：`H2Server.Writer.response` 原先把响应体写为单个 DATA 帧，> 16384 B 违反 HTTP/2 默认 max frame size，JDK HttpClient 以 FRAME_SIZE_ERROR 断流（32 KiB 首调即 `DUBBOX_UNAVAILABLE`）。改为按 16384 B 分片、仅末帧 END_STREAM，`≤16384` 保持单帧单次 write。修复后 32 KiB / 60 KiB / 65 KiB / 70 KiB / 256 KiB / 1 MiB 实测通过。新增 `StreamingIntegrationTest.unaryResponseLargerThan16KiBIsFramed`（16384 / 16385 / 20000 / 40960 B）。另修复 `XdsEndpointClientTest` 两条 ACK/NACK 记录断言竞态（改为 `await`）。
- 全 reactor：`mvn -B clean test` **140/140**（core 40 + codec 5 + transport 23 + xds 3 + telemetry-otel 4 + telemetry-otel-grpc 5 + agent 37 + schema-registry 8 + bridge 8 + wasm 7）；内核主代码 5,060 行（transport 1,439 → 1,464）。
- 产物：`p2-results/p2.12-e6-v2-147.txt`、`experiments/e6-dubbo-perf/results/147-4payloads-3rounds.txt`、`experiments/e6-dubbo-perf/RESULTS.md` §5。
- 边界：256 KiB Dubbox 慢在整包拷入写缓冲；未覆盖流式/治理/跨机 RTT/Dubbo 开 TLS。
