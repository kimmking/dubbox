# 01 · 背景与出发点：为什么要做 Dubbox

> 本篇回答"为什么"。它不描述实现细节，而是给出问题的证据、推导链和边界条件：**Dubbox 的每一条设计都不是风格偏好，而是从 Dubbo 的体检数据和 2026 年的技术与市场约束里推出来的。**

## 1.1 起点：一个基于事实的疑问

2026 年 12 月，我们对 `apache/dubbo` 3.3 分支（commit `4a3c652f29` 快照）做了一次体检，同时读了 12 篇 `dubbo-docs` 架构笔记，并对比了 15 个活跃的 RPC / 服务通信体系。问题只有一个：

> **如果今天从零设计一个服务调用框架，还需要把 Dubbo 的这些默认值再选一遍吗？**

体检给出的答案很清楚：**Dubbo 的很多默认值是 2011 年的最优解，到了 2026 年已经变成复利债务；而 Dubbo 3.3 本身的方向（Triple、xDS、HTTP 语义）是正确的——问题不在方向，在载体。**

于是出发点被定义为：

> **不改功能清单，改默认值：契约在 schema，机制在内核，策略在控制面，调用信封同时服务人与 Agent。**

这也是为什么项目不是"Dubbo 裁剪版"，而是一个新的研究型设计项目：我们产出 **设计白皮书 + 先行验证实验 + 可运行的参考实现**。

## 1.2 Dubbo 十年体检：数字与结构性负债

### 1.2.1 规模画像（本地 3.3 快照实测）

| 指标 | 实测值 | 含义 |
|---|---|---|
| 主代码行 / 文件 | 331,080 行 / 2,580 文件 | 已经超过单个团队可完整建模的阈值 |
| 构建模块 | 121 个 POM，根 POM 直挂 59 个模块，`dubbo-all` 聚合 73 个 artifact | 模块边界本身成为理解与变更成本 |
| 扩展点 | 102 个 SPI / 285 个 descriptor | 几乎每条行为路径都可在进程内被替换，组合爆炸 |
| 最大单体 | `dubbo-common` 主代码 75,088 行（占 23%）：`URL` 1,877 行、`ExtensionLoader` 1,522 行 | 一门自制的"字符串配置语言"成了事实上的核心 API |
| 质量样本 | 100 条 issue：58 open / 42 closed；关闭中位 4.1 天；29 个 open 超 60 天；23 个零评论；28 个仍 need-triage；序列化/安全 15 个中 13 个 open | 瓶颈不是"没人修"，而是**表面积 × 隐式契约**导致定位与回归成本过高 |

### 1.2.2 五层结构性负债

1. **L1 协议层**：三代协议（dubbo2 / tri / rest）+ 两代发现（接口级 / 应用级）并存，兼容路径留在核心里。
2. **L2 配置层**：6 层配置来源 + 动态配置 + 3 层 Scope，最终合并成字符串 URL；"生效值是什么、来自哪层"只能靠运行时打印。
3. **L3 治理层**：`cluster / registry / metadata / metrics / xds` 合计约 8 万行，SDK 内已有 `Cluster → Directory → RouterChain → LoadBalance → Filter` 治理链，与 xDS / Ambient / eBPF 的"治理外置"方向重复。
4. **L4 兼容层**：Java 8 目标、Spring 5.3、javax、Netty 3.2.10、fastjson 1.2.83、`com.alibaba` 兼容层，以及 3.2 / 3.3 双线维护。
5. **L5 序列化与安全层**：hessian2 / fastjson2 等多套动态类型序列化 + allowlist 匹配引擎；动态类实例化天然带来 allowlist 漏洞面（4 个同族缺口是症状，不是根因）。

### 1.2.3 公平的评价

Dubbo 3.3 的方向是对的：

- **Triple** 把默认 wire 迁到 HTTP/2 + protobuf（gRPC 兼容）；
- **xDS** 承认治理应该外置；
- **MCP 集成**（3.3.7 起 `@McpTool`）承认 Agent 是新的调用方。

但方向正确 ≠ 载体正确：**在 121 个 POM 的骨架上，每加一个方向都意味着新增模块、新增 SPI、新增配置开关、新增兼容分支。方向越多，骨架越重；骨架越重，越难转向。** 而且 Triple 路径上仍有两套并存（SDK 内治理链没有删），Agent 语义（预算、意图、委派、审计）仍缺失。

