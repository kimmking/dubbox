# 04 · 性能测试结果：方法与全部实测（重点：对比 Dubbo 3.3.8）

> 本篇汇总从先行实验 E2 到主题 14 / 15 与 bench-host 复核（P20/P21）的全部性能实测。**每个数字都带口径**（机器、JDK、TLS 状态、负载、轮次）。  
> 特别提示：Dubbox 默认 mTLS，而早期对照的 Dubbo 3.3 是明文——这是**对 Dubbox 不利的保守口径**；后文 P4 用同 CA mTLS 与跨机 RTT 补齐了公平对照。  
> 原始输出位置见各节引用；复现入口见 §4.14。

## 4.1 基准原则与口径

| 原则 | 做法 | 为什么 |
|---|---|---|
| 同机同轮 | 被测两端在**同一台机器、同一轮次**交替测量；对照（grpc-java / Dubbo 3.3）每轮同测 | 消除轮次间机器噪声；p99 尾部对背景负载敏感（E2 首轮与次轮 grpc 并发 p99 差 ~20%） |
| 多轮中位 | 3 轮取中位（个别标 8 轮 / 9 轮 / 2 pass 交替中位） | p99 与小包绝对值波动大，单轮不可作结论 |
| 写明运行时 | 每个基准记录 JDK 发行版/版本与 `-XX:+PrintFlagsFinal` 的 `UseAES` | AES-GCM 硬件加速有无可让 256 KiB 差 **13×**（Zulu 17 `UseAES=false` 6.69 ms vs Java 25 0.52 ms） |
| 独立 JVM | 每个配置/变体启动独立进程（GovernanceBench 等） | 避免先跑的配置吃 JIT 预热 |
| 预热充分 | KernelBench 预热 3000 次；GovernanceBench 同口径 | E2 实证 100 次预热不足以让 JDK HttpClient 路径 JIT 完全优化 |
| 公平 TLS | 主对照用**同 TLS**（都 mTLS 或都明文）；"mTLS vs 明文"作为附注并明确标注 | P3 未达标归因 R1：口径不对称是 256 KiB 差距主因 |
| 网络维度 | loopback（RTT≈0）+ `DelayProxy` 用户态延迟 + bench-host `tc netem` 0.1/1/10 ms 额外 RTT | 零 RTT 同机差距在真实跨机高 RTT 下会被网络延迟稀释 |
| 负载定义 | 68 B protobuf 回显（wire ≈ 68 B）；sequential（单连接顺序）+ concurrent8（8 线程）；大包 payload 64 B / 4 KiB / 32 KiB / 256 KiB | 与 KernelBench / E6 同口径 |

**吞吐口径提醒**：P2.10 之前记录的 concurrent8 吞吐（Dubbox ~8.4k–9.0k rps vs grpc ~69k–73k rps）**不可直接对比**——两侧 bench 客户端并发模型不同（grpc 客户端 8 线程在途 ≈8；Dubbox KernelBench concurrent8 由 Little 定律 `rps × mean ≈ 1` 可知在途 ≈1，8 worker 经连接池轮转）。该阶段验收口径是 p99，不是吞吐。引用吞吐时必须同时说明客户端模型。

## 4.2 测试环境

| 环境 | 配置 | 用于 |
|---|---|---|
| 远程 Linux 测试机 bench-host | Linux x86_64，32 核，Java 21.0.13（默认）/ Java 17，Maven 3.8.7 | E2、P0、P1、E6、P2.10、P3、P4、P5 各段 |
| 本机 macOS | Apple M4（8 核 / 16 GB），Zulu JDK 25.0.3（`UseAES=true`）/ Zulu JDK 17.0.19（`UseAES=false`） | P4 本机段、P7、P8、P10、P3 本地归因 |
| Dubbo 对照版本 | E6 v1：本地 `3.3` 分支 `4a3c652f29`（3.3.8-SNAPSHOT）；E6 v2：`origin/3.3` `0d6665ec23`（+52 提交）；P4/P7：Maven Central **3.3.8 release**；P7 测试基线另含 Dubbo 2.7.18 | 见各节 |

> bench-host 在 2026-12-24 晚至 12-25 期间一度不可达；2026-12-26 恢复后已完成全部 pending 复核（`../P20-RESULTS.md`），并与主题 14/15/18 复核合并。下文中「待 bench-host 复核」的历史表述已由 §4.12 / §4.13 的复核记录取代。

## 4.3 与 Dubbo 3.3.8 的对比总览（核心）

### 4.3.1 四次对照实验及其版本

| 轮次 | 时间 / 环境 | Dubbo 版本与状态 | Dubbox 状态 | 结果落点 |
|---|---|---|---|---|
| E6 v1 | 2026-12-23，bench-host / Java 21.0.13 | 3.3 分支 HEAD `4a3c652f29`（3.3.8-SNAPSHOT），Triple **明文** | `main` @ `d14197a`，H2Server mTLS | `../experiments/e6-dubbo-perf/RESULTS.md` §1–§4 |
| E6 v2 + P3 复测 | 2026-12-24，bench-host / Java 21.0.13 | `origin/3.3` `0d6665ec23`，Triple **明文** | E6 v2 基线 → P3 分片直写/流控后 | `../experiments/e6-dubbo-perf/RESULTS.md` §5；`../p3-results/P3-RESULTS.md` |
| P4 本机公平段 | 2026-12-24，本机 M4 / Java 25.0.3 | **3.3.8 release**；明文与 TLS 各一档 | mTLS | `../p4-results/P4-RESULTS.md` §1 |
| P4 bench-host 公平段 | 2026-12-25，bench-host / Java 21 | 3.3.8 Triple，明文与同 CA mTLS 各一档 | 同 CA mTLS | `../p4-results/P4-RESULTS.md` §4 |
| P7 错误/桥接实测 | 2026-12-25，本机 M4 / Java 25.0.3 | **3.3.8 release** Triple provider（对照 Dubbo 2.7.18 泛化桥） | `dubbox-bridge-dubbo-triple` | `../p7-results/P7-RESULTS.md` |

### 4.3.2 E6 v1：64 B 端到端（bench-host，3 轮中位）

被测对象：Dubbox `H2Server`（JDK `ServerSocket` + TLS 1.3 mTLS，ALPN h2）+ `HttpClientTransport`（JDK HttpClient HTTP/2，默认 4 连接池）；Dubbo `DubboBootstrap` + `ProtocolConfig(TRIPLE)`（Netty 4.2 port-unification，明文）+ `ReferenceConfig` 直连 `tri://`（`retries=0`）。契约：`dubbox.bench.v1.Bench/Echo`（68 B 请求体回显）vs `EchoService/echo`（`EchoRequest{bytes payload=64B}`，wire ≈ 68 B）。

| 指标 | Dubbox（mTLS） | Dubbo 3.3（明文） | 差距（Dubbox 相对） |
|---|---|---|---|
| sequential mean | **45.6 µs**（45.6/49.0/45.3） | 83.7 µs（81.1/83.7/88.4） | **−45.5%**（快 1.84×） |
| sequential p50 | **30.6 µs** | 53.3 µs | −42.6% |
| sequential p99 | **137.9 µs** | 317.1 µs | **−56.5%**（快 2.30×） |
| concurrent8 mean | **112.8 µs** | 158.1 µs | −28.7% |
| concurrent8 p50 | **93.8 µs** | 147.1 µs | −36.2% |
| concurrent8 p99 | **269.7 µs** | 403.3 µs | **−33.1%**（快 1.50×） |
| sequential rps | **21,919** | 11,943 | +83.5% |
| concurrent8 rps | **8,864** | 6,326 | +40.1% |
| 启动到 READY | **2–4 ms** | 441–454 ms | **约 150×** |

