# 后续研究方向（10 个主题）

依据：截至 2026-12-24（`5885c27`）的实测数据与代码现状；**状态列已更新至 2026-12-26 夜**（bench-host 复核 `P20-RESULTS.md`、真实 Istio 联调 `P21-RESULTS.md`、主题 14–19 收尾 `P14`–`P19`）。每个主题给出「现状依据 / 要回答的问题 / 做法 / 验收标准 / 成本与风险」，优先级按「对结论影响 × 可闭环程度」排序。

## 总览

| # | 主题 | 优先级 | 现状锚点 | 预计产出 | 状态 |
|---|---|---|---|---|---|
| 1 | 大包响应拷贝路径优化 | P0 | 256 KiB seq mean 487.2 vs Dubbo 417.3 µs（+16.8%）、p50 +24.8% | 内核改动 + 基准刷新 | **已处理（2026-12-24）**：mean 451.7 vs 418.1（+8.0%，未达 ≤417）、p99 −15.4%、64 B 无回归；见 `p3-results/P3-RESULTS.md` |
| 2 | HTTP/2 发送流控与多路复用公平性 | P0 | 服务端忽略 `WINDOW_UPDATE`；实测到 1 MiB 可通，但无窗口管理 | 流控实现 + 对照实验 | **已处理**：连接/流级窗口 + 轮转调度；gRPC-Java/Go 1.66.0 对端全 PASS；`FlowControlTest` 4 用例 |
| 3 | 全双工流式与取消/超时语义 | P0 | 现为 half-duplex bidi，无 client-stream、无 RST_STREAM 取消语义 | 内核 + 三语言 SDK + conformance 用例 | **已处理**：`DuplexStreamHandler` + RST_STREAM(CANCEL)/grpc-timeout；cases.json 21；吞吐 92–103% grpc-java；取消释放 1.9–3 ms |
| 4 | 跨机 RTT 与 TLS 公平基准 | P1 | 现有对照同机 loopback、Dubbo 明文（对 Dubbox 不利但只测了一种网络） | netem 曲线 + 归因报告 | **已处理（2026-12-24/25）**：本机 `DelayProxy`+Dubbo TLS 等效闭环（§1）+ bench-host `tc netem`+同 CA mTLS 公平基准（§4），同 TLS 下 Dubbox 全面领先；见 `p4-results/P4-RESULTS.md`、`p4-results/PENDING-147.md` |
| 5 | 治理热路径开销与策略评估点 | P1 | 治理/遥测/ledger 开启后的 p99 增量未量化 | 开销基线 + 优化 + OPA/Cedar 评估点 | **已处理（2026-12-24/25）**：本机 8 配置成本表（§2）+ bench-host 8 档开关矩阵与热路径优化（§8），`all-async` seq p99 −3.3%/−1.6% 达 ≤5%；`PolicyEngine` 快照/本地 YAML/OPA/Cedar；P20 复核（`P20-RESULTS.md` §2）：seq p99 +3.0% 达标、conc8 p99 +9.8% 记残留；见 `p5-results/P5-RESULTS.md` |
| 6 | 真实控制面联调（Envoy/Istio）与影子流量自动化 | P1 | **联调部分已完成（2026-12-26）**：kind + Istio 1.24.2 上 delta ADS/EDS 通、修 2 处口径、Istio 不下发自定义 `DubboxPolicy`（见 `P21-RESULTS.md`）；影子流量仍待真实业务样本（脚手架 `shadow/` + `scripts/nightly.sh` 就绪） | 联调脚本 + 演练报告 | 联调完成；影子流量待样本 |
| 7 | Dubbo 3.3 Triple 直连桥 | P1 | 现桥走 Dubbo 2.7 `GenericService.$invoke`；3.3 错误体无 `ErrorInfo` | 新桥实现 + 错误码矩阵 | **已处理（2026-12-25/26）**：新可选模块 `dubbox-bridge-dubbo-triple`（schema 驱动 JSON↔protobuf + `GrpcH2Client` + 结构化错误矩阵 16 条）；真实 3.3.8 provider 直连通过 + 真实 3.3.8 consumer 反向（`P18-RESULTS.md`）；延迟验收 **bench-host 复核达标**（`P20-RESULTS.md` §4：handler 16 KiB mean −33.7% / p50 −34.4%，4 KiB mean −31.1%）；见 `p7-results/P7-RESULTS.md` |
| 8 | WASM 策略沙箱生产化 | P2 | 手写解释器仅 i32 子集（if/else/call），无 loop/memory/gas | 解释器扩展 + 工具链互操作 | **已处理（2026-12-25）**：控制流 block/loop/br/br_table、线性内存 data/load/store/grow、i64、global、导入函数 + 只读宿主 ABI、燃料预算 100k 步（死循环截断失败关闭）、SHA-256 解析缓存；真实 Rust wasm32 策略模块 allow/deny + 宿主 ABI 判定；单次判定 76–211 ns（<1 µs）；新增 14 测试；见 `p8-results/P8-RESULTS.md` |
| 9 | 三语言 SDK 差分测试与 wire fuzz | P2 | 三语言同跑 17 用例；无随机/属性测试 | 差分 fuzz 套件 + CI 门禁 | **已处理（2026-12-24/25）**：wire fuzz 1000 例 0 差异（§1–§7，修复 6 类容错缺陷）+ 信封 fuzz 1000 例 0 差异（修复 HTTP/2 头值合法性）；CI 步骤 7/8（当时 6/7，P13 在步骤 2 插入 compliance）；见 `p5-results/P5-RESULTS.md`、`p9-results/P9-RESULTS.md` |
| 10 | 冷启动 / 体积 / 内存与 native-image | P2 | 启动 2–3 ms vs Dubbo ~450 ms；未测 RSS/镜像体积/AOT | 裁剪与 AOT 实验报告 | **已处理（2026-12-25/26）**：本机五形态对比（JVM G1/ZGC/Serial、jlink 32 MB、native-image 30.9 MB）；native-image 启动 30 ms（wall 47.8）、RSS 99 MB、64 B p99 −53%，但 256 KiB p99 +330%（无 AES-GCM 硬件加速）→ 负结论；**bench-host Linux/x86 复核**（`P20-RESULTS.md` §5）：默认 `-march=compatibility` 同样退化 +713%，`-march=native` 后 968 µs 持平 JVM、启动 9.9 ms、RSS 99.7 MB → 生产必须显式 `-march=native`；见 `p10-results/P10-RESULTS.md` |

