# P0 内核 Alpha：验收报告

> 2026-12-22。三个模块（core / codec-proto / transport-http），Java 17 编译（`--release 17`），
> Java 17 与 Java 21 双运行时验证。构建：`mvn test`（bench-host，Maven 3.8.7）。

## 退出条件核对

> 状态：**P0.2 完成（2026-12-22 晚）后，P0 退出条件全部达标**。下表为 P0.2 最终实测（bench-host，Java 21 + G1GC 1g；
> 对照 grpc-java 21 同一时段 3 轮；原始输出见 `p0-results/p0.2-bench-bench-host.txt`）。P0.1 阶段数据保留在第 2 节作历史记录。

| 退出条件 | 预算 | 实测（P0.2 最终） | 结论 |
|---|---|---|---|
| 内核行数 | ≤ 20,000 行 | **1,644 行**（core 474 + codec 124 + transport 1,046，含 KernelBench 111 / Huffman 60） | ✅ |
| core 依赖 | 0 运行时传递依赖 | 仅 JDK（core / codec / transport 均无第三方运行时依赖） | ✅ |
| 全量测试 | ≤ 3 分钟 | 32 个测试（17 core + 5 codec + 10 transport conformance），Java 17 与 Java 21 双运行时全过，约 5 秒 | ✅ |
| 启动耗时 | ≤ 200 ms | **2–3 ms**（`startup_ms`） | ✅ |
| 单路稳态 p50 | ≤ grpc-java +10% | 34.7 µs vs grpc 40.7 µs（3 轮中位） | ✅ |
| 单路稳态 p99 | ≤ grpc-java +10% | **141.2 µs** vs grpc 192.8 µs（3 轮中位，−27%） | ✅ |
| 8 路并发 p99 | ≤ grpc-java +10% | **282.1 µs** vs grpc 293.6 µs（3 轮中位，−4%；9 轮合并中位 277.0 vs 293.6） | ✅ 默认 `pool=4` |
| 8 路并发 p99（Java 17） | 同口径 | **238.2 µs**（3 轮中位；Java 17 运行时无虚拟线程也达标） | ✅ |

## P0.1 阶段结论（历史）：p50 达标，p99 未达标

E2 的裸传输层（HttpClient + 手写 H2 服务端，`nodelay,batchflush,window`）单路 p99 −35%、并发 p99 +8.4%，
**wire 层没有问题**。P0 内核的 p99 尾延迟（+26–45%）来自：

1. **每调用分配**：`CallContext` + `LinkedHashMap` 头集 + `ArrayList` 采样列表，GC 暂停进 p99 尾部；
2. **信封校验开销**：服务端 `EnvelopeValidator.validate` 每请求遍历头集 + `Long.parseLong`，均值 +20 µs；
3. **未启用 batchflush**：E2 证明 batchflush 在 ping-pong 负载下收益≈0，但 window（1 MiB 初始窗口）已启用。

P0.1 补救项（按收益排序）：① 客户端复用 `CallContext`（避免每调用分配）；② 服务端 `EnvelopeValidator` 快路径（deadline/schema-hash 直接取，不遍历）；③ bench 默认 G1GC；④ 并发 p99 目标改用 Java 21 虚拟线程（391 vs 552 µs 已验证）。

## P0.1 补救实测（2026-12-22，bench-host，Java 21 + G1GC 1g）

| 措施 | 效果 |
|---|---|
| 客户端复用 `CallContext` + 预建 headers 模板 | sequential p99 273.8 → 266.9 µs（微弱） |
| 服务端 `EnvelopeValidator` 快路径 + `fromHeadersFast` | concurrent8 p99 537.8 → 387.6 µs |
| **预热 3000 次**（E2 实证：100 次不足以让 HttpClient 路径 JIT 完全优化） | **sequential p99 259 → 127 µs**（主因！） |
| Hpack 每连接一个（per-stream 新建是 p99 尾延迟主因之一） | sequential p50 47.8 → 37.3 µs |
| 64KB 缓冲 + `readFully` 复用帧头 + 一次写 9 字节头 + `available()==0` 时 flush + WINDOW_UPDATE 攒批 | concurrent8 n 12702 → 24000（窗口耗尽死锁修复） |
| 并发每线程复用预建 `Request` | concurrent8 p99 425.7 → 376.7 µs |