读法：**Dubbox 在默认开启 mTLS（双向证书校验）的情况下，仍比 Dubbo 3.3 明文更快**——因此这是对 Dubbox 不利的保守口径，差距是保守下限。两端均使用各自原生客户端（端到端栈），不是只测服务端 handler。

### 4.3.3 E6 v2：四档 payload（bench-host，3 轮中位，µs）

| payload | 场景 | 指标 | Dubbox（mTLS） | Dubbo 3.3（明文） | 差距 |
|---|---|---|---|---|---|
| 64 B | sequential | mean / p99 | **48.8 / 145.5** | 87.5 / 336.1 | −44.2% / −56.7% |
| 64 B | concurrent8 | mean / p99 | **109.1 / 284.1** | 173.0 / 432.0 | −36.9% / −34.2% |
| 4 KiB | sequential | mean / p99 | **53.8 / 147.2** | 86.8 / 349.7 | −38.0% / −57.9% |
| 4 KiB | concurrent8 | mean / p99 | **123.9 / 323.3** | 152.5 / 407.6 | −18.8% / −20.7% |
| 32 KiB | sequential | mean / p99 | **100.4 / 190.4** | 116.9 / 387.3 | −14.1% / −50.8% |
| 32 KiB | sequential | p50 | 90.1 | **80.4** | **+12.1%（Dubbox 慢）** |
| 32 KiB | concurrent8 | mean / p99 | **247.6 / 675.3** | 334.0 / 1039.8 | −25.9% / −35.1% |
| 256 KiB | sequential | mean / p50 | 487.2 / 462.9 | **417.3 / 371.0** | **+16.8% / +24.8%（Dubbox 慢）** |
| 256 KiB | sequential | p99 | **800.0** | 841.4 | −4.9% |
| 256 KiB | concurrent8 | mean / p99 | **1270.9 / 2783.6** | 1348.4 / 3990.2 | −5.7% / −30.2% |

启动到 READY：Dubbox 2–3 ms vs Dubbo 437–453 ms（4 档 × 3 轮）。  
与 E6 v1 相比两端同向 +5%~7%（同机同轮负载差异），相对差距无变化 → Dubbo 的 +52 个提交未改变本基准路径的相对性能。

**本轮顺带修复的缺陷**：32 KiB 首个调用即 `DUBBOX_UNAVAILABLE`——根因是 `H2Server.Writer.response()` 把响应体写成单个 DATA 帧，超过 HTTP/2 默认 max frame size 16384，JDK HttpClient 判 `FRAME_SIZE_ERROR` 断流。修复为按 16 KiB 分片、仅末帧 `END_STREAM`，`≤16 KiB` 保持单帧单 write 热路径；新增回归测试 `unaryResponseLargerThan16KiBIsFramed`。

### 4.3.4 P3 复测：大包路径优化后（bench-host，3 轮中位）

| payload | 场景 | 指标 | Dubbox（mTLS） | Dubbo 3.3（明文） | 差距 | 对比 E6 v2 |
|---|---|---|---|---|---|---|
| 64 B | sequential | mean / p50 / p99 | **49.2 / 38.9 / 131.2** | 基线 87.5 / — / 336.1 | 无回归 | mean +0.8%，p99 −9.8% |
| 64 B | concurrent8 | mean / p50 / p99 | **115.0 / 94.0 / 289.1** | 基线 173.0 / — / 432.0 | 无回归 | mean +5.4%，p99 +1.8% |
| 256 KiB | sequential | mean / p50 / p99 | 451.7 / 421.0 / **719.5** | **418.1 / 373.6** / 850.6 | +8.0% / +12.7% / **−15.4%** | mean −7.3%，p50 −9.0%，p99 −10.1% |
| 256 KiB | concurrent8 | mean / p50 / p99 | **1157.5 / 1027.6 / 2510.9** | 1362.2 / 1206.8 / 4142.7 | **−15.0%** / −14.9% / **−39.4%** | mean −8.9%，p99 −9.8% |
| 256 KiB | sequential | rps | 2,214 | 2,391 | −7.4% | — |

**结论**：P3-1 把 256 KiB sequential mean 从 487.2 → 451.7 µs（−7.3%）、conc8 p99 −39.4%；但「256 KiB seq mean ≤417 µs」与「p99 ≤ −20%」两项未达成（见 §4.3.6 归因与 §4.7 公平口径翻盘）。

### 4.3.5 同 TLS 公平口径：P4 本机 + bench-host 跨机 RTT

#### 本机 loopback（M4 / Java 25.0.3，3 轮中位，SEQ n=10000，CONC8 n=8×300）

| payload | 实现 | seq mean | seq p50 | seq p99 | conc8 mean | conc8 p99 |
|---|---|---|---|---|---|---|
| 64 B | **Dubbox mTLS** | **98.9** | 75.8 | **375.5** | **543.2** | **2028.6** |
| 64 B | Dubbo 3.3.8 明文 | 161.1 | 103.6 | 947.1 | 716.9 | 2706.6 |
| 64 B | Dubbo 3.3.8 TLS | 178.1 | 112.9 | 1077.5 | 1089.4 | 3481.5 |
| 256 KiB | **Dubbox mTLS** | **517.1** | **485.1** | **1000.2** | **2999.3** | **9863.1** |
| 256 KiB | Dubbo 3.3.8 明文 | **374.2** | **303.7** | 1411.3 | 4123.2 | 10930.2 |
| 256 KiB | Dubbo 3.3.8 TLS | 657.2 | 560.4 | 1869.3 | 6239.5 | 15830.6 |

读法：**同 TLS 下 Dubbox 全面领先**——64 B seq mean −44%（98.9 vs 178.1）、p99 −65%；256 KiB seq mean −21%（517.1 vs 657.2）、p99 −46%；256 KiB conc8 mean −52%、p99 −38%。对 Dubbo 明文，64 B 仍领先（98.9 vs 161.1），256 KiB seq mean 仍慢 38%（TLS 税，与 bench-host 的 +8% 同方向，幅度因 CPU 的 TLS 成本占比不同）。

#### bench-host `tc netem` + 同 CA mTLS（3 轮中位，216 行原始数据）

实验口径：bench-host 本机 loopback + `tc netem` 注入单向延迟 `d`（额外 RTT = 2d）：`d = 0.05 / 0.5 / 5 ms` ⇒ 额外 RTT 0.1 / 1 / 10 ms；统一 CA `/root/dubbox-p3/certs-p4`（SAN 覆盖 `localhost`、`127.0.0.1` 与两台测试机地址）；TLS 1.3 mTLS + ALPN h2；3 RTT × 3 payload × 3 实现 × 2 场景 × 3 轮。

**RTT 0.1 ms（额外）— sequential（mean / p50 / p99，µs）**