---

## 1. 大包响应拷贝路径优化（P0）— 已处理（结果见 `p3-results/P3-RESULTS.md` §1）

- **结果**：服务端 >16 KiB 分片直写、客户端按 `content-length` 精确分配、`BodyAcc` 预分配；256 KiB seq mean 487.2 → **451.7 µs**（p50 421.0 / p99 719.5），Dubbo 同轮 418.1 / 850.6；**mean ≤417 µs 未达成（+8.0%）**，JFR 归因客户端 JDK TLS 1.3 解密 ~33%（Dubbo 侧明文）；64 B 热路径无回归（seq p99 131.2、conc8 p99 289.1）。后续归入主题 4。

- **现状依据**：E6 v2 四档 payload 中，256 KiB sequential mean 487.2 µs（Dubbo 417.3，+16.8%）、p50 462.9 vs 371.0 µs（+24.8%）；但 p99 800.0 vs 841.4 µs 仍优，concurrent8 p99 2783.6 vs 3990.2 µs（−30.2%）。32 KiB 段 seq p50 也已出现 +12.1% 的交叉点。根因候选：`Writer.response` 把整个响应体拷入写缓冲（一次 `ensure` + `arraycopy`），随后经 TLS 整块写出；客户端 JDK HttpClient 读路径同样整包落地。
- **要回答的问题**：拷贝占 256 KiB 响应的多少时间？分片直写（HEADERS 后逐片 `arraycopy` + write，跳过整包缓冲）能回收多少？缓冲池化（ThreadLocal / 有界池）是否值得复杂度？
- **做法**：① 用 JFR/async-profiler 在 bench-host 上采 256 KiB 场景，定位 copy/TLS record/GC 占比；② 实现「大响应分片直写」路径（阈值如 >32 KiB 走直写，小响应保持单帧单次 write 的热路径）；③ 客户端侧复用读缓冲、避免 `ByteArrayOutputStream`。
- **验收**：256 KiB sequential mean ≤ Dubbo 3.3 同轮（≤417 µs），p99 仍 ≤ −20%；64 B 热路径零回归（p99 波动 <3%）；新增 >16 KiB 分片与直写路径测试。
- **成本与风险**：改动集中在 `H2Server.Writer`，风险是破坏现有「小响应单次 write」优化；需用 KernelBench + E6 v2 脚本回归。

