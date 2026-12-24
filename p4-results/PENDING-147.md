# PENDING-147：需要 147（192.168.3.147）恢复后才能做的验证

登记时间：2026-12-24 22:54（147 当晚 `ping`/`ssh` 超时不可达；本机无 Docker/k8s）。
规则：**这些项在 147 上跑之前，一律记为 pending，不得当作已通过**；其它不依赖 147 的主题（7 / 8 / 9 / 10 的本机部分）照常推进。

| # | 来源 | 待验证项 | 验收点 | 复现命令（147 上） |
|---|---|---|---|---|
| P1 | 主题 4 | RTT 扫描跨机核对（DelayProxy 本机等效之外的真实跨机/`tc netem`） | 0.1/1/10 ms 三档曲线与「RTT≥1 ms 后网络延迟主导」结论一致 | `tc qdisc add dev <nic> root netem delay 5ms` + `experiments/rtt-proxy/run-topic4.sh all` |
| P2 | 主题 4 / 主题 1 | 256 KiB / 64 B **同 TLS 公平对照**在 147 复跑（本机是 M4 + Java 25 + Dubbo 3.3.8 release） | 同 TLS 下 256 KiB seq mean/p99 不高于 Dubbo TLS；P3 的「+8.0%」被口径修正解释 | `JAVA_HOME=<jdk21> experiments/rtt-proxy/run-topic4.sh A` |
| P3 | 主题 1 | P3 未达标项用 147 的 49 µs 基线重测（本机 98.9 µs，量级不同） | 64 B seq p99 波动 <3%；复测 `p3-results/kb-final.txt` 口径 | `java -cp ... dev.dubbox.transport.KernelBench <port> ... 262144`（见 P3-RESULTS §4） |
| P4 | 主题 5 | `GovernanceBench` 3 轮 × 8 配置在 147（本机 49→？µs 量级不同，成本占比会变） | 逐项成本表刷新；「全开 sequential p99 ≤5%」的最终判定 | `experiments/governance-bench/run.sh`（`JAVA_HOME=<jdk21>`） |
| P5 | 主题 5 | ledger 采样/批量化后的复测（若实施） | all 配置 p99 增量 ≤5% | 同上 |
| P6 | 主题 7 | `TripleBridge` 与 147 上 Dubbo 3.3 分支（`3.3.8-SNAPSHOT`）实机对照 | 桥接延迟相对 2.7 泛化下降 ≥30%（同轮，147） | `mvn -Ddubbo.version=3.3.8-SNAPSHOT` + 桥实验脚本 |
| P7 | 主题 10 | GraalVM native-image / jlink 在 Linux 上构建与度量（本机 macOS 未装 GraalVM） | 启动 <50 ms、p99 退化 ≤20%、体积/RSS 表 | `native-image` 构建脚本（`experiments/e7-coldstart/`） |
| P8 | 主题 6（阻塞） | 真实 Envoy/Istio 控制面联调（kind/k3s + Istio，自定义 xDS type URL） | v1→v2 热更新 / stale NACK / removed 清空 / 控制面 `kill -9` fail-static 四项通过 | 需 147 上 Docker/k3s 环境（147 之前有 docker） |
| P9 | 主题 6 | 影子流量自动化接 nightly（离线 `experiments/shadow-drill/run.sh` 已可） | 3 服务 24h 差异率 0 + 报告 | 需真实服务样本 |
| P10 | P1 退出条件 | 「3 个内部服务真实影子流量 2 周」 | 真实业务环境 | 需业务侧 |
| P11 | P2 遗留 | Go/TS 跨主机 conformance（`DUBBOX_CONFORMANCE_TARGET`）在 147 复跑 | Go 23/23、TS 23/23 跨主机一致 | `DUBBOX_CONFORMANCE_TARGET=https://147:port ... go test ./...` |
| P12 | E6 | E6 v2 四档 payload 数表在 P3/P4 之后刷新（147，含 TLS 两档） | 64 B 结论不变 + 256 KiB 同 TLS 段 | `experiments/e6-dubbo-perf`（147） |
| P13 | P3-3 | 流式吞吐（4 KiB/64 KiB/1 MiB）与取消释放时延在 147 复测 | ≥80% grpc-java | `experiments/p3-grpc-interop`（147） |

**本机已做、147 恢复后的第一件事**（建议顺序）：`run-topic4.sh all` → `governance-bench/run.sh` → Go/TS 跨主机 conformance → E6 v2 刷新。

**参考**：本机等效结果见 `p4-results/P4-RESULTS.md` §1（主题 4）/ §2（主题 5）；P3 归因见 `p3-results/P3-PERF-ANALYSIS.md`。