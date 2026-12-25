# P3 主题 1 未达标分析：256 KiB sequential 差距在哪儿、怎么改

日期：2026-12-24 · 对象：P3 主题 1（大包响应拷贝路径优化）的两项未达标验收
（256 KiB seq mean ≤417 µs、p99 ≤ −20%）。结论只依据本轮可复现的实测与本仓库内的 JFR / 基准原始输出，
不改变 `P3-RESULTS.md` 的记录，只做归因与改进方案。

## 0. 一句话结论

**256 KiB 剩下的 +8% 主要不是「拷贝路径」的钱，而是「只有 Dubbox 这边在算 TLS」的钱。**
服务端整包拷贝已在 P3-1 去掉；把 256 KiB 一次往返拆开看（本地同机同轮，M4 + Java 25）：

| 层 | 256 KiB 一次往返 | 说明 |
|---|---|---|
| 纯 loopback socket 回显（明文） | **68.7 µs** | 不含 TLS、不含 HTTP/2 |
| 同一条路径 + TLS 1.3 mTLS（SSLSocket 回显） | **289–391 µs**（+220–320 µs） | 4 次 AES-GCM（客户端加密/解密 + 服务端解密/加密） |
| KernelBench 当前实现（mTLS + HTTP/2 + JDK HttpClient） | **499–522 µs** | 比 TLS 回显多 ~130–230 µs，是 HTTP/2 + JDK HttpClient 机制开销 |
| 对照组 Dubbo 3.3（bench-host，**明文**） | 418 µs | 无 TLS |

即：256 KiB 的世界里 **TLS 是最大单项（约 45–60% 延迟）**，客户端传输栈是第二项（约 25–35%），
Dubbox 自己的服务端/拷贝代码合计只占个位数百分比（JFR 抽样 5–7%）。

另外本轮发现一个**运行环境前提**：AES-GCM 的硬件加速（HotSpot `UseAES`）在本机 Azul Zulu 17 上是
`false`（纯 Java AES，256 KiB AES-GCM 只有 **0.09 GB/s**），同一个二进制在 Java 25 上是 3.79 GB/s。
同一个 KernelBench 256 KiB 在 Java 17 下是 **6.69 ms**，Java 25 下是 **0.52 ms**，差 13×。
因此「哪个 JDK 跑」对 256 KiB 数字的影响远大于我们所做的任何拷贝优化 —— 基准必须写明运行时。

## 1. 未达标复盘（bench-host，2026-12-24，3 轮中位数）

| 验收项 | 目标 | 实测 | 差距 |
|---|---|---|---|
| 256 KiB seq mean | ≤417 µs（≤ Dubbo 同轮 418.1） | 451.7 µs | +8.0% |
| 256 KiB seq p99 | ≤ −20%（≤680.5 µs） | 719.5 µs（−15.4%） | 差 4.6 个百分点 |
| 64 B 热路径 | 无回归（<3%） | seq p99 131.2（基线 144）、conc8 p99 289.1（基线 298） | 达标 |
| 新增分片/直写测试 | 有 | `GrpcCompatTest` 4、`FlowControlTest` 4 等 | 达标 |

P3-1 自身把 256 KiB seq mean 从 487.2 → 451.7（−7.3%）、p50 −9.0%、p99 −10.1%；concurrent8 p99 −39.4%。
**剩下没走过去的部分，就是下面 4 节拆出来的东西。**

## 2. 证据

### 2.1 bench-host 的 JFR（P3-RESULTS §1.2 原记录）

- `jdk.ExecutionSample`（256 KiB sequential）：客户端 `SSLFlowDelegate$Reader.unwrapBuffer` 合计约 **33%** 样本；
  服务端 `H2Server.serve` 仅 ~15 个样本。→ 服务端写路径和拷贝已经不是热点，热点在客户端 TLS 解密与 JDK HttpClient 读栈。

### 2.2 本地复测（2026-12-24，本机 M4；同机同轮；`dev.dubbox.transport.KernelBench 262144`）

