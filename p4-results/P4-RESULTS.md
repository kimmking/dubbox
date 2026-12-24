# P4：ROADMAP 主题 4 / 5 结果（2026-12-24）

> 代码基线：本批提交（P3 之后）。环境：**本机 macOS（Apple M4，Java 25.0.3，`UseAES=true`）**；
> Dubbo 3.3 用 Maven Central 的 **3.3.8 release**（147 之前用的是 `3.3.8-SNAPSHOT` 分支 HEAD）；
> 147 当晚不可达（`ping`/`ssh` 超时），故本轮所有实测为**本机 loopback**，147 复跑待机器恢复后同一脚本可复现。
> 原始输出：`p4-results/p4.1-local-tls-rtt-*.txt`（主题 4）、`p4-results/p4.2-governance-local-*.txt`（主题 5）。

## 0. 总览

| 主题 | 状态 | 结果一句话 |
|---|---|---|
| 4 跨机 RTT 与 TLS 公平基准 | **本机等效闭环（待 147 核对）** | 同 TLS 口径下 Dubbox 64 B / 256 KiB 的 mean、p99 均优于 Dubbo 3.3 TLS；256 KiB 对 Dubbo 明文仍慢（TLS 税）；RTT ≥1 ms 后三者收敛到网络延迟主导 |
| 5 治理热路径开销与策略评估点 | **已测 + 优化 + SPI** | policy / telemetry / interceptor / GovernedClient 均 ≤+3%（64 B mean）；唯一 >5% 的是 **JSONL ledger（+16.9% mean / +28.2% p99）**；`AsyncCallLedger` 把 ledger 自身增量降到 ~+6.6 µs，但「全开 ≤5%」本地仍未达标（all-async mean +14.0% / p99 +13.1%） |
| 6 真实控制面（Envoy/Istio）+ 影子自动化 | **阻塞，未开始** | 本机无 Docker / k8s，147 不可达；脚本化方案待环境 |
| 7 Dubbo 3.3 Triple 直连桥 | **未做（本轮解锁工具链）** | 已验证 Maven Central 3.3.8 可在本机构建并跑起 Triple（明文 + TLS）服务；下一轮可做 `TripleBridge` |

---

## 1. 主题 4：跨机 RTT 与 TLS 公平基准（本机等效）

### 1.1 本轮新增/改动

| 产物 | 落点 | 说明 |
|---|---|---|
| Dubbo 3.3 Triple 可选 TLS | `experiments/e6-dubbo-perf/src/main/java/dubbox/bench/v1/DubboTripleBenchServer.java` / `DubboTripleBenchClient.java` | `-De6.ssl=true -De6.certDir=<dir>`：服务端 `ProtocolConfig.setSslEnabled(true)` + `bootstrap.ssl(SslConfig)`；客户端 `ref.setParameters({"ssl-enabled":"true"})` + `bootstrap.ssl(...)`；`-De6.host=` 可换 host |
| 本机公平对照证书 | `experiments/e6-dubbo-perf/gen_certs.sh` | 与 `dubbox-transport-http/certs` 同逻辑 + **把本机 LAN IP 写入服务端 SAN**。原因：Dubbo 3.3 Triple 客户端 TLS 在本机把 127.0.0.1 连接做 hostname 校验时按 LAN IP（`No subject alternative names matching IP address 192.168.69.94 found`），否则握手失败 |
| 用户态 RTT 注入代理 | `experiments/rtt-proxy/DelayProxy.java` | 无 root 依赖的 TCP 延迟代理：每方向有序队列，`due = 读到时刻 + RTT/2`；读线程不等待写（大消息流水线）；尾部 2 ms 自旋消除 macOS 定时器合并误差。用法 `java DelayProxy.java <listen> <host> <target> <rttMs>` |
| 主题 4 驱动脚本 | `experiments/rtt-proxy/run-topic4.sh` | A 段：RTT≈0 同 TLS 对照 3 轮（Dubbox mTLS / Dubbo TLS / Dubbo 明文 × 64 B、256 KiB）；B 段：RTT 0.1/1/10 ms 扫描一轮 |
| KernelBench 可注入 | `KernelBench.java` | `-Dkb.clientPort=`（客户端指向代理）、`-Dkb.seqN=` / `-Dkb.concPerThread=`（RTT 扫描时缩短每点时长；默认值与原来一致 20000/3000） |

