# P3：ROADMAP 前三个 P0 主题结果（2026-12-24）

> 代码基线：`main`（P3-1/P3-2/P3-3 提交序列，最终 `p3-results/` 同批提交）。环境：bench-host（Linux x86_64，32 核，Java 21.0.13），本地 macOS（Java 17 编译/测试）。原始输出见同目录 `kb-final.txt` / `dubbo-final.txt` / `stream-bench3.txt` / `interop-java.txt` / `interop-go.txt`。

## 0. 验收总览

| 主题 | 验收项 | 结果 | 状态 |
|---|---|---|---|
| 1 大包拷贝路径 | 256 KiB sequential mean ≤ Dubbo 3.3 同轮（≤417 µs） | 451.7 vs 418.1 µs（+8.0%） | **未达标**（见 §1.4 归因） |
| 1 | 256 KiB sequential p99 仍 ≤ −20% | 719.5 vs 850.6 µs（−15.4%） | 未达标（−15.4%，差距收窄） |
| 1 | 64 B 热路径零回归（p99 波动 <3%） | seq p99 131.2 µs（基线 144）；conc8 p99 289.1 µs（基线 298） | **达标**（无回归，略优） |
| 1 | 新增 >16 KiB 分片与直写路径测试 | `GrpcCompatTest` 4、`StreamingIntegrationTest` 大包回归、`FlowControlTest` 4 | **达标** |
| 2 发送流控/公平 | gRPC-Java 客户端 256 KiB/1 MiB/4 MiB 流式 + 大包 unary 全过 | 4 档 × 4 形态（unary/client-stream/server-stream/full-duplex）+ deadline 全 PASS | **达标** |
| 2 | gRPC-Go 客户端同上 | 同上全 PASS | **达标** |
| 2 | 64 B sequential/concurrent8 无回归 | 同 §1.3：seq mean 49.2 / p99 131.2；conc8 mean 115.0 / p99 289.1 | **达标** |
| 2 | 新增窗口耗尽-恢复单测 | `FlowControlTest` 4 用例（流窗口 0→SETTINGS 增量→WINDOW_UPDATE、连接窗口耗尽与恢复、轮转交错、小响应插队） | **达标** |
| 3 全双工/取消/超时 | 三语言 conformance 新增用例全绿 | cases.json 21 用例（+4）：Java 160/160、Go 23/23、TS 23/23 | **达标** |
| 3 | 流式吞吐 ≥ 同轮 grpc-java 的 80% | 4 KiB 93.8%、64 KiB 92.0%、1 MiB 102.8%（MB/s 中位） | **达标** |
| 3 | 取消后 100 ms 内服务端释放流资源（可观测） | Java 断言 ≤100 ms（实测 ~1–3 ms）；Go/TS 经 `StreamStats` 观测 1.9–3 ms | **达标** |

---

## 1. 主题 1：大包响应拷贝路径优化

### 1.1 改动

- 服务端 `H2Server.Writer`：`>16 KiB` 响应按 `hdr9 + body[off,n]` 分片直写连接写缓冲，不再把整包拷入临时缓冲；`BodyAcc` 按 `content-length` 预分配请求体数组；unary 响应头按 `content-length` 缓存（每连接零分配）。
- 客户端 `HttpClientTransport`：自定义 `BodySubscriber<byte[]>`，首包按响应 `content-length` 精确分配目标数组，`onNext` 直接拷贝，替代 JDK 内置 `ByteArraySubscriber` 的 `ArrayList<ByteBuffer>` 收集 + `join` 二次拷贝。
- `Hpack.responseHeaders(int)`：静态索引 `content-length` 拼装头块。
- 新增 gRPC 兼容响应头块（`GRPC_RESPONSE_HEADERS` / `grpcResponseHeaders`），供主题 2 的真实 gRPC 客户端使用。

### 1.2 JFR 归因（bench-host，256 KiB sequential）