| payload | Dubbox mTLS | Dubbo 明文 | Dubbo mTLS |
|---|---|---|---|
| 64 B | **208.2 / 189.0 / 359.4** | 362.1 / 329.8 / 729.7 | 418.1 / 396.0 / 775.0 |
| 4096 B | **215.5 / 206.1 / 358.3** | 366.2 / 327.9 / 775.6 | 462.1 / 433.0 / 819.0 |
| 262144 B | **594.4 / 553.4 / 991.7** | 658.4 / 605.9 / 1329.3 | 871.2 / 806.2 / 1527.3 |

同 TLS（Dubbox mTLS vs Dubbo mTLS）：256 KiB sequential mean **−31.8%**（594.4 vs 871.2）、p99 **−35.1%**（991.7 vs 1527.3）；64 B sequential mean **−50.2%**（208.2 vs 418.1）。相对 Dubbo 明文 256 KiB sequential mean 仍 **−9.7%**——P3「同 TLS 下大包已反超」结论在 bench-host 上成立。concurrent8（摘要）：64 B mean/p99 432.3/841.4（Dubbox）vs 605.5/1359.8（明文）vs 803.2/2044.7（mTLS）；256 KiB 1720.6/4705.6 vs 2212.7/4661.6 vs 4064.0/10830.7。

**RTT 1 ms（额外）— sequential（mean / p50 / p99，µs）**

| payload | Dubbox mTLS | Dubbo 明文 | Dubbo mTLS |
|---|---|---|---|
| 64 B | **1119.5 / 1089.9 / 1314.3** | 1337.4 / 1319.0 / 1764.7 | 1399.5 / 1367.4 / 1844.2 |
| 4096 B | **1133.5 / 1114.7 / 1346.1** | 1364.5 / 1333.4 / 1942.7 | 1516.4 / 1471.8 / 2185.7 |
| 262144 B | **1609.5 / 1547.1 / 2059.4** | 1742.1 / 1656.5 / 2740.0 | 1970.8 / 1876.7 / 3231.9 |

同 TLS：256 KiB sequential mean **−18.3%**（1609.5 vs 1970.8）、p99 **−36.3%**（2059.4 vs 3231.9）；256 KiB concurrent8 mean **−47.3%**（2778.3 vs 5272.7）。

**RTT 10 ms（额外）— sequential（mean / p50 / p99，µs）**

| payload | Dubbox mTLS | Dubbo 明文 | Dubbo mTLS |
|---|---|---|---|
| 64 B | **10724.3 / 10693.4 / 11386.7** | 10824.5 / 10755.3 / 11676.4 | 10897.9 / 10827.8 / 11764.0 |
| 4096 B | **10716.6 / 10684.2 / 11263.6** | 10830.0 / 10758.4 / 12056.5 | 11039.9 / 10983.5 / 11920.7 |
| 262144 B | **10887.6 / 10841.9 / 11614.7** | 11241.3 / 11088.4 / 14019.3 | 11531.8 / 11328.6 / 15018.5 |

10 ms 档 sequential 三者 mean 收敛至 10.7–11.5 ms（额外 RTT 10 ms + 单次处理 ~0.7–1.5 ms），说明高 RTT 下框架差异被网络时延稀释；256 KiB sequential Dubbox 仍最优（p99 11.6 vs Dubbo mTLS 15.0 ms）。

**观察项（必须如实记录）**：10 ms RTT concurrent8 下 Dubbox p99 出现 67–134 ms 长尾（64 B 67,674.9 µs、4 KiB 67,225.2 µs、256 KiB 134,404.7 µs），p50 仅 10.3–11.4 ms；同轮 Dubbo 明文 p99 12.9–22.0 ms、Dubbo mTLS 12.3–33.5 ms。该尖刺与 payload 无关，指向 `tc netem` loopback 排队/调度或 JDK HttpClient 长 RTT 下的连接级队头阻塞/写线程调度；需真实跨机复核，暂不据此修改内核。

#### 归因（P4 §4.5）

| 因素 | 结论 |
|---|---|
| TLS 成本 | Dubbo 开 mTLS 相对自身明文：0.1 ms RTT 256 KiB seq mean 658.4 → 871.2（+32.3%），64 B 362.1 → 418.1（+15.5%）；与 P3 JFR「客户端 JDK TLS 解密 ~33%」一致 |
| 序列化 / framing | 0.1 ms RTT 下 64 B vs 4 KiB 的 Dubbox seq mean 仅 208.2 → 215.5 µs（+3.5%），协议开销稳定 |
| RTT 主导 | 10 ms RTT 下三者 seq mean 收敛到 ~10.7–11.5 ms，框架内耗时占比 < 15% |

### 4.3.6 为什么会有这个结果：归因链

**P3 主题 1 未达标归因**（`../p3-results/P3-PERF-ANALYSIS.md`，JFR 1815 个 `jdk.ExecutionSample` + 本地拆层实验）：

| 根因 | 贡献（256 KiB seq，本机 Java 25 口径） | 证据 |
|---|---|---|
| R1 对比口径不对称：Dubbox 走 mTLS，Dubbo 明文 | 基准里的 "+8%" 完全落在 TLS 税里 | 拆层：明文 Socket 回显 68.7 µs → TLS 1.3 mTLS SSLSocket 回显 289–391 µs（TLS 税 220–320 µs） |
| R2 客户端 JDK HttpClient 传输栈开销（调度器/重启任务/流订阅包装/`ByteArrayPublisher` 拷贝） | ~25–35% | 本地拆层：KernelBench 500 µs 比 TLS 回显再 +130–230 µs；客户端线程栈 37.8% 在 `jdk.internal.net.http` |
| R3 TLS 1.3 AES-GCM（一次往返 4 趟加解密） | ~45–60% | JFR：TLS/crypto 60.1%；拆层 TLS 税 220–320 µs |
| R4 运行时 AES 硬件加速依赖（`UseAES=false` 时 0.09 GB/s） | 环境依赖，非代码 | Zulu 17 256 KiB 6.69 ms vs Java 25 0.52 ms（13×） |
| R5 残余拷贝 | 个位数 % | JFR：`H2Server` 自有代码 5.5%（HPACK 仅 0.4%） |

**JFR 分类（Java 25 本地，256 KiB sequential + concurrent8）**：TLS/crypto **60.1%**（`DecryptOp.doFinal` 396、`EncryptOp.doFinal` 195、`GCTR.doFinal` 128）；JDK HttpClient 内部 **23.5%**；JDK socket IO 5.5%；`H2Server` 自有代码 **5.5%**；其他 4.9%。只看客户端线程：TLS/crypto 53.6%、JDK HttpClient 内部 37.8%、其他 8.5%。

**Dubbox 之所以还能领先，靠的是**：单帧单 write、HPACK Huffman 查表与头缓存、响应头按 content-length 静态拼装、分片直写、按 content-length 精确分配客户端缓冲、默认 4 连接池、虚拟线程（Java 21）等实现质量；Dubbo 3.3 Triple 在 Netty 4.2 + 泛化/代理链路上的每调用开销更高（E6 结果可见，但未做逐项 JFR 分解，只能说明"端到端更快"，不能宣称"每一项都快"）。

### 4.3.7 启动、依赖与体积（对比 Dubbo 3.3.8）