复现：
```bash
export PATH=/opt/homebrew/bin:$PATH JAVA_HOME=$HOME/.jenv/versions/25
mvn -B -q -DskipTests compile
(cd experiments/e6-dubbo-perf && mvn -B -q -DskipTests -Ddubbo.version=3.3.8 compile dependency:build-classpath -Dmdep.outputFile=target/e6cp.txt && ./gen_certs.sh)
experiments/rtt-proxy/run-topic4.sh A     # ~3.4 min
experiments/rtt-proxy/run-topic4.sh B     # ~5.9 min
```

### 1.2 A 段结果（本机 loopback，RTT≈0，3 轮中位；SEQ n=10000，CONC8 n=8×300；Java 25）

| payload | 实现 | seq mean | seq p50 | seq p99 | conc8 mean | conc8 p99 |
|---|---|---|---|---|---|---|
| 64 B | **Dubbox mTLS** | **98.9** | 75.8 | 375.5 | **543.2** | 2028.6 |
| 64 B | Dubbo 3.3.8 明文 | 161.1 | 103.6 | 947.1 | 716.9 | 2706.6 |
| 64 B | Dubbo 3.3.8 TLS | 178.1 | 112.9 | 1077.5 | 1089.4 | 3481.5 |
| 256 KiB | **Dubbox mTLS** | 517.1 | 485.1 | **1000.2** | **2999.3** | **9863.1** |
| 256 KiB | Dubbo 3.3.8 明文 | **374.2** | 303.7 | 1411.3 | 4123.2 | 10930.2 |
| 256 KiB | Dubbo 3.3.8 TLS | 657.2 | 560.4 | 1869.3 | 6239.5 | 15830.6 |

（单位 µs；原始 3 轮：`p4-results/p4.1-local-tls-rtt-222131.txt`）

**读法**：

- **同 TLS（mTLS ↔ TLS）是公平口径**：64 B seq mean 98.9 vs 178.1（−44%）、p99 375.5 vs 1077.5（−65%）；
  256 KiB seq mean 517.1 vs 657.2（−21%）、p99 1000.2 vs 1869.3（−46%）；conc8 mean 2999 vs 6239（−52%）、p99 9863 vs 15831（−38%）。
  → 与 P3 在 147 上「mTLS 对明文 +8.0%」形成对照：**只要把 TLS 拉平，256 KiB 也是 Dubbox 更快**，即 P3 的未达标确实主要是 R1（口径不对称）。
- 对 **Dubbo 明文**：64 B 仍领先（98.9 vs 161.1）；256 KiB seq mean 517.1 vs 374.2（+38%）—— 与 147 的 +8% 同方向、幅度因 CPU 的 TLS 成本比例不同（M4 + 无 `UseAES` 历史问题见 `p3-results/P3-PERF-ANALYSIS.md` §2）。
- 本机噪声：3 轮里 256 KiB 的 Dubbo TLS seq mean 为 657/846/595（p99 尾巴波动大），故取中位；单轮比较请谨慎。

### 1.3 B 段结果（DelayProxy RTT 扫描；1 轮；SEQ n=1000，CONC8 n=400）

实测有效 RTT ≈ configured + 0.2–0.6 ms（代理两条 TCP 跳 + 线程调度的固有开销；72 B 回显实测 rtt=0 时 302 µs，
rtt=1→1413 µs、rtt=10→11067 µs，见 P3-PERF-ANALYSIS §4 步骤 A）。两方走**同一条代理**，相对比较公平。

**64 B sequential（mean / p50 / p99, µs）**

| configured RTT | Dubbox mTLS | Dubbo 明文 | Dubbo TLS |
|---|---|---|---|
| 0.1 ms | 293.8 / 261.0 / 727.1 | 336.5 / 269.3 / 1128.0 | 381.5 / 283.8 / 1337.3 |
| 1 ms | **1209.1** / 1195.9 / 1549.5 | 1242.3 / 1223.4 / 1629.5 | 1264.3 / 1233.3 / 1847.3 |
| 10 ms | **10733.1** / 10605.3 / 11800.5 | 11187.0 / 10976.6 / 13002.3 | 10975.4 / 10856.1 / 12727.7 |

