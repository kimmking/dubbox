# 下一阶段研究方向（主题 11–19）· 2026-12-25 调研（状态更新至 2026-12-26 夜：全部本机可闭环项收尾）

依据：调研基线为 2026-12-25（HEAD `69cbc62`）；主题 11–19 结果已更新至 2026-12-26（规范 **0.9** / Java **364/364** / 符合性矩阵 **61/61 covered** / CI **11/11**（P22：性能残留与主题 16/17/18 残余收尾，见 `P22-RESULTS.md`））。bench-host 于 2026-12-26 恢复并完成全部复核（`P20-RESULTS.md`、`P21-RESULTS.md`），`p4-results/PENDING-147.md` 仅剩 P9/P10 真实影子流量。

ROADMAP 1–10 主题均已处理（主题 6 Envoy/Istio 已联调）；主题 11–19 中 14/15/16/17/18 完成（P22 收尾：性能残留 + 主题 16/17/18 残余），19 除 Go/TS 第三服务端外完成。剩余未闭环项均需外部条件：
① P1 上线门槛（3 个内部服务 2 周真实影子流量）；② P-1 退出条件（真实未参与设计的工程师 1 天写出互通 server，GA-24）；③ 生态/部署残余（主题 16 跨副本/KMS、主题 18 ZK/Nacos 与流式反向桥、主题 19 Go/TS 第三服务端、TinyGo/OPA 互操作、非阻塞 SSLEngine 管线）。

## 总览

| # | 主题 | 优先级 | 现状锚点 | 预计产出 | 依赖 |
|---|---|---|---|---|---|
| 11 | HTTP/2 攻击面与资源耗尽评估（DoS 安全基线） | P0 | 规范 §2 规则 4 要求「单连接并发流上限默认 100（抗 DoS，不受策略放宽）」，`H2Server` **未实现**；无 `SETTINGS_MAX_CONCURRENT_STREAMS` / `MAX_HEADER_LIST_SIZE`；`CONTINUATION` 直接断连；请求体累计无上限 | **已处理（2026-12-25）**：8 类攻击 before/after 实测（修改前全部无拦截，修改后全部 GOAWAY/RST 合规拒绝）；`H2HardeningTest` 11 新增；spec 0.4 §2 规则 5；bench-host 复核完成（`P20-RESULTS.md` 修 gRPC 4 MiB 帧前缀回归）；见 `p11-results/P11-RESULTS.md` | 已闭环 |
| 12 | 规范洁净室复现实验（P-1 退出条件） | P0 | 退出条件「未参与设计的工程师 1 天内写出互通 server」未验证；`dubbox-schema-hash` 定义与实现不一致、conformance Echo 服务无 proto/descriptor 集 | **已处理（2026-12-26）**：隔离代理仅读 `spec/` 用 Node 标准库实现 `experiments/p12-cleanroom/server.mjs`，中立 `runner.py` 22/22 PASS；`SPEC-GAPS.md` 25 条（16 已修 / 4 文档待修 / 5 需设计决策）；spec 0.5；Echo `echo.proto`/`echo.pb`；符合性矩阵 36/36；见 `p12-results/P12-RESULTS.md` | 本机闭环（代理非真人，真人复验仍待 GA-24） |
| 13 | 规范 ↔ 实现符合性矩阵（compliance matrix） | P1 | 规范 39 处 MUST（含 5 处 MUST NOT）无到代码/测试的映射；已发现 §2 规则 4 未执行、§8 仍写「14 个用例」而 `cases.json` 已 22 | **已处理（2026-12-25；P12 后 36/36 covered）**：`spec/compliance.json` 36 条（P11 阶段 34 covered / 1 partial / 1 gap；P12 关闭 C09/C33 后 **36/36 covered**），`compliance_check.py` + `ci.sh` 步骤 2 门禁上线；F1/F2/F3/F5 关闭 | 本机已闭环 |
| 14 | 客户端 `H2TlsClient`（SSLEngine）与服务端 TLS 写合并 | P1 | **已完成**：本机 `P14` + bench-host `P20` §1（并修连接池缺陷）：4 场景全胜（64 B mean −61%/p99 −56%；256 KiB mean −26.4%/−24.2%） | 残余仅非阻塞 SSLEngine 管线 | 完成 |
| 15 | 尾延迟收敛：治理 concurrent8 +10.5% 与 10 ms RTT 尖刺 | P1 | 批量入队 + 热路径分配削减（`P22` §1）；同 JVM 配对 conc8 p99 **+1.8%** 达标 | 10 ms netem 尖刺根因=连接池懒建连（`preConnect()` 修复，`P22` §2）→ 已闭环 | 完成 |
| 16 | 控制面规范与预算令牌签发（spec 0.6 已定验签；剩余签发端点/轮换） | P1 | §5 已在 spec 0.6 定 `exp`/`kid`/HMAC-SHA256/±30s/`DUBBOX_BUDGET_INVALID` 与固定向量（GA-16 关闭） | **已处理（2026-12-26，spec 0.8，`P16-RESULTS.md`）**：§5.1 签发端点 + §5.2 密钥轮换；`dubbox-controlplane` 参考实现 16 测试 + 端到端轮换演练；残余仅跨副本扣减/KMS 分发 | 残余需外部存储 |
| 17 | WASM 拦截器主路径接入与恶意模块健壮性 | P2 | `H2Server.interceptor(...)` 接入点已有但主路径未默认装配；无恶意模块矩阵 | **已处理（2026-12-26，spec 0.9 附录 B，`P17-RESULTS.md`）**：9 处缺陷失败关闭 + 矩阵 13 + fuzz 20k + 成本表（allow-all p50 42 ns）+ 宿主 ABI 入规范；残余 TinyGo/OPA 互操作 | 残余需外部工具链 |
| 18 | 反向互操作与发现集成（Dubbo 3.3 consumer → Dubbox；ZK/Nacos） | P2 | 主题 7 只做 Dubbox 桥 → Dubbo provider 单向；Dubbo 3.3 Triple 客户端调 Dubbox 服务端未验证；ZK/Nacos 发现未验证 | **直连矩阵已处理（2026-12-26，`P18-RESULTS.md`）**：真实 Dubbo 3.3.8 consumer 经 `tri://` 调 Dubbox 7 用例（echo/跨帧/错误映射/grpc-timeout/mTLS/TLS 轻量路径）；`GrpcH2Client` 补 TLS/ALPN h2 | 残余 ZK/Nacos 与流式反向桥需外部组件 |
| 19 | 生态一致性：ProtoJson conformance、三语言 SDK 对等、MCP/A2A 官方对端 | P2 | `ProtoJson` 为 proto3 子集；Go/TS/Rust 对等未成表；`dubbox-agent` 只对自测 | **大部分已处理（2026-12-26，`P19-RESULTS.md`、`SDK-PARITY.md`）**：ProtoJson 官方对照 7 用例；四语对等表 + Go/TS 预算验签；Rust SDK + Rust 服务端；官方 MCP TS SDK 1.32.3 / A2A JS SDK 1.3.0 各 7/7（修 Agent Card `preferredTransport`）；残余仅 Go/TS 第三服务端 | 残余可按需 |

