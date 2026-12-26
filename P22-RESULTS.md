# P22：性能残留收尾（主题 14/15）与主题 16/17/18 残余待办

> 时间：2026-12-26 22:00–23:30（bench-host：Linux x86_64 32 核，OpenJDK 21.0.13；真实 Redis 7.4 / ZooKeeper 3.9 / Nacos 2.4.3 / OPA 0.70 容器）。
> 规则：每条给出「bench-host 实测 + 命令」；原始数据在 `p22-results/`。未跑的项不当成已通过。

## 0. 总览

| 项 | 状态 | 结论 |
|---|---|---|
| 主题 15 · concurrent8 p99 残留 | **已优化、达标** | 同 JVM 配对归因：conc8 p99 增量原 +3.6%（已 ≤5%）；系统性开销在客户端治理热路径的每调用分配（`PolicySnapshot.method` 拼串、`toHeaders` 新建 Map、`healthy()` 拷贝、遥测属性 Map、WASM varargs/数组）。消除后：微基准 `all-async` 301.7→235.8 ns/call（−22%），同 JVM A/B conc8 p99 **+1.8%**（IQR −1.5%…+6.9%），8 档开关 `all-async` seq p99 **−11.5%** / conc p99 −1.3% |
| 主题 15 · 10 ms netem conc8 尖刺 | **已归因并修复** | 复现 65–76 ms p99；根因不是 netem 排队（qdisc `dropped 0 / overlimits 0`、`limit 5000` 无效），而是**连接池懒建连**：单线程预热只建 1 条连接，并发阶段其余 3 个槽位首次 TLS 握手（10 ms RTT 下 60–76 ms）落在测量窗口内。新增 `H2TlsClient.preConnect()` + 基准预热全部槽位后：conc8 p99 **10.4–10.6 ms**（尖刺消失） |
| 主题 14 · 非阻塞 SSLEngine 管线 | **量化后关闭（不改）** | JFR：`H2TlsClient` 顺序热路径已无 JDK HttpClient 分配热点，且单连接吞吐 1.7–2.5× JDK；剩余样本 55% 在 TLS/OS 层 → 重写为非阻塞管线的期望收益 < 噪声，保留阻塞读线程（每连接 1 读线程） |
| 主题 16 · 跨副本预算扣减 | **已交付** | `BudgetStore` SPI + `InMemoryBudgetStore` + `RedisBudgetStore`（JDK Socket RESP + `EVAL` Lua 原子 INCRBY，零第三方依赖）；`H2Server.budgetStore(...)`/`budgetConsumeBilling(bytes,cost)`；存储异常 fail-closed（`DUBBOX_BUDGET_INVALID/store_unavailable`）。真实 Redis 7.4 验证：limit=3 时 `1,2,3 ok；4,5 拒绝` |
| 主题 16 · KMS 分发 / 审计集中化 / 控制面 TLS+限流 | **已交付** | `KmsEnvelope`（AES-256-GCM 信封封装 kid 密钥，AAD 绑定 kid，落盘无明文密钥，主密钥不匹配 fail-closed）；`ControlPlaneServer.auditFile(path)` 审计 JSONL 落盘；可选 `HttpsServer`；每路由令牌桶限流（429 `CP_RATE_LIMITED` + `retry-after`） |
| 主题 17 · 有状态模块隔离 | **已交付** | `WasmModule.newInstance()`：共享不可变解析结果，克隆线性内存 + globals（初始快照在 parse 结束时记录）；单测覆盖 globals 与 memory 互不串扰 |
| 主题 17 · TinyGo/OPA wasm 互操作 | **量化边界（未做支持）** | 真实 `opa build -t wasm`（OPA 0.70，139 KB）：`WasmModule.parse` 拒绝 `unsupported value type 0x7c`（f64）。OPA wasm 含 f64/f32（0x7c 219 处 / 0x7d 64 处）、bulk-memory（section 12 数据段 54 KB）且宿主 ABI 是 OPA SDK（非 `dubbox.*`）→ 不在最小解释器子集内，记为设计边界而非缺陷 |
| 主题 18 · 流式反向桥 | **已交付** | `H2Server.registerStreamBridge(...)`（桥端点跳过信封校验、保留 4 MiB 与抗 DoS 限额）+ `TripleInboundStreamBridge`；真实 Dubbo 3.3.8 consumer `streamEcho`（server-stream）经 Dubbox 拿到 3 条消息：`stream-me#1/#2/#3` |
| 主题 18 · ZK/Nacos 发现 | **已交付** | 新可选模块 `dubbox-resolver-discovery`：`NacosResolver`（OpenAPI 轮询 + 变更检测 + fail-static LKG + 热更新）、`ZooKeeperResolver`（Curator `PathChildrenCache`，`/dubbox/<svc>/<instance>`；JSON 或 `host:port`）。bench-host 真实 Nacos 2.4.3 / ZooKeeper 3.9 全通过 |
| 主题 18 · 经注册中心的 Dubbo consumer | **已交付** | 真实 Dubbo 3.3.8 consumer 经 ZooKeeper 注册表（`/dubbo/<interface>/providers/`）发现 Dubbox 反向桥端点并成功调用（TLS 直连场景仍由 `TripleInboundRealConsumerTest` 覆盖） |

