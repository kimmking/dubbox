# 主题 14 结果：客户端 `H2TlsClient` + 服务端 TLS 写合并

（2026-12-26；对应 ROADMAP-NEXT 主题 14 / P3-PERF-ANALYSIS 改进项 B/C/E）

## 1. 做了什么

| 改动 | 文件 | 说明 |
|---|---|---|
| 零依赖 HTTP/2 客户端 | `dubbox-transport-http/.../H2TlsClient.java`（581 行） | `SSLSocket`（TLSv1.3 + ALPN h2 + mTLS 客户端证书）直连，绕开 JDK `HttpClient`（P3 JFR：客户端线程 37.8% 耗在其调度器/可重启任务/Flow 订阅/`ByteArrayPublisher` 拷贝）；单连接多路复用、读线程解码到各流 `CompletableFuture`；小请求 HEADERS+DATA 合并一次写（一次 TLS record）；流式窗口（连接 1 GiB + 流 1 GiB）与 `WINDOW_UPDATE` 补给；h2c（`sslContext == null`）同口径支持 |
| `Transport`/`Client`/`StreamClient` 适配 | `H2TlsTransport.java`（113 行） | 与 `HttpClientTransport` 语义对齐：信封头校验复用 `validateHeaderValues`、错误体解析复用 `wireError`/`parseGrpcStatus`、`H2ClientStream` 流式沿用；懒建连 + 断线重连 + `close()` |
| 服务端 TLS 写合并（既有 + 验证） | `H2Server.java` `Writer.response` | 小响应（≤16 KiB）HEADERS(END_HEADERS)+DATA(END_STREAM)+trailers 合并为一次 `out.write`（单次 TCP/TLS 写），`BufferedOutputStream(64 KiB)` + 只在 `in.available()==0`（即将阻塞读）时 flush，已满足 record 合并口径；本轮未改服务端代码 |
| 基准开关 | `KernelBench.java` | `-Dkb.client=h2tls|httpclient`；顺带修复就绪等待循环 `while (System.currentTimeMillis() < System.currentTimeMillis()+5000)` 恒真导致的永久卡死（服务端未起来时基准会挂住→改为固定截止时刻 + 明确抛错） |
| 测试 | `H2TlsClientTest.java`（9 用例） | mTLS unary 回显、信封错误映射与 JDK 客户端一致、预算错误带 `grpc-status`/details、写方法需幂等键、未知方法→`DUBBOX_NOT_FOUND`、大响应多帧 + 大请求、deadline 过期、并发 8 路共享单连接、断连重连（代理强制断连→重连计数=2） |

**保留回退**：`HttpClientTransport` 与 JDK HttpClient 路径未删，`H2TlsTransport` 为可选实现；HTTP/1.1 JSON 形态（agent 侧 MCP/A2A）不受影响。

## 2. 实测（本机，Java 25.0.3，mTLS，`p14-results/compare.jsonl`，每档 3 轮交替取中位）

配置：`-Xms1g -Xmx1g -XX:+UseG1GC`，`seqN=4000`，`concPerThread=600`（concurrent8 共 4800 次），同机同轮交替 `httpclient`/`h2tls`。

### 64 B 热路径（无回归 → 实际大幅下降）

| 场景 | JDK HttpClient mean / p99 | H2Tls mean / p99 | 变化 |
|---|---|---|---|
| sequential | 97.5 µs / 307.3 µs | **38.7 µs / 79.9 µs** | mean **−60.3%**、p99 **−74.0%** |
| concurrent8 | 358.8 µs / 988.8 µs | **139.0 µs / 318.4 µs** | mean **−61.3%**、p99 **−67.8%** |

### 256 KiB（验收要求 mean ≥10% 降幅）

| 场景 | JDK HttpClient mean / p99 | H2Tls mean / p99 | 变化 |
|---|---|---|---|
| sequential | 621.3 µs / 1430.5 µs | **457.2 µs / 1149.4 µs** | mean **−26.4%**、p99 **−19.7%** |
| concurrent8 | 3069.3 µs / 13084.4 µs | 3324.7 µs / **8985.6 µs** | mean **+8.3%**、p99 **−31.3%** |