---

## 本轮代码调研新发现（写进 11/12/13 的依据）

| # | 发现 | 证据锚点 |
|---|---|---|
| F1 | 规范要求单连接并发流上限默认 100 且「不受策略放宽」，实现没有这条限额：`SETTINGS` 只发 `INITIAL_WINDOW_SIZE=1 MiB`，`streams.put`（`:958`/`:987`）与每流 `startThread`（`:966`/`:991`/`:1658`）都无上限；客户端可开任意流数并各起一个线程 | `spec/dubbox-1.md` §2 规则 4；`H2Server.java:1714` `buildSettings()`、`:958`、`:987`、`:1658` |
| F2 | `CONTINUATION`(0x09) 分支直接 `return`（关连接），未按 RFC 9113 §6.10 重组头块；>16 KiB 的头或未带 `END_HEADERS` 的合法客户端会被断连 | `H2Server.java:441` |
| F3 | 请求体按流累计无上限：`bodies`/`BodyAcc` 以 1 MiB 流窗口 × 任意并发流放大；规范「单消息上限默认 4 MiB」只在装配 `PolicySource` 时生效（`policySource != null`），默认路径不设限 | `H2Server.java:876`、`:941`；`spec/dubbox-1.md` §2 规则 4 / §4.5 第 4 条 |
| F4 | `dubbox-schema-hash` 规范只写「服务 descriptor 的 SHA-256 小写 hex」，实现实际是**整个 descriptor set 字节**的 SHA-256；一致性夹具里的 Echo 服务（`dubbox.conformance.v1.Echo`，hash `f6892414…`）在 `spec/` 下没有 `.proto`、descriptor set，也不在 `spec/registry.json`（只有 `shop.v1.OrderService` / `inventory.v1.InventoryService`） | `spec/dubbox-1.md` §3 表 + 术语；`SchemaRegistry.java:84`；`spec/registry.json`；`spec/conformance/cases.json` |
| F5 | 规范 §8 写「`cases.json`：14 个规范性用例」，实际已有 22 个（+ 0.3/流式/fuzz 回归用例）；`validate.py` 只校验夹具自身，不校验规范正文 | `spec/dubbox-1.md:186`；`spec/conformance/cases.json`（22） |
| F6 | HPACK 动态表固定 `maxSize = 4096`，不随对端 `SETTINGS_HEADER_TABLE_SIZE` 调整；头块解码前没有头数量/头表大小的集中上限 | `Hpack.java:181`、`:191` |