## 2. HTTP/2 发送流控与多路复用公平性（P0）— 已处理（结果见 `p3-results/P3-RESULTS.md` §2）

- **结果**：连接级 + 流级发送窗口（初始 65535，`WINDOW_UPDATE` 增量，`SETTINGS_INITIAL_WINDOW_SIZE` 作用于已开流）；`OutStream` 队列 + `ready` 轮转 + 惰性写线程；gRPC-Java 1.66.0 与 gRPC-Go 1.66.0 对 256 KiB / 1 MiB / 4 MiB × unary/client-stream/server-stream/full-duplex + deadline 全部 PASS（`experiments/p3-grpc-interop/`、`p3-results/interop-*.txt`）；`FlowControlTest` 4 用例。

- **现状依据**：`H2Server` 对 `WINDOW_UPDATE` 直接忽略（P0 不做发送流控），实测 32 KiB–1 MiB 均能通（JDK HttpClient 消费快），但这是对端宽容而非协议正确；多路并发下大响应流可能挤占同连接小请求（无 per-stream 配额）。
- **要回答的问题**：在慢消费者 / 小窗口对端（如 gRPC-Go 默认 64 KiB 连接窗口）下会不会断流？如何在不牺牲小包热路径的前提下做发送窗口记账与分片调度？
- **做法**：① 引入连接级 + 流级发送窗口（初始 65535，收 `WINDOW_UPDATE` 增量，`SETTINGS_INITIAL_WINDOW_SIZE` 生效）；② 发送队列按流轮转，避免单流饿死；③ 用 grpc-go / grpc-java 客户端做对端验证。
- **验收**：与 gRPC-Go、gRPC-Java 客户端各跑 256 KiB / 1 MiB / 4 MiB 流式与大包 unary 全部通过；小包 64 B 的 sequential/concurrent8 无回归；新增窗口耗尽-恢复单测。
- **成本与风险**：需要改连接读写循环（当前同步阻塞模型），是内核最大的一处结构性改动；建议先做「大响应直写 + 窗口记账」最小闭环，再考虑异步写。

## 3. 全双工流式与取消/超时语义（P0）— 已处理（结果见 `p3-results/P3-RESULTS.md` §3）

- **结果**：`DuplexStreamHandler` 生命周期 + `StreamState` 状态机；`RST_STREAM(CANCEL)` 取消传播、`grpc-timeout` 与 `dubbox-deadline` 统一、`DEADLINE_EXCEEDED(4)` trailers、服务端提前结束 `RST_STREAM(NO_ERROR)`；Go/TS `ClientStream`；`cases.json` 21 用例（+4）；Java 160/160、Go 23/23、TS 28/28；流式吞吐 4 KiB 93.8% / 64 KiB 92.0% / 1 MiB 102.8% grpc-java；取消释放 1.9–3 ms。

