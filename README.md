# Dubbox 设计白皮书（调研与设计 · 未实现）

> 基于 `apache/dubbo` 3.3 分支（commit `4a3c652f29`，2026-12-04 快照）、`dubbo-docs` 12 篇架构笔记与 2026 年 RPC 市场调研。
> 完整图文报告：打开同目录 [`index.html`](index.html)（独立文件、无外部依赖、可直接用浏览器打开）。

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

## 下一步（若进入实现）

先做第 08 节的五个不写框架代码的实验：E1 gRPC 互通、E2 JDK HttpClient 性能下限、E3 Dubbo 3.3 Triple 迁移、E4 proto→MCP/A2A 生成、E5 xDS 治理外置 + 断连 fail-static。任一被否证，回到对应 ADR 重评，再决定是否动工。

## 说明

- 本文为调研与设计（白皮书），**不包含 RPC 框架实现代码**，未修改 `apache/dubbo` 或 `apache/dubbo-docs`。
- 数字口径：Dubbo 规模数据为本地 3.3 快照实测；issue 统计为 2026-05-14 ~ 12-05 的 100 条样本；市场信息来自公开文档与报道，未在本机复现压测。