---

> 状态（2026-12-26 夜）：F1/F2/F3/F5 已随主题 11/13 关闭；F4/C09（schema-hash 口径）与 C33（重复方法登记）已随主题 12/13 关闭；**F6（HPACK 动态表不随 SETTINGS）已随 B 类收口关闭**（spec 0.7、Hpack/H2Server/GrpcH2Client、C49–C52、52/52 covered）。

## 11 · HTTP/2 攻击面与资源耗尽评估（P0）— 已处理（结果见 `p11-results/P11-RESULTS.md`）

- **结果**：SETTINGS 宣告 `MAX_CONCURRENT_STREAMS=100` / `MAX_HEADER_LIST_SIZE=16384` 并服务端强制；并发流超限 `RST_STREAM(REFUSED_STREAM)`；`CONTINUATION` 按 RFC 9113 §6.10 重组；头数量 128 / 头块 16 KiB / 头列表 16 KiB 超限 `GOAWAY(ENHANCE_YOUR_CALM)`；解码异常 `GOAWAY(COMPRESSION_ERROR)`（`Hpack` 补越界校验）；`RST_STREAM` 与非 ACK `PING` 每秒 100 帧上限；默认 4 MiB 单消息上限不依赖 `PolicySource`；连接级未完成请求体累积 8 MiB；全双工入站队列 256 条。8 类攻击 before/after 实测见 `p11-results/`（before 全部无拦截，after 全部拒绝、正常探针 60/60 无回归）；新增 `H2HardeningTest` 11 用例，Java 229/229。残余：入站队列按条数不按字节（最坏 256 × 4 MiB）、丢弃流仍补窗、连接级上限在部署侧。


- **要回答的问题**：亲手写的 `H2Server` / `Hpack` 在 HTTP/2 已知 DoS 手法下（Rapid Reset 类：HEADERS+END_STREAM 后立即 `RST_STREAM` 的流创建/重置循环；CONTINUATION flood；HPACK 头表/头列表膨胀；慢速/巨量小 DATA 帧；单连接上千并发流；PING 洪泛；GOAWAY 后继续发帧）资源是否有界？限额设在什么值，不牺牲 64 B 热路径？与 grpc-java / Go `net/http2` 默认限额差多少？
- **做法**：① `experiments/h2-dos/` 用原始 socket 写攻击序列（每种一个独立开关 + 观测 **RSS / 线程数 / 新连接延迟 / 正常请求 p99**，每个跑 30–60 s）；② 实现限额：`SETTINGS_MAX_CONCURRENT_STREAMS=100` 并在服务端强制（超限 `RST_STREAM(REFUSED_STREAM)` 或 `GOAWAY`）；`MAX_HEADER_LIST_SIZE` 与头数量上限；`CONTINUATION` 按 RFC 9113 §6.10 重组（或超限 `ENHANCE_YOUR_CALM`/431 合规拒绝）；流/连接缓冲上限与 `BodyAcc` 预检（默认 4 MiB 不依赖 `PolicySource`）；`RST_STREAM`/PING 速率限制；③ 与 grpc-java、Go 各跑同一组序列对照拒收行为；④ 把限额默认值写入规范 §2 与原「抗 DoS 默认值」对齐，补负向用例/测试。
- **验收**：8 类手法均有「进程不崩 + 资源有界（给阈值）+ 对端收到合规错误 + 正常请求 p99 波动 <3%」的实测数据；新增 >10 个单测/负向用例；`ci.sh` 通过。允许负结论（如某类无法在单进程内围堵，则写清边界与部署侧建议）。
- **成本与风险**：本机闭环；主要风险是限额逻辑进入请求热路径导致 64 B 回归，需 KernelBench 回归。

## 12 · 规范洁净室复现实验（P0，P-1 退出条件）— 已处理（结果见 `p12-results/P12-RESULTS.md`）