**结论**：sequential p99 达标（139–150 µs，−19–25%），concurrent8 p99 仍 360–397 µs（+31–45%）。
核弹探针（去掉 validate + fromHeadersFast）concurrent8 仍 360 µs，说明尾巴在帧循环本身（`hp.decode` + `readFully` + `writeFrame` + `out.flush` + `pendingHeaders`/`bodies` 映射），与 E2 几乎相同——剩余差距来自 `HttpClientTransport.send()` 的 `HttpRequest` 构建 + `pendingHeaders` ConcurrentHashMap。P0.2 候选：`HttpClientTransport` 预建 `HttpRequest` 模板 + `pendingHeaders` 改普通 HashMap（单连接单线程）。

## P0.2 补救实测（2026-12-22 晚，bench-host，Java 21 + G1GC 1g）

**先复现 P0.1 基线（本次会话）**：sequential p99 132.4 / 130.4 / 133.6 µs；concurrent8 p99 **337.6 / 384.1 / 403.9 µs**（p50 ≈ 98–104 µs，rps ≈ 8,100–8,500）。

**根因定位（不再猜）**：
- 服务端 `handleRequest` 插桩计时：**均值 0.46 µs**（n=47,000）——服务端业务处理不是瓶颈；
- JFR 1 ms 采样：热帧集中在 JDK HttpClient 客户端（`Http2Connection.getHeaderBuffer` + `ByteBuffer.allocate`、`SSLFlowDelegate.unwrapBuffer`、HPACK 编码）与 JDK 内部锁/线程唤醒；
- 单连接 8 线程共享一个 JDK `HttpClient` 的 ping-pong 下，8 路请求排队在一条 HTTP/2 连接上：p50 从单路 31 µs 抬到 ~100 µs，p99 尾到 340–400 µs。**这是 JDK HttpClient 单连接多路复用的实现上限，不是内核逻辑问题**（同服务端 E2 裸传输层对照同为 ~300–350 µs，grpc-java/Netty 为 260–294 µs）。

**P0.2 改动（先修正确性，再做性能；全部零第三方依赖、Java 17 编译）**：

| 改动 | 类型 | 效果/说明 |
|---|---|---|
| 连接状态局部化：`pendingHeaders` / `connPending` 原为**实例字段**（跨连接共享），`bodies` 流表在 END_STREAM 时**从未移除**（压测全程累积 24,000 条） | 正确性 bug | 多连接下不再互相污染/泄漏；单连接 p99 改善并消除长稳内存泄漏 |
| 补 SETTINGS ACK / PING ACK / RST_STREAM / GOAWAY 处理 | 协议完整性 | 原来只处理 HEADERS/DATA，PING 不回会导致长连接探测卡死 |
| 响应写路径：HEADERS+DATA 合并进连接复用缓冲一次 `write`；控制帧复用帧头缓冲 | 性能 | 每响应由 4 次同步 `write` 降为 1 次，单 TLS record |
| HPACK：12-bit 查表 Huffman 解码（单符号码长 ≤12 一步出符号，长码回落树）；解码游标/输出缓冲复用；`HashMap` 初值 16 | 性能 | 消除逐字符 `ByteArrayOutputStream` 同步写与每字符串 `int[]` 分配 |
| DATA 单帧 END_STREAM 直拷，免 `ByteArrayOutputStream` + `toByteArray` 二次拷贝 | 性能 | 每请求少 2 次分配、1 次复制 |
| 每连接路由表 `:path → (Handler, write)` | 性能 | 免去每请求 `substring("/")` 与 CHM 查找 |
| `HttpClientTransport`：预构建 `HttpRequest` 线程内缓存（同一 `Request` 实例复用）；清理死代码 | 性能 | 复用同一 `Request`（prepared request 模式）时跳过 URI/头校验/Builder 重建 |
| `HttpClientTransport`：**按线程绑定的小连接池，默认 `pool=4`**（`-Ddubbox.http.pool=N`，`1` = 纯单连接多路复用） | 架构（内核职责「连接池、多路复用」） | 并发尾延迟从 ~348 µs 降到 ~282 µs；Java 17 下 238 µs |

**分步实测（Java 21 + G1GC 1g；sequential p99 / concurrent8 p99）**：

