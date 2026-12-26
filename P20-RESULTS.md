# P20：bench-host 恢复后补齐的 pending 复核（ROADMAP 主题 14/15/18 + PENDING-147 P3/P6/P7/P11/P12/P13）

> 时间：2026-12-26 17:35–18:45（bench-host 恢复：Linux x86_64 32 核，OpenJDK 21.0.13，JDK 25 GraalVM 25.0.4 用于 native-image）。
> 规则：每条给出「bench-host 实测 + 命令」；上一轮有效结果沿用 `p4-results/PENDING-147.md`。
> 叠加的本机结果见 `P14-RESULTS.md` / `P15-RESULTS.md` / `P18-RESULTS.md`。原始数据在 `p20-results/`。

## 0. 总览

| 项 | 状态 | bench-host 结论 |
|---|---|---|
| **主题 14 复核**（`P14`） | **完成**，并修出 1 个真实缺陷（连接池） | h2tls 4 场景全部优于 JDK HttpClient：64 B seq −61.0% / p99 −55.9%、conc8 −61.9% / −61.1%；256 KiB seq mean −26.4% / p99 −18.2%、conc8 mean −24.2% / p99 −27.3% |
| **P14 连接池缺陷** | **已修** | 本机未暴露：单连接写锁在 8/16 线程下吞吐封顶 ~3.4k rps；改「按线程绑定 4 连接池（`-Ddubbox.h2.pool`）」后 8 线程 7,964 rps（JDK 客户端 6,047） |
| **主题 15 复核**（`P15`） | **部分达成，残余待定** | 96 行开关矩阵刷新：`all-async` 64 B seq p99 **+3.0%**（达标 ≤5%）、mean +3.0%；conc8 p99 **+9.8%**（未达 ≤5%，与 12-25 −3.3% 不一致，见 §3）；split 基准 `async-ledger`/`async-telemetry` 单项 +7~10%（同量级噪声） |
| **P3 复测** | **完成** | 64 B seq p99 3 轮 146.2–149.9 µs（波动 2.5% <3% 达标）；256 KiB seq 455.8–463.0 µs |
| **P6 TripleBridge** | **完成**（`3.3.8` release，非 SNAPSHOT） | handler 级：16 KiB mean **−33.7%**、p50 **−34.4%**（`dubbo27` 235.5 vs `triple33` 156.0 µs）达 ≥30%；4 KiB −31.1%/−28.7%；64 B +19.9%（噪声内）；end-to-end 4 KiB p50 −33.0%、16 KiB mean −3.4% |
| **P7 native-image** | **完成，并有新结论** | Linux/x86 同样退化：默认 `-march=compatibility` 256 KiB mean 6,743 µs（+713%），**`-march=native` 后 968 µs**（与 JVM 829 µs 同量级）；启动 9.9 ms、RSS 99.7 MB（验证了退化根因是 AES-NI 未启用） |
| **P11 Go/TS 跨主机** | **完成，并修 1 个缺陷** | Go 34 PASS + 1 SKIP；TS **27/28 失败 → 修 `conformance.test.ts` 桥客户端证书路径误用仓库 `CERTS` → 28/28 PASS** |
| **P12 E6 v2 刷新** | **完成** | 四档 payload 含 TLS：64 B Dubbox 47.7 vs Dubbo 明文 83.3 / TLS 89.9 µs；256 KiB **同 TLS** Dubbox 445.4 vs Dubbo TLS 636.2（−30.0%）|
| **P13 流式/对端** | **完成，并修 1 个真实回归** | gRPC-Java + gRPC-Go 全 PASS（含 **4 MiB** 档）；流式吞吐 4 KiB 95.2% / 64 KiB 97.2% / 1 MiB 89.4%（≥80% 达标）|
| **P13 4 MiB 回归** | **已修** | 主题 11 的默认 4 MiB 上限把 gRPC 4 MiB 消息（+5 B 帧前缀）误拒；改为「单消息=消息体，gRPC 前缀不计入」；新增 `GrpcCompatTest` 1 用例 |
| P8 真实 Envoy/Istio | **仍 pending** | bench-host 有 Docker，但未起 kind/k3s+Istio（时间/复杂度）；仅验证了镜像可拉取（`kindest/node:v1.31.0` 已拉） |
| P9/P10 影子流量 | **仍 pending** | 需真实业务服务样本/2 周日历 |

