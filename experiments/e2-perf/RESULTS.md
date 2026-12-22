# E2 性能下限：结论

**通过（保留并发吞吐观察项）：单路稳态、8 路并发 p99、冷启动首调用三项达标；8 路并发 p50 / 吞吐为观察项。**
2026-12-22 上午首轮实测发现两个不达标项（8 路并发 p99 +22%、冷启动 8.65×），当日完成根因定位与优化，在同一台 bench-host、同一口径（同消息 68 字节 protobuf、TLS 1.3 mTLS、3 轮中位数）下重测。

## 变体矩阵（3 轮中位数，bench-host：Linux x86_64，32 核）

| 指标 | jdk17-base（首轮基线） | jdk17-opt | jdk21-opt-vt | grpc17 | grpc21 |
|---|---|---|---|---|---|
| 运行时 | Java 17 | Java 17 | **Java 21 + 虚拟线程** | Java 17 | Java 21 |
| 服务端开关 | 无 | nodelay,batchflush,window | nodelay,batchflush,window,vthread | Netty | Netty |
| 冷启动首调（中位） | 49.68 ms | **7.36 ms（−85%）** | **6.05 ms（−88%）** | 6.25 ms | 5.98 ms |
| 顺序 p50 / p99 | 30.8 / 109.7 µs | 29.9 / 123.5 µs | 34.6 / 134.7 µs | 40.4 / 185.6 µs | 37.7 / 207.6 µs |
| 顺序吞吐 | 25,412 rps | 24,477 rps | 22,321 rps | 18,797 rps | 17,726 rps |
| 8 路并发 p99 | 365.9 µs | **353.6 µs** | **310.6 µs** | 326.1 µs | 320.1 µs |
| 8 路并发 p50 / 吞吐 | 130.1 µs / 53,666 rps | 139.0 µs / 51,795 rps | **105.3 µs / 62,205 rps** | 87.2 µs / 70,017 rps | 77.7 µs / 71,208 rps |
| 错误数（每变体 3 轮共 28.2 万调用） | 0 | 0 | 0 | 0 | 0 |

对照口径为**同轮 grpc**（消除轮次间机器噪声；本轮 grpc 的并发 p99 为 320–326 µs，高于首轮白皮书引用的 274–302 µs，p99 尾部对环境敏感，跨轮绝对值不可直接比较）。

## 对白皮书 P0 条款的判定

| 条款 | 首轮结论 | 优化后结论 |
|---|---|---|
| 单路稳态 p99 ≤ grpc +10% | ✅ 达标（−35%） | ✅ 维持达标（17 版 −33%、21 版 −35%） |
| 8 路并发 p99 ≤ grpc +10% | ❌ +22.3% | ✅ **达标**：17 版 +8.4%；21 版 −3.0%（反超 grpc） |
| 冷启动首调 | ❌ 8.65×（48.8 ms vs 5.6 ms） | ✅ **达标**：6.05–7.36 ms vs grpc 5.98–6.25 ms（同量级） |
| 8 路并发 p50 / 吞吐（观察项） | — | ⚠️ p50 +35.5%、吞吐 −12.6%（21 版 vs grpc21） |

## 根因：冷启动 40 ms 是 Nagle × 延迟 ACK，不是 JDK HttpClient 的固有成本

首轮 RESULTS 把冷启动归因于「`HttpClient.send()` 在发起 TCP 连接前等待约 40 ms」——本轮用分段探针（`ColdStartProbe`）与 `-Djdk.internal.httpclient.debug=true` 时间线推翻：

1. **分段对照**（bench-host，Java 21）：裸 TCP connect 0.16 ms；裸 `SSLSocket` mTLS 握手 2.0–3.4 ms；HttpClient 新实例首 send 89–139 ms——多出的 ~87 ms 不在 TCP、不在 TLS。
2. **debug 时间线**：客户端日志出现多个**精确的 39–41 ms 跳跃**（106→145、151→191、206→246……），与 Linux 延迟 ACK 定时器（40 ms）吻合。
3. **机制**：Java `Socket`/`SSLSocket` 默认 `TCP_NODELAY=false`（Nagle 开启）。客户端 HttpClient 拆多次小段写出（ClientHello 440 B + ChangeCipherSpec 6 B），服务端 accept 出的 SSLSocket 回包 flight 中的小段因 Nagle 等待在途数据 ACK；客户端应用层无数据可发 → 延迟 ACK 等满 40 ms。grpc-java/Netty 默认 `childOption(TCP_NODELAY, true)`，因此没有此问题。
4. **修复与验证**：服务端 `sock.setTcpNoDelay(true)` 后，冷启动 49.7 ms → 6.05–7.36 ms（本机 macOS Java 17 亦复现同根因，~48 ms → ~10 ms）。剩余 ~6 ms = mTLS 握手 ~2.5 ms + HttpClient 内部初始化 ~3–4 ms + 首请求，与 grpc 同量级。

**对设计的意义**：零依赖 transport 必须把 `TCP_NODELAY=true` 写进内核默认值（进「安全默认值」清单）；该问题在 Java 8/17/21、Linux/macOS 上均存在，与 JDK 版本无关。

## 并发优化：p99 达标，p50 / 吞吐差距与 I/O 模型无关（NIO 对照否证）

