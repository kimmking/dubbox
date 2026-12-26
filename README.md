# Dubbox 设计白皮书（调研与设计 · 未实现）

> 基于 `apache/dubbo` 3.3 分支（commit `4a3c652f29`，2026-12-04 快照）、`dubbo-docs` 12 篇架构笔记与 2026 年 RPC 市场调研。
> 完整图文报告：打开同目录 [`index.html`](index.html)（独立文件、无外部依赖、可直接用浏览器打开）。
>
> 后续 10 个研究方向：[`ROADMAP.md`](ROADMAP.md)；完整细节文档集：[`docs/README.md`](docs/README.md)（背景与出发点 / 设计与架构 / 功能与实现 / 性能结果与 Dubbo 3.3.8 对比 / 验证与路线），HTML 版可直接打开 [`docs/index.html`](docs/index.html)；已交付结果与实测数据：`P0-RESULTS.md` / `P1-RESULTS.md` / `P1.3-RESULTS.md` / `p2-results/P2-RESULTS.md` / `p3-results/P3-RESULTS.md`（含 `P3-PERF-ANALYSIS.md`：256 KiB 未达标归因与改进方案）/ `p4-results/P4-RESULTS.md`（主题 4：本机等效 §1–§3 + bench-host netem/同 CA mTLS §4；bench-host 待办 `p4-results/PENDING-147.md` 已核对）/ `p5-results/P5-RESULTS.md`（主题 9 wire fuzz §1–§7 + 主题 5 治理热路径 bench-host 实测 §8）/ `p9-results/P9-RESULTS.md`（主题 9 信封差分 fuzz）/ `p7-results/P7-RESULTS.md`（主题 7：Dubbo 3.3 Triple 直连桥）/ `p8-results/P8-RESULTS.md`（主题 8：WASM 策略沙箱生产化）/ `p10-results/P10-RESULTS.md`（主题 10：冷启动/体积/内存与 native-image）/ `p11-results/P11-RESULTS.md`（主题 11 HTTP/2 抗 DoS 限额与攻击实测 + 主题 13 规范符合性矩阵）/ `p12-results/P12-RESULTS.md`（主题 12 规范洁净室复现：隔离 Node 标准库 server 22/22 + 规范缺口清单 + spec 0.5）/ `BC-RESULTS.md`（B 类 8 项 + C 类 2 项收口、spec 0.7、30 s 长稳与影子流量脚手架）/ `P16-RESULTS.md`（主题 16 控制面预算令牌签发与密钥轮换、spec 0.8）/ `rust-sdk-design.md`（Rust SDK 第四语言 + 四语差分）/ `RUST-SERVER-RESULTS.md`（Rust 服务端 28/28）/ `SDK-PARITY.md`（四语能力对等表）/ `P14-RESULTS.md`（主题 14）/ `P15-RESULTS.md`（主题 15）/ `P16-RESULTS.md`（主题 16 控制面）/ `P17-RESULTS.md`（主题 17 WASM）/ `P18-RESULTS.md`（主题 18 反向互操作）/ `P19-RESULTS.md`（主题 19 生态一致性 + 官方 MCP/A2A 互操作）/ `P20-RESULTS.md`（bench-host 全量复核）/ `P21-RESULTS.md`（真实 Istio 联调）/ `P22-RESULTS.md`（性能残留 + 主题 16/17/18 残余）；下一阶段方向 `ROADMAP-NEXT.md`。

---

## 一句话结论

**Dubbo 的臃肿不是功能太多，而是「治理在 SDK、配置在 URL 字符串、契约在 Java 接口、兼容所有历史版本、调用方是人」这组 2011 年默认值在十年尺度上的复利。Dubbox 不改功能清单，改默认值：契约在 schema，机制在内核，策略在控制面，调用信封同时服务人与 Agent。**

## 七条判断