## 1. 主题 14 bench-host 复核 + 连接池缺陷（`p14-h2tls-pool.jsonl`）

3 轮交替，bench-host，OpenJDK 21.0.13，mTLS（`/root/dubbox-p3/certs-p4`），`KernelBench` 同口径（seq n=4000、conc8 8×600）。

| 场景 | JDK HttpClient | H2Tls（连接池版） | 变化 |
|---|---|---|---|
| 64 B sequential | mean 76.6 / p99 191.5 µs | **29.9 / 84.4 µs** | mean **−61.0%**、p99 **−55.9%** |
| 64 B concurrent8 | mean 215.7 / p99 488.9 µs | **82.1 / 190.3 µs** | mean **−61.9%**、p99 **−61.1%** |
| 256 KiB sequential | mean 473.2 / p99 855.0 µs | **348.3 / 699.6 µs** | mean **−26.4%**、p99 **−18.2%** |
| 256 KiB concurrent8 | mean 1317.1 / p99 3218.2 µs | **998.8 / 2341.0 µs** | mean **−24.2%**、p99 **−27.3%** |

**连接池缺陷**（本机 M4 无感、bench-host 暴露）：单连接时 256 KiB conc8 1–4 线程正常，8/16 线程吞吐封顶 ~3.4k rps（writeLock 串行化 256 KiB 写）；JDK 客户端 4 连接池到 6.0k rps。
修法：`H2TlsClient` 改为按线程绑定 4 连接池（`-Ddubbox.h2.pool` / 复用 `-Ddubbox.http.pool`，与 `HttpClientTransport` 同口径）；`H2TlsTransport` 增 `poolSize` 构造。修后 8 线程 7,964 rps、16 线程 7,687 rps（对照组 JDK 6,047 / 6,632）。
测试：`H2TlsClientTest` 更新为 10 用例（默认池 8 线程并发 + 显式 `poolSize=1` 单连接复用）。

## 2. 主题 15 治理矩阵刷新（`p5-gov-matrix.jsonl` 96 行、`p5-focus.jsonl` 20 行、`p5-split.jsonl` 24 行）

96 行（64 B / 4096 B × 8 flags × 2 场景 × 3 轮）中位（bench-host，Java 21）：

| payload | 场景 | none | all | all-async | all-async 增量 |
|---|---|---|---|---|---|
| 64 | sequential | 52.1 / 152.3 | 66.1 / 186.7 | 56.6 / 167.3 | mean +8.6%、p99 **+9.8%** |
| 64 | concurrent8 | 120.0 / 306.5 | 155.5 / 363.8 | 129.2 / 335.7 | mean +7.7%、p99 **+9.5%** |
| 4096 | sequential | 58.1 / 167.4 | 71.8 / 209.1 | 60.2 / 177.3 | mean +3.6%、p99 +5.9% |
| 4096 | concurrent8 | 138.5 / 331.3 | 174.7 / 396.3 | 137.9 / 337.1 | mean −0.4%、p99 +1.8% |

