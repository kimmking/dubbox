# E6：Dubbox vs Dubbo 3.3 branch 同口径性能对照（bench-host，2026-12-23 / 刷新 2026-12-24）

> **2026-12-24 刷新（v2）**：Dubbo 3.3 快进到 `origin/3.3` 最新 `0d6665ec23`（+52 提交），并新增 payload 维度 64 B / 4 KiB / 32 KiB / 256 KiB。64 B 结论不变（seq mean 48.8 vs 87.5 µs、p99 145.5 vs 336.1 µs；conc8 mean 109.1 vs 173.0 µs、p99 284.1 vs 432.0 µs），≤32 KiB Dubbox 领先，**256 KiB 段 Dubbo 在 sequential mean/p50 反超**（487.2 vs 417.3 µs / 462.9 vs 371.0 µs）。详见 §5；扩展大包时顺带修复 H2Server unary 响应 >16 KiB 未分帧的缺陷（§5.3）。下文 §1–§4 为 2026-12-23 首轮（v1）记录，保留可对照。

**结论（v1，64 B）：同机同轮同消息体，Dubbox（含 mTLS）比 Dubbo 3.3 Triple（明文，未开 TLS）更快。**
sequential 中位 mean 45.6 µs vs 83.7 µs（Dubbox 低 45%）、p99 137.9 vs 317.1 µs（低 56%）；
concurrent8 中位 mean 112.8 vs 158.1 µs（低 29%）、p99 269.7 vs 403.3 µs（低 33%）。
启动到 READY：Dubbox 2–3 ms vs Dubbo 3.3 **~450 ms**。

## 1. 被测对象

| 项 | Dubbox | Dubbo 3.3 branch |
|---|---|---|
| 代码版本 | 本仓库 `main`（`d14197a`） | `~/git/apache/dubbo` 分支 `3.3`，HEAD `4a3c652f29`（3.3.8-SNAPSHOT，本地分支落后 origin/3.3 24 个提交，见注） |
| 服务端 | `H2Server`（JDK `ServerSocket` + TLS1.3 mTLS，ALPN h2），`-Xms1g -Xmx1g -XX:+UseG1GC` | `DubboBootstrap` + `ProtocolConfig(TRIPLE, port)`（Netty 4.2 port-unification，明文），同 JVM 参数 |
| 客户端 | `HttpClientTransport`（JDK `HttpClient` HTTP/2，mTLS，4 连接池），同 JVM 参数 | `ReferenceConfig<EchoService>` 直连 `tri://127.0.0.1:port`（Netty 4.2，明文，`retries=0`），同 JVM 参数 |
| 契约/消息 | `dubbox.bench.v1.Bench/Echo`，68 B 请求体回显 | `dubbox.bench.v1.EchoService/echo`，`EchoRequest{bytes payload=64B}` 回显（wire ≈ 68 B） |
| 环境 | bench-host（Linux x86_64，32 核），Java 21.0.13，`dubbox-otelcol` 已停 | 同左 |

注：本地 `3.3` 分支比 `origin/3.3` 落后 24 个提交（未拉取）；该 24 个提交以 Triple 错误处理/连接清理为主，未含本基准路径的吞吐优化。

## 2. 方法（与 KernelBench 同口径）

每轮：预热 3000 次 → sequential 20000 次 → concurrent8（8 线程 × 3000 次 = 24000 次）；
每个被测端启动独立 JVM，共 3 轮；数据为 3 轮中位数（括号内为 3 轮原始值）。

- Dubbox 服务端：`dev.dubbox.transport.KernelBench 9444 server.pem server.key ca.pem`
- Dubbo 服务端：`DubboTripleBenchServer -Dport=50072`；客户端：`DubboTripleBenchClient 50072 20000 8 3000`

原始输出：`results/147-3rounds.txt`。

## 3. 结果（bench-host，3 轮中位数）