`jdk.ExecutionSample` 采样：客户端 JDK TLS 解密路径 `SSLFlowDelegate$Reader.unwrapBuffer` 合计约 33% 样本（125 + 69），服务端 `H2Server.serve` 约 15 个样本；服务端拷贝路径已不是主要热点。即 256 KiB 的剩余差距主要来自 **客户端 JDK HttpClient 的 TLS 1.3 解密**，而 Dubbo 3.3 对照为**明文**。

### 1.3 bench-host 同轮实测（3 轮中位数，KernelBench / DubboTripleBenchClient）

| 指标 | Dubbox（mTLS） | Dubbo 3.3（明文） | 差距 |
|---|---|---|---|
| 64 B sequential mean / p50 / p99 | **49.2 / 38.9 / 131.2 µs** | —（E6 v2 基线 87.5 / — / 336.1） | 无回归（P3-2 时 49.8 / 144） |
| 64 B concurrent8 mean / p50 / p99 | **115.0 / 94.0 / 289.1 µs** | —（基线 173.0 / — / 432.0） | 无回归（P3-2 时 121 / 298） |
| 256 KiB sequential mean / p50 / p99 | 451.7 / 421.0 / 719.5 µs | **418.1 / 373.6** / 850.6 µs | +8.0% / +12.7% / **−15.4%** |
| 256 KiB concurrent8 mean / p50 / p99 | **1157.5 / 1027.6 / 2510.9 µs** | 1362.2 / 1206.8 / 4142.7 µs | **−15.0%** / −14.9% / **−39.4%** |
| 256 KiB sequential rps | 2214 | 2391 | −7.4% |

P3-1 前基线（E6 v2）：256 KiB seq mean 487.2 µs / p50 462.9 / p99 800.0 → 本批 451.7 / 421.0 / 719.5（mean −7.3%、p50 −9.0%、p99 −10.1%）。

### 1.4 未达标说明

- `≤417 µs`（≤ Dubbo 同轮）**未达成**：451.7 vs 418.1 µs（+8.0%）。服务端写路径已直写分片、无整包拷贝，JFR 显示瓶颈在客户端 JDK TLS 解密；Dubbo 侧为明文，差距是 TLS 成本而非拷贝成本。
- p99 `≤ −20%` **未达成**：−15.4%（719.5 vs 850.6 µs）；concurrent8 p99 −39.4% 达标。
- 后续路径：跨机 RTT + 双方同 TLS 的公平基准（ROADMAP 主题 4）；或替换客户端传输层（自研 H2/TLS 客户端）后再评估。

---

## 2. 主题 2：HTTP/2 发送流控与多路复用公平性

### 2.1 实现

- 连接级 + 流级发送窗口（初始 65535；`WINDOW_UPDATE` 增量；`SETTINGS_INITIAL_WINDOW_SIZE` 增量作用于已打开流）。
- 每流 `OutStream` 数据队列 + `ready` 轮转队列 + 惰性写调度线程 `dubbox-h2-writer`（单次持锁最多 8 帧 / 128 KiB），小响应（≤16 KiB 且窗口足够）仍走读线程内联单次写热路径。
- 流级背压水位 `STREAM_HIGH_WATER = 1 MiB`；接收侧初始流窗口 1 MiB、连接接收窗口扩到 1 MiB，按 DATA payload 记账补回。
- 对端兼容：请求 `content-type` 以 `application/grpc` 开头时，响应头回 `content-type: application/grpc`，unary 成功为 `HEADERS + DATA + trailers(grpc-status: 0)`，错误 trailers-only 亦带 gRPC content-type（`GrpcCompatTest` 4 用例）。

### 2.2 真实 gRPC 客户端对端验证（bench-host，mTLS，`experiments/p3-grpc-interop/`）

同一 `InteropServer`（H2Server）由两种官方客户端驱动：

- **gRPC-Java 1.66.0**（grpc-netty-shaded）：`ALL PASS grpc-java`（`interop-java.txt`）
- **gRPC-Go 1.66.0**：`ALL PASS grpc-go`（`interop-go.txt`）