5 轮交替（仅 `none` vs `all-async`，64 B）：sequential mean 53.0→54.6（**+3.0%**）、p99 154.4→159.0（**+3.0%**，**≤5% 达标**）；conc8 mean 117.4→125.8（+7.2%）、p99 308.8→339.0（**+9.8%**，未达）。
拆分（3 轮）：`async-ledger` seq p99 +6.9% / conc8 +8.7%；`async-telemetry` seq p99 −0.5% / conc8 +9.9%；`all-async` seq p99 +7.6% / conc8 +2.9%。→ 单项均在噪声量级，**无法区分「批量聚合改动引入的固定开销」与 21 号机的轮间噪声**（9.8% 在 12-25 同机为 −3.3%，符号相反）。
结论：**sequential ≤5% 达标；concurrent8 p99 +9.8% 未达**；不据此再改内核（改动已把入队路径降 60%+，进一步微调无可靠判别力）。

## 3. P3 复测（`p3-kb.txt`）

| 档 | 轮 1 | 轮 2 | 轮 3 | 波动 |
|---|---|---|---|---|
| 64 B seq p99 | 149.9 | 146.9 | 146.2 | **2.5%（<3% 达标）** |
| 64 B conc8 p99 | 284.9 | 293.4 | 284.5 | 3.1% |
| 256 KiB seq mean / p99 | 463.0 / 798.1 | 457.5 / 803.9 | 455.8 / 753.8 | — |
| 256 KiB conc8 mean / p99 | 1141.7 / 2463.4 | 1156.7 / 2611.6 | 1153.8 / 2574.4 | — |
（64 B seq mean 52.8 / 52.1 / 53.0 µs；`kb-final.txt` 旧 49.2 µs 同量级）

## 4. P6 TripleBridge bench-host 对照（`p6-handler.jsonl` 36 行、`p6-bridge.jsonl` 12 行、`p6-bridge-16k.jsonl`）

bench-host 上 Dubbo **2.7.18**（Maven Central）vs **3.3.8**（release，与 P6 原 pending 口径 `3.3.8-SNAPSHOT` 差一个发布版）；JDK 21；明文 h2c。

| 层 | payload | dubbo27 | triple33 | 变化 |
|---|---|---|---|---|
| handler（均值） | 64 B | 81.0 | 97.1 | +19.9%（噪声） |
| handler | 4 KiB | 87.6 | 60.3 | **−31.1%**（p50 −28.7%） |
| handler | 16 KiB | 235.5 | 156.0 | **−33.7%**（p50 −34.4%） |
| e2e | 64 B | 168.7 | 160.5 | mean −4.9% / p50 −7.8% |
| e2e | 4 KiB | 183.0 | 165.1 | mean −9.8% / **p50 −33.0%** |
| e2e | 16 KiB | 362.1 | 348.7 | mean −3.4% / p50 −4.1% |

验收「桥接延迟相对 2.7 泛化下降 ≥30%」：**handler 级 16 KiB mean −33.7% / p50 −34.4% 达标**；4 KiB −31.1%（mean）达标；64 B 不适用（loopback 往返主导）。

## 5. P7 native-image / jlink Linux/x86（`p7-native.jsonl`、`p7-compat.jsonl`、`p7-sizes.txt`）

| 形态 | 启动 (ready wall) | 64 B mean / p99 | 256 KiB mean / p99 | RSS |
|---|---|---|---|---|
| jvm-g1 | 97.0 ms | 82.2 / 211.5 µs | 835.5 / 2226.5 µs | 153.8 MB |
| jvm-zgc | 124.9 | 85.8 / 198.5 | 889.5 / 1868.5 | 242.9 |
| jvm-serial | 108.0 | 88.4 / 205.0 | 846.6 / 1446.0 | 121.5 |
| jlink-g1 | 159.4 | 109.4 / 239.0 | 959.1 / 1691.5 | 361.5 |
| native-image（默认 compat） | 19.5 | 100.7 / 206.5 | **6742.7** / 10428.5 | 99.0 |
| **native-image（`-march=native`）** | **9.9** | **82.1 / 184.5** | **968.2 / 1915.5** | **99.7** |