**256 KiB sequential（mean / p50 / p99, µs）**

| configured RTT | Dubbox mTLS | Dubbo 明文 | Dubbo TLS |
|---|---|---|---|
| 1 ms | **1616.5** / 1594.2 / 2081.4 | 1647.1 / 1564.9 / 2715.7 | 2392.6 / 2052.5 / 5690.8 |
| 10 ms | **11025.1** / 10957.5 / 12290.3 | 11378.1 / 11275.0 / 12899.1 | 11794.3 / 11423.8 / 17001.1 |

**读法**：

- **RTT ≥1 ms 后 64 B 基本被网络延迟主导**：三者 mean 差 2–5%（10 ms：10.73 vs 11.19 vs 10.98），
  RTT=10 ms 时 Dubbox 仍以 ~2% 领先；0.1 ms 档（proxy 固有开销占比大）Dubbox 领先 ~15%。
- **256 KiB**：RTT=1 ms 时 Dubbox（1616）已追平 Dubbo 明文（1647）、比 Dubbo TLS（2393）快 32%；
  RTT=10 ms 时三者 11.0–11.8 ms（Dubbox 与明文 −3%，与 TLS −7%）。→ P0 的「大包」差距主要存在于零 RTT 同机基准
  （网络延迟把 µs 级差异淹没）。
- concurrent8 尾巴很大（如 rtt=1 dbx p99 29.2 ms 对比 rtt=10 p99 56.7 ms），单轮 + 本机噪声，仅作方向参考，不作为验收。

### 1.4 边界与遗留

- 本机不是 147：147 的同机/同 JDK（Java 21）数值可能与这里不同（尤其 64 B 绝对值和 256 KiB 的 TLS 比例）；
  同一 `run-topic4.sh` 在 147 上把 `JAVA_HOME` 指向 `/usr/lib/jvm/java-21-openjdk-amd64` 即可复跑；
  真 `tc netem` 跨机核对仍需第二台主机。
- Dubbo 用 3.3.8 release 而非 147 的 3.3.8-SNAPSHOT 分支 HEAD（`0d6665ec23`）：预期不影响 Triple 路径相对结论，
  但要在 147 上用同一版本重跑一次才算闭环。
- `DelayProxy` 只做字节转发，不模拟丢包/带宽限制（netem 的 loss/rate 未模拟）；B 段是 1 轮非 3 轮中位，p99 不作结论。
- TLS 会话为长连接单次握手，未涉及握手摊销（ROADMAP 主题 4 的「握手摊销」通过在 147 的 `tc netem` 跨机实验补）。

---

## 2. 主题 5：治理热路径开销与策略评估点

### 2.1 本轮交付

| 产物 | 落点 | 说明 |
|---|---|---|
| 策略引擎 SPI | `dubbox-core/.../gov/PolicyEngine.java` | `evaluate(Input{method,principal,write,bodyBytes,nowMs}) → Decision{allow,policyId,fixHint}` |
| 本地快照实现 | `dubbox-core/.../gov/SnapshotPolicyEngine.java` | 读 `PolicySource`（xDS / LKG `PolicyCache`）的方法级 deny；语义与内核一致 |
| OPA / Cedar 适配 | `dubbox-core/.../gov/HttpPolicyEngine.java` | 仅 JDK HttpClient、零依赖；OPA：`POST /v1/data/<path>` 读 `result`（bool 或 `{allow}`）；Cedar：`POST /v1/is_authorized` 读 `decision`（Allow/Deny）；**非 200 / 超时 / 解析失败一律 fail-closed deny**；默认 200 ms 超时 |
| GovernedClient 接入 | `dubbox-core/.../gov/GovernedClient.java` | 新增 `builder.policyEngine(...)`；在 `max_message_bytes` 之后、resolver 之前调用；deny → `DUBBOX_POLICY_DENIED`（`policy_id` 进 ledger） |
| 异步 Ledger | `dubbox-core/.../gov/AsyncCallLedger.java` | 有界 `ArrayBlockingQueue`（默认 8192）+ 后台守护线程批量 drain → 下游 `JsonlCallLedger`；`record()` 永不阻塞，满/关即丢并入 `dropped` 计数；`close()` 排空（最多 2 s） |
| 服务端拦截器钩子 | `dubbox-transport-http/.../H2Server.java` | `H2Server.interceptor(Interceptor)`：信封校验之后、策略判定之前 `onRequest`（拒绝抛 `DubboxException`），unary 返回后 `onResponse`；未装配时零开销（`volatile` 一次读） |
| 治理基准 | `dubbox-transport-http/.../GovernanceBench.java` + `experiments/governance-bench/run.sh` | 与 KernelBench 同口径（同进程 loopback、64 B、自包含 mTLS）；配置 = `cgov` / `policy` / `telemetry` / `ledger` / `async-ledger` / `interceptor` / `all` / `all-async`（`+` 可组合）；每个配置**独立 JVM**（避免先跑的配置吃 JIT 冷启动）、3 轮中位 |
| 单测 | `dubbox-core/src/test/.../PolicyEngineTest.java`（8）、`AsyncCallLedgerTest.java`（3）、`dubbox-transport-http/src/test/.../InterceptorHookTest.java`（2） | OPA/Cedar 用真实本地 `HttpServer` stub；含 fail-closed（503/垃圾响应/超时）、异步丢弃/排空、拦截器 allow/deny |