| 形态 | 256 KiB | 1 MiB | 4 MiB |
|---|---|---|---|
| unary（Grpc/Echo） | PASS | PASS | PASS |
| client-stream（Grpc/Collect，4 条聚合） | PASS | PASS | PASS |
| server-stream（Grpc/ServerStream，3 条） | PASS | PASS | PASS |
| full-duplex（Grpc/StreamEcho，先回显后发送下一条） | PASS | PASS | PASS |
| deadline（Grpc/Slow，250 ms） | DEADLINE_EXCEEDED（252 / 250 ms） | — | — |

### 2.3 流控单测

`FlowControlTest`（RawH2Client 原始帧客户端）：`streamWindowZeroHoldsDataThenResumesOnWindowUpdateAndSettings`、`connectionWindowCapsTotalAcrossStreamsAndRecovers`、`roundRobinInterleavesLargeStreamsAndSmallStreamFinishesFirst`、`smallResponseCompletesWhileLargeResponseQueued`。其中连接窗口用例改为「初始流窗口 0 + 单帧 SETTINGS 同时放开两条流」，消除原先依赖时序的偶发失败（5/5 稳定通过）。

---

## 3. 主题 3：全双工流式与取消/超时语义

### 3.1 实现

- 生命周期接口 `DuplexStreamHandler`（`onStart/onMessage/onHalfClose/onCancel`），`StreamSink` 扩展 `endWithError` / `isCancelled`。
- `H2Server` 流状态机 `StreamState` + 入站事件队列 `Event`（`CANCEL`/`HALF_CLOSE`/消息）；handler 线程（Java 21 虚拟线程优先，Java 17 平台线程回退）。
- `RST_STREAM(CANCEL)`：标记取消、中断 handler 线程、触发 `onCancel`、取消 deadline 定时器、回收流与出站队列；取消后 `send` 抛 `IOException`，不再写 trailers。
- deadline 统一：`grpc-timeout`（H/M/S/m/u/n，1–8 位）换算绝对毫秒并与 `dubbox-deadline` 取更严格者；缺失 `dubbox-deadline` 时补齐以通过信封校验；到期发 `DEADLINE_EXCEEDED(4)` trailers 并中断 handler。
- 服务端提前结束响应且客户端未半关闭：发 `RST_STREAM(NO_ERROR)`。
- 流式吞吐热路径（本批新增）：handler 线程内联直写（`Writer.streamMessage`，5 字节前缀 + 消息体分片，免整包拷贝与写线程唤醒）；入站 `readDuplexData` 按「帧头→精确长度消息数组」直接读入，零中间拷贝。
- SDK：Go `Client.NewStream/NewStreamContext`（`Send/CloseSend/Recv/Cancel/Close/GrpcCode`）、TS `DubboxClient.newStream`（`ClientStream.send/end/cancel/recv/response`）。
- conformance：`cases.json` 新增 `client_stream_ok`、`full_duplex_ok`、`cancel_stream_ok`、`deadline_stream_ok`（共 21 用例 + 2 黄金帧）；`ConformanceServer` 注册 `Echo/Collect`、`Echo/ChatDuplex`、`Echo/Hang`、`Echo/Slow`、`Echo/StreamStats`；`validate.py` 增加 accept_stream expect 契约校验。

### 3.2 测试结果

| 套件 | 结果 |
|---|---|
| Java 全仓库（Java 17） | **160 / 160**（`dubbox-transport-http` 40：Conformance 10、DuplexStream 8、FlowControl 4、Governance 5、PolicyLimits 3、StreamingIntegration 9、GrpcCompat 4；新增 `DuplexStreamTest` 8 用例覆盖客户端流/全双工/取消/超时/提前结束/RST_NO_ERROR/超时解析） |
| Go SDK | **23 / 23 conformance**（新增 4 用例 + `ClientStream`），`go test ./...` 全绿 |
| TS SDK | **28 / 28**（conformance 23 + sdk 5），`node --test` 全绿 |
| 夹具自检 | `python3 spec/conformance/validate.py`：21 用例 + 2 黄金帧 ALL PASS |