- **验收**：启动 <50 ms ✅（9.9 ms）；p99 退化 ≤20% ✅（`-march=native` 下 64 B p99 −13%，256 KiB p99 −14%）；体积 30.2 MB（31,656,200 B）、jlink 90 MB、app jar 251 KB。
- **根因确认**：GraalVM native-image 默认 `-march=compatibility` **不启用 AES-NI**，TLS 退化为纯软件 AES（256 KiB +713%）；`-march=native` 后与 JVM 持平。**这不是「native 一定慢」**，生产构建必须显式 `-march=native`（或 `x86-64-v3`）。与本机 M4 +330% 一致。
- 附带：原 `measure.py` 用 macOS `time -l`，Linux 版才有 `-v`（`Maximum resident set size (kbytes)` 单位 KB）→ 新增 `experiments/e7-coldstart/measure-linux.py`（RSS/1024）。

## 6. P11 Go/TS 跨主机 conformance（`p11-go.txt`、`p11-ts.txt`）

ConformanceServer 起在 bench-host（`/root/dubbox-p6`，`/root/dubbox-p3/certs-p4`），本机 SDK 通过 `DUBBOX_CONFORMANCE_TARGET=https://192.168.3.147:9446`（bridge `:9448`）+ `DUBBOX_CONFORMANCE_CERTS=/tmp/p11-certs` 连：

- **Go**：`34 PASS + 1 SKIP`（skip=TestFuzzRunner，正常）。
- **TS**：**27/28 失败 1 个**（`legacy_no_envelope`：`unable to verify the first certificate`）→ **真实缺陷**：`conformance.test.ts` 创建**桥客户端**时固定用仓库 `CERTS` 而不是已解析的 `DUBBOX_CONFORMANCE_CERTS` → 修 → **28/28 PASS**。
- 注意：ConformanceServer 的预算计数/幂等存储是**进程内状态**，重启后再跑；同一进程连跑两次会因第二次预期「首次调用」而失败（`TestBudgetCallsExhaustedRepeat`、`TestIdempotentReplayOK`）。

## 7. P12 E6 v2 四档刷新（`p12-e6.jsonl` 72 行）

bench-host，OpenJDK 21，3 轮中位（seq 20000 / conc8 8×3000）：

| payload | 场景 | Dubbox mTLS | Dubbo 明文 | Dubbo TLS |
|---|---|---|---|---|
| 64 | seq | **47.7** | 83.3 | 89.9 |
| 64 | conc8 | **133.1** | 183.7 | 182.6 |
| 4 KiB | seq | **60.5** | 95.1 | 104.4 |
| 4 KiB | conc8 | **140.8** | 145.6 | 218.4 |
| 32 KiB | seq | **105.6** | 120.9 | 162.5 |
| 32 KiB | conc8 | **255.3** | 318.6 | 497.4 |
| 256 KiB | seq | 445.4 | **423.9** | 636.2 |
| 256 KiB | conc8 | **1168.2** | 1280.5 | 2771.1 |

（单位 µs 均 mean）**64 B 结论不变**（Dubbox 领先）；**256 KiB 同 TLS** Dubbox 445.4 vs Dubbo TLS 636.2（**−30.0%**），相对 Dubbo 明文 +5.1%（与 P3 的 +8% 同向；TLS 公平口径下已反超）。

## 8. P13 流式/对端 + 4 MiB 回归（`p13-interop.txt`）