| 运行时 | AES 加速 | 256 KiB seq mean / p50 / p99 | 64 B seq mean / p99 | 备注 |
|---|---|---|---|---|
| Java 17（Zulu 17.0.19）`UseAES=false` | 无（0.09 GB/s） | 6,693.6 / 6,536.4 / 9,188.7 µs | 90.3 / 257.0 µs | 说明：**纯 crypto 占 99%**，不可用于对比 |
| Java 25（Zulu 25.0.3）`UseAES=true` | 有（3.79 GB/s） | 498.8–522.5 / 468.0–476.9 / 1077–1187 µs | 79.4 / 207.4 µs | 下面所有分解用这一档 |

`p3-results/kb-final.txt`（bench-host 的数字）是 Java 21.0.13（x86 AES-NI）下的 451.7 µs；
本地 Java 25 / M4 的 500 µs 量级同阶，**只用于看比例，不与 bench-host 绝对值比较**。

### 2.3 拆层实验（本地，Java 25，同机同轮，256 KiB 一次往返回显）

| 层 | mean | 相对明文增量 |
|---|---|---|
| 明文 `Socket` 回显（256 KiB write→read） | **68.7 µs**（p50 67.8） | — |
| TLS 1.3 mTLS `SSLSocket` 回显（ALPN h2 协商、同目录证书） | **289–391 µs**（p50 284–315） | **+220–320 µs** |
| 同上，强制 `TLS_AES_256_GCM_SHA384` | 289.3 µs | 默认套件本来就是它 |
| 同上，强制 `TLS_AES_128_GCM_SHA256` | 338.9 µs | 无收益（差异在噪声内） |
| 同上，强制 `TLS_CHACHA20_POLY1305_SHA256` | 692.8 µs | 慢 ~2×，不要选 |
| `KernelBench` 当前实现（mTLS + HTTP/2 + JDK HttpClient） | 498.8–522.5 µs | 比 TLS 回显再 +130–230 µs |

> 说明：SSLSocket 回显是最小传输路径（没有 HTTP/2 帧、HPACK、JDK HttpClient 状态机），所以「TLS 税」是
> 289–391 − 68.7 ≈ **220–320 µs**，占 500 µs 的 **45–60%**。剩下 130–230 µs 是 HTTP/2 协议栈 + JDK HttpClient。

### 2.4 Java 25 本地 JFR（256 KiB sequential + concurrent8，1815 个 `jdk.ExecutionSample`）

按「命中的第一类栈帧」归类（含全部栈位置的存在统计在括号里）：

| 类别 | 占比 |
|---|---|
| TLS/crypto（`sun.security.ssl` + `com.sun.crypto`） | **60.1%**（最好栈帧：`DecryptOp.doFinal` 396、`EncryptOp.doFinal` 195、`GCTR.doFinal` 128） |
| JDK HttpClient 内部（`jdk.internal.net.http`） | **23.5%**（`Reader.unwrapBuffer`、`LockingRestartableTask`、`HttpBodySubscriberWrapper.onNext`、`SequentialScheduler`、`ByteArrayPublisher.copy` …） |
| JDK socket IO | 5.5% |
| `H2Server` 自己的代码（含 `Writer.writeDataFrame`、HPACK/Huffman） | 5.5%（HPACK 仅 0.4%） |
| 其他 JDK 核心 | 4.9% |

只看 **客户端线程**（计时的那条线程）：TLS/crypto **53.6%**、JDK HttpClient 内部 **37.8%**、其他 8.5%。
→ 客户端线程上一半是 TLS，四成是 JDK HttpClient 自身机制；Dubbox 自己的请求构建不到 1%。

### 2.5 已排除的两个怀疑

- **HTTP/2 流控窗口**：JDK HttpClient 默认 `jdk.httpclient.windowsize = 16 MiB`、
  `jdk.httpclient.connectionWindowSize = 32 MiB`（源码 `Http2ClientImpl.getClientSettings`），256 KiB 不会被窗口卡住，
  不需要调窗口参数。