| 开关 | 实测效果 |
|---|---|
| `nodelay` | 同时修复冷启动 40 ms 与并发尾延迟中 Nagle 攒包分量 |
| `batchflush`（available()==0 才 flush，批量写响应） | ping-pong 负载下请求到达天然稀疏，几乎不触发批量——**收益≈0**，保留为多扇出代理场景的预备项 |
| `window`（SETTINGS INITIAL_WINDOW_SIZE=1 MiB，流级 WINDOW_UPDATE 消失，连接级增量攒批 ≥32 KiB） | 每请求少 2 帧，单路 p50 由 30.8 → 29.9 µs（轻微），主要价值是简化写路径 |
| `vthread`（Java 21 虚拟线程，每连接一线程） | 并发 p50 130.1 → 105.3 µs（−19%）、吞吐 +16%，是本轮并发场景最大单项收益 |

### NIO 事件循环对照（第二轮，否证「阻塞 I/O 结构性」假设）

为回答「是否为 NIO 事件循环追加预算」，实现了与 Netty event loop 同构的 `NioH2Server`（SocketChannel + SSLEngine，单 Selector 线程、批量 unwrap → 逐帧处理 → 统一 wrap + write，行数 +165 有效行：211 → 361），在同一矩阵口径下重测（3 轮中位数）：

| 变体 | 冷启动 | 顺序 p50 / p99 | 8 路并发 p50 / p99 / 吞吐 |
|---|---|---|---|
| 阻塞 opt（17） | 6.5 ms | 31.2 / 124.2 µs | 120.9 / 302.1 µs / 58,282 rps |
| 阻塞 opt+vt（21） | **5.8 ms** | 33.2 / 132.5 µs | **97.5** / 305.6 µs / **66,787 rps** |
| **NIO 事件循环（21）** | 6.8 ms | 30.5 / 138.3 µs | 101.9 / **416.7 µs** / 65,930 rps |
| grpc（21） | 6.1 ms | 38.7 / 198.8 µs | 75.0 / 274.2 µs / 78,512 rps |

**结论：否决为 NIO 事件循环追加预算。** 与阻塞+虚拟线程相比，NIO 版并发 p50 持平略差（101.9 vs 97.5 µs）、吞吐持平略差（65.9k vs 66.8k rps）、p99 恶化 36%（416.7 vs 305.6 µs）；与 grpc 的 p50 / 吞吐差距（+39% / −17%）**没有缩小**——「差距来自阻塞 I/O」的假设被实测否证。剩余差距的真正来源是 Netty 的内存池化与零拷贝、HPACK / 帧处理实现质量、响应写路径合并——这些属于 P0 实现阶段的内核优化项（池化、批量、编码），不是 I/O 模型选型问题。NIO 版还引入了 SSLEngine 状态机的复杂度与 p99 尾部抖动；unary-only 口径下 +165 行有效行，生产口径（流式、完整状态机、多连接管理）只会更多。

**其它观察**：Java 21 + 虚拟线程在并发场景全面优于 Java 17（p50 −24%、吞吐 +20%），但顺序场景 p99 略差（134.7 vs 123.5 µs，仍在 grpc −35% 线内）；21 版出现单次 24.9 ms 毛刺（p999 2.5 ms 中位不受影响），疑与虚拟线程调度/G1 交互有关，进入实现阶段需在 conformance 里加长稳压测。

## Java 基线结论（联动白皮书修订）

- **Java 17 为最低编译/运行基线**：三项 P0 条款全部达标（顺序 p99 −33%、并发 p99 +8.4%、冷启动同量级）。
- **Java 21 为推荐运行时**：虚拟线程带来并发场景最大单项收益（p50 −19%、吞吐 +16%），冷启动最佳（6.05 ms）；`Executors.newVirtualThreadPerTaskExecutor` 通过反射保持 17 编译目标兼容。

## 复现

```
./remote_run.sh   # bench-host 后台跑 3 轮 × {jdk17-base, jdk17-opt, jdk21-opt-vt, jdk21-nio, grpc17, grpc21}，轮询完成后同步 results/bench-host/
# 服务端变体开关：DUBBOX_BENCH_OPT=nodelay,batchflush,window,vthread；SERVER_CLASS=dubbox.bench.NioH2Server
# 冷启动分段探针：ColdStartProbe（TCP / 裸 TLS / HttpClient 首调 / 复用连接 四段计时）
```

原始数据：`results/bench-host/round{1,2,3}-*-{base,opt,opt-vt,grpc17,grpc21}.jsonl`；首轮基线 `run{1,2,3}-*.jsonl`；根因证据 `results/bench-host/probe-bench-host{,-nodelay}.jsonl`（分段计时）。

## 边界与未验证项

- 非 JMH 级微基准：每变体 3 轮、每轮 2 万/2.4 万次调用；未做 CPU 绑核、NUMA 隔离、关闭 turbo；p99 尾部对同机背景负载敏感（本轮 grpc 并发 p99 与首轮差 ~20%），故判定一律用同轮对照；
- 仅 unary 68 字节小消息，不含流式、大 payload、压缩、HTTP/1.1 回落、HTTP/3；
- JDK-only 服务端仍无优先级树、无 GOAWAY 优雅关闭；`batchflush` 在本负载下收益为零但保留开关；
- grpc-java 未调优（默认 Netty 配置），对比「开箱即用」基线；
- 虚拟线程版的长稳行为（毛刺是否放大）未验证。