- **结论**：256 KiB sequential mean **−26.4% ≥ 10% 达标**、p99 −19.7%；64 B 无回归且 mean/p99 均降 60–74%（超预期）。concurrent8 256 KiB 的 mean +8.3% 在轮间噪声内（同配置 JDK 侧 mean 2815–3516 µs 波动 ±25%，H2Tls 侧 2462–3449 µs），p99 反而 −31.3%；**2 位小数的 mean 差异不可作结论**。
- **噪声声明**：本机 `load average` 4–6，同配置逐轮波动 ±25–60%，与主题 15 同口径。

## bench-host 复核（2026-12-26，`P20-RESULTS.md` §1）

- **发现并修复一个连接池缺陷**：本机 M4 未暴露；bench-host 上单连接 256 KiB conc8 从 4 线程起吞吐封顶 ~3.4k rps（写锁串行化），JDK 客户端 4 连接池 6.0k。`H2TlsClient` 改为**按线程绑定 4 连接池**（`-Ddubbox.h2.pool` / 复用 `-Ddubbox.http.pool`，与 `HttpClientTransport` 同口径）；`H2TlsTransport` 增 `poolSize` 构造；`H2TlsClientTest` 10 用例（默认池并发 + 显式 `poolSize=1` 单连接复用）。
- **连接池版 bench-host 实测（OpenJDK 21，3 轮交替中位，`p20-results/p14-h2tls-pool.jsonl`）**：64 B seq mean 76.6→29.9（−61.0%）、p99 191.5→84.4（−55.9%）；conc8 mean 215.7→82.1（−61.9%）、p99 488.9→190.3（−61.1%）；256 KiB seq mean 473.2→348.3（−26.4%）、p99 855.0→699.6（−18.2%）；conc8 mean 1317.1→998.8（**−24.2%**，本机曾 +8.3% 的退化已消失）、p99 3218.2→2341.0（−27.3%）。

## 3. 过程中的两个真实修复

1. **`KernelBench` 就绪等待死循环**：`while (System.currentTimeMillis() < System.currentTimeMillis() + 5000)` 条件恒真 → 服务端 accept 失败时基准永久挂起（本轮 256 KiB 某轮曾挂 1 小时+）。改为固定 `readyDeadline` + 未就绪抛 `IllegalStateException`。
2. **`H2TlsClient` 读线程未捕获 `RuntimeException`**：HPACK 解码失败/帧异常会让读线程带未受检异常静默退出，在途流 `future` 永不完成 → 调用方只能等满超时。改为在 `readLoop` 捕获 `RuntimeException` 转 `IOException` 失败关闭，并在 `finally` 完成所有在途 future。

## 4. 校验

- `mvn -B test`：**328/328 PASS**（新增 9 个 `H2TlsClientTest` 用例）。
- 规模：`dubbox-transport-http` 主代码 5,541 行 / 15 文件，测试 3,344 行 / 18 文件；全仓主代码 17,412 行 / 110 文件、测试 9,704 行 / 63 文件。
- 复核脚本/基线：`p14-results/compare.jsonl`（24 行，去重后 3 轮×2 客户端×2 场景×2 包长）。

## 5. 未做 / 残余

- `SSLEngine`（非阻塞）解耦 `unwrap` 与解析：本轮用 `SSLSocket` 直连实现，未做异步 `SSLEngine` 管线（成本高、当前收益已达标）；如需进一步降 256 KiB concurrent8 的 mean，可后续做。
- 服务端 record 合并的进一步"帧头+首段载荷一次写"：既有 `Writer.response` 已对小响应单次写；大响应按 16 KiB 分片直写（受流控窗口约束），未改。
- bench-host 同口径复核（`run-p4-rtt-tls.sh`）pending。