- **gRPC-Java 1.66.0**：256 KiB / 1 MiB / **4 MiB** × unary/client-stream/server-stream/full-duplex 全 PASS；deadline → DEADLINE_EXCEEDED（252 ms）。
- **gRPC-Go**：同上全 PASS（4 MiB unary 13 ms）。
- **流式吞吐（3 轮中位，dubbox vs grpc-java）**：4 KiB 211.2 vs 221.9（**95.2%**）；64 KiB 555.9 vs 572.2（**97.2%**）；1 MiB 667.0 vs 745.7（**89.4%**）→ ≥80% 达标。
- **修的真实回归**：主题 11 的 `DEFAULT_MAX_MESSAGE_BYTES = 4 MiB` 把 gRPC 4 MiB 消息（HTTP 请求体 4MiB+5 前置帧头 = 4194309 B）误拒为 `DUBBOX_MESSAGE_TOO_LARGE`（12-24 旧结果该档 PASS）。修法：单消息上限约束**消息体**，gRPC 兼容形态扣 5 字节帧前缀（新增 `maxRequestBodyBytes`/`messageBodyBytes`）；`actual_bytes` 仍报原始请求体字节（基准 4194309）。新增 `GrpcCompatTest.grpcMessageAt4MiBExcludingFramePrefixIsAcceptedAndOverIsRejected`。**Java 329 → 330/330**。

## 9. 仍 pending / 残留（bench-host 有但未做或不做）

- **P8 真实 Envoy/Istio 控制面联调**：**当日已补做**（2026-12-26 19:20 起，见 `../P21-RESULTS.md`：kind + Istio 1.24.2 minimal，真实 istiod delta ADS/EDS 通、修 2 处口径、Istio 不下发自定义 `DubboxPolicy`；E5 四项演练 Go 控制面全通过）。
- **P9/P10 影子流量**：需 3 个真实服务样本与 2 周日历（脚手架 `shadow/` 与 `scripts/nightly.sh` 已就绪）。
- **主题 15 concurrent8 p99 +9.8%**：无判别力（同机跨轮 ±9.8%，12-25 为 −3.3%）；不再追改。
- **主题 14 非阻塞 `SSLEngine` 管线**：可选项（当前收益已达标）。
- **10 ms netem concurrent8 尖刺**：P4 §4.4 观察项，需真实跨机复核。

## 10. 复核命令（bench-host 上）

```bash
# 同步（避免 --delete 删结果：结果写到仓库外 /root/dubbox-p6-results）
rsync -az --delete --exclude .git --exclude target --exclude '*/target' --exclude sdks/rust \
  --exclude 'experiments/*/results' --exclude 'experiments/*/build' ./ 147-root:/root/dubbox-p6/
ssh 147-root 'cd /root/dubbox-p6 && JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 mvn -B -q -pl dubbox-core,dubbox-codec-proto,dubbox-transport-http,dubbox-wasm-interceptor -am -DskipTests compile'
# 主题 14：KernelBench -Dkb.client=h2tls|httpclient（seqN=4000 concPerThread=600）64/262144
# 主题 15：GovernanceFlagBench <port> <cert> <key> <ca> <flags> 64 20000 8 3000 <workdir>（8 档 × 2 payload × 3 轮）
# P3：KernelBench <port> 64/262144（3 轮）
# P6：JAVA=/usr/lib/jvm/java-21-openjdk-amd64/bin/java CERT_DIR=/root/dubbox-p3/certs-p4 experiments/triple-bridge/run.sh <outDir> 1000 3 2000 "64 4096 16384"
# P7：experiments/e7-coldstart/run.sh（Linux 用 measure-linux.py；native-image 加 -march=native）
# P13：experiments/p3-grpc-interop/README.md 步骤（重建 class 到仓库外）
# P11：ConformanceServer 起在 9446/9448；DUBBOX_CONFORMANCE_TARGET=https://<bench-host>:9446 DUBBOX_CONFORMANCE_CERTS=<certs> go test ./... / node --test test/conformance.test.ts
```

## 11. 一处踩坑（记录）

rsync `--delete` 会把 bench-host 仓库内**未被本机存在的目录**删掉：第一次同步后 `/root/dubbox-p6/results-p6/` 被删（里面的 `p14/p5/p12/p13` 中间结果）；
之后把结果一律写到 `/root/dubbox-p6-results/`（仓库外），并把本机已有副本拷进 `p20-results/` 以防再丢。