| # | 判断 | 关键证据 |
|---|---|---|
| 1 | 复杂度已越过单团队可完整建模的阈值 | 主代码 331,080 行 / 2,580 文件；121 个 POM；102 个 SPI；根 POM 直挂 59 模块；`dubbo-all` 聚合 73 个 artifact |
| 2 | 最重的债务在 `dubbo-common`：一门字符串配置语言 | `dubbo-common` 主代码 75,088 行（占 23%）；`URL` 1,877 行；`ExtensionLoader` 1,522 行；100 issue 中约 35 个根因在此及序列化模块，典型症状是静默错误 |
| 3 | 治理写在 SDK 里已从资产变成负债 | cluster / registry / metadata / metrics / xds 合计约 8 万行；SDK 内治理与 xDS / Ambient / eBPF 重复 |
| 4 | 兼容性已上升为架构约束 | Java 8 目标、Spring 5.3、javax、Netty 3.2.10、fastjson 1.2.83、`com.alibaba` 兼容层、3 代协议、2 代发现、3.2/3.3 双线 |
| 5 | 质量瓶颈是「表面积 × 隐式契约」 | 100 issue：58 open / 42 closed，关闭中位 4.1 天；29 个 open 超 60 天；23 个零评论；28 个仍 need-triage；序列化/安全 15 个中 13 个 open |
| 6 | 市场已给出四条收敛的答案 | Connect/Buf（契约严格 + 传输宽容）、xDS/Ambient/eBPF（治理外置）、MCP/A2A（Agent 调用方）、Temporal/Restate（重试与状态机上移） |
| 7 | 未来十年只有三个确定性 | 传输收敛到 HTTP 语义；治理收敛到控制面；调用方扩展到 Agent（身份、预算、意图、审计） |

## Dubbox 是什么

> 一个 ≤ 20,000 行内核、≤ 12 个扩展点、0 运行时传递依赖的 HTTP 语义 RPC 框架：契约由 Protobuf schema 单一描述，传输走 HTTP/2 与 HTTP/3，治理由控制面通过 xDS 下发，每次调用携带可验证的调用信封（deadline、幂等键、重试预算、身份、花费/深度预算、schema 哈希），同时服务人写客户端、浏览器、API 网关与 AI Agent。

**五条公理**：Wire = HTTP 语义 · Contract = Schema · Policy = Out-of-process · Minimal mechanism, explicit assembly · Every call is accountable。

**明确不做**：注册中心、配置中心、控制台、API 网关、工作流引擎、自研传输/序列化、Java 8/Spring 5/javax/Netty 3/fastjson 1、泛化调用与动态脚本、`dubbo://` 与 hessian2 兼容（交给独立 bridge）、多协议并存。

**核心设计决定**

- 一种 wire、三种形态：Binary（`application/dubbox+proto`）/ gRPC 兼容（`application/grpc`）/ JSON 映射（`application/json`，可 curl、可浏览器 fetch）；同一套路径规则、错误模型、信封头、schema 哈希。
- 治理外置：内核无 Router / Directory / Cluster 链；只有 Resolver、3 个 Balancer（pick_first / round_robin / ewma_least_loaded）、retry budget（10% 窗口）、last-known-good 策略缓存。
- 扩展点 ≤ 12，显式装配：无 classpath 扫描、无 `@Adaptive` 运行时代码生成、无字符串 key 配置。
- 安全默认值：mTLS 默认开、deadline 必填、写调用无幂等键不自动重试、principal 只由传输层注入、反序列化只认 schema 声明类型。
- Agent 原生：从 schema 生成 MCP tools 与 A2A Agent Card；信封原生携带 budget / intent / delegation / schema-hash；数据面执行预算与深度上限；默认无状态。

**「轻」的验收预算**

| 指标 | Dubbo 3.3 现状 | Dubbox 预算 |
|---|---|---|
| 主代码行 | 331,080 | ≤ 20,000 |
| 构建模块 | 121 个 POM | ≤ 15 |
| 扩展点 | 102 SPI | ≤ 12 |
| core 运行时传递依赖 | 数十个 | 0（仅 JDK） |
| 配置来源层数 | 6 + 动态 + 3 层 Scope | 2 + 1 |
| 冷启动到可服务 | 秒级 | ≤ 200 ms |
| 新增治理能力的内核代码 | 数百至数千行 | 0 行（在控制面） |

## 报告结构（index.html）

| 节 | 内容 |
|---|---|
| 00 | 结论先行（七条判断） |
| 01 | 调研方法与证据基础（含局限说明） |
| 02 | Dubbo 十年体检：规模画像、五层结构性负债、质量瓶颈、公平评价、九个旧默认值 |
| 03 | 市场调研：七条路线、定位图、十五体系对标矩阵、八条规律、反面模式 |
| 04 | 未来十年九个变量与硬约束（HTTP/3、控制面、WASM、Serverless、Agent、零信任、OTel、FinOps、数据主权） |
| 05 | Dubbox 定义、Non-goals、五条公理、能力归属表、「轻」的验收 |
| 06 | 架构设计：三平面图、模块 LOC 预算、Dubbox/1 协议与信封头、错误模型、schema、编程模型、治理外置、扩展模型、配置、安全、可观测、Agent 原生、多语言、与 Dubbo 迁移、十条 ADR |
| 07 | 反臃肿宪法：预算与门禁、进内核三问、删除机制、风险表、何时不该用 |
| 08 | 落地路线（不实现）：五个先行验证实验、分阶段退出条件 |
| 09 | 附录：复核命令、术语表、来源链接 |