| 指标 | Dubbox | Dubbo 3.3.8 | 证据 |
|---|---|---|---|
| 启动到 READY | **2–3 ms**（bench-host，4 档 × 3 轮） | **437–453 ms**（同机同轮） | E6 v2 |
| 单服务依赖体量 | 内核仅 JDK（0 第三方运行时依赖） | **63 个 jar / 30 MB**（Dubbo 一个依赖带入 Netty 4.2 全家桶 40+ jar） | E3（bench-host，JDK 17.0.21） |
| 空载常驻内存 | 未测（E3 未测 Dubbox 空载 RSS；P10 本机 JVM G1 `-Xms64m -Xmx256m` RSS 148.8 MB，含 mTLS 服务与测量开销） | **RSS ≈ 240 MB** | E3 |
| 服务端启动（进程内） | 2–3 ms | ≈ 0.5 s（`READY in_ms=481~509`） | E3 |

**为什么这很重要**：启动 2–3 ms vs ~450 ms 差 ~150×，直接决定 Serverless / 冷启动 / sidecar 场景是否可行；依赖 63 jar / 30 MB / 240 MB RSS vs 零依赖内核，决定镜像体积、CVE 面与启动时间。

### 4.3.8 一句话读法

1. **小包（64 B–32 KiB）**：Dubbox 全面领先，且在「Dubbox 含 mTLS、Dubbo 明文」的保守口径下仍领先（64 B seq mean −44%~−46%，p99 −56%）。
2. **大包（256 KiB）sequential 明文口径**：Dubbox 在 E6 v2 / P3 的 mean 落后 +16.8% → +8.0%，p99 领先；**同 TLS 口径下反超**（bench-host 0.1 ms RTT：−31.8%；本机：−21%）。差距的绝大部分是 TLS 税（JFR 60.1%），不是内核拷贝。
3. **跨机高 RTT**：RTT ≥ 1 ms 后 64 B 被网络延迟主导，三者差 2–5%；256 KiB Dubbox 在同 TLS 下仍领先；10 ms 时 sequential 收敛到 ~10.7–11.5 ms。
4. **启动/体积/依赖**：2–3 ms vs ~450 ms；零第三方依赖 vs 63 jar / 30 MB / 240 MB RSS。
5. **未解观察项**：10 ms netem concurrent8 Dubbox p99 67–134 ms 尖刺（待真实跨机复核）。

## 4.4 内核自身性能演进（P0 → P3）

| 阶段 / 时间 | 环境与口径 | 结果 |
|---|---|---|
| **P0 内核 Alpha**（2026-12-22） | bench-host / Java 21 + G1GC 1g，对照 grpc-java 21 同轮 3 轮；3 模块 1,644 行、32 测试 | 启动 2–3 ms；seq p50 34.7 vs grpc 40.7 µs；seq p99 **141.2 vs 192.8 µs（−27%）**；conc8 p99 **282.1 vs 293.6 µs（−4%，默认 pool=4，9 轮合并中位 277.0）**；Java 17 运行时 conc8 p99 238.2 µs |
| **P0.2 连接池** | 同机同轮 | `pool=1`：conc8 p99 348 µs（不达标，JDK HttpClient 单连接多路复用上限）；`pool=4`：282.1 µs；`pool=8`：232.6 µs。默认取 **4**（每连接 2 路复用，p99 达标且不过重）；`-Ddubbox.http.pool=1` 可回退纯单连接 |
| **P1 回归**（2026-12-23） | bench-host / Java 21 + G1GC 1g，3 轮中位，grpc-java 21 同轮 | seq p99 **137.6 vs 189.3 µs（−27%）**；conc8 p99 **267.8 vs 332.7 µs（−19.5%）**；启动 2 ms；治理钩子在 `ledger==NOOP && telemetry==NOOP && policySource==null` 时零额外解析 |
| **P2.10 回归**（2026-12-24，bench-host，8 轮） | bench-host / Java 21 + G1GC，8 轮中位 | seq p99 **140.3 µs**、conc8 p99 **265.45 µs**；对比 P2.2（140.5 / 290.6）为 −0.1% / −8.6%，无回归 |
| **P3 复测**（2026-12-24，bench-host，3 轮） | 同上，含 P3-1/2/3 | 64 B seq mean/p50/p99 **49.2 / 38.9 / 131.2 µs**；conc8 **115.0 / 94.0 / 289.1 µs**；256 KiB seq **451.7 / 421.0 / 719.5 µs**；conc8 **1157.5 / 1027.6 / 2510.9 µs** |

> 口径说明：P0/P1/P2.10 的 p99（~140 µs）与 P3/E6 的 mean/p99（~49/131 µs）来自不同轮次与不同预热/样本配置，绝对值不可直接拼接；表中按各自原始报告记录。

### P0.1 → P0.2 的关键修复（为什么能达标）

| 改动 | 效果 / 说明 |
|---|---|
| 每连接一个 `Hpack`（per-stream 新建是 p99 尾延迟主因之一） | seq p50 47.8 → 37.3 µs |
| 服务端 `EnvelopeValidator` 快路径 + `fromHeadersFast` | conc8 p99 537.8 → 387.6 µs |
| 预热 3000 次（100 次不足以让 HttpClient 路径 JIT 完全优化） | seq p99 259 → 127 µs（主因） |
| 响应 HEADERS+DATA 合并进连接复用缓冲一次 write；控制帧复用帧头缓冲 | 每响应 4 次同步 write → 1 次，单 TLS record |
| HPACK 12-bit 查表 Huffman、游标/缓冲复用 | 消除逐字符 `ByteArrayOutputStream` 同步写与每字符串 `int[]` 分配 |
| DATA 单帧 END_STREAM 直拷 | 每请求少 2 次分配、1 次复制 |
| 每连接路由表 `:path → (Handler, write)` | 免每请求 `substring("/")` 与 CHM 查找 |
| `HttpClientTransport` 预构建 `HttpRequest` 线程内缓存 + 按线程绑定连接池 `pool=4` | 并发尾延迟 ~348 → ~282 µs；Java 17 下 238 µs |
| 修掉的真 bug | 连接状态跨连接共享、`bodies` 流表不清理（压测累积 24,000 条泄漏）、SETTINGS ACK/PING ACK/RST_STREAM/GOAWAY 缺失、SETTINGS 帧长度 8 字节（应为 6）、响应 HEADERS 误带 PRIORITY 标志、连接级窗口耗尽死锁、HPACK indexed-name 前缀 |

## 4.5 E2 先行实验：冷启动根因与 NIO 对照

### 变体矩阵（bench-host，Linux x86_64 32 核，3 轮中位，同消息 68 B protobuf + TLS 1.3 mTLS）

| 指标 | jdk17-base（首轮基线） | jdk17-opt | jdk21-opt-vt | grpc17 | grpc21 |
|---|---|---|---|---|---|
| 服务端开关 | 无 | nodelay,batchflush,window | +vthread | Netty | Netty |
| 冷启动首调（中位） | 49.68 ms | **7.36 ms（−85%）** | **6.05 ms（−88%）** | 6.25 ms | 5.98 ms |
| 顺序 p50 / p99 | 30.8 / 109.7 µs | 29.9 / 123.5 µs | 34.6 / 134.7 µs | 40.4 / 185.6 µs | 37.7 / 207.6 µs |
| 顺序吞吐 | 25,412 rps | 24,477 rps | 22,321 rps | 18,797 rps | 17,726 rps |
| 8 路并发 p99 | 365.9 µs | **353.6 µs** | **310.6 µs** | 326.1 µs | 320.1 µs |
| 8 路并发 p50 / 吞吐 | 130.1 µs / 53,666 rps | 139.0 µs / 51,795 rps | **105.3 µs / 62,205 rps** | 87.2 µs / 70,017 rps | 77.7 µs / 71,208 rps |