- **结果（2026-12-26）**：隔离代理仅读 `spec/`，用 Node 标准库实现 `experiments/p12-cleanroom/server.mjs`，中立 `runner.py` 22/22 PASS（Java 参考实现同 runner 亦 22/22）；`SPEC-GAPS.md` 25 条（16 已修 / 4 文档待修 / 5 需设计决策），含发现并修复 `runner.py` 5 字节 SETTINGS 帧缺陷；spec 0.5 回写、Echo `echo.proto`/`echo.pb`、符合性矩阵 36/36 covered。残余：GA-24 真实未参与工程师复验（代理非真人）、GA-01/25 形态/tls/DoS 覆盖边界；需设计决策 5 项（GA-16/19/21/22/23）。
- **要回答的问题**：只给 `spec/`（规范 + schema + 夹具 + golden），不给源码与夹具实现，一个没参与设计的实现者能否在 1 天内写出互通 server？卡在哪些规范缺口？
- **已知会卡住的点**（来自 F4/F5）：`dubbox-schema-hash` 的哈希输入未定义（整个 descriptor set 还是单服务）、Echo 服务的 `.proto` / descriptor 不在 `spec/`、`cases.json` 用例数过时、JSON 形态请求体未给样例（只有 headers 与期望）。
- **做法**：① 先补齐「给实现者的最小信息集」到 `spec/conformance/`（Echo `.proto` + descriptor set / 或改为由 `.proto` 现场编译 + hash 规则一条公式 + 每用例请求体样例）；② 隔离实现者：真实外部工程师，或**作为独立会话的代理**（仅授予 `spec/` 目录，禁止读 `dubbox-*` 源码）计时 24 h 内实现 Node.js（`node:http2`）或 Go 标准库 server；③ 逐用例跑 `cases.json`，记录每条失败是「规范缺失 / 歧义 / 实现者错」；④ 产出 `spec-gaps.md` → 回写规范下一修订（实际已回写为 spec 0.5：含糊条款、缺失样例、CLI 与 schema 校验说明）。
- **验收**：24 h 内 ≥ 22 用例全部通过（或给出未通过用例的规范归因）；`spec-gaps.md` 至少列出 10 条并分成「已修 / 文档待修 / 需设计决策」；洁净室 server 留在 `experiments/spec-cleanroom/` 可复跑。
- **成本与风险**：低代码成本、中协调成本（需要真正隔离的实现者，自己看源码写不算数）；规范缺漏被暴露是预期收益，不是失败。

## 13 · 规范 ↔ 实现符合性矩阵（P1）— 已处理（结果见 `p11-results/P11-RESULTS.md` §3）

- **结果**：`spec/compliance.json` 36 条（覆盖规范全部 33 行 MUST/MUST NOT；34 covered / 1 partial=C09 schema-hash 口径 / 1 gap=C33 重复方法登记）；`spec/conformance/compliance_check.py` 门禁（quote 逐字、路径存在、MUST 行全覆盖、§8 用例数一致）→ PASS；`scripts/ci.sh` 新增步骤 2；F1/F2/F3/F5 关闭。


- **要回答的问题**：39 处 MUST/MUST NOT 各自在哪个模块、哪个测试被执行？哪些只有文字没有实现（如 F1/F3），哪些有实现没测试？
- **做法**：① 把每条规范条款抽成 `spec/compliance.json`：`id`、条文摘要、`MUST|MUST NOT|SHOULD`、实现锚点（路径:符号）、测试锚点（用例 id / `@Test`）；② 先登记已发现的 4 处不符（F1/F2/F3/F4/F5），逐条补测试或补实现；③ CI 加门禁：每条 MUST 至少一个测试锚点，且引用的测试存在；`validate.py` 顺带检查规范正文中声明的用例数与 `cases.json` 一致。
- **验收**：矩阵覆盖率 100%（未实现的显式标注 `gap` 并排期）；CI 门禁上线；本轮至少关闭 F1/F3/F5。
- **成本与风险**：低风险；注意别把 `SHOULD`/`MAY` 误标成 MUST。

## 14 · 客户端 `H2TlsClient` 与服务端 TLS 写合并（**已处理 2026-12-26，见 `P14-RESULTS.md`；bench-host 已复核 `P20-RESULTS.md` §1**）