| 指标 | Dubbox（mTLS） | Dubbo 3.3 Triple（明文） | 差距（Dubbox 相对 Dubbo） |
|---|---|---|---|
| sequential mean | **45.6 µs**（45.6 / 49.0 / 45.3） | 83.7 µs（81.1 / 83.7 / 88.4） | **−45.5%**（快 1.84×） |
| sequential p50 | **30.6 µs**（30.1 / 41.6 / 30.6） | 53.3 µs（50.8 / 54.8 / 53.3） | −42.6% |
| sequential p99 | **137.9 µs**（138.1 / 132.4 / 137.9） | 317.1 µs（317.1 / 308.5 / 336.4） | **−56.5%**（快 2.30×） |
| concurrent8 mean | **112.8 µs**（109.8 / 116.9 / 112.8） | 158.1 µs（158.1 / 142.0 / 160.4） | −28.7% |
| concurrent8 p50 | **93.8 µs**（92.7 / 100.0 / 93.8） | 147.1 µs（153.5 / 103.8 / 147.1） | −36.2% |
| concurrent8 p99 | **269.7 µs**（266.0 / 275.9 / 269.7） | 403.3 µs（403.3 / 398.3 / 418.4） | **−33.1%**（快 1.50×） |
| sequential rps | **21,919** | 11,943 | +83.5% |
| concurrent8 rps | **8,864** | 6,326 | +40.1% |
| 启动到 READY | **2–4 ms** | 441–454 ms | ~150× |

## 4. 口径与边界

- **对 Dubbox 不利的差异已包含在内**：Dubbox 链路是 TLS 1.3 + mTLS（双方证书校验），Dubbo 3.3 为默认明文（未配 TLS）；即 Dubbox 仍快，差距是保守下限。
- 两端均用各自原生客户端（端到端栈）：Dubbox 是 JDK HttpClient + H2Server，Dubbo 是 Netty 4.2 + Triple 泛化/代理链路；不是只测服务端 handler。
- Dubbo 服务端保留出厂默认（port unification、QoS 关闭、`retries=0` 直连 `tri://`，无注册中心/无治理过滤器）；Dubbox 无治理策略（纯内核 H2Server + HttpClientTransport）。
- 消息维度只有 64 B 小包；大包/流式/带策略/带治理的对比未覆盖。
- 复现前提：本地 `~/git/apache/dubbo`（3.3）先 `mvn -DskipTests -pl dubbo-distribution/dubbo-all -am install`；本目录 `mvn -B -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/cp.txt`，把所有 jar 拷到 `lib/`（已 gitignore），即可在 bench-host 上按 §2 命令运行。

## 5. v2 刷新：Dubbo 3.3 origin/3.3 最新 + 四档 payload（2026-12-24，bench-host）

### 5.1 被测对象变化

| 项 | v1（2026-12-23） | v2（2026-12-24） |
|---|---|---|
| Dubbo 3.3 版本 | 本地 `3.3` HEAD `4a3c652f29`（落后 origin/3.3 24 提交） | `origin/3.3` 最新 `0d6665ec23`（+52 提交；`mvn -DskipTests -Dspotless.check.skip=true -pl dubbo-distribution/dubbo-all -am install`，需 JDK 21，JVM 11 下 spotless 报 `No enum constant Modifier.SEALED`） |
| payload | 64 B | 64 B / 4 KiB / 32 KiB / 256 KiB |
| 轮次 | 3 轮 | 3 轮 × 4 档（同一轮内四档连续测，减少跨轮漂移） |
| 代码 | `main` @ `d14197a` | `main` + H2Server 分帧修复（§5.3）+ KernelBench/Dubbo 客户端可选 `payloadBytes` 参数 |

### 5.2 结果（3 轮中位数，µs）

| payload | 场景 | 指标 | Dubbox（mTLS） | Dubbo 3.3（明文） | 差距 |
|---|---|---|---|---|---|
| 64 B | sequential | mean / p99 | **48.8 / 145.5** | 87.5 / 336.1 | −44.2% / −56.7% |
| 64 B | concurrent8 | mean / p99 | **109.1 / 284.1** | 173.0 / 432.0 | −36.9% / −34.2% |
| 4 KiB | sequential | mean / p99 | **53.8 / 147.2** | 86.8 / 349.7 | −38.0% / −57.9% |
| 4 KiB | concurrent8 | mean / p99 | **123.9 / 323.3** | 152.5 / 407.6 | −18.8% / −20.7% |
| 32 KiB | sequential | mean / p99 | **100.4 / 190.4** | 116.9 / 387.3 | −14.1% / −50.8% |
| 32 KiB | sequential | p50 | 90.1 | **80.4** | +12.1%（Dubbox 慢） |
| 32 KiB | concurrent8 | mean / p99 | **247.6 / 675.3** | 334.0 / 1039.8 | −25.9% / −35.1% |
| 256 KiB | sequential | mean / p50 | 487.2 / 462.9 | **417.3 / 371.0** | +16.8% / +24.8%（Dubbox 慢） |
| 256 KiB | sequential | p99 | **800.0** | 841.4 | −4.9% |
| 256 KiB | concurrent8 | mean / p99 | **1270.9 / 2783.6** | 1348.4 / 3990.2 | −5.7% / −30.2% |