## 先行实验结论（2026-12-22 已执行）

按可行性排序 **E1 → E5 → E2 → E4 → E3** 全部跑完，代码与原始输出在 [`experiments/`](experiments/README.md)（验证用最小程序，不是框架实现）：

| 实验 | 结论 | 关键实测 |
|---|---|---|
| E1 互通 | ✅ 通过（50/50） | gRPC / Connect / Connect+JSON / gRPC-Web 四模式；6 类非法信封按约定错误码拒绝 |
| E5 外置治理 | ✅ 通过 | delta xDS v1→v2 热生效、stale 版本 NACK；SIGKILL 控制面后 60/60 按 LKG 判定；重启从磁盘 LKG 恢复 |
| E2 性能下限 | ✅ 通过（吞吐观察项） | 首轮冷启动 48.8ms vs 5.6ms（8.65×）、8 路并发 p99 +22%；定位冷启动根因为服务端 Nagle × 延迟 ACK，修复后 3 轮中位：冷首调 **6.05–7.36ms vs grpc 5.98–6.25ms**、并发 p99 **353.6µs（+8.4%）/ 310.6µs（反超 −3%）**；并发 p50/吞吐 +39%/−17% 列为观察项——**NIO 对照实验否证了「换 I/O 模型」假设，预算决策：否决追加** |
| E4 Agent 原生 | ✅ 通过 | 0 手写描述生成 3 个 MCP tool + A2A Agent Card；bench-host Qwen4-35B-A3B 真实工具调用；预算超限被模型正确理解 |
| E3 迁移 | ✅ 有条件 | Dubbo 3.3.8 Triple 4/4 断言；暴露 ImplBase 映射歧义、错误体无 `ErrorInfo`；63 jar / 30 MB / 240 MB RSS |

**对设计的修正**：P0 延迟退出条件按实测写精确为「单路稳态与 8 路并发 p99 均 ≤ grpc-java +10%（同轮对照）」，实测均已达标；冷启动 40ms 根因（Java Socket 默认 Nagle × Linux 延迟 ACK）修复，`TCP_NODELAY=true` 进入内核默认值；**Java 17 确定为最低基线、Java 21 为推荐运行时（虚拟线程，并发 p50 −19%、吞吐 +16%）**；并发 p50/吞吐与 grpc 的差距保留观察项，NIO 对照实验否证了「阻塞 I/O 结构性」假设（+165 有效行无收益、p99 恶化 36%），**否决 NIO 事件循环追加预算**，差距归入 P0 内核优化项（内存池化、HPACK、写路径合并）。预算超限消息必须带 `scope/limit/retry_after_ms/fix_hint` 并纳入 conformance。

## 下一步（若进入实现）

