# Dubbox 详细文档集

> 版本基线：`main`（2026-12-26，主题 14–19 与 bench-host 复核收尾；最近提交 `bb39794`）。
> 适用读者：第一次接触 Dubbox 的工程师、参与设计评审的人、需要核对性能数字与复现实验的人。
> **HTML 版**：同目录 [`index.html`](index.html)（单文件、无外部依赖、可直接用浏览器打开，带侧边目录与章节筛选）。

这套文档回答三个问题：

1. **为什么要有 Dubbox**——Dubbo 3.3 的结构性负担从哪里来、市场与未来十年给了哪些约束、我们为什么选择"改默认值"而不是"删功能"。
2. **Dubbox 设计成了什么样**——协议、 invocation envelope（调用信封）、错误模型、治理外置、Agent 原生、扩展模型与安全默认值，以及每个关键决定背后的取舍、代价与撤回条件。
3. **已经做到什么、性能到底如何**——P-1 规范、P0–P21 各阶段的功能与验证结果；以及和 **Dubbo 3.3.8** 的同机同轮对照结论、归因、未达标项与待复核项。

## 文档地图

| 文档 | 内容 | 适合什么时候读 |
|---|---|---|
| [01-background-and-motivation.md](01-background-and-motivation.md) | 背景与出发点：Dubbo 十年体检、九个旧默认值、市场七条路线、未来十年变量、五条公理、Non-goals、先行验证实验 E1–E6 | 想知道"为什么要做 Dubbox"、"为什么不是给 Dubbo 打补丁" |
| [02-architecture-and-design.md](02-architecture-and-design.md) | 总体设计与关键决定：三平面架构、模块与预算、Dubbox/1 协议、信封与错误模型、治理外置、扩展模型、安全默认、可观测、Agent 原生、迁移路径、十条 ADR、反臃肿宪法 | 要评审设计、理解某个机制为何这么定、准备二次开发 |
| [03-features-and-implementation.md](03-features-and-implementation.md) | 功能清单与实现地图：每个能力落在哪个模块、行为契约是什么、如何验证、边界在哪；P-1 到 P13 的交付物、测试矩阵与模块/代码量统计 | 想了解"现在有哪些能力"、"某个功能在哪个包里"、"代码量是多少"、"哪些还没做" |
| [04-performance-results.md](04-performance-results.md) | 性能测试方法与全部结果：E2 冷启动与 NIO 对照、P0–P3 内核演进、**与 Dubbo 3.3.8 的同机同轮对比（64 B–256 KiB、同 TLS/RTT 公平基准、桥接、启动/依赖体量）**、治理热路径、WASM、native-image、归因与观察项 | 关心性能数字、需要对外引用对比数据、准备复跑基准 |
| [05-verification-and-roadmap.md](05-verification-and-roadmap.md) | 验证体系与路线：规范一致性夹具、多语言差分 fuzz、CI 门禁、阶段退出条件对照、真实外围联调、残留清单、ROADMAP 10 个主题与 ROADMAP-NEXT 11–19 状态与下一步 | 想知道"结论有多可信"、"还差什么才能闭环"、"下一步做什么" |

## 一句话结论

> **Dubbo 的臃肿不是功能太多，而是「治理在 SDK、配置在 URL 字符串、契约在 Java 接口、兼容所有历史版本、调用方是人」这组 2011 年默认值在十年尺度上的复利。Dubbox 不改功能清单，改默认值：契约在 schema，机制在内核，策略在控制面，调用信封同时服务人与 Agent。**

## 核心事实速览