- **已做**：① `H2TlsClient`（581 行）：`SSLSocket`（TLSv1.3 + ALPN h2 + mTLS）直连，绕开 JDK `HttpClient`；单连接多路复用、读线程→各流 `CompletableFuture`、小请求 HEADERS+DATA 合并一次写、连接/流发送流控窗口与 `WINDOW_UPDATE` 补给、h2c 同口径；② `H2TlsTransport`（113 行）以 `Transport`/`Client`/`StreamClient` 形式复用 `validateHeaderValues`/`wireError`/`parseGrpcStatus`/`H2ClientStream` 同一口径，保留 `HttpClientTransport` 回退路径；③ 服务端既有 `Writer.response` 小响应（≤16 KiB）已合并单次写（HEADERS+DATA+trailers）+ 仅在 `in.available()==0` 时 flush，未改服务端代码；④ `KernelBench` 加 `-Dkb.client=h2tls|httpclient`。
- **实测（本机 Java 25.0.3，mTLS，`p14-results/compare.jsonl` 3 轮交替取中位）**：**64 B seq mean 97.5→38.7 µs（−60.3%）、p99 −74.0%；conc8 mean 358.8→139.0 µs（−61.3%）、p99 −67.8%**；**256 KiB seq mean 621.3→457.2 µs（−26.4%）、p99 −19.7%**；256 KiB conc8 mean +8.3% 在噪声内（同配置逐轮 ±25%）、p99 −31.3%。噪声：load 4–6、逐轮 ±25–60%，同主题 15 口径。
- **顺带修复 2 处真实缺陷**：`KernelBench` 就绪等待 `currentTimeMillis() < currentTimeMillis()+5000` 恒真→服务端失败时永久挂起（改固定截止时刻+抛错）；`H2TlsClient.readLoop` 未捕 `RuntimeException`（HPACK/帧异常）→读线程静默退出、在途流永不完成（改转 `IOException` 失败关闭并完成所有 future）。
- **验收**：256 KiB seq mean ≥10% 降幅达标（−26.4%）；64 B 无回归且大幅优化；新增 `H2TlsClientTest` 9 用例（328/328 PASS）。残余：未做非阻塞 `SSLEngine` 管线（当前收益已达标）、bench-host `run-p4-rtt-tls.sh` 同口径复核 pending。

## 15 · 尾延迟收敛（**已处理 2026-12-26：`P15-RESULTS.md` + `P20-RESULTS.md` §2 + `P22-RESULTS.md` §1–§2 收口**）

- **要回答的问题**：(a) `all-async` 64 B concurrent8 p99 +10.5% 的锁竞争/调度占比；(b) bench-host 10 ms netem concurrent8 p99 67–134 ms 尖刺来自写队列、调度、`flush` 时机还是 GC？
- **做法（已做）**：① `AsyncJsonlCallLedger` / `SamplingJsonlTelemetrySink` 改为**每线程 64 条本地聚合 → 一次整批入队**（热路径无锁、无共享写；`close()` 冲刷尾批）；② 归因开关 `async-ledger` / `async-telemetry` 进 `GovernanceFlagBench`；③ 隔离微基准 `p15-results/EnqueuePathBench.java`（逐条 `ABQ.offer` vs 批量入队）。
- **实测结论**：入队成本 **96–153 → 85–99 ns/record**、逐条版每轮丢 1.9万–25万条而批量版**零丢弃**；Vyukov 无锁 MPSC 队列经实测**更差**（375–505 ns/op、尾刺 4–21 ms）已弃用；本机端到端 p99 因 `load average` 3–6 逐轮自波动 ±60%，**无法给出 ≤5% 判定**。
- **验收**：入队路径改善已立（可复跑）；concurrent8 p99 ≤5% 判定、96 行开关矩阵刷新、10 ms netem 尖刺归因 **待 bench-host 恢复后**用 `run-p5-governance.sh` / `run-p4-rtt-tls.sh` 复核。
- **成本与风险**：中；已避免把账本优化成丢数据（整批丢弃语义、`written+dropped` 守恒已有单测）。

## 16 · 控制面规范与预算令牌签发（**已处理 2026-12-26，spec 0.8**）

- **结果**：`dubbox-1.md` 0.8 新增 §5.1 签发端点契约（请求字段/授权 fail-closed/`CP_*` 错误码/审计不落令牌原文与密钥/管理令牌鉴权）与 §5.2 密钥轮换（多 `kid` 并存、≥24h 重叠窗口、吊销后 `cause=unknown_kid`、`/v1/keys` 不返回密钥材料）；`Budget.canonical/sign` 成为控制面与数据面共用签名口径；新增模块 `dubbox-controlplane`（932 行 / 6 文件，16 测试；`BudgetIssuer`/`IssuePolicy`/`KeyRing`/`ControlPlaneServer`/`ControlPlaneMain`）；`spec/schema/controlplane-api.schema.json` 入 `validate.py` 自检；符合性矩阵 52 → **61/61 covered**（C53–C61）。端到端演练（真实 `H2Server` + mTLS）：签发→通过→轮换（旧 `kid` 可验）→吊销（旧令牌 `unknown_kid`、新令牌通过）、过期令牌 `cause=expired`。结果见 `P16-RESULTS.md`。
- **残余**：跨副本预算扣减存储（Redis/DB）、KMS/HSM 密钥分发、审计集中化、控制面端点 TLS/限流（均属部署与控制面实现细节，已在 `P16-RESULTS.md` §6 列明）。

## 17 · WASM 拦截器主路径接入与恶意模块健壮性（**已处理 2026-12-26，见 `P17-RESULTS.md`；spec 0.9 附录 B**）