复现（本机）：
```bash
export PATH=/opt/homebrew/bin:$PATH JAVA_HOME=$HOME/.jenv/versions/25
mvn -B -q -DskipTests compile
experiments/governance-bench/run.sh          # 8 配置 × 3 轮 × 独立 JVM，~70 s
```

### 2.2 结果（64 B sequential，n=20000/配置，3 轮中位，Java 25 / M4）

| 配置 | mean µs | Δmean vs base | p50 µs | p99 µs | Δp99 vs base | rps |
|---|---|---|---|---|---|---|
| `base`（HttpClientTransport 直连，等价 KernelBench） | 71.5 | — | 64.8 | 150.7 | — | 13985 |
| `cgov`（客户端 GovernedClient，无 policy/遥测/ledger） | 73.5 | +2.8% | 64.8 | 183.8 | +22.0% | 13602 |
| `policy`（+双端 PolicySource 快照） | 72.1 | +0.8% | 62.3 | 149.4 | −0.9% | 13871 |
| `telemetry`（+双端 TelemetrySink 计数实现） | 73.6 | +2.9% | 64.8 | 167.5 | +11.1% | 13583 |
| `interceptor`（+服务端拦截器：3×fnv1a，模拟 WASM） | 73.1 | +2.2% | 62.8 | 155.0 | +2.9% | 13683 |
| `ledger`（+双端 JsonlCallLedger，逐条 flush） | **83.6** | **+16.9%** | 72.3 | **193.2** | **+28.2%** | 11965 |
| `all`（cgov+policy+telemetry+ledger+interceptor） | **84.7** | **+18.5%** | 74.0 | 176.8 | **+17.3%** | 11807 |
| `all-async`（同 all，ledger 换 `AsyncCallLedger`） | **81.5** | **+14.0%** | 72.8 | 170.4 | **+13.1%** | 12265 |

（原始：`p4-results/p4.2-governance-local-223549.txt`；同一配置的逐轮 p99 波动较大：base 150.7–186.8、all 167.9–272.8，
p99 结论在小包上对机器噪声很敏感，见 §2.3 的单轮补充测量也在同量级。）

**Ledger 单独归因**（补充 1 轮，同机同轮）：

| 配置 | mean µs | p99 µs |
|---|---|---|
| `cgov` | 72.1 | 150.1 |
| `cgov+ledger`（同步 JSONL） | 90.8（**+18.7 µs**） | 270.5 |
| `cgov+async-ledger` | 78.7（**+6.6 µs**） | 169.8（`written=23000/dropped=0` × 客户端+服务端） |

→ **`AsyncCallLedger` 把 ledger 增量从 ~+19 µs 压到 ~+6.6 µs（−65%）**，方向上把「全开」从 +18.5% 压到 +14.0%（3 轮中位）。

### 2.3 结论 / 验收判定