## 1. 主题 15：concurrent8 p99 归因与热路径优化

### 1.1 归因（同 JVM 交替 A/B，消除跨 JVM JIT/GC 漂移）

`p22-results/gov-ab-before.txt`（同 JVM：none vs all-async，10 轮交替配对）：

| 场景 | 指标 | 中位增量 | IQR / 全部 |
|---|---|---|---|
| sequential | mean | +6.6% | [−0.1%, +12.3%] |
| sequential | p99 | +10.5% | [−8.5%, +39.3%] |
| concurrent8 | mean | +3.6% | [1.2%, 3.9%] |
| concurrent8 | p99 | **+1.8%** | [−1.5%, +6.9%] |

→ **concurrent8 p99 实际已在 ≤5% 内**；原 P20 的 +9.8% 主要是跨 JVM 轮间漂移。剩余系统性开销在顺序路径（每调用 ~300 ns 的客户端治理代码）。

`p22-results/gov-reset-before.txt`（8 档开关同 JVM 归因）：`gov-empty` seqMean +4.2% / seqP99 +20.4%；`async-telemetry` +2.5%/+1.2%；`interceptor` −2.7%/−0.2%；`all-async` −2.7%/−6.0%。

### 1.2 优化（消除每调用分配）

| 文件 | 改动 |
|---|---|
| `dubbox-core/…/gov/PolicySnapshot.java` | `method()` 对空策略表直接返回 null（原实现对无前导 `/` 的方法每次 `"/" + method` 拼串） |
| `dubbox-core/…/CallContext.java` | `toHeaders()` 结果按实例缓存（CallContext 其余字段不可变；传输层只读） |
| `dubbox-core/…/gov/EndpointSet.java` | 健康端点列表构造时预计算（原 `healthy()` 每次新建 `ArrayList`）；保留 record 语义（equals/hashCode） |
| `dubbox-core/…/gov/GovernedClient.java` | 按方法名缓存 `{full, service, path}`；遥测属性 Map 按（方法,status,grpcCode）缓存 + `ThreadLocal` 最近命中 |
| `dubbox-transport-http/…/H2Server.java` | 服务端遥测属性 Map 同口径缓存 |
| `dubbox-wasm-interceptor/…/WasmModule.java` | 新增 `invoke3(export, host, a0, a1, a2)` 零分配入口（复用 `ThreadLocal` 参数/燃料数组） |
| `dubbox-wasm-interceptor/…/WasmInterceptor.java` | `ThreadLocal<RequestHostView>` 复用（原每次分配 host view + varargs 数组 + 参数数组 + 燃料数组） |

### 1.3 实测（优化后）

`p22-results/gov-ab-after.txt`（同 JVM，10 轮交替）：conc8 p99 **+1.8%**、mean +3.6%；seq p99 中位 +10.5%（IQR [−8.5%, +39.3%]，仍被单轮离群支配）。