- **要回答的问题（已答）**：装配顺序已确认（信封校验 → 预算验签 → 拦截器 → 策略判定 → handler）；隔离成本 allow-all `onRequest` p50 **42 ns** / mean 118 ns（<0.2% 占比）；恶意/畸形模块（栈耗尽、`memory.grow` 溢出、越界索引、超大模块、递归、除零、坏 LEB/名长、截断）全部失败关闭。
- **做法（已做）**：① 恶意模块矩阵 `WasmMalformedModuleTest` 13 用例 + 固定种子 fuzz `WasmFuzzTest` 2 用例（默认 300 例，实跑 20,000 例）；② 修复 9 处缺陷（操作数栈/块栈上溢、`local.get` 越界静默返回 0、`memory.grow` int 溢出静默截断内存、global 越界、`call` 越界/下溢、模块体积上限 1 MiB、名称长度越界、`WasmInterceptor.load` 未受控异常）；③ 宿主 ABI 与上限写成 **spec 0.9 附录 B（资料性）**；④ `scripts/ci.sh` 步骤 11 `wasm malformed-module fuzz`。
- **验收**：恶意模块全拒绝且不抛未受检异常 ✔；成本表 ✔（<0.2%）；新增测试 15 ✔；fuzz 接入 CI ✔ → CI **11/11**、Java **312/312**。
- **残余（可选）**：TinyGo / OPA wasm 产物互操作（需外部工具链）；有状态模块需每调用克隆实例（未做，文档注明须无状态）。

## 18 · 反向互操作与发现集成（**直连矩阵已处理 2026-12-26，见 `P18-RESULTS.md`；桥延迟复测已随 P20 完成；ZK/Nacos 与流式反向桥待外部条件**）

- **已完成（直连反向矩阵，7 用例全过）**：真实 Dubbo 3.3.8 Triple consumer（`ReferenceConfig` 直连 `tri://` + 生成的 `BridgeEcho` stub）→ Dubbox `H2Server`：echo / 20k 字符跨帧 / 错误映射 / `grpc-timeout`→`CallContext.deadlineMs` / mTLS 端点 / `GrpcTripleClient` 的 TLS 轻量 h2 路径（≤32 KiB）与 >32 KiB 回落 JDK；`GrpcH2Client` 补 **TLS/ALPN h2**（`GrpcH2Client(host, port, SSLContext)`，此前仅 h2c）。
- **测试隔离坑（已记）**：同 JVM 多个 Dubbo 测试须用 `DubboBootstrap.newInstance()` + `reset(false)`，**不能** `destroy()`（否则 `ApplicationModel is destroyed`），也不能换 `ApplicationConfig` 名称（`Duplicate Configs`）。
- **剩余**：① ZK/Nacos 发现集成（本机无 Docker/ZK/Nacos，需外部组件）；② ~~桥延迟基准同口径复测~~ 已随 P20 完成（`P20-RESULTS.md` §4：handler 16 KiB mean −33.7%）；③ 流式（Dubbo 3.3 服务端流/双向流经 Triple 反向桥未做，`GrpcTripleClient` 仅 unary）；④ 经真实注册中心的 Dubbo consumer（非直连）未做。

## 19 · 生态一致性（P2；**Rust SDK + 官方 MCP/A2A 互操作均已交付 2026-12-26**）