- **现状依据**：P2.7 的 bidi 是 half-duplex（客户端多帧 → 服务端逐条回显），无 client-stream、无 full-duplex、无 `RST_STREAM`/`grpc-timeout` 取消传播、无流级背压；conformance 只覆盖 server-stream 3 帧与 bidi 回显。
- **要回答的问题**：在同步阻塞读写模型下能否支持 full-duplex（独立读/写线程或 NIO）？取消如何传播到 handler（`StreamSink` 中断、资源释放、trailers `grpc-status: 1`）？超时如何与 `dubbox-deadline` 统一？
- **做法**：① 定义 `StreamHandler` 生命周期（`onMessage`/`onHalfClose`/`onCancel`）与流状态机；② H2Server 支持 `RST_STREAM(CANCEL)` 与 `grpc-timeout`；③ Go/TS SDK 加 `ClientStream`、取消 API；④ conformance 新增 4–6 用例（client-stream、full-duplex、cancel、deadline）。
- **验收**：三语言 conformance 新增用例全绿；流式吞吐 ≥ 同轮 grpc-java 的 80%（同机同轮）；取消后 100 ms 内服务端释放流资源（可观测）。
- **成本与风险**：涉及 SDK 与内核协议面，工作量最大；建议与主题 2 的窗口管理合并设计。

## 4. 跨机 RTT 与 TLS 公平基准（P1）— 已处理（结果见 `p4-results/P4-RESULTS.md`）

- **结果**：bench-host 上 `tc netem` 注入额外 RTT 0.1 / 1 / 10 ms，统一 CA mTLS 证书（SAN 覆盖双机 IP），3 payload（64 / 4096 / 262144 B）× 3 实现 × 2 场景 × 3 轮，216 行 JSONL 在 `p4-results/`。**同 TLS 下 Dubbox 全面领先**：0.1 ms 256 KiB seq mean 594.4 vs Dubbo mTLS 871.2（−31.8%）、64 B seq 208.2 vs 418.1（−50.2%）；1 ms 256 KiB seq 1609.5 vs 1970.8（−18.3%）；10 ms RTT seq 三者收敛至 ~10.7–11.5 ms（RTT 主导）。观察项：10 ms `netem` concurrent8 Dubbox p99 67–134 ms 尖刺，与 payload 无关，指向排队/调度，需真实跨机复核。P3 主题 1「Dubbo 明文 vs Dubbox mTLS 不可比」已闭环。本机等效路径（`DelayProxy` + Dubbo 3.3.8 Triple TLS）见 `p4-results/P4-RESULTS.md` §1–§3，两条路径结论同向。

- **现状依据**：E6 v1/v2 均为同机 loopback、Dubbo 侧明文；差距（64 B seq mean −44%）对 Dubbox 不利，但无法回答「跨机 RTT 10 ms 时差异还剩多少」「Dubbo 开 TLS 后差距如何」。
- **要回答的问题**：RTT 0.1 / 1 / 10 ms 下两者 mean/p99 如何变化？TLS 握手摊销（长连接）对两者的影响？连接池大小（pool=1/4/8）敏感性？
- **做法**：① 两台 LAN 主机用 `tc netem` 注入 RTT 与 0.1% 丢包；② Dubbo 侧开 `ssl-enabled` + 自签证书；③ 矩阵：{RTT 3 档} × {TLS 2 档} × {payload 3 档}，各 3 轮；④ 结果写 `experiments/e6-dubbo-perf/`。
- **验收**：给出 RTT 曲线与归因（序列化、framing、TLS record、调度各占多少）；结论在 README 与 index 同步。
- **成本与风险**：需要第二台测试机（bench-host 与另一台）；netem 需要 root（bench-host 有）。

## 5. 治理热路径开销与策略评估点（P1）— 已处理（结果见 `p5-results/P5-RESULTS.md`）