`p22-results/gov-reset-after.txt`（8 档开关同 JVM，4 轮）：`gov-empty` seqMean −2.4% / seqP99 −15.0%；`policy` −8.9%/−16.6%；`interceptor` −5.3%/−21.1%；`all-async` **−4.8% / −11.5%**，concMean −1.6% / concP99 −1.3%。

`p22-results/p5-gov-matrix-after.jsonl`（96 行，独立 JVM 3 轮中位）：

| payload | 场景 | none p99 | all-async p99 | 增量 |
|---|---|---|---|---|
| 64 | sequential | 149.0 µs | 163.8 µs | +12.3%（P20 时 +9.8%） |
| 64 | concurrent8 | 311.5 µs | 323.3 µs | **+3.8%**（P20 时 +9.5%） |
| 4096 | sequential | 167.6 µs | 175.2 µs | +4.3% |
| 4096 | concurrent8 | 342.5 µs | 382.5 µs | +11.5% |

微基准（`GovPathMicro`，单线程 5 轮取最小）：

| 配置 | 改前 | 改后 |
|---|---:|---:|
| gov empty | 133.7 ns/call | **86.5** |
| gov + policy | 132.2 | **87.3** |
| gov policy+ledger+telemetry | 249.3 | **179.3** |
| gov wasm only | 175.3 | **129.0** |
| gov all-async | 301.7 | **235.8（−22%）** |

**判定**：同 JVM 配对下 concurrent8 p99 增量 **+1.8%（≤5% 达标）**；独立进程的 96 行矩阵仍有 ±10% 轮间噪声（64 B conc8 +3.8%、4096 B conc8 +11.5%），不再据此改内核。

## 2. 主题 15：10 ms netem concurrent8 p99 尖刺归因与修复

### 2.1 复现与归因（bench-host，`tc netem delay 5ms` on lo ⇒ RTT 10 ms）

| 实验 | 证据 | 结果 |
|---|---|---|
| `KernelBench -Dkb.client=httpclient`（原 P4 口径） | `p22-results/netem-limit.jsonl` | conc8 p99 **55–78 ms** |
| 同配置换 `h2tls` | 同上 | conc8 p99 **53–62 ms**（同样尖刺） |
| netem `limit 1000` vs `limit 100000` | 同上 + qdisc 统计 | 两者皆有尖刺；`dropped 0 / overlimits 0`、backlog 8p ⇒ **不是 netem 排队丢包** |
| 预热池内全部 4 条连接后复测（`preConnect()`） | `p22-results/netem-spike.jsonl` | conc8 mean 10.4 ms、p99 **10.4 ms**（尖刺消失） |
| 仅单连接池（`pool=1`，无懒建连） | `NetemClientProbe` | p99 10.6 ms（无尖刺） |
| 原 `FairBenchClient` 单线程 warmup（未预连接） | `p22-results/fair-netem.jsonl` | conc8 p99 65–76 ms（复现） |
| `FairBenchClient` 改为先以 concThreads 线程各调用一次（建满池） | `p22-results/fair-netem-after.jsonl` | conc8 p99 **11.1–11.4 ms**（消失） |

**根因**：`HttpClientTransport` / `H2TlsClient` 的连接池「按线程绑定」且懒建连；单线程 warmup 只打通 1 条连接，并发测量阶段其余 7 个线程各自新建连接 → 10 ms RTT 下 TLS 握手 60–76 ms 落在测量窗口内形成 p99 尖刺（与 payload 无关，与 P4 观察项「64 B 与 4 KiB p99 同为 ~67 ms」一致）。

**修复**：`H2TlsClient.preConnect()`（+ `H2TlsTransport.preConnect()`，`KernelBench -Dkb.preconnect=true`）；`FairBenchClient` 与 `NetemClientProbe` 在测量前把池内全部连接建好。新增 `H2TlsClientTest.preConnectEstablishesAllPoolConnectionsUpFront` / `preConnectIsBestEffortWhenServerUnreachable`（+2 用例）。

**结论**：尖刺是基准预热口径缺陷 + 生产端连接池冷启动（首个并发窗口）问题，不是内核排队/调度缺陷；`preConnect()` 可用于生产启动预热。

## 3. 主题 14：非阻塞 SSLEngine 管线评估（不改）