先做第 08 节的五个不写框架代码的实验已完成（见 `experiments/`），结论为 4 项通过 / 1 项有条件通过（E2 已完成根因修复与复测）。P-1 规范当前 **0.9**（见 `spec/`：`dubbox-1.md` + 信封/错误体 JSON Schema + conformance 夹具 **28 用例**全过 + 符合性矩阵 **61/61 covered**；0.6 关闭 A 组设计决策、0.7 收口 B 类工程残余、0.8 增 §5.1/§5.2 控制面签发与密钥轮换、0.9 增资料性附录 B（WASM 宿主 ABI）；隔离代理洁净室 Node 标准库 server 在 0.5 时点 22/22 通过，见 `p12-results/P12-RESULTS.md`）。**P2 生态已交付七批（2026-12-23）**：三语言 SDK + conformance 全绿（TypeScript `sdks/typescript/` 零依赖 `node:http2`；Go `sdks/go/` 零第三方依赖、仅标准库 HTTP/2；两 SDK 读同一 `spec/conformance/cases.json` 夹具 17 用例全部执行（另加 `unknown_method` 附加用例，各 19 个测试、0 N/A）；跨主机模式 `DUBBOX_CONFORMANCE_TARGET` 实测 Mac 客户端 → bench-host 服务端全绿）。新增可选模块 **`dubbox-agent`**（2,142 行，预算 2,500：从 descriptor 生成 MCP tools / A2A Agent Card，描述 100% 来自 proto 注释、缺注释 lint 阻断；MCP stdio 适配器把 tool 调用桥成 Dubbox/1 信封调用，写方法幂等键宿主生成；后续批次的 Streamable HTTP 与 A2A 任务协议也在此模块，共 37 个测试）；第三批 **schema registry 与 CI 门禁**（可选模块 `dubbox-schema-registry`：descriptor → `schema-hash` 注册/校验 + breaking / 注释 lint 门禁，`spec/registry.json`，8 个测试；`scripts/ci.sh` 一条命令跑 spec 夹具 → Java 全量测试 → registry 门禁 → Go/TS conformance；registry 8 个测试）；第四批 **MCP Streamable HTTP + A2A 任务协议**（`McpHttpServer`：POST JSON/SSE、`Mcp-Session-Id` 会话、通知 202、GET 405、批量 400、DELETE 终止，7 测试；`A2aServer`：Agent Card、`message/send`/`message/stream`（SSE）、`tasks/get`/`tasks/cancel`、Task 状态机，8 测试；全 reactor 当时 120、最终 139）；第五批 **Go/TS SDK 流式 + 迁移桥端点 + 预算重复语义**（内核 `StreamHandler`/`StreamSink` + H2Server `registerStream`/`registerBridge`（HEADERS → 多帧 DATA → trailers）、Go `Client.Stream` 与 TS `stream()`、ConformanceServer `StreamN`/`Chat`/`BudgetCalls` 与独立 bridge 端口、4 个原 N/A 用例全部转绿：Go 19/19、TS 19/19，Java 124/124）；第六批 **Dubbo 迁移桥**（可选模块 `dubbox-bridge-dubbo`：JSON 请求 → Dubbo 2.7 泛化调用 `GenericService.$invoke`，后端异常补全为结构化错误体（timeout/transport → `DUBBOX_UNAVAILABLE` 14/503 retryable，biz → `DUBBOX_INTERNAL` 13/500），新增 `DUBBOX_BRIDGE_BAD_REQUEST`（3/400）入 spec schema 与 validate.py，8 个测试含真实 Dubbo 2.7.18 provider 直连；全 reactor **132** 个测试）；第七批 **WASM 拦截器原型**（可选模块 `dubbox-wasm-interceptor`：手写 WASM 解析 + 栈式解释器（i32 子集、if/else、call），`WasmInterceptor` 经 `Interceptor#onRequest` 按 `on_call(method_hash, principal_hash, body_len)` 决策放行 / `DUBBOX_POLICY_DENIED`，7 个测试；全 reactor **139** 个测试）。产物见 `p2-results/`（`P2-RESULTS.md`、`p2.3-agent.txt`、`p2.4-schema-registry.txt`、`p2.5-mcp-http.txt`、`p2.6-a2a.txt`、`p2.7-ts-conformance.txt`、`p2.7-go-conformance-147.txt`、`p2.10-bench-147.txt`）。P2.10 性能复测（bench-host，8 轮）：sequential p99 中位 **140.3 µs**、concurrent8 p99 中位 **265.45 µs**，对比 P2.2（140.5 / 290.6）为 −0.1% / −8.6%，无回归。P2.11 与 Dubbo 3.3 branch（本地 3.3 HEAD `4a3c652f29`，3.3.8-SNAPSHOT，Triple 明文）同机同轮对照：sequential mean 45.6 vs 83.7 µs / p99 137.9 vs 317.1 µs、concurrent8 mean 112.8 vs 158.1 µs / p99 269.7 vs 403.3 µs（Dubbox 含 mTLS，仍低 29%–57%），启动 2–4 ms vs ~450 ms；实验见 `experiments/e6-dubbo-perf/`。E6 v2 刷新（2026-12-24）：Dubbo 3.3 快进到 `origin/3.3` `0d6665ec23`（+52 提交），新增 4 KiB / 32 KiB / 256 KiB payload 对照——≤32 KiB Dubbox 领先，256 KiB sequential mean/p50 Dubbo 反超（487.2 vs 417.3 µs / 462.9 vs 371.0 µs），concurrent8 p99 仍 Dubbox 优（2783.6 vs 3990.2 µs）；扩展大包时修复 H2Server unary 响应 >16 KiB 未分帧缺陷（`Writer.response` 按 16384 B 分片，新增回归测试，全 reactor **140** 个测试），并修复 `XdsEndpointClientTest` 两条 ACK/NACK 记录竞态断言。**P0 内核 Alpha 已完成并全部达标**（`dubbox-core` / `dubbox-codec-proto` / `dubbox-transport-http`：1,644 行、32 个测试在 Java 17 与 21 双运行时全过、启动 2–3 ms；单路 p99 141.2 µs vs grpc-java 192.8 µs（−27%）；8 路并发 p99 282.1 µs vs 293.6 µs（−4%，默认按线程绑定 4 条 HTTP/2 连接）；详见 `P0-RESULTS.md` 与 `p0-results/p0.2-bench-bench-host.txt`）。P0.2 顺带修掉连接状态跨连接共享、请求体流表不清理等 4 个 bug，并把并发尾延迟根因定位到 JDK HttpClient 单连接多路复用上限（服务端 `handleRequest` 实测 0.46 µs，不是瓶颈）。**P1 生产就绪已交付两批（2026-12-22 / 12-23）**：第一批内核治理执行点（Resolver + pick_first/round_robin/ewma_least_loaded、PolicyCache LKG 原子落盘、RetryBudget 10×1s 滑动窗口、mTLS SPIFFE principal 注入、Call Ledger 双端 JSONL、OTel 语义指标接口）+ 可选 `dubbox-resolver-xds`（delta ADS `DubboxPolicy` 客户端），xDS 演练完成 v1→v2 热更新、stale NACK、LKG 重启恢复与 `kill -9` 控制面 fail-static；第二批（P1.3）xDS EDS 端点解析（`XdsEndpointClient`：ClusterLoadAssignment → EndpointSet，zone/权重/健康映射、stale NACK、removed 清空端点）与 spec 0.3 策略限额执行（`DUBBOX_MESSAGE_TOO_LARGE` 8/413、`DUBBOX_RATE_LIMITED` 8/429；`max_message_bytes` 客户端预检 + 服务端执行、`max_qps_per_principal` 方法×principal 令牌桶）；P1.4 可选 `dubbox-telemetry-otel`（OTLP/HTTP JSON 指标导出，仅 JDK HttpClient）；P1.5 可选 `dubbox-telemetry-otel-grpc`（OTLP/gRPC `:4317` gauge + `CallRecord` → Span/Log 桥接，traceId/spanId 确定性派生），并在 bench-host 上对真实 `otel/opentelemetry-collector-contrib:0.116.1` 端到端联调通过（20 指标点 / 4 spans / 4 logs、0 失败导出，`p1-results/otlp-grpc-drill/`）。离线影子演练 `experiments/shadow-drill/`（15 s × 100 QPS、1,501 请求、0 不一致，详见 `P1.3-RESULTS.md`）。全量 **80 个测试**（全 reactor 140）Java 17/21 双运行时全过（详见 `P1-RESULTS.md` 与 `p1-results/`）。仍待：与真实 Envoy/Istio 控制面联调、3 个内部服务真实影子流量 2 周（离线等效演练已完成）；若规范期内否证任何假设则回到对应 ADR 重评。**P3 已交付 ROADMAP 前三个 P0 主题（2026-12-24，详见 `p3-results/P3-RESULTS.md`）**：主题 1 大包路径（服务端 >16 KiB 分片直写、客户端按 `content-length` 精确分配、`BodyAcc` 预分配；256 KiB seq mean 487.2 → 451.7 µs，Dubbo 同轮 418.1，**mean ≤417 µs 未达成**，JFR 归因客户端 JDK TLS 解密占 ~33%、Dubbo 侧明文；p99 −15.4%、concurrent8 p99 −39.4%，64 B 热路径无回归）；主题 2 发送流控（连接级+流级窗口、`SETTINGS_INITIAL_WINDOW_SIZE`/`WINDOW_UPDATE`、`OutStream` 轮转调度、gRPC 兼容 `content-type: application/grpc` 形态；gRPC-Java 1.66.0 与 gRPC-Go 1.66.0 对 256 KiB/1 MiB/4 MiB × unary/client-stream/server-stream/full-duplex + deadline 全 PASS；`FlowControlTest` 4 用例）；主题 3 全双工流式（`DuplexStreamHandler` 生命周期、`RST_STREAM(CANCEL)`、`grpc-timeout` 与 `dubbox-deadline` 统一、`DEADLINE_EXCEEDED` trailers；Go/TS `ClientStream`；conformance `cases.json` 21 用例；Java 全仓库 **160/160**、Go **23/23**、TS **28/28**；流式吞吐 4 KiB 93.8% / 64 KiB 92.0% / 1 MiB 102.8% grpc-java，取消释放 1.9–3 ms）。