## 1.3 问题的本质：九个旧默认值

Dubbo 的臃肿 = **九年的功能叠加 × 无限兼容窗口 × 进程内治理** 三者相乘。它不是靠"删几个模块"能治的：删掉一个 SPI，旧的兼容路径还在；删掉一个旧协议，双代发现还在。所以 Dubbox 重新定义默认值：

| 维度 | Dubbo 的默认（2011 年合理） | Dubbox 的默认（2026） |
|---|---|---|
| 部署形态 | 长驻 JVM + Spring 容器 | 容器 / Serverless / 多运行时皆可；启动 ≤ 200 ms，不依赖 Spring |
| 契约 | Java 接口 + 注解（code-first） | IDL schema（Protobuf Editions）为唯一真源，代码、文档、工具描述同源 |
| 传输 | 自研 TCP 长连接（`dubbo://`） | HTTP 语义（h2 / h3），能穿越任何代理、网关、CDN |
| 治理 | SDK 内 Cluster / Router / LoadBalance 链表 | 控制面（xDS）下发；SDK 只保留解析、3 个均衡器、重试预算 |
| 配置 | 6 层字符串 URL 合并 | 2 层类型化配置 + 控制面；生效值与来源可追溯 |
| 扩展 | 102 个 SPI、隐式激活、运行时代码生成 | ≤ 12 个显式扩展点，编译期装配，无 classpath 扫描 |
| 序列化 | hessian2 / fastjson2 多套 + allowlist 匹配 | Protobuf 单一默认（白名单由 schema 天然确定），JSON 仅作映射 |
| 调用方 | 人写的 Java / Go 客户端 | 人 + 网关 + Agent（MCP / A2A）共用同一条调用信封 |
| 兼容 | 尽可能兼容所有历史版本 | 明确窗口（wire 2 个大版本 / API 1 个大版本），其余交给独立 bridge |

这九个默认值的变化，后面每一条都能在架构里找到对应的落点（见 [02-architecture-and-design.md](02-architecture-and-design.md)）。

## 1.4 市场给出的四条收敛答案

我们把 2026 年活跃的 RPC 体系分成七条路线，按"复杂度放在哪"来比较（详见 `../index.html` 第 03 节）：

| 路线 | 代表 | 对 Dubbox 的意义 |
|---|---|---|
| ① HTTP 标准派 | gRPC、ConnectRPC（Buf）、gRPC-Web、Twirp | 继承 gRPC wire 生态，体验向 Connect 对齐（可 curl、可浏览器直连） |
| ② 自研高性能派 | Thrift、bRPC、Kitex、TARS、Finagle | 学"薄"；不学全家桶 |
| ③ 云原生控制面派 | Istio Ambient、Envoy + xDS、Linkerd、Cilium eBPF | **治理外置是第一条原则** |
| ④ 浏览器与边缘派 | Connect-Web、tRPC、GraphQL、WebTransport | 同一条 wire 同时服务浏览器（JSON / HTTP） |
| ⑤ 零拷贝与数据派 | Cap'n Proto、FlatBuffers、Arrow Flight | 不替换 Protobuf；所有调用默认走通用 RPC 通道 |
| ⑥ 事件与工作流派 | CloudEvents、NATS、Temporal、Restate | 重试状态机、补偿不进 RPC 内核 |
| ⑦ Agent 与工具派 | MCP、A2A、OpenAI tools | 调用方扩展到 Agent，带来身份、预算、意图、审计语义 |

四条收敛结论直接写入了设计：

1. **契约要严格、传输要宽容**（Connect/Buf）：`schema-hash` 在信封中强校验，但信封头是普通 HTTP 头，任何代理/网关都能透传。
2. **治理要外置**（xDS / Ambient / eBPF）：内核只有 Resolver、3 个均衡器、RetryBudget 与 LKG 缓存。
3. **Agent 是新的调用方**（MCP / A2A）：适配在边缘，语义在信封，预算在数据面执行。
4. **重试与状态机上移**（Temporal / Restate）：内核只做"一次尝试"，重试由 retry budget 约束，工作流交给工作流引擎。

## 1.5 未来十年的变量与三个确定性

九个变量（HTTP/3、控制面、WASM、Serverless、Agent、零信任、OTel、FinOps、数据主权）中，Dubbox 认为只有三个是确定的：

