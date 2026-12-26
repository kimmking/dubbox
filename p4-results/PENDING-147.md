# PENDING-147：需要 bench-host 恢复后才能做的验证

登记时间：2026-12-24 22:54（bench-host 当晚 `ping`/`ssh` 超时不可达；本机无 Docker/k8s）。
规则：**这些项在 bench-host 上跑之前，一律记为 pending，不得当作已通过**；其它不依赖 bench-host 的主题（7 / 8 / 9 / 10 的本机部分）照常推进。

| # | 来源 | 待验证项 | 验收点 | 复现命令（bench-host 上） |
|---|---|---|---|---|
| P1 | 主题 4 | RTT 扫描跨机核对（DelayProxy 本机等效之外的 `tc netem`） | 0.1/1/10 ms 三档曲线与「RTT≥1 ms 后网络延迟主导」结论一致 | **已完成（2026-12-25）**：`experiments/e6-dubbo-perf/run-p4-rtt-tls.sh`，结果 `p4-results/P4-RESULTS.md` §4（10 ms netem concurrent8 p99 尖刺列观察项） |
| P2 | 主题 4 / 主题 1 | 256 KiB / 64 B **同 TLS 公平对照**在 bench-host 复跑（本机是 M4 + Java 25 + Dubbo 3.3.8 release） | 同 TLS 下 256 KiB seq mean/p99 不高于 Dubbo TLS；P3 的「+8.0%」被口径修正解释 | **已完成（2026-12-25）**：统一 CA `/root/dubbox-p3/certs-p4`，0.1 ms 256 KiB seq mean 594.4 vs Dubbo mTLS 871.2（−31.8%）、64 B 208.2 vs 418.1（−50.2%）；见 `p4-results/P4-RESULTS.md` §4 |
| P3 | 主题 1 | P3 未达标项用 bench-host 的 49 µs 基线重测（本机 98.9 µs，量级不同） | 64 B seq p99 波动 <3%；复测 `p3-results/kb-final.txt` 口径 |  **已完成（2026-12-26，见 `P20-RESULTS.md`）** |
| P4 | 主题 5 | 治理 3 轮 × 8 档开关在 bench-host（本机 49→？µs 量级不同，成本占比会变） | 逐项成本表刷新；「全开 sequential p99 ≤5%」的最终判定 | **已完成（2026-12-25）**：`experiments/e6-dubbo-perf/run-p5-governance.sh`（`GovernanceFlagBench`），96 行 `p5-results/gov-bench.jsonl`，见 `p5-results/P5-RESULTS.md` §8 |
| P5 | 主题 5 | ledger 采样/批量化后的复测（若实施） | all 配置 p99 增量 ≤5% | **已完成（2026-12-25）**：`all-async` sequential p99 −3.3%（64 B）/ −1.6%（4096 B），达 ≤5%；`p5-results/P5-RESULTS.md` §8.3 |
| P6 | 主题 7 | `TripleBridge` 与 bench-host 上 Dubbo 3.3 分支（`3.3.8-SNAPSHOT`）实机对照 | 桥接延迟相对 2.7 泛化下降 ≥30%（同轮，bench-host）；本机（M4/JDK25，3.3.8 发布版）已测：16 KiB p50 −32%、mean −26%，4 KiB −21%，64 B 持平 |  **已完成（2026-12-26，见 `P20-RESULTS.md`）** |
| P7 | 主题 10 | GraalVM native-image / jlink 在 bench-host（Linux/x86）上构建与度量 | 启动 <50 ms、p99 退化 ≤20%、体积/RSS 表；本机（macOS aarch64，GraalVM 25.0.4）已测：native 启动 30 ms/RSS 99 MB/64 B p99 −53%，**256 KiB p99 +330%**（疑似 native 无 AES-GCM 硬件加速，`-XX:-UseAES` 对照 +4.1×）→ x86/Linux 是否同样退化待 bench-host 复核 |  **已完成（2026-12-26，见 `P20-RESULTS.md`）** |
| P8 | 主题 6（阻塞） | 真实 Envoy/Istio 控制面联调（kind/k3s + Istio，自定义 xDS type URL） | v1→v2 热更新 / stale NACK / removed 清空 / 控制面 `kill -9` fail-static 四项通过 | **已完成（2026-12-26，见 `P21-RESULTS.md`）**：kind 集群 + istio 1.24.2 minimal（镜像经 docker save/ctr 导入）；修 2 处口径（EDS 资源名=istio cluster 名 `outbound|8080||<svc>.<ns>.svc.cluster.local`；`system_version_info` 为非数字时间戳串 → 不再 `Long.parseLong` 而是保原串续传）；真实 istiod 端点下发 `https://10.244.0.6:8080`（acks=1 nacks=0）、删端点清空/恢复再现；**Istio 不能下发自定义 `DubboxPolicy`（回 `removed=[default]`，客户端 `removed_ignored=1` 保 LKG）**；E5 四项演练（v1→v2/stale NACK/removed/kill -9 fail-static）用 Go 控制面全通过 |
| P9 | 主题 6 | 影子流量自动化接 nightly（离线 `experiments/shadow-drill/run.sh` 已可） | 3 服务 24h 差异率 0 + 报告 | 需真实服务样本 |
| P10 | P1 退出条件 | 「3 个内部服务真实影子流量 2 周」 | 真实业务环境 | 需业务侧 |
| P11 | P2 遗留 | Go/TS 跨主机 conformance（`DUBBOX_CONFORMANCE_TARGET`）在 bench-host 复跑 | Go 23/23、TS 23/23 跨主机一致 |  **已完成（2026-12-26，见 `P20-RESULTS.md`）** |
| P12 | E6 | E6 v2 四档 payload 数表在 P3/P4 之后刷新（bench-host，含 TLS 两档） | 64 B 结论不变 + 256 KiB 同 TLS 段 |  **已完成（2026-12-26，见 `P20-RESULTS.md`）** |
| P13 | P3-3 | 流式吞吐（4 KiB/64 KiB/1 MiB）与取消释放时延在 bench-host 复测 | ≥80% grpc-java |  **已完成（2026-12-26，见 `P20-RESULTS.md`）** |