**冷启动 40 ms 根因**：分段探针（裸 TCP connect 0.16 ms；裸 `SSLSocket` mTLS 握手 2.0–3.4 ms；HttpClient 首 send 89–139 ms）+ `-Djdk.internal.httpclient.debug=true` 时间线出现多个精确 39–41 ms 跳跃 → Java `Socket`/`SSLSocket` 默认 `TCP_NODELAY=false`（Nagle 开启），客户端拆多段写出，服务端 accept 的 SSLSocket 回包小段等 ACK，客户端应用层无数据可发 → 延迟 ACK 等满 40 ms。服务端 `setTcpNoDelay(true)` 后 49.7 ms → 6.05–7.36 ms。grpc-java/Netty 默认 `childOption(TCP_NODELAY, true)` 所以没有此问题。

**NIO 事件循环对照（第二轮，否证"阻塞 I/O 结构性"假设）**：

| 变体 | 冷启动 | 顺序 p50 / p99 | 8 路并发 p50 / p99 / 吞吐 |
|---|---|---|---|
| 阻塞 opt（17） | 6.5 ms | 31.2 / 124.2 µs | 120.9 / 302.1 µs / 58,282 rps |
| 阻塞 opt+vt（21） | **5.8 ms** | 33.2 / 132.5 µs | **97.5** / 305.6 µs / **66,787 rps** |
| **NIO 事件循环（21）** | 6.8 ms | 30.5 / 138.3 µs | 101.9 / **416.7 µs** / 65,930 rps |
| grpc（21） | 6.1 ms | 38.7 / 198.8 µs | 75.0 / 274.2 µs / 78,512 rps |

结论：NIO 版 +165 有效行（211 → 361），并发 p50 持平略差（101.9 vs 97.5 µs）、吞吐持平略差（65.9k vs 66.8k rps）、**p99 恶化 36%**（416.7 vs 305.6 µs）；与 grpc 的 p50/吞吐差距（+39% / −17%）没有缩小 → **否决 NIO 追加预算**，归入内核实现质量优化。

## 4.6 P3：流式、流控、互操作与大包（bench-host）

### 4.6.1 真实 gRPC 对端互操作（bench-host，mTLS）

同一 `InteropServer`（H2Server）由两种官方客户端驱动：

- **gRPC-Java 1.66.0**（grpc-netty-shaded）：`ALL PASS grpc-java`
- **gRPC-Go 1.66.0**：`ALL PASS grpc-go`

覆盖：unary、client-stream（4 条聚合）、server-stream（3 条）、full-duplex（先回显后发下一条）× 256 KiB / 1 MiB / 4 MiB 全部 PASS；deadline（250 ms）→ `DEADLINE_EXCEEDED`（实测 252 / 250 ms）。

### 4.6.2 流式吞吐（同 gRPC-Java 客户端驱动两侧服务端，3 轮中位）

| payload × 消息数 | Dubbox MB/s | grpc-java MB/s | 比值 | 验收（≥80%） |
|---|---|---|---|---|
| 4 KiB × 50,000 | 204.0 | 217.4 | **93.8%** | 达标 |
| 64 KiB × 5,000 | 564.9 | 613.7 | **92.0%** | 达标（优化前 78.6%） |
| 1 MiB × 300 | 815.1 | 793.1 | **102.8%** | 达标 |

优化：handler 线程内联直写（`Writer.streamMessage`，5 字节前缀 + 消息体分片，免整包拷贝与写线程唤醒）+ 入站 `readDuplexData` 按「帧头 → 精确长度消息数组」直接读入（零中间拷贝）。取消资源释放：Java 断言 ≤100 ms（实测 ~1–3 ms）；Go/TS 经 `StreamStats` 观测 **1.9–3 ms**。`FlowControlTest` 4 用例（含连接窗口改「初始流窗口 0 + 单帧 SETTINGS 放开两条流」消除时序偶发失败，5/5 稳定）。

## 4.7 P4：跨机 RTT 与 TLS 公平基准

详见 §4.3.5。补充实验方法：

- **本机等效**：`experiments/rtt-proxy/DelayProxy.java` 用户态 TCP 延迟代理（每方向有序队列，`due = 读到时刻 + RTT/2`；无 root 依赖）；Dubbo 3.3.8 加可选 TLS（`-De6.ssl=true -De6.certDir=<dir>`，`ProtocolConfig.setSslEnabled(true)` + `bootstrap.ssl(SslConfig)`，客户端 `ssl-enabled=true`）；`gen_certs.sh` 把本机 LAN IP 写入服务端 SAN（Dubbo 3.3 Triple 客户端 TLS 在本机按 LAN IP 校验 hostname，否则握手失败）。
- **bench-host 实测**：`tc netem` 注入单向延迟（额外 RTT = 2d），统一 CA mTLS；`experiments/e6-dubbo-perf/run-p4-rtt-tls.sh`；原始 216 行 JSONL `../p4-results/p4-rtt-tls.jsonl`，`analyze_p4.py` 按键去重后取 3 轮中位。
- **修复/观察**：本机 `DelayProxy` 实测有效 RTT ≈ configured + 0.2–0.6 ms（两条 TCP 跳 + 线程调度），两方走同一代理，相对比较公平；bench-host 10 ms netem concurrent8 p99 尖刺见 §4.3.5。

## 4.8 P5：治理热路径开销（bench-host，96 行开关矩阵）

实验：`GovernanceFlagBench`，与 KernelBench 同口径（预热 3000 → sequential 20000 → concurrent8 8×3000），bench-host / Java 21 G1GC `-Xms1g -Xmx1g`，同一 mTLS 连接；8 档开关 × 2 payload（64 / 4096 B）× 2 场景 × 3 轮 = 96 行（`../p5-results/gov-bench.jsonl`）。

### bench-host 逐项开关成本表（3 轮中位）