1. **传输收敛到 HTTP 语义**——所以不新造线协议，只定义"HTTP 上的怎么用"。
2. **治理收敛到控制面**——所以 SDK 不做治理大脑，只做执行点，且控制面失联时 fail-static。
3. **调用方扩展到 Agent**——所以每次调用必须可解释：身份、预算、意图、委派、schema 哈希进入信封，数据面执行预算与深度上限。

对不确定的变量（HTTP/3 细节、MCP/A2A 版本演进、WASM 标准），设计上选择"隔离"：HTTP/3 是可选独立 artifact，Agent 能力放在适配层，WASM 是可选模块——它们的变化不进入内核协议。

## 1.6 由此推导出五条公理

| 公理 | 内容 | 来自哪里 |
|---|---|---|
| **AXIOM 01 Wire = HTTP 语义** | 不造线协议，只定义 Content-Type、路径、头、错误体的约定；代理能做的事 Dubbox 不重复做 | 市场规律 + 未来确定性 1 |
| **AXIOM 02 Contract = Schema** | `.proto` 是唯一真源；反序列化只认 descriptor 声明类型；同一份 schema 派生 Stub、JSON 映射、MCP tools、A2A Card、审计文档 | 安全教训（动态类型的 allowlist 漏洞面）+ 工具链规律 |
| **AXIOM 03 Policy = Out-of-process** | SDK 只是执行点；路由、灰度、限流、熔断、授权、预算签发在控制面/网关；SDK 只缓存策略、执行 deadline 与 retry budget、做 3 个均衡算法 | 云原生控制面路线 + L3 债务 |
| **AXIOM 04 Minimal mechanism, explicit assembly** | ≤ 12 个扩展点、typed config、构造器显式装配；无 classpath 扫描、无 `@Adaptive` 运行时代码生成、无字符串 key | L2/L5 债务 |
| **AXIOM 05 Every call is accountable** | 每次调用有身份、截止时间、schema 哈希；写调用有幂等键；超预算/超深度直接拒绝；默认 mTLS、默认有 deadline | 零信任 + Agent 变量 |

### 明确不做（Non-goals）

这份清单与功能清单同等重要：

- 注册中心与配置中心（交给 K8s / xDS / 既有基础设施）
- 控制台 / Admin / 服务目录 UI
- API 网关与业务路由
- 工作流引擎、状态机、Saga 补偿
- 自研传输层与自研序列化格式
- Java 8 / Spring 5 / javax / Netty 3 / fastjson 1
- 泛化调用、动态脚本、服务端规则引擎
- `dubbo://` 与 hessian2 兼容（交给独立 bridge）
- 多协议并存（dubbo / rest / grpc / injvm 四套）
- 内置 metrics registry / 自建可观测后端
- 服务端 sticky session
- "尽量兼容所有历史版本"的默认政策

### 「轻」是可验收的预算，不是口号

| 指标 | Dubbo 3.3 现状 | Dubbox 预算 | 结果 |
|---|---|---|---|
| 主代码行 | 331,080 | ≤ 20,000（内核） | 当前全仓 18,953 行 Java（119 文件，含可选模块，14 模块；2026-12-26 spec 0.9） |
| 构建模块 | 121 个 POM | ≤ 15 个 | 14 个子模块 + 根 POM（15 个 POM） |
| 扩展点 | 102 个 SPI | ≤ 12 个 | 设计上限 12 |
| core 运行时传递依赖 | 数十个 | 0（仅 JDK） | 达成 |
| 配置来源层数 | 6 + 动态 + 3 层 Scope | 2 + 1 | 设计达成 |
| 冷启动到可服务 | 秒级 | ≤ 200 ms | 实测 2–3 ms（bench-host）/ 进程内 30 ms（native-image） |
| 新增治理能力的内核代码 | 数百至数千行 | 0 行（在控制面） | P1 治理全部在 core 执行点 + xDS 可选模块 |

## 1.7 方法论：先证伪，再动工

项目不是"先写框架再找场景"，而是**先做 5 个不写框架代码也能做的最小实验**（E1–E6），用真实测量校正设计，再进入实现阶段（P-1 → P0 → …）。原因很简单：白皮书里最贵的错误是"看起来合理但未经测量的架构假设"。