**进度（2026-12-26 21:00）**：P1–P8 / P11–P13 全部完成；仅 **P9 / P10（3 个内部服务 × 14 天真实影子流量）** 仍待业务侧样本与日历窗口（脚手架 `shadow/` 与 `scripts/nightly.sh` 已就绪，`--dry-run` 自测 PASS）。同期完成的非 147 事项：主题 14–19 收尾（`P14`–`P19`）、官方 MCP/A2A SDK 互操作（`experiments/official-agent-interop/`，修 Agent Card `preferredTransport` 缺陷）。

**进度（2026-12-26 19:20）**：P8 也已做（见 `P21-RESULTS.md`）；P9/P10 仍待真实影像样本。

**进度（2026-12-26 17:35–18:45）**：P1–P7/P11/P12/P13 已在 bench-host 完成（P20 汇总 `P20-RESULTS.md`；主题 14 加连接池后 4 场景全胜；P7 发现 native-image 默认 `-march=compatibility` 关 AES-NI 导致 256 KiB +713%，`-march=native` 后持平）；P8（真实 Envoy/Istio）已备 kind/Envoy 镜像未起集群；P9/P10 仍待真实样本。**历史**：P1 / P2 / P4 / P5 已在 bench-host 完成并闭环（见 `p4-results/P4-RESULTS.md` §4、`p5-results/P5-RESULTS.md` §8）；主题 7 / 8 / 10 已在本机推进（`p7-results/`、`p8-results/`、`p10-results/`），P6（TripleBridge bench-host 对照）与 P7（native-image Linux）等 bench-host 项仍 pending。建议顺序：E6 v2 刷新 → Go/TS 跨主机 conformance → P3 流式复测。

**参考**：本机等效结果见 `p4-results/P4-RESULTS.md` §1（主题 4）/ §2（主题 5）；P3 归因见 `p3-results/P3-PERF-ANALYSIS.md`。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: b9267d14-dd27-41a7-875d-d2b1bff97505:c7d6091b-1066-4050-865c-fa9e3053b49f
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: b9267d14-dd27-41a7-875d-d2b1bff97505:c7d6091b-1066-4050-865c-fa9e3053b49f
  ReservedCode2: ""
---