- **AES 套件选择 / TLS record 参数**：AES-256-GCM 与 AES-128-GCM 在本机差异在噪声内，ChaCha20 反而 2× 慢；
  套件调优不是杠杆。

## 3. 根因排序（按贡献与可改动性）

| # | 根因 | 贡献（256 KiB seq，本地口径） | 证据 | 改动成本 |
|---|---|---|---|---|
| R1 | **对比口径不对称**：Dubbox 侧 mTLS（TLS 1.3 双向认证），Dubbo 3.3 侧明文 | 基准里的 "+8%" 完全落在 TLS 税里 —— 公平对照下应为两方同 TLS 或两方明文 | §2.1、§2.3；P3-RESULTS §1.2 | **0**（改测量，不改代码） |
| R2 | **客户端 JDK HttpClient 传输栈开销**：调度器/重启任务/流订阅包装/`ByteArrayPublisher` 拷贝等，每 256 KiB 约 130–230 µs 全在客户端线程上 | ~25–35% | §2.3、§2.4（客户端线程 37.8%） | 中—高（自研 H2+SSLEngine 客户端）或低（先做局部替换验证） |
| R3 | **TLS 1.3 AES-GCM 成本**：一次往返 4 趟加解密（客户端加密请求 + 服务端解密 + 服务端加密响应 + 客户端解密） | ~45–60% | §2.3（TLS 税 220–320 µs）、§2.4（60.1%） | 不可消（mTLS 是内核默认值），但可让两方同口径 + 选对运行时 |
| R4 | **运行时 AES 硬件加速依赖**：JDK 的 `UseAES=false` 时 AES-GCM 掉到 0.09 GB/s（13× 退化） | 环境依赖，非代码 | §2.2（Java 17 → 6.69 ms，Java 25 → 0.52 ms） | 0（文档 + CI 环境检查） |
| R5 | **残余拷贝**：服务端 `BufferedOutputStream(64 KiB)` 还会把 256 KiB 响应再拷一遍；客户端 `BodySubscriber` 必须把 ByteBuffer 拷入最终 `byte[]`（1 次，API 要求） | 个位数 % | §2.4（H2Server 自有代码 5.5%，含 socket 写） | 低（服务端可去 1 次拷贝，收益小） |

## 4. 改进方案（按顺序做，每步有验收）

### 步骤 A（先修口径，0 行内核代码）— 对应 ROADMAP 主题 4

1. **两方同 TLS 对照**：Dubbo 3.3 打开 Triple TLS（`ProtocolConfig.setSslEnabled(true)` + `bootstrap.ssl(SslConfig)`，
   客户端 `ref.setParameters(Map.of("ssl-enabled","true"))`），与 Dubbox mTLS 同证书目录、同 ALPN。
   - 本轮已把 e6 的 `DubboTripleBenchServer/Client` 加上可选 TLS（`-De6.ssl=true -De6.certDir=...`），
     并在本机跑通（见 `experiments/e6-dubbo-perf/`、`p4-results/`）。
2. **跨机 RTT 与 netem 等效**：本轮新增 `experiments/rtt-proxy/DelayProxy.java`（用户态 TCP 延迟代理，
   按字节排队、固定单程延迟，1 个 RTT = 2×单程；无需 root，本机和 bench-host 都能跑），用于 RTT 0.1/1/10 ms 扫描；
   bench-host 可复现时再叠加 `tc netem` 做一次核对。
3. **重定义验收口径**（见 §5）：把「≤ Dubbo 同轮」改成「同 TLS 状态 / 同网络状态下 ≤ Dubbo 同轮」，
   并单独报告「非 TLS 开销（总延迟 − TLS 税）」。

**验收**：同 TLS 下 256 KiB seq mean 是否落在 418 µs 附近，若已落进，则 R1 是全部差距；
若仍高，再按 B/C 做。

### 步骤 B（客户端传输层替换，主攻 R2）

**目标**：把客户端线程上那 37.8% 的 JDK HttpClient 机制开销拿掉，而不是继续抠服务端。

