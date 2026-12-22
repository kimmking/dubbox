# P0 内核 Alpha：验收报告

> 2026-12-22。三个模块（core / codec-proto / transport-http），Java 17 编译（`--release 17`），
> Java 17 与 Java 21 双运行时验证。构建：`mvn test`（bench-host，Maven 3.8.7）。

## 退出条件核对

| 退出条件 | 预算 | 实测 | 结论 |
|---|---|---|---|
| 内核行数 | ≤ 20,000 行 | **1,434 行**（core 474 + codec 210 + transport 750，含测试外主代码） | ✅ |
| core 依赖 | 0 运行时传递依赖 | 仅 JDK（core / codec / transport 均无第三方运行时依赖） | ✅ |
| 全量测试 | ≤ 3 分钟 | 32 个测试，bench-host 上 `mvn test` 约 5 秒 | ✅ |
| 启动耗时 | ≤ 200 ms | **2–3 ms**（JVM 启动到 READY） | ✅ |
| 32 个测试 | — | 17 core + 5 codec + 10 transport conformance，全过 | ✅ |
| 单路稳态 p50 | ≤ grpc-java +10% | 41.6–42.0 µs vs grpc 39.1 µs（+6–7%） | ✅ |
| 单路稳态 p99 | ≤ grpc-java +10% | **139–150 µs** vs grpc 184.7 µs（−19–25%）| ✅ P0.1 达标 |
| 8 路并发 p99 | ≤ grpc-java +10% | Java 21：**360–397 µs** vs grpc 274.3 µs（+31–45%）| ⚠️ P0.1 仍未达标 |

## 诚实的结论：p50 达标，p99 未达标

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

## 调试中修掉的真 bug（值得记录）

- **SETTINGS 帧长度**：每条 setting 是 2 字节 ID + 4 字节值 = 6 字节，初版写成 8 字节 → HttpClient `invalid SettingsFrame size`。
- **响应 HEADERS 的 PRIORITY 标志误带**：`0x04 | 0x20` 让客户端按偏移 5 解码头块 → 卡死。
- **连接级 flow-control 窗口**：服务端从不发连接级 WINDOW_UPDATE，963 次 × 68 字节 ≈ 64 KiB 窗口耗尽后客户端拆帧死锁（DATA 51+17 两段）。
- **HPACK indexed-name 前缀**：`0x0F` + 续字节是 4-bit 前缀形式，与 decode 的 4-bit 对称（E2 遗留，HttpClient 宽容、curl 严格）。

## 复现

```bash
# bench-host 上
./gen_certs.sh
mvn test                                    # 32 个测试
mvn -q package -DskipTests
java -cp dubbox-transport-http/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes \
  dev.dubbox.transport.KernelBench 9444 dubbox-transport-http/certs/server.pem \
  dubbox-transport-http/certs/server.key dubbox-transport-http/certs/ca.pem
```
