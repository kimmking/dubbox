# E6：Dubbox vs Dubbo 3.3 branch 同口径性能对照（147，2026-12-23）

**结论：同机同轮同消息体，Dubbox（含 mTLS）比 Dubbo 3.3 Triple（明文，未开 TLS）更快。**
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
| 环境 | 147（Linux x86_64，32 核），Java 21.0.13，`dubbox-otelcol` 已停 | 同左 |

注：本地 `3.3` 分支比 `origin/3.3` 落后 24 个提交（未拉取）；该 24 个提交以 Triple 错误处理/连接清理为主，未含本基准路径的吞吐优化。

## 2. 方法（与 KernelBench 同口径）

每轮：预热 3000 次 → sequential 20000 次 → concurrent8（8 线程 × 3000 次 = 24000 次）；
每个被测端启动独立 JVM，共 3 轮；数据为 3 轮中位数（括号内为 3 轮原始值）。

- Dubbox 服务端：`dev.dubbox.transport.KernelBench 9444 server.pem server.key ca.pem`
- Dubbo 服务端：`DubboTripleBenchServer -Dport=50072`；客户端：`DubboTripleBenchClient 50072 20000 8 3000`

原始输出：`results/147-3rounds.txt`。

## 3. 结果（147，3 轮中位数）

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
- 复现前提：本地 `~/git/apache/dubbo`（3.3）先 `mvn -DskipTests -pl dubbo-distribution/dubbo-all -am install`；本目录 `mvn -B -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/cp.txt`，把所有 jar 拷到 `lib/`（已 gitignore），即可在 147 上按 §2 命令运行。