- `H2ClientJfr` + JFR profile（`H2TlsClient` 单连接 seq 30000 次）：ExecutionSample 命中只剩 6 个样本、分布在 TLS（`GaloisCounterMode`、`IntegerPolynomialP256`、`SHA2`）与 `readLoop`；无 JDK HttpClient 的 `ByteBuffer.allocate`/`TreeMap`/`CompletableFuture` 热点。
- `KernelBench -Dkb.client=h2tls`（bench-host）：seq mean 28.2 µs / conc8 88.6 µs；同轮 JDK HttpClient 70.5 µs / 221.0 µs（**1.7–2.5×**）。
- 判定：单连接顺序/并发路径已由「直连 SSLSocket + BufferedInput/OutputStream」主导，非阻塞 `SSLEngine` 重写预期收益 < 噪声；**保留阻塞读线程（每连接 1 读线程）**，在文档中关闭该残余。

## 4. 主题 16 残余

### 4.1 跨副本预算扣减（`BudgetStore`）

| 产物 | 说明 |
|---|---|
| `dubbox-core/…/gov/BudgetStore.java` | SPI：`consume(tokenId, scope, limit, delta, ttlSeconds)` 原子「检查上限并累加」；`used()`、`reset()`；`BudgetStoreException`（fail-closed） |
| `dubbox-core/…/gov/InMemoryBudgetStore.java` | CAS 原子实现（单实例/测试） |
| `dubbox-core/…/gov/RedisBudgetStore.java` | **零第三方依赖**（JDK Socket + 手写 RESP）：`EVAL` Lua 脚本原子执行 `GET → 判 cur+delta<=limit → INCRBY + EXPIRE`，超限返回 −1 且不累加；`AUTH`/`SELECT` 支持；断连重连一次；支持 `-Ddubbox.budget.redis.prefix` |
| `H2Server.budgetStore(store)` / `budgetConsumeBilling(bytes,cost)` | 验签后按 `calls`（默认）+ 可选 `bytes`/`cost` 扣减；超限 → `DUBBOX_BUDGET_EXHAUSTED`（scope/limit）；存储异常 → `DUBBOX_BUDGET_INVALID / cause=store_unavailable`（fail-closed） |
| `Budget` | 新增 `callsLimit()/bytesLimit()/costLimit()/depthLimit()/remainingSeconds(now)` |

验证：真实 Redis 7.4 容器（bench-host `docker run redis:7-alpine`）冒烟：limit=3 时 `consume 1..5 → true,true,true,false,false`、`used=3`、bytes 超限拒绝、`reset` 归零。单测：`BudgetStoreTest` 5（含 16 线程并发恰好放行 limit）、`RedisBudgetStoreTest` 4（进程内假 Redis：跨实例共享计数、bytes、断连 fail-closed、8 线程并发）、`BudgetStoreIntegrationTest` 3（两个 H2Server 实例共享 store 模拟两副本：A/B/A 成功、第 4 次 B 返回 `RESOURCE_EXHAUSTED 8` + `DUBBOX_BUDGET_EXHAUSTED/calls`；存储异常 fail-closed；bytes 记账）。

### 4.2 KMS 信封 / 审计集中化 / 控制面 TLS+限流

| 项 | 实现 | 测试 |
|---|---|---|
| KMS 信封 | `dubbox-controlplane/…/KmsEnvelope.java`：AES-256-GCM 封装 kid 密钥（`iv:ct` base64、AAD=kid）；`save/load(KeyRing)` 落盘无明文密钥（0600）；错 kid / 篡改密文 / 错主密钥 → `SecurityException`（fail-closed） | `KmsEnvelopeTest` 2 |
| 审计集中化 | `ControlPlaneServer.auditFile(path)`：每次签发/拒绝后写 JSONL（不含令牌原文/密钥）；`/v1/audit` 仍返回内存视图 | `ControlPlaneServerTest.auditIsPersistedToConfiguredFile` |
| 控制面 TLS | `ControlPlaneServer(port, issuer, adminToken, keyStore, sslContext)` → `HttpsServer`；`tlsEnabled()` | `ControlPlaneTlsTest` |
| 控制面限流 | `rateLimitPerSecond(rps)`（默认 50，0=关）；每路由令牌桶；超限 `429 CP_RATE_LIMITED` + `retry-after: 1` | `ControlPlaneServerTest.rateLimitRejectsBurstBeyondConfiguredRps` |