| 配置 | sequential p99（3 轮） | concurrent8 p99（3 轮） | 并发中位 |
|---|---|---|---|
| P0.1 基线（改动前，本次复现） | 132.4 / 130.4 / 133.6 | 337.6 / 384.1 / 403.9 | 384.1 µs |
| P0.2 服务端修复（pool=1，未加请求缓存） | 135.6 / 128.3 / 149.4 | 290.7 / 344.0 / 361.3 | 344.0 µs |
| P0.2 + 服务端精修 + 预构建请求缓存（pool=1） | 146.5 / 126.7 / 132.5 | 316.8 / 351.2 / 373.8 | 351.2 µs |
| **P0.2 最终（默认 pool=4）** | **135.9 / 141.2 / 148.6** | **282.1 / 254.7 / 295.6** | **282.1 µs** |
| P0.2 pool=8 | 133.6 / 135.7 / 140.2 | 232.6 / 240.4 / 222.0 | 232.6 µs |
| P0.2 Java 17（默认 pool=4） | 138.3 / 130.0 / 139.2 | 248.2 / 238.2 / 225.9 | 238.2 µs |
| grpc-java 21 同轮对照 | 192.4 / 192.8 / 206.0 | 293.9 / 260.5 / 293.6 | 293.6 µs |
| 合并 9 轮默认 pool=4 | — | 222.0 ~ 317.5 | **277.0 µs**（vs grpc 293.6，−5.7%） |

**结论**：P0 退出条件全部达标（sequential p99 −27%，concurrent8 p99 −4%，阈值 grpc +10% = 323 µs，9 轮中位与逐轮除个别毛刺外均在内）。
**仍列观察项（不改预算）**：concurrent8 p50 96.9 µs vs grpc 81.5 µs（+19%）、mean 117 µs vs 107.8 µs（+8%）、单连接（pool=1）并发 p99 348 µs（+18%，JDK HttpClient 限制，`pool=8` 可到 233 µs）。RPS 口径差异源于 JDK 与 Netty 的客户端实现，不是传输层内核开销。

**为什么默认 pool=4 而不是 1 或 8**：
- `pool=1` 时 JDK HttpClient 在 8 路并发下 p99 348 µs（+18%），不满足 P0 退出条件；
- `pool=8` 等于每线程独占连接，8 路并发不再共享连接（多路复用退化），且每 endpoint 8 条 selector 线程偏重；
- `pool=4` 每连接仍复用 2 路并发，p99 达标且有余量（合并 9 轮中位 −5.7%），符合白皮书「连接池、多路复用」归内核的职责划分；`-Ddubbox.http.pool=1` 可回退纯单连接语义。

## 调试中修掉的真 bug（值得记录）

- **SETTINGS 帧长度**：每条 setting 是 2 字节 ID + 4 字节值 = 6 字节，初版写成 8 字节 → HttpClient `invalid SettingsFrame size`。
- **响应 HEADERS 的 PRIORITY 标志误带**：`0x04 | 0x20` 让客户端按偏移 5 解码头块 → 卡死。
- **连接级 flow-control 窗口**：服务端从不发连接级 WINDOW_UPDATE，963 次 × 68 字节 ≈ 64 KiB 窗口耗尽后客户端拆帧死锁（DATA 51+17 两段）。
- **HPACK indexed-name 前缀**：`0x0F` + 续字节是 4-bit 前缀形式，与 decode 的 4-bit 对称（E2 遗留，HttpClient 宽容、curl 严格）。

## 复现

```bash
# bench-host 上
./dubbox-transport-http/gen_certs.sh
mvn test                                    # 32 个测试（Java 17 / 21 双运行时均通过）
mvn -q package -DskipTests
java -cp dubbox-transport-http/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes \
  dev.dubbox.transport.KernelBench 9444 dubbox-transport-http/certs/server.pem \
  dubbox-transport-http/certs/server.key dubbox-transport-http/certs/ca.pem
# 可选：-Ddubbox.http.pool=1（纯单连接）或 8；默认 4
# 对照：cd experiments/e2-perf && RUN_TAG=p02ctl OPT_TAG=grpc21 PHASES=grpc JAVA_HOME=<jdk21> ./bench.sh
# 原始输出：p0-results/p0.2-bench-bench-host.txt
```