- **要回答的问题**：`ProtoJson` 与 protobuf 官方 JSON mapping（默认值、未知字段、oneof、map、well-known types、int64 字符串边界）差多少？Go/TS/Rust SDK 相对 Java 缺哪些能力（预算令牌校验、重试预算、策略限额预检、遥测、grpc-web/connect 形态）？`dubbox-agent` 的 MCP/A2A 端点对官方客户端是否互通？
- **已完成（Rust 主线，见 `rust-sdk-design.md` / `RUST-SERVER-RESULTS.md`）**：第四语言 `sdks/rust`（源码 1,282 行 + 测试 797 行 + 服务端 `bin/server.rs`）：`unary`/`stream`/`new_stream`/`call`、§4.4 容错读取、预算令牌验签 `budget::parse` 与 golden 向量逐字节一致；26 测试全绿；`dubbox-wire-diff`/`dubbox-fuzz-runner` 接入既有门禁（四语 wire 60 例 0 偏差 / 信封 200 例 0 差异）；CI 扩为 9 步（步骤 9 `rust sdk`）。
- **已完成（对等补齐）**：② 四语能力对等表 `SDK-PARITY.md`（四语在信封/流式/错误归一化/幂等键/预算验签/两套 fuzz 全对等；治理链仅 Java 内核属设计边界）；Go/TS 各补 `ParseBudget`/`parseBudget`（golden 向量逐字节 + 4 类 cause，Go +2 测试、TS +3 测试）。
- **新增（Rust 服务端）**：第三种独立服务端实现 `dubbox-server`（`h2::server`），对 `runner.py` 28/28 PASS、对 Rust 客户端 mTLS 18/18；CI 10 步。
- **已完成（ProtoJson 官方对照，见 `P19-RESULTS.md`）**：`ProtoJsonOfficialDiffTest` 7 用例（`JsonFormat` 4.35.0 仅 test scope）——标量/枚举+嵌套+repeated+map/lowerCamel/base64/未知字段拒绝 5 项与官方**逐字节一致**；差异量化留档（int64 输出数字、默认值输出、字段名输出 proto 原名、WKT 未支持）。测试总数 288 → **295**。
- **已完成（③ 官方 MCP/A2A 客户端互操作，2026-12-26，见 `P19-RESULTS.md` §3）**：`experiments/official-agent-interop/` 用官方 `@modelcontextprotocol/sdk` 1.32.3（Streamable HTTP）与官方 `@a2a-js/sdk` 1.3.0（v0.3 兼容层）各 7/7 检查通过；**并修 1 个真实缺陷**：Agent Card `preferredTransport` 误写 `HTTP+JSON`（`A2aServer` 实际是 JSON-RPC 2.0）→ 官方 SDK `No compatible transport found` → 改为 `JSONRPC`（含 E4 Go 生成器与 golden 同步 + `AgentViewsTest` 防回归）。
- **剩余**：④ 第三服务端（Go/TS）未做（Rust 已覆盖第二服务端语言）。
- **验收**：JSON conformance 通过率 ≥95% 或列明不支持项；SDK 对等表缺口关闭或有书面豁免；官方客户端互通报告。
- **成本与风险**：低；工作量分散。

---

## 建议执行顺序

1. ~~**11 + 13 一起做**~~ **已完成（2026-12-25）**：见 `p11-results/P11-RESULTS.md`。~~12 洁净室~~ **已完成（2026-12-26，代理洁净室；真人复验待做）**：见 `p12-results/P12-RESULTS.md`。下一步从 **16（GA-16 预算 HMAC 设计决策）** 或 **14（H2TlsClient）** 开始。
2. ~~**12 洁净室**~~ 已完成；残余真人复验与设计决策见 `experiments/p12-cleanroom/SPEC-GAPS.md`。
3. **14 → 15**：性能遗留项，按 P3-PERF-ANALYSIS 与 P4/P5 观察项收尾；bench-host 恢复后按 `PENDING-147.md` 顺序先跑 pending 复核（P6/P7/P11/P12/P13/P3）。
4. **16 → 17**：控制面预算令牌签发端点实现（spec 0.6 已定验签；GA-16 关闭）与 WASM 主路径接入。
5. **18 / 19**：生态扩展，按外部组件可得性排。

> bench-host 已恢复（2026-12-26）：`p4-results/PENDING-147.md` 的 P3/P6/P7/P11/P12/P13 已复核闭环（`P20-RESULTS.md`）；**P8 真实 Envoy/Istio 联调也已做（`P21-RESULTS.md`：kind+istio 1.24.2，真实 istiod EDS 通、修 2 处口径、Istio 不下发自定义 `DubboxPolicy`）**；仅 **P9/P10（真实影子流量样本）** 仍 pending。不得把未跑的写成已通过。

---

## 后续建议调研主题重排（2026-12-26，主题 15/16/17/18 本机部分收口后）

A 组 10 项设计决策（spec 0.6）、B 类 8 项工程残余（spec 0.7）、主题 16 控制面签发/轮换（spec 0.8）、主题 17 WASM 健壮性（spec 0.9 附录 B）、主题 15 本机入队路径（`P15-RESULTS.md`）、主题 18 直连反向矩阵（`P18-RESULTS.md`）均已闭环；C 类 2 项脚手架与 nightly 已就绪，只剩真实业务环境窗口。剩余可本机闭环/需协调的项按「**离 GA 门槛最近 → 可本机闭环 → 生态扩展**」重排如下：