取消资源释放可观测：`DuplexStreamTest.cancelPropagatesOnCancelAndReleasesWithin100ms` 断言 `onCancel` 与 `activeStreams` 在 100 ms 内归零且 `sink.send` 抛 `IOException`；Go/TS conformance 通过 `Echo/StreamStats`（`active=..;cancelled=..`）轮询观测，bench-host 上实测 1.9–3 ms。

### 3.3 流式吞吐对照（bench-host，同机同轮，3 轮中位数）

同一 gRPC-Java 客户端（窗口 16 条在途，mTLS）分别驱动 **Dubbox H2Server** 与 **grpc-java 1.66.0 服务端**（`Grpc/StreamEcho` full-duplex 逐条回显；`StreamBenchServer` / `StreamBenchClient`）：

| payload × 消息数 | Dubbox MB/s | grpc-java MB/s | 比值 | 判定（≥80%） |
|---|---|---|---|---|
| 4 KiB × 50,000 | 204.0 | 217.4 | **93.8%** | 达标 |
| 64 KiB × 5,000 | 564.9 | 613.7 | **92.0%** | 达标 |
| 1 MiB × 300 | 815.1 | 793.1 | **102.8%** | 达标 |

（优化前 64 KiB 为 78.6% 未达标；内联直写 + 入站零中间拷贝后升至 92.0%。）

---

## 4. 复现

```bash
# 本地：Java 17 全量测试
JAVA_HOME=~/.jenv/versions/17 mvn -B -q test
# Go / TS conformance（需先编译 Java 类：mvn -pl dubbox-core,dubbox-codec-proto,dubbox-transport-http compile）
cd sdks/go && GOTOOLCHAIN=go1.25.0 go test -count=1 ./...
cd sdks/typescript && node --test test/conformance.test.ts test/sdk.test.ts
python3 spec/conformance/validate.py

# bench-host：内核基准（64 B / 256 KiB）
cd /root/dubbox-p3
/usr/lib/jvm/java-21-openjdk-amd64/bin/java -Xms1g -Xmx1g -XX:+UseG1GC \
  -cp "transport:core:codec:e6" dev.dubbox.transport.KernelBench 9461 certs/server.pem certs/server.key certs/ca.pem 64
# bench-host：gRPC-Java / gRPC-Go 对端 + 流式吞吐（详见 experiments/p3-grpc-interop/README.md）
```

## 5. 变更文件

- 内核：`H2Server.java`、`Hpack.java`、`HttpClientTransport.java`、`ConformanceServer.java`
- 接口：`dubbox-core/.../DuplexStreamHandler.java`（新）、`StreamSink.java`
- 测试：`DuplexStreamTest.java`（新）、`GrpcCompatTest.java`（新）、`FlowControlTest.java`、`StreamingIntegrationTest.java`、`RawH2Client.java`
- SDK：`sdks/go/client.go`、`sdks/go/conformance_test.go`、`sdks/typescript/src/index.ts`、`sdks/typescript/test/conformance.test.ts`
- 夹具：`spec/conformance/cases.json`、`spec/conformance/validate.py`
- 实验：`experiments/p3-grpc-interop/`（InteropServer、GrpcJavaClient、StreamBenchServer、StreamBenchClient、Go 客户端、README）
- 结果：`p3-results/`（本文件 + 5 份原始输出）

## 6. 未完成 / 风险

- 主题 1 的 256 KiB mean 目标未达成（+8.0%），根因在客户端 TLS 解密；需要主题 4（跨机 RTT / 同 TLS 公平基准）或自研客户端传输层才能闭环。
- 流式吞吐对照使用同一 gRPC-Java 客户端驱动两侧服务端（隔离服务端流式路径）；Dubbox 自有 Java 客户端尚无 streaming API，端到端 Dubbox-Java 流式吞吐未测。
- 服务端 `grpc-timeout` 仅在 `grpc-timeout` 头存在时参与（`dubbox-deadline` 始终必填）；gRPC 原生客户端仅带 `grpc-timeout` 时由服务端补齐 deadline，已验证（`grpcTimeoutAloneFillsDeadlineAndExpires`）。
- 全双工单流为单 handler 线程串行处理消息；多流并发由连接级轮转与 1 MiB 流级背压约束，未做慢消费者长期压测。