- **结果**：8 档开关 × 2 payload × 2 场景 × 3 轮（96 行，`p5-results/gov-bench.jsonl`）。同步 sink 是主要成本（`ledger` / `telemetry` sequential p99 +11~25%）；经异步批量账本、采样遥测、惰性 SHA-256、ThreadLocal Builder、`Map.of` 属性、无锁 `RetryBudget` 优化后，**`all-async` 全开 sequential p99 增量 −3.3%（64 B）/ −1.6%（4096 B），达成 ≤5%**；`PolicyEngine` SPI + Local YAML / OPA / Cedar 三实现与单测齐备。观察项：`all-async` 64 B concurrent8 p99 +10.5%（8 路下队列锁竞争与后台写线程 CPU 争用）。本机 8 配置成本表（`policy` +0.8%、`telemetry` +2.9%、`interceptor` +2.2%、`ledger` +16.9%）见 `p5-results/P5-RESULTS.md` §2，两条路径均指向 ledger 为主要成本。

- **现状依据**：KernelBench 走无策略源路径（`policySource == null`），治理/遥测/ledger 开启后的开销从未量化；P2.9 WASM 拦截器每调用做 3 次 fnv1a + 解释执行，开销未知。
- **要回答的问题**：开启 PolicySource + OTel + ledger + 拦截器后 p99 增量多少？信封校验/哈希/JSON 序列化哪项最贵？哪些可采样/批量/异步化？OPA/Cedar 评估点放在哪一层？
- **做法**：① 新建 `GovernanceBench`（同 KernelBench 口径，打开策略/遥测/ledger 开关矩阵）；② 逐项开关定位成本；③ 优化候选：ledger 批量异步落盘、telemetry 采样、信封校验零拷贝；④ 预留 `PolicyEngine` SPI（本地 YAML / OPA / Cedar 三种实现）。
- **验收**：全开状态下 sequential p99 增量 ≤5%（相对无治理基线）；给出逐项开关成本表；新增策略引擎 SPI 单测。
- **成本与风险**：低风险；需注意 benchmark 与治理测试都改 `ConformanceServer` 时避免互相污染。

## 6. 真实控制面联调（Envoy/Istio）与影子流量自动化（P1）— 联调已处理（`P21-RESULTS.md`），影子待业务样本

- **结果（2026-12-26，`P21-RESULTS.md`）**：bench-host 上 kind + istioctl 1.24.2 minimal；`XdsEndpointClient` 连真实 istiod（delta ADS :15010）拿到 EDS 端点 `https://10.244.0.6:8080`（acks=1 nacks=0）；修 2 处真实口径（EDS 资源名=Istio cluster 名、`system_version_info` 非数字时间戳串）；删 EndpointSlice → 空 localities（1→0→1）；**Istio 不能下发自定义 `DubboxPolicy`**（回 `removed=[default]`，客户端保 LKG）→ 需独立控制面；E5 四项演练 Go 控制面全通过。影子流量脚手架 `shadow/` + `scripts/nightly.sh` 已就绪，缺真实业务样本。
- **现状依据**：xDS 客户端只对自写控制面（Go `controlplane-eds`）演练过；真实 Envoy/Istio 的 delta ADS 行为（nonce、TTL、资源版本、NACK 细节）未验证。影子流量只有离线等效演练（15 s × 100 QPS、1,501 请求、0 不一致）。
- **要回答的问题**：Istio 的 `EnvoyFilter`/`WorkloadEntry` 能否直接下发 `DubboxPolicy`/`ClusterLoadAssignment`？与真实控制面断连/重连/版本回退行为是否一致？影子流量如何做成可重复的 CI 任务？
- **做法**：① 在 bench-host 上起 kind/k3s + Istio，注册自定义 xDS type URL；② 用真实服务做 24h 影子（回放录制的生产流量样本，至少 3 个服务）；③ 把离线演练脚本化为 `experiments/shadow-drill/run.sh` 并接入 CI（可选 nightly）。
- **验收**：Istio 下 v1→v2 热更新 / stale NACK / removed 清空 / 控制面 `kill -9` fail-static 四项演练通过；影子差异率 0 且有报告。
- **成本与风险**：需要集群环境与真实服务样本；外部依赖最多，但这是 P1 退出条件的唯一缺口。

## 7. Dubbo 3.3 Triple 直连桥（P1）— 已处理（结果见 `p7-results/P7-RESULTS.md`）