| payload | 场景 | flags | mean (µs) | p50 (µs) | p99 (µs) | p99 增量 | rps |
|---|---|---|---|---|---|---|---|
| 64 | sequential | none | 51.6 | 41.5 | 153.0 | +0.0% | 19372 |
| 64 | sequential | gov-empty | 51.3 | 44.0 | 138.2 | −9.7% | 19501 |
| 64 | sequential | policy | 55.5 | 42.2 | 154.5 | +1.0% | 18027 |
| 64 | sequential | ledger | 62.3 | 44.5 | 190.8 | +24.7% | 16046 |
| 64 | sequential | telemetry | 59.6 | 45.6 | 176.0 | +15.0% | 16772 |
| 64 | sequential | interceptor | 53.5 | 42.6 | 153.7 | +0.5% | 18675 |
| 64 | sequential | all | 62.4 | 48.5 | 187.2 | +22.4% | 16013 |
| 64 | sequential | **all-async** | **54.4** | **42.7** | **148.0** | **−3.3%** | 18385 |
| 64 | concurrent8 | none | 120.4 | 102.4 | 291.8 | +0.0% | 8306 |
| 64 | concurrent8 | gov-empty | 119.4 | 100.5 | 302.9 | +3.8% | 8374 |
| 64 | concurrent8 | policy | 121.3 | 101.3 | 304.2 | +4.2% | 8244 |
| 64 | concurrent8 | ledger | 151.4 | 132.5 | 361.3 | +23.8% | 6606 |
| 64 | concurrent8 | telemetry | 141.4 | 122.2 | 346.8 | +18.8% | 7074 |
| 64 | concurrent8 | interceptor | 127.7 | 111.0 | 306.0 | +4.9% | 7831 |
| 64 | concurrent8 | all | 156.4 | 139.1 | 369.5 | +26.6% | 6396 |
| 64 | concurrent8 | **all-async** | **133.1** | **114.0** | **322.3** | **+10.5%** | 7512 |
| 4096 | sequential | none | 56.6 | 37.4 | 164.4 | +0.0% | 17680 |
| 4096 | sequential | gov-empty | 57.3 | 44.0 | 165.8 | +0.9% | 17463 |
| 4096 | sequential | policy | 60.1 | 44.1 | 168.0 | +2.2% | 16653 |
| 4096 | sequential | ledger | 66.3 | 48.2 | 191.0 | +16.2% | 15074 |
| 4096 | sequential | telemetry | 64.6 | 46.6 | 183.2 | +11.4% | 15481 |
| 4096 | sequential | interceptor | 58.6 | 42.1 | 168.5 | +2.5% | 17062 |
| 4096 | sequential | all | 71.3 | 52.7 | 194.5 | +18.3% | 14031 |
| 4096 | sequential | **all-async** | **60.2** | **48.8** | **161.7** | **−1.6%** | 16599 |
| 4096 | concurrent8 | none | 129.3 | 110.0 | 318.0 | +0.0% | 7733 |
| 4096 | concurrent8 | gov-empty | 126.6 | 106.2 | 341.9 | +7.5% | 7901 |
| 4096 | concurrent8 | policy | 135.4 | 112.0 | 329.7 | +3.7% | 7387 |
| 4096 | concurrent8 | ledger | 161.3 | 143.6 | 356.7 | +12.2% | 6200 |
| 4096 | concurrent8 | telemetry | 149.6 | 131.8 | 340.7 | +7.1% | 6684 |
| 4096 | concurrent8 | interceptor | 131.8 | 111.6 | 340.9 | +7.2% | 7588 |
| 4096 | concurrent8 | all | 164.2 | 139.3 | 378.4 | +19.0% | 6090 |
| 4096 | concurrent8 | **all-async** | **139.5** | **122.8** | **331.5** | **+4.2%** | 7168 |

### 归因与优化

| 配置 | 成本结论 |
|---|---|
| `policy`（PolicyCache 快照读 + 方法策略查表） | ≈ +1~2%，几乎零成本 |
| `interceptor`（allow-all WASM：3×fnv1a + i32 解释执行） | ≈ +0.5~2.5% |
| `ledger` / `telemetry`（同步 sink，每条 synchronized write + flush，阻塞服务端读线程） | **+11~25%**，全开 p99 主因 |
| `all-async`（异步批量账本 + 采样遥测 + 惰性 SHA-256 + 无锁 RetryBudget + ThreadLocal Builder + Map.of） | sequential p99 增量 **−3.3%（64 B）/ −1.6%（4096 B）**，达 ≤5% 验收；mean 增量 +5.4% / +6.4% |

**本地首轮（P4 本机 M4 / Java 25，64 B sequential，3 轮中位）**：`base` 71.5 µs；`cgov` +2.8% mean；`policy` +0.8%；`telemetry` +2.9%；`interceptor` +2.2%；`ledger` **+16.9% mean / +28.2% p99**（83.6 µs）；`all` +18.5%；`all-async` +14.0%（81.5 µs）。本地未达标是 64 B 绝对基线仅 ~72 µs，µs 级固定开销百分比被放大；bench-host 的 8 档矩阵 + 优化后达标。`AsyncCallLedger` 把 ledger 增量从 ~+19 µs 压到 ~+6.6 µs（−65%）。

**观察项**：`all-async` 64 B concurrent8 p99 +10.5%（8 路下 `ArrayBlockingQueue` 锁竞争 + 后台写线程与请求线程争 CPU）；后续可用 MPSC 无锁队列收敛。`all`（同步 sink）不建议生产全开。

## 4.9 P7：Dubbo 3.3 Triple 直连桥性能（本机 M4 / JDK 25，2 pass 交替中位）

契约：`echo(String payload)`（2.7）/ `echo(EchoRequest{string payload})`（3.3），payload 64 / 4096 / 16384 B；每 pass：预热 4000 → 3 轮 × 1000 次；2 pass 交替先后顺序（27→33、33→27），取稳态中位。原始数据 `../p7-results/handler-bench.jsonl`、`bridge-bench.jsonl`。

**handler 级**（只测 `Bridge.handle`，不含客户端→桥端点的共享 mTLS hop）：

| payload | 2.7 泛化桥 mean / p50 / p99 (µs) | 3.3 Triple 桥 mean / p50 / p99 (µs) | mean 变化 | p50 变化 |
|---|---|---|---|---|
| 64 B | 76.3 / 60 / 301 | 83.7 / 72 / 283 | 3.3 慢 9.7%（噪声内） | 3.3 慢 20.0% |
| 4096 B | 99.7 / 97 / 123 | 78.9 / 75 / 111 | **快 20.9%** | **快 22.7%** |
| 16384 B | 222.2 / 217 / 249 | 168.5 / 147 / 372 | **快 24.2%** | **快 32.3%** |

**16384 B 复测**（5 轮 × 2 pass）：2.7 mean 中位 258.7 / p50 229.5 µs，3.3 mean 中位 191.3 / p50 158 µs → **mean 快 26.1%、p50 快 31.2%**；端到端（含共享 hop，`bridge-bench-16k.jsonl`）2.7 341–375 µs vs 3.3 251–267 µs → **快 27.6%**。

**端到端**（仅供参照）：64 B 2.7 175.2/140 vs 3.3 131.5/114（mean 快 24.9%，噪声大）；4 KiB 314.1/237 vs 279.5/210（mean 快 11.0%）。

**归因**：

| 因素 | 观察 |
|---|---|
| payload 相关成本 | 2.7 泛化 handler 41 → 100 → 222 µs（64 B → 4 KiB → 16 KiB），3.3 桥 42 → 79 → 168 µs；斜率约为 2.7 的 0.63（protobuf 紧凑编码 + schema 直写 vs hessian2 + 泛化转换） |
| 小包固定成本 | loopback 调度 / TCP / HTTP/2 与 dubbo 协议往返 ~35–40 µs 占主导；JSON 解析与 protobuf 编解码占比 <5% |
| 客户端实现优化过程 | 初版 `GrpcTripleClient` 用 JDK HttpClient：64 B 56 µs、16 KiB 169 µs（落后 2.7）；加入内核 `GrpcH2Client` 后 64 B 42 µs（−25%）、16 KiB 142 µs；`TripleJson` 无转义快路径后 16 KiB JSON parse 40→20 µs、write 26→18 µs |
| 2.7 侧为何不慢 | 基准契约是单个 String 参数：`PojoUtils.realize` 对 String 无转换成本；若换嵌套 POJO/Map，泛化转换成本会更高（未测） |

验收：本机 16 KiB p50 −32.3% / 复测 −31.2% 达标，mean −24.2% / −26.1% 未达「≥30%」；4 KiB −21%；64 B 持平。**bench-host 复核（2026-12-26，Dubbo 3.3.8 release / JDK 21，`../P20-RESULTS.md` §4）：handler 级 16 KiB mean 235.5 → 156.0 µs（−33.7%）、p50 −34.4% 达标；4 KiB mean −31.1%；端到端 4 KiB p50 −33.0%、16 KiB mean −3.4%。**