- **B1 零依赖自研客户端 `H2TlsClient`**（可选模块或 `dubbox-transport-http` 内部类）：
  - `SSLEngine`（TLS 1.3 + ALPN h2 + 客户端证书）直连 `SocketChannel`，单连接一个 64 KiB 读缓冲 + 一个写缓冲；
  - `unwrap` 解密区间直接做 HTTP/2 帧解析（`Reader` 式流式状态机），**payload 只做一次拷贝到 `byte[]`**（API 约定）；
  - 写侧 `wrap` 一次成 16 KiB TLS record，避免 JDK HttpClient 的 `ByteArrayPublisher` + 调度器逐块转发；
  - 发送流控复用 P3-2 服务端那套连接/流窗口记账 + 轮转调度（协议决策已写在 `H2Server.Conn`，可照搬）。
  - 接口仍实现 `dev.dubbox.core.Transport/Client`，三语言 conformance 与 21 用例可直接回归。
  - **预期**：256 KiB seq 减 100–200 µs（本地口径 500 → 300–400 µs），**有望把 bench-host 的 451.7 拉到 ≤417**；
    64 B 热路径还要对一遍无回归（小包上自研客户端可能比 JDK HttpClient 更快，需 3 轮核）。
- **B2 先用可测的中间形态验证假设（半天）**：在现有 `HttpClientTransport` 上绕开
  `HttpResponse.BodySubscriber` 调度器 = 换成 `sendAsync` 后阻塞 `join()`，或 `BodyHandlers.ofByteArray()` 对照，
  **只要测出机制开销是否集中在 `HttpBodySubscriberWrapper/SequentialScheduler`**（JFR 里它排前三），
  若结论模糊就回退到 B1。
- **非目标**：不引入 grpc-java/Netty 当客户端依赖（零第三方依赖原则）。

**验收**：21 用例 conformance 全绿；256 KiB seq mean ≤ Dubbo 同轮同 TLS（或 ≤417 µs，以 A 的口径为准）；
256 KiB seq p99 ≤ −20%（或同 TLS 口径下 ≤ Dubbo）；64 B 热路径 p99 波动 <3%。

### 步骤 C（服务端残余拷贝，低成本顺手做）

- `H2Server.Writer` 大响应路径直接写 `s.getOutputStream()` 还是经 `BufferedOutputStream`？现在 16 KiB 分片经 64 KiB
  BOS 会再拷 1 次（256 KiB）。改法：写侧自带一块 16 KiB+9 B 复用缓冲，**一帧头 + 首段载荷合成一次 TLS record 写**
  （避免 9 B 头单独成 record），后续分片直写；只省 1 次 `arraycopy`，预计个位数 %。
- HPACK 已缓存（0.4% 样本），不再动。

**验收**：64 B 与 256 KiB 同轮无回归；JFR 中 `H2Server` 自有代码占比不超过 5.5%。

### 步骤 D（运行时与环境，防踩回退）

- 基准脚本/文档明确记录：JDK 版本 + `-XX:+PrintFlagsFinal | grep UseAES`；**AES-GCM 走硬件加速要求 `UseAES=true`**。
  本机 Zulu 17.0.19（mac arm64）为 `false`，Java 25.0.3 为 `true`；bench-host 的 Java 21（x86_64）是 `true`。
- CI/结果文档里附带一行 "crypto backend" 字段；避免把「JDK 没有 AES 加速」误读成「Dubbox 内核慢」。
- TLS 套件保持默认（AES-256-GCM）；不要选 ChaCha20（实测 2× 慢），AES-128 无收益。

### 步骤 E（可交付的后续，非本轮必须）

- 若 B1 落地后仍差：把客户端 `SSLEngine` 放到独立线程/虚拟线程做 `unwrap` 与解析解耦（客户端侧异步读），
  或评估「同 TLS 下 p99 尾巴」的 GC 归因（`-Xlog:gc*` + 3 轮 p99 分布）。

## 5. 验收口径建议