- **结果**：新增可选模块 `dubbox-bridge-dubbo-triple`（`TripleBridge` + `ProtoSchema`/`ProtoJson`（JSON↔`DynamicMessage`）+ `GrpcTripleClient` + `TripleErrors` + CLI），**不依赖 Dubbo 客户端 / Netty**（唯一新依赖 `protobuf-java`）；内核新增 `dev.dubbox.transport.GrpcH2Client`（h2c 轻量 unary gRPC 兼容客户端，复用 Hpack）。错误矩阵 16 条全覆盖并测试（gRPC 3/4/5/7/8/12/13/14/16/2/1/其它 + 超时/传输/坏响应 → `DUBBOX_*`；Dubbo 3.3 业务异常实测为 grpc 2 UNKNOWN、未知方法 12 UNIMPLEMENTED、trailers-only）；**真实 Dubbo 3.3.8 Triple provider 直连通过**（echo / 业务异常 / 未知方法 / mTLS H2Server 桥端点），新增 14 测试。基准（本机 M4 / JDK 25，Dubbo 2.7.18 泛化 vs 3.3.8 Triple，同机同轮，payload 64/4096/16384 B）：handler 级 16 KiB **p50 −32.3%（复测 −31.2%）、mean −24.2%（复测 −26.1%）**；4 KiB mean −20.9% / p50 −22.7%；64 B 持平（±10% 噪声内）。**延迟验收「≥30%」部分达成**（p50 达标、mean 未达；小包被 loopback 往返主导，2.7 单 String 泛化成本本就不高）。bench-host 复核（3.3.8-SNAPSHOT / JDK 21）见 PENDING-147 P6。

- **现状依据**：`dubbox-bridge-dubbo` 走 Dubbo 2.7.18 `GenericService.$invoke`，8 个测试含真实 2.7 provider；E3 实验暴露 3.3 的错误体无 `ErrorInfo`、JSON 状态码与 gRPC 码分叉。
- **要回答的问题**：桥直接调 Dubbo 3.3 Triple（gRPC 兼容形态）能否去掉 2.7 泛化层的序列化开销？3.3 的 `tri://` 服务端错误体如何映射到 `DUBBOX_*` 结构化错误？双向（Dubbo 调 Dubbox）是否对称？
- **做法**：① 新增 `TripleBridge`（JSON → Triple protobuf 或 DynamicMessage），保留 2.7 泛化作为回退；② 建错误码矩阵（gRPC code / Dubbo biz exception / timeout / transport → `DUBBOX_*`）；③ 与主题 4 共用 3.3 测试服务。
- **验收**：桥接延迟相对 2.7 泛化下降 ≥30%（同机同轮）◐（16 KiB p50 达标、mean −26%）；错误码矩阵 100% 覆盖并测试 ✔；真实 3.3 provider 直连通过 ✔。
- **成本与风险**：不需要 Dubbo 3.3 triple client / Netty（gRPC 兼容线格式 + Dubbox 自己的 h2 客户端即可）；`GrpcH2Client` 为原型级（仅 h2c unary，>32 KiB 回落 JDK HttpClient）；JSON↔protobuf 为 proto3 子集。

## 8. WASM 策略沙箱生产化（P2）— 已处理（结果见 `p8-results/P8-RESULTS.md`）