| 维度 | 实测/交付 | 证据 |
|---|---|---|
| 定义 | ≤ 20,000 行内核、≤ 12 个扩展点、0 运行时传递依赖的 HTTP 语义 RPC 框架 | `../README.md`、`../index.html` 第 05 节 |
| 当前规模 | 14 个 Maven 模块（+根 POM 共 15 个 POM；新增可选 `dubbox-resolver-discovery`），主代码 **18,953** 行 Java / 119 文件（2026-12-26 spec 0.9 统计）；测试 11,205 行 / 73 文件、**364** 用例（本地 3 个依赖真实 ZK/Nacos 的用例 skip，bench-host 全绿）；内核三模块 0 第三方运行时依赖（codec 仅 protobuf-java 为设计内例外） | 本文档 §03 §3.12，命令可复核 |
| 协议规范 | Dubbox/1 规范 0.9：一种 wire 三种形态（Binary / gRPC 兼容 / JSON 映射）、信封头与固定判定优先级、两层错误模型（21 条 reason）、预算令牌 HMAC-SHA256/`kid`/`exp` 验签、幂等重放契约、策略限额执行语义、抗 DoS 默认限额、`@dubbox: method-kind=write` 注解、覆盖边界与验证锚点、资料性附录 A（HTTP/3 映射）与附录 B（WASM 拦截器宿主 ABI） | `../spec/dubbox-1.md` |
| 一致性 | 28 个夹具用例 + 2 个黄金帧 + 4 预算令牌向量 ALL PASS（`runner.py` 28/28）；Java **364/364**、Go **34 PASS + 1 SKIP**、TS **40 pass + 1 skipped**、Rust **26 pass**；规范↔实现矩阵 **61/61 covered**；洁净室（隔离代理，仅读 `spec/`）Node 标准库 server 0.5 时点 22/22；`scripts/ci.sh` **11/11 PASS**；官方 MCP TS SDK / A2A JS SDK 互操作各 7/7（`../experiments/official-agent-interop/`）；主题 16/17/18 残余与性能残留收尾见 `../P22-RESULTS.md` | `../spec/conformance/`、`../experiments/p12-cleanroom/`、`../scripts/ci.sh` |
| 性能（vs Dubbo 3.3.8，同机同轮，bench-host） | 64 B sequential：Dubbox（含 mTLS）mean 45.6–49.2 µs vs Dubbo 3.3 Triple（明文）83.7–87.5 µs；E6 v2 的 10 个 sequential/concurrent8 对比指标中，除 32 KiB sequential p50 与 256 KiB sequential mean/p50（均为 Dubbo 明文口径）外，Dubbox 均不慢于 Dubbo（详见 04 文档；同 TLS 公平口径见下表） | `../experiments/e6-dubbo-perf/RESULTS.md`、`../p3-results/P3-RESULTS.md` |
| 公平 TLS 口径（bench-host，同 CA mTLS） | 0.1 ms RTT：64 B seq mean 208.2 vs 418.1 µs（−50.2%）；256 KiB seq mean 594.4 vs 871.2 µs（−31.8%）；1 ms RTT 256 KiB seq −18.3%；10 ms RTT sequential 收敛至 ~10.7–11.5 ms；P20 刷新：256 KiB 同 TLS Dubbox 445.4 vs Dubbo TLS 636.2（−30.0%） | `../p4-results/P4-RESULTS.md` §4、`../P20-RESULTS.md` §7 |
| 启动 | Dubbox 2–3 ms vs Dubbo 3.3 437–453 ms（约 150×） | `../experiments/e6-dubbo-perf/RESULTS.md` §5 |
| 依赖体量 | Dubbo 3.3.8 Triple 单服务 63 jar / 30 MB / 空载 RSS ≈ 240 MB；Dubbox 内核仅 JDK | `../experiments/e3-migration/RESULTS.md` |
| 已知未闭环 | bench-host 复核已全部完成；性能残留（主题 14/15）与主题 16/17/18 残余已收口（`P22-RESULTS.md`）；仍未闭环：3 个内部服务 2 周真实影子流量（需业务侧）、GA-24 真人洁净室复验、主题 19 Go/TS 第三服务端、OPA/TinyGo wasm 互操作（记为边界）、主题 18 双向流反向桥 | `../P20-RESULTS.md`、`../P21-RESULTS.md`、`../P19-RESULTS.md`、`../p4-results/PENDING-147.md` |

## 阅读建议