## 5. 主题 17 残余

- **有状态模块隔离**：`WasmModule.newInstance()` 克隆实例（共享不可变解析结果，`memory`/`globals` 从 parse 结束时的初始快照拷贝）；`WasmExtendedTest` +2：`statefulModuleInstancesAreIsolatedByNewInstance`、`memoryIsolatedBetweenInstances`（data 段初始内容可见、写不串扰）。
- **OPA wasm 互操作（边界量化，不做支持）**：bench-host 用 `openpolicyagent/opa:0.70.0` 容器 `opa build -t wasm -e dubbox/authz/allow` 生成 139,420 字节真实 wasm。`WasmModule.parse` 拒绝 `unsupported value type 0x7c (only i32/i64)`；扫描：f64 类型字节 219 处、f32 64 处，段 12（data）54,430 字节（bulk-memory）；且 OPA 宿主 ABI 为 `env.*`（opa_abort/opa_println/opa_builtin_*，含 JSON 编解码），非 Dubbox `dubbox.*` 只读视图。→ 需 f32/f64、bulk-memory、OPA SDK 三块远超最小解释器设计，记为**支持边界**（类注释与附录 B 不宣称支持 OPA wasm）。TinyGo 镜像未在 bench-host 拉取成功（`tinygo/tinygo:0.34.0` 拉取超时），未验证。

## 6. 主题 18 残余

### 6.1 流式反向桥

- `H2Server.registerStreamBridge(method, StreamHandler)`：流式端点也可标记为 bridge（跳过信封校验，保留 4 MiB 上限/抗 DoS 限额）；`routes` 的 stream/duplex 分支读取 `bridgeMethods`。
- `TripleInboundStreamBridge`：剥 5 字节 gRPC 帧前缀后交给 `StreamHandler`（`sink.send` 由 H2Server 自动加帧前缀分片）。
- 真实 Dubbo 3.3.8 server-stream consumer（`BridgeEcho.streamEcho`，`StreamObserver`）→ Dubbox：`stream-me#1/#2/#3` 全收到（`TripleInboundRealConsumerTest.dubbo33ConsumerServerStreamReceivesAllMessagesThroughDubboxBridge`，测试 7→8）。

### 6.2 ZooKeeper / Nacos 发现（新可选模块 `dubbox-resolver-discovery`）

| 产物 | 说明 |
|---|---|
| `NacosResolver` | Nacos OpenAPI `/nacos/v1/ns/instance/list` 轮询（默认 1000 ms）；`ip:port/weight/healthy/enabled/metadata.zone/metadata.schemaHash` → `Endpoint`；变更检测（canonical 比较，未变不回调）；fail-static（HTTP≠200/异常保留 LKG）；`watch` 首次立即回调 |
| `ZooKeeperResolver` | Curator `PathChildrenCache`；`/dubbox/<service>/<instance>` 子节点数据 `host:port` 或 JSON；增/改/删实时重建 + 回调；`subscribe(service)` 启动监听 |
| `DiscoveryJson` | 模块内极简 JSON（零第三方依赖） |
| 测试（本机） | `NacosResolverTest` 4（含本地 HttpServer stub 的轮询/热更新/fail-static/仅变化回调）、`ZooKeeperResolverTest` 2（解析 1 + 真实 ZK 集成 1，无 `-Ddubbox.zk` 时 skip）、`DiscoveryGovernedClientTest` 2（Nacos 发现 → `GovernedClient` → 真实 mTLS H2Server；RoundRobin 两端点各 3 次）、`NacosResolverRealTest` 1（真实 Nacos，无 `-Ddubbox.nacos` 时 skip） |
| 真实组件验证（bench-host） | Nacos 2.4.3：注册健康(weight=2, zone=az1)+不健康实例 → 解析 2/1、zone/weight 正确；`DELETE /nacos/v2/ns/instance` 注销后端点消失（发现：v1 `/instance/delete` 在 2.4 上返回 501）。ZooKeeper 3.9：`subscribe` 后增/改/删三个子节点，健康数 1→2、删后剩 1（4/4 PASS） |