## P4 / P5 / P9 补充实测（2026-12-25）

- **P4 跨机 RTT 与 TLS 公平基准**（`p4-results/P4-RESULTS.md`）：bench-host 上 `tc netem` 注入额外 RTT 0.1 / 1 / 10 ms，统一 CA mTLS 证书，3 payload（64 / 4096 / 262144 B）× 2 场景 × 3 轮。**同 TLS 下 Dubbox 全面优于 Dubbo 3.3 Triple**：0.1 ms 256 KiB seq mean 594.4 vs Dubbo mTLS 871.2（−31.8%）、64 B seq 208.2 vs 418.1（−50.2%）；1 ms 256 KiB seq 1609.5 vs 1970.8（−18.3%）；10 ms seq 三者收敛至 ~10.7–11.5 ms。观察项：10 ms `netem` concurrent8 Dubbox p99 67–134 ms 尖刺（与 payload 无关，指向排队/调度，需真实跨机复核）。P3 主题 1「Dubbo 明文 vs Dubbox mTLS 不可比」已闭环。
- **P9 三语言差分 fuzz**（`p9-results/P9-RESULTS.md` + `p5-results/P5-RESULTS.md` §1–§7）：两套互补 1000 例差分 fuzz 均 0 差异——① 信封 fuzz（`ok=645, error=355, diffs=0`）发现并修复 HTTP/2 头值 CR/LF/NUL/非 ASCII 三语言口径分叉（RFC 9113 §8.2.1 严格 ASCII），固化 `cases.json` 第 22 用例 `wire_ctrl_char_rejected`；② wire fuzz 修复 6 类容错缺陷并新增规范 §4.4.1。`scripts/ci.sh` fuzz 双门禁（原步骤 6/7，现 7/8）。合并后全量：Java 190/190、Go 28 PASS + 1 SKIP、TS 33 pass + 1 skipped、spec 22 用例 + 2 黄金帧 ALL PASS、CI 当时 7/7 PASS（现 8/8）。
- **P7 主题 7 Dubbo 3.3 Triple 直连桥**（`p7-results/P7-RESULTS.md`）：新可选模块 `dubbox-bridge-dubbo-triple`（schema 驱动 JSON↔protobuf `DynamicMessage` + 16 条结构化错误矩阵 + `TripleBridgeServer`；**不依赖 Dubbo 客户端/Netty**，仅 `protobuf-java`）+ 内核新增 `dev.dubbox.transport.GrpcH2Client`（h2c 轻量 unary gRPC 兼容客户端，复用 Hpack）。**真实 Dubbo 3.3.8 Triple provider 直连通过**（echo / 业务异常 grpc 2 UNKNOWN → `DUBBOX_INTERNAL` / 未知方法 12 → `DUBBOX_UNKNOWN_METHOD` / mTLS 桥端点），新增 14 测试。基准（本机 M4/JDK 25，同机同轮 vs Dubbo 2.7.18 泛化桥）：handler 级 16 KiB **p50 −32.3%（复测 −31.2%）、mean −24.2%（复测 −26.1%）**，4 KiB −20.9%，64 B 持平 → **≥30% 验收部分达成**；bench-host 复核 pending。
- **P8 主题 8 WASM 策略沙箱生产化**（`p8-results/P8-RESULTS.md`）：`WasmModule` 262 → 1240 行（零第三方依赖）补齐 block/loop/br/br_if/br_table、线性内存（data/load/store/grow）、i64、global、select、符号扩展、导入函数 + 宿主只读 ABI（`dubbox.*` 按字节读 method/principal/header，不拷贝进 guest 内存）、每 invoke 燃料预算（默认 100k 步，死循环 → `FuelExhaustedException` → `DUBBOX_INTERNAL` 失败关闭）、调用深度 64、SHA-256 解析缓存；**真实 Rust `wasm32-unknown-unknown` 策略模块** 2 个（`experiments/wasm-policy/`）互操作通过（allow/deny + 宿主 ABI）；单次判定 75.8 ns（合成）/ 93.2 ns（Rust）/ 211.3 ns（宿主 ABI）→ **<1 µs 达标**；新增 14 测试（模块 21 全绿）。
- **P10 主题 10 冷启动/体积/内存与 native-image**（`p10-results/P10-RESULTS.md`）：五形态矩阵（`experiments/e7-coldstart/run.sh`，M4/Zulu 25/GraalVM 25）：JVM G1/ZGC/Serial ready wall 142/170/155 ms、RSS 149/270/126 MB；jlink 32 MB 运行时 186 ms/153 MB（延迟持平）；**native-image 30.9 MB**（构建 43.6 s）ready wall 47.8 ms（进程内 30 ms）、RSS 99 MB、64 B p99 164 vs 346 µs（−53%），但 **256 KiB p99 7872 vs 1756 µs（+330%）**（对照 JVM `-XX:-UseAES` 256 KiB mean 735 → 3010 µs，指向 native 无 AES-GCM 硬件加速）→ **mTLS + 大包场景不建议 native-image**；bench-host Linux/x86 复核 pending。合并后本机全量回归：Java **218/218**（190 + P7 14 + P8 14；后续 P11/P12 后当前 **230/230**），`mvn -B test` 11 个模块 BUILD SUCCESS。
- **P5 治理热路径**（`p5-results/P5-RESULTS.md`）：8 档开关 × 2 payload × 2 场景 × 3 轮逐项成本表；同步 ledger/telemetry 是 p99 主因（sequential +11~25%），经异步批量账本、采样遥测、惰性 SHA-256、ThreadLocal Builder、无锁 `RetryBudget` 优化后 **`all-async` 全开 sequential p99 增量 −3.3%（64 B）/ −1.6%（4096 B）**，达成 ≤5% 验收；`PolicyEngine` 提供 Local YAML / OPA / Cedar 三种评估点（默认 fail-closed）。