- **10 分钟版**：先看本页「一句话结论 + 核心事实速览」，再跳到 [04-performance-results.md](04-performance-results.md) §4.3「与 Dubbo 3.3.8 的对比总览」。
- **设计评审版**：读 [01](01-background-and-motivation.md) §1.3–1.7 与 [02](02-architecture-and-design.md) 全文，重点看 §2.17 十条 ADR 与 §2.19 实测驱动的设计修正。
- **实现/运维版**：读 [03](03-features-and-implementation.md) 与 [05](05-verification-and-roadmap.md)，然后按各结果文档中的复现命令执行。
- **数字口径提醒**：所有延迟数字都标注了机器（bench-host / 本机 M4）、JDK（21.0.13 / 25.0.3）、TLS 状态（mTLS / 明文）与轮次（3 轮中位等）。基准结论**必须**连口径一起引用；离开口径的单点数字没有可比性（详见 04 文档 §4.1）。

## 证据索引（仓库内原始记录）

| 主题 | 文档 | 原始输出 |
|---|---|---|
| 白皮书与调研 | `../README.md`、`../index.html` | — |
| 先行实验 E1–E6 | `../experiments/README.md` 及各子目录 `RESULTS.md` | `experiments/*/results/` |
| 规范与夹具 | `../spec/README.md`、`../spec/dubbox-1.md` | `../spec/conformance/`、`../spec/registry.json` |
| P0 内核 Alpha | `../P0-RESULTS.md` | `../p0-results/` |
| P1 生产就绪 | `../P1-RESULTS.md`、`../P1.3-RESULTS.md` | `../p1-results/` |
| P2 生态 | `../p2-results/P2-RESULTS.md` | `../p2-results/*.txt` |
| P3 内核深水区 | `../p3-results/P3-RESULTS.md`、`../p3-results/P3-PERF-ANALYSIS.md` | `../p3-results/*.txt` |
| P4/P5 主题 4/5 | `../p4-results/P4-RESULTS.md`、`../p5-results/P5-RESULTS.md` | `../p4-results/*.jsonl`、`../p5-results/gov-bench.jsonl` |
| P7 主题 7 桥 | `../p7-results/P7-RESULTS.md` | `../p7-results/*.jsonl` |
| P8 主题 8 WASM | `../p8-results/P8-RESULTS.md` | `../p8-results/wasm-bench.txt` |
| P9 主题 9 差分 fuzz | `../p9-results/P9-RESULTS.md` | `../p9-results/fuzz.sh` |
| P10 主题 10 冷启动 | `../p10-results/P10-RESULTS.md` | `../p10-results/startup-matrix.jsonl` |
| P11/P13 主题 11/13 抗 DoS + 符合性矩阵 | `../p11-results/P11-RESULTS.md` | `../p11-results/h2-dos-*.jsonl` |
| P12 主题 12 洁净室复现 | `../p12-results/P12-RESULTS.md`、`../experiments/p12-cleanroom/SPEC-GAPS.md` | `../experiments/p12-cleanroom/` |
| 主题 14–19 收尾 | `../P14-RESULTS.md`、`../P15-RESULTS.md`、`../P16-RESULTS.md`、`../P17-RESULTS.md`、`../P18-RESULTS.md`、`../P19-RESULTS.md`、`../P22-RESULTS.md`（性能残留 + 主题 16/17/18 残余） | `../p14-results/`、`../p15-results/`、`../p22-results/`、`../experiments/official-agent-interop/results/` |
| bench-host 全量复核 / 真实 Istio | `../P20-RESULTS.md`、`../P21-RESULTS.md` | `../p20-results/` |
| 10 个后续方向 | `../ROADMAP.md` | — |
| 下一阶段方向（主题 11–19） | `../ROADMAP-NEXT.md` | — |
| bench-host 待办清单 | `../p4-results/PENDING-147.md`（文件名保留历史编号） | — |

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 741809d9-b0da-4747-9907-f3fd0203e4e7:cf6f7777-fefb-43fc-952d-106dc72db3ab
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 741809d9-b0da-4747-9907-f3fd0203e4e7:cf6f7777-fefb-43fc-952d-106dc72db3ab
  ReservedCode2: ""
---