## 4.10 P8：WASM 策略判定性能（本机 M4 / Zulu JDK 25.0.3）

预热 200k 次 → 测 1,000,000 次/项（`../p8-results/wasm-bench.txt`）：

| 场景 | mean | p50 | p99 | 验收（<1 µs） |
|---|---|---|---|---|
| 合成常量放行（3× fnv1a + 解释器最短路径） | 75.8 ns | 83 ns | 125 ns | ✔ |
| Rust `policy_body.wasm` 放行（body=64 B） | 93.2 ns | 83 ns | 250 ns | ✔ |
| Rust `policy_host.wasm`（走宿主 ABI 导入） | 211.3 ns | 208 ns | 375 ns | ✔ |

热路径要点：解析/编译一次完成（跳转表 + 指令校验），每次 invoke 只做 ThreadLocal scratch、3 次 FNV-1a、少量数组查表；宿主只读视图懒编码（不用 ABI 的模块完全不触发）。死循环模块由 100k 步燃料截断（`FuelExhaustedException` → `DUBBOX_INTERNAL`）。

## 4.11 P10：冷启动 / 体积 / 内存与 native-image（本机 M4 / Zulu 25 / GraalVM 25.0.4）

2 轮中位；`experiments/e7-coldstart/run.sh`；`-Xms64m -Xmx256m`（JVM），loopback mTLS；原始 `../p10-results/startup-matrix.jsonl`。

| 形态 | ready wall (ms) | ready 进程内 (ms) | max RSS (MB) | 64 B mean / p99 (µs) | 256 KiB mean / p99 (µs) | 体积 |
|---|---|---|---|---|---|---|
| JVM G1 | 141.9 | 93.0 | 148.8 | 102.1 / 346 | 740.1 / 1756 | jar 202 KB + JDK |
| JVM ZGC | 169.8 | 104.0 | 269.6 | 102.3 / 379 | 744.8 / 1781 | 同上 |
| JVM Serial | 155.2 | 93.5 | 125.8 | 108.4 / 376 | 721.1 / 1859 | 同上 |
| jlink 运行时（G1） | 185.9 | 111.0 | 152.9 | 99.5 / 376 | 728.5 / 1871 | 镜像 32 MB（3 模块） |
| **native-image** | **47.8** | **30.0** | **99.1** | **94.7 / 164** | **7500.1 / 7872** | 可执行 30.9 MB（构建 43.6 s，峰值 2.47 GB RSS） |

**验收拆分**：启动 <50 ms ✔（进程内 30 ms；wall 39.3/56.2 ms 贴线）；p99 退化 ≤20% ◐——64 B p99 164 vs 346 µs（−53%，更好），**256 KiB p99 7872 vs 1756 µs（+330%，不达标）**。

**归因**：对照 JVM G1 加 `-XX:-UseAES`：256 KiB mean 735 → **3010 µs（+4.1×）**、64 B mean 102 → 193 µs；native-image 256 KiB 7.5 ms 方向一致 → 该 macOS aarch64 平台 native-image **无 TLS AES-GCM 硬件加速**（软件 AES），而 Dubbox 默认 mTLS，大包被 AEAD 拖慢。**结论：mTLS 默认开 + 大包场景不建议 native-image**；小包 + 启动敏感场景（CLI/边缘函数/sidecar 控制面）有明确收益（启动 −66%、RSS −33%、64 B p99 −53%）；jlink 只省体积（32 MB 镜像，启动/RSS/延迟与 JVM 无实质差异）。

**Linux/x86 复核（2026-12-26，`../P20-RESULTS.md` §5）**：GraalVM 25.0.4 native-image 默认 `-march=compatibility` **不启用 AES-NI**，256 KiB mean 6,742.7 µs（+713%）；**`-march=native` 后 968.2 µs（JVM 829.5 µs，持平）**、64 B mean/p99 82.1/184.5 µs（−13%）、启动 **9.9 ms**、RSS **99.7 MB**、体积 30.2 MB → 根因是构建参数不是 native 本身；生产构建必须显式 `-march=native`（或 `x86-64-v3`）。

## 4.12 性能测试时间线与结论一览

| 时间 | 实验 | 关键结论 |
|---|---|---|
| 2026-12-22 | E2 性能下限 | 冷启动根因 Nagle×延迟ACK，`TCP_NODELAY` 后 6.05–7.36 ms 与 grpc 同量级；并发 p99 310.6 vs 320.1 µs；NIO 对照否决 |
| 2026-12-22 | P0.2 内核 Alpha | seq p99 141.2 vs grpc 192.8（−27%）；conc8 p99 282.1 vs 293.6（−4%）；默认 pool=4 |
| 2026-12-23 | P1 回归 | seq p99 137.6 vs 189.3（−27%）；conc8 p99 267.8 vs 332.7（−19.5%）；无治理开销泄漏到裸内核路径 |
| 2026-12-23 | E6 v1（vs Dubbo 3.3） | 64 B：45.6 vs 83.7 µs（−45.5%）；启动 2–4 ms vs 441–454 ms |
| 2026-12-24 | E6 v2（vs Dubbo 3.3） | 四档 payload：≤32 KiB 领先；256 KiB明文口径 mean +16.8%；修 >16 KiB 未分帧缺陷 |
| 2026-12-24 | P2.10 回归（bench-host，8 轮） | seq p99 140.3、conc8 p99 265.45，无回归 |
| 2026-12-24 | P3（bench-host） | 256 KiB seq mean 487.2→451.7（−7.3%），p99 −10.1%，conc8 p99 −39.4%；同 TLS 口径在 P4 闭环；流式吞吐 92–103% grpc-java |
| 2026-12-24 | P4 本机 / P5 本机 | 同 TLS 下 Dubbox 64 B −44%、256 KiB −21%；同步 ledger +16.9% 是治理主因 |
| 2026-12-25 | P4 bench-host（netem × 同 CA mTLS） | 0.1 ms RTT 64 B −50.2%、256 KiB −31.8%；1 ms RTT 全面领先；10 ms 收敛；concurrent8 尖刺观察项 |
| 2026-12-25 | P5 bench-host（96 行矩阵） | `all-async` sequential p99 −3.3% / −1.6% 达 ≤5%；同步 sink 是 p99 主因；concurrent8 +10.5% 观察项 |
| 2026-12-25 | P7 桥接（本机） | 16 KiB handler p50 −32.3% / mean −26.1%；4 KiB −21%；64 B 持平 |
| 2026-12-25 | P8 WASM（本机） | 单次判定 75.8–211.3 ns（<1 µs） |
| 2026-12-25 | P10 冷启动（本机） | native-image 启动 30 ms / RSS 99 MB / 64 B p99 −53%，但 256 KiB p99 +330% → 大包场景不建议 |
| 2026-12-26 | 主题 14 `H2TlsClient`（本机 + bench-host） | 本机 64 B mean −60.3%、p99 −74.0%、256 KiB seq mean −26.4%；bench-host 修连接池缺陷后 4 场景全胜（64 B mean −61.0% / p99 −55.9%，256 KiB seq mean −26.4%） |
| 2026-12-26 | 主题 15 入队路径 + 复核 + P22 收尾 | 每线程 64 条批量入队 96–153 → 85–99 ns/rec、零丢弃；热路径分配削减（all-async 301.7→235.8 ns/call）；同 JVM 配对 conc8 p99 **+1.8%** 达标；10 ms netem 尖刺根因=连接池懒建连，`preConnect()` 后 p99 65–76 ms → 10.4–10.6 ms（`P22-RESULTS.md`） |
| 2026-12-26 | P20 复核（bench-host） | P3 64 B seq p99 波动 2.5%；P6 handler 16 KiB mean −33.7%；P7 native `-march=native` 968 µs 持平 JVM；P12 256 KiB 同 TLS −30.0%；P13 流式 95.2%/97.2%/89.4%；P8 真实 istiod EDS 通 |