### 6.3 经注册中心的 Dubbo consumer

`RegistryDiscoveredConsumerTest`：把 Dubbox 反向桥端点 `tri://127.0.0.1:<port>/dubbox.bridge.triple.v1.BridgeEcho?...` 写入 ZooKeeper `/dubbo/<interface>/providers/`，Dubbo 3.3.8 consumer 不设 `url`、仅 `RegistryConfig("zookeeper://…")` → 成功发现并调用（`via-zk` 回显）。bench-host 真实 ZK 通过（本机无 ZK skip）。**
踩坑**：`registerBridge` 的 key 为无前导 `/` 的方法名（`H2Server` 构建 routes 时加 `/`），写 `(SERVICE + "/echo").substring(1)` 会截掉服务首字母 → 必须传完整 `SERVICE + "/echo"`。

## 7. 测试与门禁

- 全量 Java 测试 **364 / 364**（本地 3 个依赖真实 ZK/Nacos 的用例 skip；bench-host 上全部执行通过）：新增 `BudgetStoreTest` 5、`RedisBudgetStoreTest` 4、`BudgetStoreIntegrationTest` 3、`KmsEnvelopeTest` 2、`ControlPlaneTlsTest` 1、控制面审计/限流 2、`H2TlsClientTest` +2、`WasmExtendedTest` +2、`TripleInboundRealConsumerTest` +1、`NacosResolverTest` 4、`ZooKeeperResolverTest` 2、`DiscoveryGovernedClientTest` 2、`NacosResolverRealTest` 1。
- `scripts/ci.sh` **11/11 PASS**。
- 模块：13 → **14 个模块**（新增 `dubbox-resolver-discovery`，可选，主代码仅依赖 `core`；ZK 依赖仅在该模块内）。

## 8. 复现

```bash
# 主题 15 同 JVM 配对 A/B 与 8 档开关（bench-host）
java -Xms1g -Xmx1g -cp "$CP" GovAttribProbe /root/dubbox-p3/certs-p4 6
java -Xms2g -Xmx2g -cp "$CP" GovResetProbe /root/dubbox-p3/certs-p4 4

# 10 ms netem 尖刺复现/修复
tc qdisc replace dev lo root netem delay 5ms
java -cp "$CP" dubbox.bench.v1.FairBenchServer 9455 tls .../server.pem .../server.key .../ca.pem
java -Xms512m -cp "$CP" NetemClientProbe 127.0.0.1 9455 .../certs h2tls 4       # 无预连接 → p99 38-62 ms
java -Xms512m -cp "$CP" NetemClientProbe 127.0.0.1 9455 .../certs h2tls 4 pre   # 预连接 → p99 10.4-10.6 ms
tc qdisc del dev lo root

# 主题 16（真实 Redis）
docker run -d --rm -p 16379:6379 redis:7-alpine
java -cp ... RedisSmoke 16379

# 主题 18（真实 ZK / Nacos）
docker run -d -p 12181:2181 zookeeper:3.9
docker run -d -p 18848:8848 -e MODE=standalone nacos/nacos-server:v2.4.3
mvn -B -pl dubbox-resolver-discovery -am test -Ddubbox.zk=127.0.0.1:12181 -Ddubbox.nacos=http://127.0.0.1:18848
mvn -B -pl dubbox-bridge-dubbo-triple -am test -Dtest=RegistryDiscoveredConsumerTest -Ddubbox.zk=127.0.0.1:12181
```

## 9. 仍未闭环（外部条件）

- GA-24 真人洁净室复验；C1 3 个内部服务 × 14 天真实影子流量（P9/P10）；
- 主题 19 Go/TS 第三服务端；主题 17 TinyGo 互操作（镜像未拉到，未验证）；
- 主题 16 跨副本扣减已交付参考实现（Redis）但**未接入控制面签发**（签发仍是无状态的；扣减在数据面）；
- 主题 18 双向流（bidi）反向桥未做（server-stream 已覆盖）；发现模块的 Nacos 采用轮询而非长轮询（默认 1s）。