| 实验 | 验证的假设 | 结论 | 关键实测 |
|---|---|---|---|
| **E1 互通** | 信封头 + 路径规则可与 gRPC 生态兼容（ADR-02） | ✅ 通过 50/50 | gRPC / Connect / Connect+JSON / gRPC-Web 四种模式；6 类非法信封按约定错误码拒绝；`dubbox-*` 头对存量 gRPC 服务是普通 HTTP 头 |
| **E2 性能下限** | 零依赖 transport 不等于性能妥协（ADR-07） | ✅ 通过（保留并发吞吐观察项） | 首轮冷启动 48.8 ms vs 5.6 ms（8.65×）→ 定位为服务端 Nagle × Linux 40 ms 延迟 ACK，`TCP_NODELAY=true` 修复后 49.7 ms → 6.05–7.36 ms vs grpc 5.98–6.25 ms；8 路并发 p99 从 +22% 到 −3%（Java 21 虚拟线程）。NIO 事件循环对照实验否证"阻塞 I/O 结构性"假设，**否决追加 NIO 预算** |
| **E3 迁移** | Dubbo 3.3 Triple 可零改码被信封头调用 | ✅ 有条件通过 4/4 | connect-go 加 7 个 `dubbox-*` 头调用 Dubbo 3.3.8 Triple 返回 `hello,dubbo-3.3.8`；暴露 `ImplBase` REST 映射歧义、`await()` 阻塞、错误体无 `ErrorInfo`、JSON 状态码 500 与 gRPC 码分叉；单服务 63 jar / 30 MB / 240 MB RSS |
| **E4 Agent 原生** | schema 即 Agent 能力清单 | ✅ 通过 | 0 手写描述生成 3 个 MCP tool + A2A Card；本地 Qwen4-35B-A3B 真实完成工具调用；预算 `calls=3` 第 4 次起返回 `DUBBOX_BUDGET_EXHAUSTED`，模型正确理解并停止重试 |
| **E5 外置治理** | 治理可外置且控制面失联可 fail-static（ADR-03） | ✅ 通过 | delta xDS v1→v2 热更新；stale 版本被 NACK；`kill -9` 控制面后 60/60 判定仍按 v2（拒绝规则继续生效）；重启仅凭磁盘 LKG 恢复 |
| **E6 性能对照** | 同口径下 vs Dubbo 3.3 的真实位置 | 同机同轮对照建立 | 64 B：Dubbox（mTLS）vs Dubbo 3.3（明文）seq mean 45.6 vs 83.7 µs；启动 2–4 ms vs 441–454 ms（详见 04 文档） |

### 实验对设计的四处直接修正

1. **`TCP_NODELAY=true` 写入内核默认值表**（E2：Java Socket 默认 Nagle 开启 × Linux 延迟 ACK，会让新建连接的首调用多等 ~40 ms；grpc-netty 默认开启）。
2. **Java 基线定为两档**：Java 17 为最低编译/运行基线，Java 21 为推荐运行时（虚拟线程带来并发 p50 −19%、吞吐 +16%）。
3. **否决 NIO 事件循环追加预算**：对照版增加 165 有效行，换来 p99 恶化 36%、p50/吞吐无改善——差距根源是内存池化/HPACK/写路径实现质量。
4. **规范吸收实测结论**：预算超限错误体必须带 `scope / limit / retry_after_ms / fix_hint`（E4）；迁移桥必须补全结构化错误（E3）；P0 延迟口径改为"单路与 8 路并发 p99 均 ≤ grpc-java +10%（同轮对照）"。

## 1.8 风险与边界：什么时候不该用 Dubbox

| 风险 | 可能性/影响 | 缓解手段 |
|---|---|---|
| R1 生态冷启动 | 高 / 高 | 继承 gRPC wire（现有客户端/网关可用）；Dubbo 3.3 Triple 服务可直接被调用；体验对标 Connect；兼容 schema 工具链 |
| R2 依赖控制面 | 中 / 中 | 一行配置的静态模式（端点表 + 默认策略）；SDK 内只有只读 LKG 缓存；没有控制面也能跑，只是不能动态治理 |
| R3 多语言投入分散 | 中 / 中 | 先做 Java / Go / TS 三语言；规范 + 夹具先行；第三方扩展走 WASM 沙箱 |
| R4 Agent 标准仍在变 | 中 / 中 | Agent 只做适配层，wire 本体不依赖 MCP/A2A 具体版本；信封语义是 Dubbox 自有 |
| R5 被"兼容"拉回老路 | 高 / 高 | 兼容窗口写进宪法；bridge 独立模块、允许被废弃；"为兼容在核心里加分支"的 PR 默认拒绝 |
| R6 治理与商业化 | 中 / 中 | 中立治理 + 公开 ADR + 删除配额；商业化放在控制面与企业支持 |