## 4.13 基准边界、观察项与待复核

**必须一起引用的限定条件**：

1. **TLS 口径**：E6 v1/v2/P3 的 Dubbo 侧是明文，Dubbox 侧是 mTLS；公平结论看 P4 同 TLS 数据。
2. **运行时**：bench-host Java 21.0.13（x86_64，`UseAES=true`）；本机 M4 Zulu 25.0.3（`UseAES=true`）与 Zulu 17.0.19（`UseAES=false`）。Zulu 17 的 256 KiB 6.69 ms 不可当作 Dubbox 能力结论。
3. **网络**：E2/E6/P3 为同机 loopback（RTT≈0）；P4 本机用 `DelayProxy`、bench-host 用 `tc netem`；真实跨机（两台主机）尚未做。
4. **噪声**：本机为共享开发机，跨 pass 均值漂移可达 ±15%；单轮 p99 尾巴波动大（如 P4 本机 256 KiB Dubbo TLS seq mean 657/846/595），故取中位。bench-host 10 ms netem concurrent8 p99 尖刺需真实跨机复核。
5. **负载范围**：主基准是 unary 回显（64 B–256 KiB）；流式吞吐另测（4 KiB/64 KiB/1 MiB）；未做带压缩、HTTP/1.1 回落、HTTP/3、NUMA/绑核/关 turbo 的 JMH 级微基准。
6. **复核状态**：P3/P6/P7/P11/P12/P13 与主题 14/15 复核已于 2026-12-26 在 bench-host 完成（`../P20-RESULTS.md`），P8 真实 Istio 联调见 `../P21-RESULTS.md`；仅 P9/P10 真实影子流量待业务侧样本。新发现与修复：主题 14 单连接写锁 → 按线程 4 连接池；P13 gRPC 4 MiB 帧前缀 5 B 不计入消息体上限。
7. **吞吐口径**：见 §4.1 提醒；不要把 P2.10 之前的 rps 与 grpc 直接对比。

**后续优化候选（状态更新 2026-12-26）**：

- ~~**B1 客户端传输层 `H2TlsClient`**~~ **已实施（主题 14，`../P14-RESULTS.md`、`../P20-RESULTS.md` §1）**：`SSLSocket` TLSv1.3 + ALPN h2 + mTLS 直连、按线程 4 连接池、小请求 HEADERS+DATA 合并一次写、连接/流发送窗口；bench-host 4 场景全胜（64 B mean −61%、256 KiB mean −26.4%）。残余：非阻塞 `SSLEngine` 管线（当前收益已达标，可选项）。
- **C 服务端合并帧头 + 首段载荷为一次 TLS record 写**：服务端 `Writer.response` 对 ≤16 KiB 响应已是单次写（既有）；未改服务端。
- ~~**治理并发队列 MPSC 无锁化**~~ **已实施并否决无锁队列（主题 15，`../P15-RESULTS.md`）**：Vyukov MPSC 实测 375–505 ns/op + 尾刺 4–21 ms，比原实现更差；最终方案是**每线程 64 条本地聚合 → 一次整批入队**（85–99 ns/rec、零丢弃）。bench-host conc8 p99 +9.8% 曾记为残留；2026-12-26 P22 同 JVM 配对归因后为 **+1.8%（≤5%）**，并完成客户端治理热路径每调用分配削减与 10 ms netem 尖刺修复（`P22-RESULTS.md` §1–§2）。
- **10 ms concurrent8 尖刺**：bench-host 复核仍在 P4 观察项（`../p4-results/P4-RESULTS.md` §4.4），需真实跨机环境。

## 4.14 复现入口

| 结果 | 命令 / 脚本 | 原始输出 |
|---|---|---|
| E2 变体矩阵 | `experiments/e2-perf/run.sh`（或 `remote_run.sh`） | `experiments/e2-perf/results/` |
| 内核基准（64 B / 256 KiB） | `dev.dubbox.transport.KernelBench <port> server.pem server.key ca.pem [payload]` | `../p0-results/`、`../p1-results/p1-bench-bench-host.txt`、`../p3-results/kb-final.txt` |
| 与 Dubbo 3.3 对照（v1/v2） | `experiments/e6-dubbo-perf/`（`DubboTripleBenchServer/Client`） | `experiments/e6-dubbo-perf/results/147-*.txt` |
| P3 流式 / gRPC 互操作 | `experiments/p3-grpc-interop/README.md` | `../p3-results/interop-*.txt`、`stream-bench3.txt` |
| P4 RTT/TLS（本机） | `experiments/rtt-proxy/run-topic4.sh A\|B` | `../p4-results/p4.1-local-tls-rtt-*.txt` |
| P4 RTT/TLS（bench-host netem） | `experiments/e6-dubbo-perf/run-p4-rtt-tls.sh` | `../p4-results/p4-rtt-tls.jsonl` |
| P5 治理热路径（本机） | `experiments/governance-bench/run.sh` | `../p4-results/p4.2-governance-local-*.txt` |
| P5 治理热路径（bench-host） | `experiments/e6-dubbo-perf/run-p5-governance.sh` | `../p5-results/gov-bench.jsonl` |
| P7 桥接 | `experiments/triple-bridge/run.sh <outDir> 1000 3 4000 "64 4096 16384"` | `../p7-results/*.jsonl` |
| P8 WASM 判定 | `experiments/wasm-policy/WasmBench.java` | `../p8-results/wasm-bench.txt` |
| P10 冷启动矩阵 | `experiments/e7-coldstart/run.sh results 2` | `../p10-results/startup-matrix.jsonl` |
| 主题 14 `H2TlsClient` | `KernelBench -Dkb.client=h2tls\|httpclient`（本机）；bench-host 池版 `../p20-results/p14-h2tls-pool.jsonl` | `../p14-results/`、`../p20-results/` |
| 主题 15 入队路径 | `p15-results/EnqueuePathBench.java`；bench-host `experiments/e6-dubbo-perf/run-p5-governance.sh` | `../p15-results/`、`../p20-results/p5-*.jsonl` |
| bench-host 全量复核（P20） | `../P20-RESULTS.md` §10 复核命令（rsync 到 `/root/dubbox-p6`，结果写仓库外 `/root/dubbox-p6-results`） | `../p20-results/` |
| 真实 Istio 联调（P8） | `experiments/istio-xds/run.sh` | `../P21-RESULTS.md`、`../p20-results/p8/` |

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 741809d9-b0da-4747-9907-f3fd0203e4e7:fb6b8819-6ddf-4c52-90d0-823bd34ded20
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 741809d9-b0da-4747-9907-f3fd0203e4e7:fb6b8819-6ddf-4c52-90d0-823bd34ded20
  ReservedCode2: ""
---