## P11 / P12 / P13 补充实测（2026-12-25 / 12-26）

- **P11 主题 11 HTTP/2 抗 DoS**（`p11-results/P11-RESULTS.md`）：8 类攻击 before/after 实测（before 全部无拦截，after 全部 GOAWAY/RST 合规拒绝，正常探针 60/60）；修复项包括 SETTINGS 宣告并强制 `MAX_CONCURRENT_STREAMS=100` / `MAX_HEADER_LIST_SIZE=16384`、`CONTINUATION` 头块重组（头数量 128 / 头块 16 KiB）、`RST_STREAM`/PING 每秒 100 帧限流、默认 4 MiB 单消息上限不依赖 `PolicySource`、连接级未完成请求体 8 MiB、全双工入站队列 256 条；新增 `H2HardeningTest` 11 用例，规范 0.4；bench-host 复核 pending。
- **P13 主题 13 规范↔实现符合性矩阵**（`p11-results/P11-RESULTS.md` §3）：`spec/compliance.json` 36 条，覆盖规范全部 33 行 MUST/MUST NOT；`spec/conformance/compliance_check.py` + `scripts/ci.sh` 步骤 2 门禁；P11 阶段 34 covered / 1 partial / 1 gap，P12 后 **36/36 covered**。
- **P12 主题 12 规范洁净室复现**（`p12-results/P12-RESULTS.md`）：隔离 AI 代理仅读 `spec/`，用 Node 标准库实现 `experiments/p12-cleanroom/server.mjs`，中立 `spec/conformance/runner.py` 22/22 PASS（Java 参考实现同 runner 亦 22/22）；产出 `SPEC-GAPS.md` 25 条（16 已修 / 4 文档待修 / 5 需设计决策），回写 **spec 0.5**（schema-hash 固定为整份 FileDescriptorSet 字节 SHA-256、Echo `echo.proto`/`echo.pb`、错误 trailer 与流式口径），并修复 runner 的 5 字节 SETTINGS 帧缺陷（GA-06）。**诚实边界**：洁净室实现者是隔离代理而非真人，P-1 退出条件中「真实未参与设计的工程师 1 天内复现」仍待真人复验（GA-24）。
- **B 类 8 项 + C 类 2 项收口（2026-12-26 夜，`BC-RESULTS.md`）**：spec **0.7**（HPACK 动态表随 `SETTINGS_HEADER_TABLE_SIZE` 协商、RFC 9113 §8.2 头合法性、入站队列 256 条 + 8 MiB 双上限、拒绝流不补窗、进程级限额；符合性矩阵 **52/52 covered**）；新增 Java 公开 streaming API（`ClientStream`/`StreamClient`/`H2ClientStream`）、独立 artifact `dubbox-transport-h3`（附录 A 契约，不含 QUIC/QPACK）、反向桥 `TripleInboundBridge`（Dubbo 3.3 Triple/gRPC 消费端 → Dubbox）、`PrometheusTelemetrySink`（0.0.4 文本 + `/metrics`）、`KernelSoak` 30 s 长稳（**1,826,637 调用 0 错误**，稳态 p50 116 µs / p99 198–210 µs，无流/连接泄漏）；C 类交付 `shadow/` 可执行脚手架与 `scripts/nightly.sh`（3 PASS + 1 SKIP），**真实 3 服务 × 14 天影子流量仍待业务侧接入，未伪造数据**。
- **主题 16 控制面预算令牌签发与密钥轮换（2026-12-26，`P16-RESULTS.md`）**：spec **0.8** 新增 §5.1 签发端点契约（请求/响应/授权 fail-closed/审计不落令牌原文与密钥/管理令牌鉴权）与 §5.2 密钥轮换（多 `kid` 并存、≥24h 重叠窗口、吊销后 `cause=unknown_kid`、`/v1/keys` 不返回密钥材料）；`Budget.canonical/sign` 成为控制面与数据面共用口径；新增模块 `dubbox-controlplane`（932 行 / 6 文件，16 测试：`BudgetIssuer`/`IssuePolicy`/`KeyRing`/`ControlPlaneServer`/`ControlPlaneMain`）；端到端演练（真实 `H2Server` + mTLS）验证签发→通过→轮换→旧 `kid` 可验→吊销→旧令牌 `unknown_kid`、新令牌通过、过期 `cause=expired`；符合性矩阵 **61/61 covered**（52 行 MUST 全覆盖）。
- **Rust SDK 与四语差分（2026-12-26，主题 19 生态扩展）**：新增 `sdks/rust`（第 4 种语言实现，`h2 0.4` + `tokio` + `rustls 0.23`）：`unary` / `stream` / `new_stream`（全双工、半关闭、取消）/ `call`、两层错误归一化（spec §4.4 容错读取）、预算令牌验签 `budget::parse`（与 `golden/budget-vectors.json` 逐字节一致）；**26 个测试全绿**（`tests/conformance_test.rs` 18 对 28 用例 + `tests/sdk_test.rs` 8 单元）；两个 fuzz 执行器 `dubbox-wire-diff` / `dubbox-fuzz-runner` 已接入 `wire_fuzz.py`（默认 `--langs java,go,ts,rust`）与 `scripts/fuzz.sh`，**wire 60 例四语 oracle 偏差 0 / 跨语言差异 0**、**信封 200 例四语净化 diffs=0**；CI 扩为 **9 步**（新增 Rust SDK 步骤）；完整说明见 [`sdks/rust/README.md`](sdks/rust/README.md)。
- **主题 14–19 与 bench-host 复核收尾（2026-12-26）**：主题 14 `H2TlsClient`（64 B mean −61%、256 KiB mean −26.4%，bench-host 修连接池缺陷）；主题 15 每线程 64 条批量入队（85–99 ns/rec、零丢弃；seq p99 +3.0% 达标、conc8 +9.8% 残留）；主题 16 控制面签发/轮换（spec 0.8）；主题 17 WASM 9 处失败关闭 + fuzz 20k（spec 0.9 附录 B）；主题 18 真实 Dubbo 3.3 consumer 反向互操作 7 用例；主题 19 官方 MCP TS SDK / A2A JS SDK 各 7/7（修 Agent Card `preferredTransport` 缺陷）。bench-host 恢复后完成 P3/P6/P7/P11/P12/P13 全部复核（`P20-RESULTS.md`）与真实 Istio 1.24.2 联调（`P21-RESULTS.md`：istiod delta ADS/EDS 通，Istio 不下发自定义 `DubboxPolicy`）。
- **当前全量与规模（2026-12-26，spec 0.9）**：Java **364/364**（14 个 Maven 子模块 + 根 POM；主代码 **18,953** 行 / 119 文件，测试 11,205 行 / 73 文件；内核三模块 8,913 行 ≤ 20,000）、Go **34 PASS + 1 SKIP**、TS **40 pass + 1 skipped**、**Rust 26 pass**、spec 0.9 **28 用例 + 2 黄金帧 + 4 预算令牌向量 + 控制面 API schema 自检** ALL PASS（`runner.py` 对 Java 参考实现 28/28）、符合性矩阵 **61/61 covered**、CI **11/11 PASS**；Rust 服务端 `dubbox-server` 对 `runner.py` **28/28 PASS**、Rust 客户端对其 mTLS **18/18**（`RUST-SERVER-RESULTS.md`）；完整模块与代码量统计见 [`docs/03-features-and-implementation.md`](docs/03-features-and-implementation.md) §3.12。

## 说明

- 本文档最初为调研与设计（白皮书）；后续阶段已按路线落地 RPC 框架实现代码与实验（模块、文档与代码量见 [`docs/README.md`](docs/README.md) 与各模块），仍**不修改 `apache/dubbo` 或 `apache/dubbo-docs`**。
- 数字口径：Dubbo 规模数据为本地 3.3 快照实测；issue 统计为 2026-05-14 ~ 12-05 的 100 条样本；市场信息来自公开文档与报道，未在本机复现压测。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 741809d9-b0da-4747-9907-f3fd0203e4e7:37d658cd-5e09-4c96-9288-8da25c76b48f
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 741809d9-b0da-4747-9907-f3fd0203e4e7:37d658cd-5e09-4c96-9288-8da25c76b48f
  ReservedCode2: ""
---