**Dubbox 不适合的场景**：

1. 调用都在同一进程内——直接函数调用或共享内存库，不需要 RPC；
2. 需要强一致长事务与补偿——用工作流引擎（Temporal / Restate 等），Dubbox 只做其中一次尝试；
3. 极致 HPC、RDMA、共享内存——bRPC 类 C++ 栈或自研更合适；
4. 已经是纯 gRPC + 成熟控制面、没有 Agent 与迁移诉求——继续用 gRPC / Connect 即可。

## 1.9 从白皮书到实现：路线的由来

项目把"落地"设计成有硬门槛的阶段退出条件，不达标不晋级：

| 阶段 | 目标 | 交付物（当前状态） |
|---|---|---|
| E1–E6 先行实验 | 用最小程序证伪或校正设计假设 | ✅ 4 项通过 / E3 有条件通过 / E2 根因修复后通过（`experiments/`） |
| **P-1 规范** | 把 Dubbox/1 写到可互操作 | ✅ 0.9：`spec/dubbox-1.md` + JSON Schema + conformance 夹具（28 用例 + 2 黄金帧 + 4 预算向量，ALL PASS）+ Echo `echo.proto`/`echo.pb` + `runner.py` 中立执行器（28/28）；符合性矩阵 61/61 covered；隔离代理洁净室 Node 标准库 server 在 0.5 时点 22/22（见 `../spec/`、`../p12-results/P12-RESULTS.md`）；**真实未参与工程师复验（GA-24）仍待做** |
| **P0 内核 Alpha** | 薄内核 + 三种形态 + 静态模式 | ✅ 三模块，1,644 行起；实测 p99 优于 grpc-java（`../P0-RESULTS.md`） |
| **P1 生产就绪** | 安全、可观测、外置治理闭环 | ✅ mTLS/SPIFFE、LKG、RetryBudget、xDS 策略 + EDS、OTLP HTTP/gRPC、影子演练（`../P1-RESULTS.md`、`../P1.3-RESULTS.md`） |
| **P2 生态** | 多语言与 Agent 闭环 | ✅ TS/Go SDK、三语言 conformance、`dubbox-agent`（MCP/A2A）、schema registry、迁移桥（2.7）、WASM 原型（`../p2-results/P2-RESULTS.md`） |
| **P3 内核深水区** | 大包、流控、全双工流式、gRPC 互操作 | ✅ 交付并实测（含 256 KiB 内容未达标与后续归因，`../p3-results/`） |
| **P4–P10 后续方向** | 跨机 RTT/TLS 公平、治理热路径、WASM 生产化、三语言差分 fuzz、冷启动/native-image、Dubbo 3.3 Triple 直连桥 | 均已有结果（含 bench-host 复核）；主题 6 Envoy/Istio 也已联调（真实 istiod 1.24.2）；详见 `../ROADMAP.md`、`../P20-RESULTS.md`、`../P21-RESULTS.md` 与 04/05 文档 |
| **P11–P13 下一阶段方向** | HTTP/2 抗 DoS 加固、规范洁净室复现、规范↔实现符合性矩阵 | ✅ 主题 11/12/13 已处理（规范 0.9、矩阵 61/61 covered、隔离代理洁净室 22/22）；主题 14–19 均已推进（14/16/17 完成、15 部分、18 直连、19 大部分），见 `../ROADMAP-NEXT.md` 与 05 文档 |

> 下一步、未闭环项与 bench-host pending 的完整清单见 [05-verification-and-roadmap.md](05-verification-and-roadmap.md)。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 741809d9-b0da-4747-9907-f3fd0203e4e7:5728023a-4039-48a8-8c59-98785f28bd78
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 741809d9-b0da-4747-9907-f3fd0203e4e7:5728023a-4039-48a8-8c59-98785f28bd78
  ReservedCode2: ""
---