| 维度 | 现在 | 建议（写进 ROADMAP 主题 1 与 E6） |
|---|---|---|
| 安全等级 | Dubbox mTLS vs Dubbo 明文 | 同 TLS（都 mTLS 或都明文）为主对照；mTLS vs 明文 作为附注 |
| 网络 | loopback（RTT≈0） | RTT 0.1/1/10 ms × 同 TLS（`DelayProxy` / netem），同机同轮 3 轮中位 |
| 指标 | mean/p50/p99 + rps | 另报「非 TLS 开销 = 总延迟 − 同轮 TLS 税」 |
| 运行时 | 写 Java 21/17 | 写 JDK 发行版 + `UseAES` 值（crypto backend） |

## 6. 复现命令（本轮，本机 macOS）

```bash
export PATH=/opt/homebrew/bin:$PATH
# 重新编译当前 main（旧 target/classes 是 12-23 的 P2 版本，不能直接跑）
JAVA_HOME=$HOME/.jenv/versions/25 mvn -B -q -DskipTests compile

CP=dubbox-transport-http/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes
C=dubbox-transport-http/certs

# 256 KiB seq 基准：Java 25（UseAES=true） vs Java 17（UseAES=false）
$HOME/.jenv/versions/25/bin/java -Xms1g -Xmx1g -XX:+UseG1GC -cp "$CP" dev.dubbox.transport.KernelBench 9563 $C/server.pem $C/server.key $C/ca.pem 262144
$HOME/.jenv/versions/17/bin/java -Xms1g -Xmx1g -XX:+UseG1GC -cp "$CP" dev.dubbox.transport.KernelBench 9563 $C/server.pem $C/server.key $C/ca.pem 262144

# 查运行时有没有 AES 硬件加速
$HOME/.jenv/versions/25/bin/java -XX:+PrintFlagsFinal -version 2>&1 | grep UseAES
$HOME/.jenv/versions/17/bin/java -XX:+PrintFlagsFinal -version 2>&1 | grep UseAES

# JFR 归因
$HOME/.jenv/versions/25/bin/java -Xms1g -Xmx1g -XX:+UseG1GC \
  -XX:StartFlightRecording=filename=/tmp/kb256.jfr,settings=profile \
  -cp "$CP" dev.dubbox.transport.KernelBench 9567 $C/server.pem $C/server.key $C/ca.pem 262144
$HOME/.jenv/versions/25/bin/jfr print --json --events jdk.ExecutionSample /tmp/kb256.jfr > /tmp/kb256.json
# 「拆层」微基准（明文 vs TLS 回显）与 cipher 套件实验是本轮临时脚手架，未入仓库；
# 数字与口径记在 §2.2–§2.3，复跑可在 experiments/rtt-proxy/ 的 DelayProxy 旁重建（同 socket 回显模型）。
```

## 7. 本轮已顺手做的验证（为步骤 A 铺路）

- `experiments/e6-dubbo-perf/`：`DubboTripleBenchServer/Client` 新增 `-De6.ssl=true -De6.certDir=<dir>` 可选 TLS
  （Dubbo 3.3.8 的 `ProtocolConfig.setSslEnabled` + `bootstrap.ssl(SslConfig)` + 客户端 `ssl-enabled=true`），
  本机用仓库 `dubbox-transport-http/certs` 跑通；`-Ddubbo.version=3.3.8` 可从 Maven Central 在本机构建（bench-host 上原用 3.3.8-SNAPSHOT）。
- `experiments/rtt-proxy/DelayProxy.java`：用户态单程延迟代理（不依赖 root/tc），用于 RTT 扫描；
  与同 TLS 对照一起给出「同 TLS × 同 RTT」的公平矩阵。
- 实测与本方案的落地记录见 `p4-results/P4-RESULTS.md`（ROADMAP 主题 4 / 5）。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: c4e434eb-df90-4bc4-b206-5df3d5f631b7:3d8ee4c1-72a7-4054-9330-7741377447bc
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: c4e434eb-df90-4bc4-b206-5df3d5f631b7:3d8ee4c1-72a7-4054-9330-7741377447bc
  ReservedCode2: ""
---