- **逐项成本表**已给出（上表）。按 ROADMAP 验收：
  - 「全开 sequential p99 增量 ≤5%（相对无治理基线）」→ **本地未达标**（`all` +17.3%，`all-async` +13.1% mean +14.0%）。
    其中 policy、telemetry、interceptor、GovernedClient 都在 ≤3% mean；**唯一超标项是 ledger**，且即使异步化后仍 ~+6.6 µs
    （64 B 基线仅 ~72 µs，≈9%）。本地 64 B 的绝对基线很小，µs 级固定开销百分比就被放大（147 上基线 ~49 µs，比例会更差，需要 147 复测）。
  - 「逐项开关成本表」→ 已交付（上表 + ledger 归因）。
  - 「新增策略引擎 SPI 单测」→ 已交付（`PolicyEngineTest` 8、`AsyncCallLedgerTest` 3、`InterceptorHookTest` 2，全过）。
- **未思议/下一步（按性价比）**：
  1. **Ledger 采样**：在 `AsyncCallLedger` 上加 `sampleRate`（如 1/10），审计面按风险方法分级；是唯一能把「全开 p99 ≤5%」拉回的简单杠杆；
  2. **去掉热路径上的两处哈希/构建**：`CallRecord` 构建 + `Hashes.sha256Hex(body)`（实测合计 ~0.2 µs）+ 双端各一条（客户端+服务端）；
     真正的 ~6 µs 主要在异步线程 CPU/IO 竞争与 GC：可把后台改成「批量 JSON 序列化 + 每 50 ms/512 条 flush 一次」（当前委托 `JsonlCallLedger` 仍逐条 `flush()`）；
  3. **远端引擎（OPA/Cedar）不计入默认热路径**：`HttpPolicyEngine` 是同步 HTTP 判定点（默认 200 ms 超时），
     应在本地缓存/批处理/仅敏感方法；本轮只做了适配与 fail-closed 测试，没有把它挂到 GovernanceBench 热路径；
  4. 用 147（小包基线 ~49 µs）做同一张 8 配置表核对绝对增量。
- **Bench 可信度提示**：`base` 用直连 `HttpClientTransport` 并每次新建 headers/`Request`（与 KernelBench `call()` 一致）；
  `cgov` 通过 `GovernedClient` 预构建 `CallContext`。因此 `cgov` 的 P99 跳变（+22%）在逐轮噪声范围内，不作为「cgov 慢」的结论；
  但 mean +2.8% 是稳定可读的。

---

## 3. 边界与未完成

- **主题 6（真实 Envoy/Istio + 影子流量自动化）**：本机无 Docker/kind/Istio，147 当晚不可达 → 未开始。
  需要的环境：Linux + Docker（kind/k3s）+ Istio（`istioctl`），或 147 恢复后按其 README 起 kind 集群；
  验收四项（v1→v2 热更新 / stale NACK / removed 清空 / 控制面 kill -9 fail-static）+ 影子差异率 0 已有离线等效脚本
  （`experiments/shadow-drill/run.sh`）可直接接 CI nightly。
- **主题 7（Dubbo 3.3 Triple 直连桥）**：未做；本轮已在本机解锁 `org.apache.dubbo:dubbo:3.3.8`（Central release）
  的 Triple 客户端/服务端构建与 TLS 配置（§1.1），可直接用来做 `TripleBridge` 的 `tri://` 直连实验：
  JSON → `DynamicMessage` 或已有 proto stub（`experiments/e6-dubbo-perf` 已有 `EchoService`），保留 2.7 泛化回退，
  建错误码矩阵（4xx/5xx/超时/Dubbo biz → `DUBBOX_*`），验收「相对 2.7 泛化延迟下降 ≥30%（同机同轮）」。
- **主题 1 未达标**的分析与改进方案见 `p3-results/P3-PERF-ANALYSIS.md`（与本文 §1 配套）。
- 147 复跑前，本文所有数字带「本机 M4 / Java 25 / Dubbo 3.3.8 release / 1 轮（B 段）」限定。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: c4e434eb-df90-4bc4-b206-5df3d5f631b7:f19bcf52-24e6-45d3-af99-93f02eaa4b80
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: c4e434eb-df90-4bc4-b206-5df3d5f631b7:f19bcf52-24e6-45d3-af99-93f02eaa4b80
  ReservedCode2: ""
---