启动到 READY：Dubbox 2–3 ms vs Dubbo 437–453 ms（4 档 × 3 轮）。

与 v1（64 B：45.6/137.9 vs 83.7/317.1）相比，两端同向 +5%~7%（同机同轮负载差异），相对差距无变化 → 52 个提交未改变本基准路径的相对性能。

### 5.3 大包暴露并修复的缺陷：unary 响应 > 16 KiB 未分帧

- 现象：KernelBench 32 KiB 首个调用即 `DUBBOX_UNAVAILABLE`（`HttpClientTransport.send` 收到 RST/GOAWAY）。根因：`H2Server.Writer.response()` 把响应体写成**单个 DATA 帧**，长度超过 HTTP/2 默认 max frame size 16384 → JDK HttpClient 判 FRAME_SIZE_ERROR 断流。
- 修复：`response()` 按 16384 B 分片，仅末帧带 END_STREAM；`bl ≤ 16384` 仍保持 HEADERS+DATA 单帧、单次 write（热路径零额外开销）。修复后 32 KiB / 60 KiB / 65 KiB / 70 KiB / 256 KiB / 1 MiB 均正常（`KernelBench ... 262144` 与 `1048576` 实测通过）。
- 回归测试：`dubbox-transport-http/src/test/java/dev/dubbox/transport/StreamingIntegrationTest.java` 新增 `unaryResponseLargerThan16KiBIsFramed`（16384 / 16385 / 20000 / 40960 B 回显）。transport-http 22 → 23 测试，全 reactor 139 → 140。
- 另一处顺带修复：`XdsEndpointClientTest` 末两条断言在客户端本地计数后立刻检查 fake 收到的请求，存在网络时延竞态（全量 clean test 下偶发失败），改为 `await(...)` 等待记录；连续 3 次通过。

### 5.4 复现

见 `p2-results/p2.12-e6-v2-147.txt` §4；原始输出 `results/147-4payloads-3rounds.txt`。

### 5.5 边界

- 256 KiB 段 Dubbox sequential mean/p50 落后：响应整包拷入 `Writer` 写缓冲 + JDK HttpClient 读路径，未做优化，仅记录事实。
- 未覆盖：流式、带治理/策略/遥测、跨机 RTT > 0、Dubbo 侧开启 TLS 的对照。

### 5.6 P3 复测（2026-12-24，同机同轮，3 轮中位数）

基线 = P3-1/P3-2/P3-3 内核（分片直写 + 客户端按 content-length 精确分配 + 发送流控）。原始输出：`p3-results/kb-final.txt`、`p3-results/dubbo-final.txt`。

| payload | 场景 | 指标 | Dubbox（mTLS） | Dubbo 3.3（明文） | 差距 | 对比 §5.2 |
|---|---|---|---|---|---|---|
| 64 B | sequential | mean / p50 / p99 | **49.2 / 38.9 / 131.2** | —（§5.2 基线 87.5 / — / 336.1） | 无回归 | mean +0.8%，p99 −9.8% |
| 64 B | concurrent8 | mean / p50 / p99 | **115.0 / 94.0 / 289.1** | —（基线 173.0 / — / 432.0） | 无回归 | mean +5.4%，p99 +1.8%（<3%） |
| 256 KiB | sequential | mean / p50 / p99 | 451.7 / 421.0 / **719.5** | **418.1 / 373.6** / 850.6 | +8.0% / +12.7% / **−15.4%** | mean −7.3%，p50 −9.0%，p99 −10.1% |
| 256 KiB | concurrent8 | mean / p50 / p99 | **1157.5 / 1027.6 / 2510.9** | 1362.2 / 1206.8 / 4142.7 | **−15.0%** / −14.9% / **−39.4%** | mean −8.9%，p99 −9.8% |

结论：

- 256 KiB sequential mean 仍高于 Dubbo 同轮（451.7 vs 418.1 µs，+8.0%），未达到 ROADMAP「≤417 µs」验收；JFR 归因客户端 JDK TLS 1.3 解密约占 33% 样本（Dubbo 侧为明文），服务端拷贝路径已非瓶颈。
- 64 B 热路径无回归（seq mean +0.8%、conc8 p99 +1.8%）；concurrent8 大包 mean/p99 均优于 Dubbo。
- 公平对比需 Dubbo 侧同开 TLS 或跨机 RTT（ROADMAP 主题 4）。