- **结果**：`WasmModule` 262 → 1240 行（零第三方依赖）：解析/编译期建立跳转表并校验全部指令（不支持即拒绝）；指令集补齐 `block/loop/if/else/br/br_if/br_table/return/call/select`、线性内存（memory/data 段、i32/i64 load/store、memory.size/grow，上限 256 页）、`i64`、`global`、符号扩展/wrap、无符号比较/乘除移位；导入函数表 + 宿主只读 ABI（`dubbox.method_len/byte`、`principal_len/byte`、`header_count/len/byte`，按字节读、不拷贝进 guest 内存）；每次 invoke 燃料预算（默认 100,000 步，可配）+ 调用深度 64，死循环抛 `FuelExhaustedException` → `DUBBOX_INTERNAL`；`parseCached` 按 SHA-256 缓存解析产物。**真实 Rust `wasm32-unknown-unknown` 策略模块** 2 个（`policy_body.wasm` 322 B / `policy_host.wasm` 575 B，源码 `experiments/wasm-policy/`）互操作通过：allow/deny 判定 + 宿主 ABI 导入决策。单次判定 75.8 ns（合成）/ 93.2 ns（Rust 策略）/ 211.3 ns（走宿主 ABI）→ **< 1 µs 达标**。新增 14 测试（模块 21 全绿）。

- **现状依据**：`dubbox-wasm-interceptor`（322 行）手写解析 + i32 栈式解释器，仅支持 if/else/call；不支持 loop/block/br/memory/浮点/导入函数；无指令预算，恶意模块可死循环。
- **要回答的问题**：如何在不引入第三方依赖的前提下补齐控制流与线性内存？宿主 ABI 如何暴露 headers/principal/policy（只读视图 vs 拷贝）？gas 计量与 AOT 缓存如何做？
- **做法**：① 解释器补 `block/loop/br/br_if/return`、线性内存（1 页起）、`i64`、导入函数表；② 指令计数上限（如 100k 步/调用）+ 超限失败关闭；③ 与 TinyGo / Rust `wasm32-unknown-unknown` 产物互操作测试；④ 解析结果缓存按模块哈希。
- **验收**：能加载真实 Rust/TinyGo 策略模块并做 allow/deny 判定 ✔（Rust；TinyGo 未测）；单次判定 <1 µs ✔（76–211 ns）；死循环模块被预算截断 ✔；新增 10+ 测试 ✔（14）。
- **成本与风险**：解释器复杂度上升（1240 行）；线性内存/global 为模块实例状态（策略模块须无状态）；不支持 f32/f64、table/call_indirect、bulk-memory/reference-types（解析期拒绝，失败关闭）。

## 9. 三语言 SDK 差分测试与 wire fuzz（P2）— 已处理（结果见 `p9-results/P9-RESULTS.md`）

- **结果**：两套互补差分 fuzz 均 1000 例 0 差异。① **信封 fuzz**（`p9-results/P9-RESULTS.md`）：固定种子 1000 例（`ok=645, error=355, diffs=0`），发现并修复 HTTP/2 头值 CR/LF/NUL/非 ASCII 三语言口径分叉（统一 RFC 9113 §8.2.1 严格 ASCII `0x09`、`0x20–0x7e`），固化为 `cases.json` 第 22 用例 `wire_ctrl_char_rejected`。② **wire fuzz**（`p5-results/P5-RESULTS.md` §1–§7）：`spec/conformance/wire_fuzz.py` 三语言 0 差异 + 规范 §4.4.1 容错读取，修复 Java 449/1000 未受检异常、Go fail-open 等 6 类缺陷，H2Server 200 连接 wire fuzz。`scripts/ci.sh` 步骤 6/7 双门禁（PR 50 例、nightly 1000 例）。

- **现状依据**：Java/Go/TS 三语言跑同一 `cases.json` 17 用例（各 19 测试），但夹具是手写固定样本；无随机化、无属性测试、无跨语言差分。
- **要回答的问题**：随机 header 顺序/分片/大小写/重复头/超长值下三语言行为是否一致？HPACK 解码（服务端 Hpack.java 手写）对畸形输入是否健壮？边界值（0 字节 body、最大头表、非法 gRPC 帧长度）谁先崩？
- **做法**：① 写 `spec/conformance/fuzz.py` 生成随机合法/非法信封与帧（种子固定，可复现）；② 三语言各自跑同一批随机用例并输出规范化结果 JSON，做三方 diff；③ 把高价值种子固化为 `cases.json` 新用例；④ 接入 CI（nightly 跑 1000 例，PR 跑 50 例）。
- **验收**：三语言在 1000 随机用例上 0 差异；至少发现并修复 1 个真实边界缺陷；CI 新增 fuzz 步骤。
- **成本与风险**：低风险；收益是可长期防回归的测试资产。