| 顺位 | 主题 | 优先级 | 为什么现在做 | 具体产出与验收 | 依赖 |
|---|---|---|---|---|---|
| 1 | **GA-24 · 真人洁净室复验** | P0（P-1 退出条件） | 隔离代理 22/22 已证明规范自洽，但退出条件写的是「**未参与设计的工程师 1 天**」；目前是唯一靠真人才能关闭的 P-1 项 | 找 1 位未参与 Dubbox 的工程师仅读 `spec/` 计时实现，中立 `runner.py` 28/28 PASS，记录真实卡点 | 需协调真人 |
| 2 | **C1 · 3 个内部服务 × 14 天真实影子流量** | P0（GA 退出条件） | 脚手架、脱敏、门槛、nightly 已全就绪，仅缺真实业务接入；14 天是日历窗口，**越早启动越早闭环** | 填 `shadow/services.json` → tap 抓包 → `scripts/nightly.sh` 每日回放 → 14 天全门槛 PASS 报告签字 | 业务侧 3 服务 + 14 天 |
| 3 | **16 残余 · 跨副本预算扣减存储与 KMS 分发** | P1 | spec 0.8 已闭环签发/轮换/审计本地实现；跨副本共享扣减（Redis/DB）、KMS/HSM 密钥下发、审计集中化尚为部署侧空白 | 共享存储扣减参考实现 + 并发一致性用例；密钥由 KMS 注入/轮换演练；控制面端点 TLS/限流 | 外部存储/组件 |
| 4 | ~~15 残余 · bench-host 复核~~ **已完成并收口（`P20-RESULTS.md` §2 + `P22-RESULTS.md` §1–§2）** | P1 | 同 JVM 配对归因：conc8 p99 **+1.8%（≤5%）**；热路径分配削减（all-async 301.7→235.8 ns/call）；10 ms netem 尖刺=连接池懒建连，`preConnect()` 修复（65–76 ms → 10.4 ms） | — | 完成 |
| 5 | ~~14 · 客户端 `H2TlsClient` 与服务端 TLS 写合并~~ | P1 | **已完成（2026-12-26，`P14-RESULTS.md`）**：`H2TlsClient`+`H2TlsTransport` 直连 TLS/ALPN h2；64 B mean −60%/p99 −74%，256 KiB seq mean −26.4%；`H2TlsClientTest` 9 用例 → 328/328 | 残余仅非阻塞 `SSLEngine` 管线与 bench-host 复核（pending） | — |
| 6 | **18 残余 · ZK/Nacos 发现 + 流式反向桥** | P2 | 直连反向矩阵已闭环（`P18-RESULTS.md`，7 用例）；桥延迟复测已随 P20 完成（`P20-RESULTS.md` §4）；剩 ZK/Nacos（需外部组件）、流式反向桥、经注册中心 consumer | 发现热更新实验、流式反向桥 | 外部组件 |
| 7 | ~~17 · WASM 拦截器主路径接入与恶意模块健壮性~~ | P2 | **已完成（2026-12-26，`P17-RESULTS.md`）**：9 处缺陷修复 + 13 矩阵 + fuzz 20k + spec 0.9 附录 B + CI 步骤 11 | 残余仅 TinyGo/OPA 互操作（需外部工具链） | — |
| 8 | ~~19 残余 · 生态一致性~~ **已完成（`P19-RESULTS.md`）** | P2 | Rust SDK + Rust 服务端、ProtoJson 官方对照 7 用例、四语能力对等表、**官方 MCP TS SDK / A2A JS SDK 各 7/7**（修 Agent Card `preferredTransport` 缺陷） | 残余仅 Go/TS 第三服务端（非 GA 门槛，按需） | — |

**建议启动顺序（2026-12-26 夜更新）**：**1 + 2 并行启动**（GA-24 真人复验 + 14 天真实影子流量都是「等人/等日历」的项，越早越好）；本机与 bench-host 可闭环项至此**全部收尾**（主题 11–19 中 14/16/17 完成、15 部分残留、18 直连+延迟复测完成、19 除 Go/TS 第三服务端外完成；P1–P8/P11–P13 bench-host 复核全部完成）；**3 · 16 残余（跨副本/KMS）** 与 **6 · 18 残余（ZK/Nacos/流式反向桥）** 视外部存储/组件可得性插入；**8 · 19 残余（Go/TS 第三服务端）** 可按需做。`p4-results/PENDING-147.md` 仅剩 P9/P10 影子流量。

> 本轮不新增「HTTP/3 传输实现」为 GA 前置：`dubbox-transport-h3` 已固化附录 A 映射契约，QUIC/QPACK 需独立依赖与真实 h3 对端互通数据，列为主题 19 之后的独立课题。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: b9267d14-dd27-41a7-875d-d2b1bff97505:c7d6091b-1066-4050-865c-fa9e3053b49f
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: b9267d14-dd27-41a7-875d-d2b1bff97505:c7d6091b-1066-4050-865c-fa9e3053b49f
  ReservedCode2: ""

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 0c14edda-972a-4d0c-a0a9-85f9fd290ba5:10d1b251-144c-46ad-9265-4b883bfc95c4
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 0c14edda-972a-4d0c-a0a9-85f9fd290ba5:10d1b251-144c-46ad-9265-4b883bfc95c4
  ReservedCode2: ""
---
