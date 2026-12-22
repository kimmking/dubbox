# E2 性能下限：结论

**未完全通过（有条件）：单路稳态达标，8 路并发与冷启动首调用不达标。** 在 bench-host（Linux x86_64，32 核，JDK 17 运行，TLS 1.3 + mTLS）上同机、同消息（68 字节 protobuf 形态）、同统计口径对照 grpc-java 1.86.0（Netty shaded）：

| 指标（3 轮中位数） | JDK-only h2（HttpClient + 手写 h2 服务端） | grpc-java 1.86.0 | Δ（JDK 相对 grpc） | 预算（≤ grpc +10%） |
|---|---|---|---|---|
| 顺序 unary p99 | **119.7 µs** | 184.7 µs | **−35.2%** | 达标 |
| 顺序 unary p50 / mean | 29.4 / 41.1 µs | 39.1 / 52.2 µs | −24.8% / −21.3% | 达标 |
| 顺序吞吐 | 24,302 rps | 19,153 rps | **+26.9%** | 达标 |
| 8 路并发 p99（同连接多路复用） | 335.4 µs | 274.3 µs | **+22.3%** | **不达标（超 12.3 pt）** |
| 8 路并发 mean / 吞吐 | 146.9 µs / 53,063 rps | 96.2 µs / 81,816 rps | +52.7% / −35.1% | 不达标 |
| 冷启动首调用（新客户端，含 TLS 1.3 mTLS 握手） | **48.79 ms** | 5.64 ms | **8.65×** | **不达标** |
| 错误数（3 轮 × 2 实现，共 28.2 万次调用） | 0 | 0 | — | 达标 |

## 测了什么

| 项 | 内容 |
|---|---|
| 共同消息 | 68 字节 protobuf 线格式（varint 字段 + 64 字节 payload），两端逐字节回显校验 |
| JDK-only 栈 | `java.net.http.HttpClient`（HTTP/2）+ 手写 HTTP/2 服务端：TLS 1.3 mTLS / ALPN h2 / 帧层 / HPACK 解码（RFC 7541 静态表+动态表+Huffman）/ 流控 WINDOW_UPDATE |
| grpc 栈 | grpc-java 1.86.0 + grpc-netty-shaded，同一 method `bench.v1.Bench/Echo`，mTLS 对等配置 |
| 客户端代码量 | 传输与协议实现（服务端 + HPACK + Huffman 表 + PEM 加载）**525 行**；压测客户端 204 行 |
| 运行环境 | bench-host：32 核 / 125 GB，Linux 7.0，JDK 17（bench-host 上 17 只有 JRE，用 JDK 21 `javac --release 17` 编译、Java 17 运行）；`-Xms512m -Xmx512m -XX:+UseG1GC` 两端一致 |
| 复现 | `./remote_run.sh`（同步到 bench-host → Maven 构建 → 3 轮基准），原始数据 `results/bench-host/run{1,2,3}-*.jsonl` |

## 关键观察

1. **零依赖不等于性能妥协——在单路稳态成立。** 顺序调用下 JDK HttpClient 栈的 p99 比 grpc-java 低 35%、吞吐高 27%；全部用标准库完成，没有 Netty。
2. **并发是手写 h2 服务端的短板。** 8 路流复用同一连接时，服务端按连接单线程串行处理帧并同步解 HPACK，p99 高出 22%、吞吐低 35%；grpc-java 由 Netty event loop 并发处理。这说明内核若选 JDK-only transport，**多路复用并发处理（按流派发）必须进入 4,000 行预算内的性能设计**，否则 8 路以上会成为瓶颈。
3. **冷启动首调用慢 8.65 倍，原因在 JDK HttpClient 客户端而非服务端。** 分解证据：客户端构造耗时 0.33 ms；服务端日志显示从上一请求结束到下一次 `accept()` 相隔约 42 ms，而握手 + 首请求在 7–10 ms 内完成——即 `HttpClient.send()` 在发起 TCP 连接前等待了约 40 ms。bench-host 上 Java 21 运行时同样复现（50.5 ms），不是 17 的回归，也不是 DNS（直接用 127.0.0.1）。长连接复用后该项被摊薄，但 Serverless / Agent 短连接场景无法忽略。
4. **安全默认不拖累性能。** 两端 TLS 1.3 + 双向证书（mTLS）下 28 万次调用 0 错误；单路吞吐与 p99 均优于 grpc-java 的 mTLS 基线。

## 与白皮书预算的关系

- 白皮书 8.2 的 P0 退出条件原文是「p99 ≤ grpc-java +10%」。按本次实测，**单路稳态可以直接守线**；**8 路并发 +22%、冷启动 8.65× 需要修正设计或预算**，否则 P0 结束时应当按「预算为进度让路即失效」的原则处理：
  1. 并发：服务端按 stream 派发到线程池/事件循环（或每个连接独立解析线程），把 8 路 p99 拉回 +10% 内；
  2. 冷启动：P0 明确定义「首调用」是复用连接还是新建连接；新建连接场景接受一次性 ~49 ms（仍在 200 ms 启动预算内），或加连接预热；「首调用 ≤ +10%」按字面口径当前不成立，应显式改写或提供可选 Netty transport 作为逃生门（对应 ADR-07 的「零依赖」承诺边界）；
  3. 预算表需要给 HTTP/2 编解码（HPACK/Huffman/帧层）单列：仅服务端协议实现就 465 行（不含 Huffman 表 60 行），不含流式、HTTP/1.1 回落与 h3。

## 边界与未验证项

- 非 JMH 级微基准：每场景 3 轮、每轮 2 万/2.4 万次调用，数据稳定（见原始 jsonl），但未做 CPU 绑核、隔离 NUMA、关闭 turbo 等；
- 仅 unary 68 字节小消息，不含流式、大 payload、压缩、HTTP/1.1 回落、HTTP/3；
- JDK-only 服务端为实验实现：单连接单线程处理、无优先级树、无 SETTINGS 参数协商（用默认窗口 + 每次 DATA 补 WINDOW_UPDATE）、无 GOAWAY 优雅关闭；线程模型为 Java 17 平台线程（未用 21 虚拟线程）；
- grpc-java 未调优（默认 Netty 配置），对比的是「开箱即用」基线。