## 10. 冷启动 / 体积 / 内存与 native-image（P2）— 已处理（结果见 `p10-results/P10-RESULTS.md`）

- **结果**：本机 M4 / Zulu 25.0.3 / Oracle GraalVM 25.0.4 native-image，五形态矩阵（每形态 2 轮，`experiments/e7-coldstart/run.sh`）：JVM G1/ZGC/Serial（ready wall 142/170/155 ms、RSS 149/270/126 MB）、jlink 32 MB 运行时（186 ms / 153 MB / 延迟持平）、**native-image 30.9 MB**（构建 43.6 s；ready wall **47.8 ms**、进程内 30 ms、RSS **99 MB**）。**验收拆分**：启动 <50 ms ✔（wall 39.3/56.2 ms 贴线；进程内 23–37 ms）；p99 退化 ≤20% ◐——64 B p99 164 vs 346 µs（−53%，更好），**256 KiB p99 7872 vs 1756 µs（+330%，不达标）**。归因：native-image 在该平台无 TLS AES-GCM 硬件加速（对照：JVM `-XX:-UseAES` 让 256 KiB mean 735 → 3010 µs，+4.1×；native 7.5 ms 同向）。**结论：mTLS 默认开 + 大包场景不建议 native-image**；小包/启动敏感场景有收益；jlink 只省体积。bench-host（Linux/x86）AES 加速与 native-image 复核 pending。

- **现状依据**：启动到 READY 2–3 ms vs Dubbo 3.3 ~450 ms（E6 v2）；但未测 RSS、jar 体积、镜像大小，也未尝试 GraalVM native-image / AOT / jlink。
- **要回答的问题**：native-image 后启动能到 sub-ms 吗？TLS（JDK SSLContext + mTLS）在 native-image 下的反射/安全提供者配置成本多大？内核 0 第三方依赖（除可选模块）对镜像裁剪的帮助有多大？
- **做法**：① 度量矩阵：JVM（G1/ZGC/Serial）、jlink 裁剪运行时、native-image（含 `--enable-https` 与证书资源）；② 记录启动、RSS、二进制体积、p99（小包/大包）；③ 输出 `experiments/e7-coldstart/` 与结论。
- **验收**：三形态对比表 ✔；native-image 启动 <50 ms ✔（进程内 30 ms / wall 47.8 ms）且 p99 退化 ≤20% ◐（64 B −53%、256 KiB +330%）；可复现脚本 ✔。
- **成本与风险**：native-image 在该平台没有 AES-GCM 硬件加速（大包退化 4–10×）；构建 43.6 s / 峰值 RSS 2.47 GB；GraalVM 25 需单独安装（本机下载 324 MB 到 `/tmp/gvm`）。

## 建议执行顺序

> 进度（2026-12-26 夜）：**1–10 主题全部处理完毕**（1/2/3 `p3-results/`；4/5 `p4-results/`、`p5-results/` + P20 复核；6 联调 `P21-RESULTS.md`（影子待业务样本）；7/8/10 `p7`/`p8`/`p10` + P20 复核；9 `p9-results/`）。bench-host 待办 `p4-results/PENDING-147.md` 除 P9/P10 外全部闭环；无阻塞项。

1. **先做 1 + 2（一起设计）**：大包直写与发送流控共用 `Writer` 改造，一次回归 KernelBench + E6 v2。
2. **再做 3**：流式语义是内核协议面最后一块短板，做完 conformance 可扩到 21+ 用例。
3. **并行 4 / 5 / 9**：4 需要第二台机器，5 与 9 都在本机可闭环，适合穿插。
4. **6 / 7 依赖外部环境**（集群、真实服务样本、Dubbo 3.3 测试服务），可与内部主题并行推进。
5. **8 / 10** 探索性，允许负结论。
