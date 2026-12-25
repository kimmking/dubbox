# B 类 8 项 + C 类 2 项收口结果 — 2026-12-26

> 结论先行：**B 类 8 项已完成 7 项工程闭环 + 1 项观察项登记；C 类 2 项交付可执行脚手架与 nightly 入口（真实 3 服务 × 14 天影子流量明确 pending，不伪造业务数据）。** 规范升版 **0.7**，符合性矩阵 **52/52 covered**（44 行 MUST 全覆盖），Java **272/272**，CI **8/8 PASS**（nightly fuzz=1000），`scripts/nightly.sh` **3 PASS + 1 SKIP**，30 s 长稳 **1,826,637 调用 / 0 错误**。

## 1. B 类 8 项逐项状态

| # | 原问题 | 状态 | 交付与证据 |
|---|---|---|---|
| B1 | F6 HPACK 动态表固定 4096，不随 `SETTINGS_HEADER_TABLE_SIZE` 调整 | ✅ 闭环 | `Hpack.declaredMax` / `setMaxSize` 越权拒绝 → `GOAWAY(COMPRESSION_ERROR)`；`H2Server.headerTableSize(int)` 可配置；`GrpcH2Client` 与 `H2Server` 均宣告 `SETTINGS_HEADER_TABLE_SIZE=4096`；spec 0.7 §2 规则 5、C49；`HpackTest` + `H2HardeningTest` |
| B2 | 请求头合法性未全量校验 | ✅ 闭环 | `Hpack.validateRequestHeaders` 按 RFC 9113 §8.2 覆盖伪头/顺序/小写 token/控制字符/禁连接头/`te: trailers`，违例 → `GOAWAY(PROTOCOL_ERROR)`；spec 0.7 C50 |
| B3 | 全双工入站队列按条数（256）不按字节；拒绝流仍补 `WINDOW_UPDATE`；连接/进程级限额未控 | ✅ 闭环 | 队列 256 条 + 8 MiB 双上限（`duplexInboundBytes`）；拒绝/关闭流只丢弃 DATA 与状态、不补流级窗口；进程级 `maxConnections=1000` / `maxGlobalStreams=4096` / `maxWorkerThreads=512` 可配置，附 `activeConnections`/`rejectedConnections`/`activeGlobalStreams` 观测；spec 0.7 C51/C52；`H2HardeningTest` + `H2ResourceLimitsTest` |
| B4 | Java 客户端无公开 streaming API | ✅ 闭环 | `dev.dubbox.core.ClientStream` / `StreamClient` + `H2ClientStream`（h2c 与 TLS ALPN h2，`send`/`closeSend`/`recv`/`responseHeaders`/`cancel`/`close`）；`HttpClientTransport implements StreamClient`；`JavaClientStreamTest` 5 用例（client-stream / server-stream / full-duplex / cancel / 非法头） |
| B5 | HTTP/3 无独立 artifact | ✅ 闭环（契约层） | 新增 `dubbox-transport-h3`（`H3Mapping`：ALPN `h3`/`h3-29`、头校验、0-RTT 写幂等键、限额常量；3 测试，0 第三方运行时依赖）；**不含 QUIC/QPACK 实现**，spec 0.7 附录 A 仍为资料性，升级条件见模块 README |
| B6 | 桥与可观测：仅 Dubbox→Dubbo 单向；OTLP 未接 Prometheus；无长稳压测 | ✅ 闭环 | ① 反向桥 `TripleInboundBridge`（Dubbo 3.3 Triple / gRPC 兼容消费端 → Dubbox `Handler`，5 字节 gRPC 帧剥离/重封装、`grpc-timeout` 映射策略拒绝，5 测试）；② `PrometheusTelemetrySink`（OTel 语义指标 → Prometheus 0.0.4 文本 + `/metrics`，有界 4096 序列，4 测试）；③ `KernelSoak` + `scripts/soak.sh`（30 s 实测见 §2） |
| B7 | 性能观察项：`all-async` 64 B concurrent8 p99 +10.5%；P3 主题 1 256 KiB 原口径未达 | ⏸ 登记 | 256 KiB 原口径已由 P4 同 TLS 公平口径闭环（0.1 ms mean 594.4 vs Dubbo mTLS 871.2，−31.8%）；`all-async` concurrent8 +10.5% 由后续主题 15（尾延迟收敛）专项处理，本轮不重复跑独立基准，见 `ROADMAP-NEXT.md` |
| B8 | 30 s 长稳压测实际执行与趋势判断 | ✅ 闭环 | 见 §2 与 `soak-results/SOAK-RESULTS.md` |

## 2. 长稳压测（B8）

- 命令：`bash scripts/soak.sh 30 8 soak-results/soak-20261226-0200.jsonl 256`
- 结果：**1,826,637 ok / 0 err**，稳态 p50 116 µs、p99 198–210 µs；`active_conn=4` 恒定，`rejected_conn=0`、`active_streams=0`、`global_streams=0`；堆 12–156 MiB 锯齿、无单调增长。
- 断点修复：`KernelSoak` 原以明文 `http://` 跑，JDK HttpClient 走 HTTP/1.1 `Upgrade: h2c`，而 `H2Server` 明文模式只支持 HTTP/2 prior-knowledge，导致全部 `DUBBOX_UNAVAILABLE`；改为与 `ConformanceTest` 同口径的 TLSv1.3 + ALPN h2 + mTLS 后全通。

## 3. C 类 2 项状态（真实业务环境依赖，未伪造数据）

| # | 原条件 | 状态 | 交付 |
|---|---|---|---|
| C1 | 3 个内部服务 2 周真实影子流量 | ⏸ 脚手架就绪，真实流量 pending | `shadow/`：`services.example.json`（3 服务模板）、`shadow.py`（配置守卫 / 归一化脱敏 / 回放 / 差分 / 门槛 / 报告）、`README.md`、`REPORT-TEMPLATE.md`；`scripts/shadow.sh` 统一入口；`dry-run` 120 条**显式标注 `synthetic=true`** 样本全链路 PASS + 负向门槛检测；真实模式遇 `REPLACE_ME` 或 `synthetic=true` 直接拒绝执行 |
| C2 | 影子流量自动化接 nightly | ✅ 已接入，真实回放 SKIP | `scripts/nightly.sh`：CI 全量（fuzz=1000）→ 30 s soak → shadow dry-run → 真实影子流量（仅 `SHADOW_ENABLED=1` 且配置/抓包就绪时执行）；本机自测 **3 PASS + 1 SKIP**，报告见 `nightly-results/20261226-021243/nightly.md`；cron 示例见脚本与 `shadow/README.md` |

退出门槛（`shadow/services.example.json`）：3 服务 × 14 天、每日每服务 ≥ 1,000 条、状态一致率 ≥ 99.5%、响应体一致率 ≥ 99.0%（`compare_body=true`）、Δp99 ≤ +5.0 ms、Δ错误率 ≤ +0.005、强制脱敏。

## 4. 回归与规模

| 项 | 值 |
|---|---|
| 规范 | `spec/dubbox-1.md` **0.7**；`spec/compliance.json` **52/52 covered**（44 行 MUST 全覆盖）；`cases.json` 28 用例不变 |
| Java | **272/272**（12 子模块 + 根 POM；主代码 **15,591 行 / 102 文件**，测试 **8,139 行 / 55 文件**；内核三模块 **7,992 行**，预算 ≤ 20,000） |
| CI | `scripts/ci.sh` **8/8 PASS**（含 nightly fuzz=1000）；`scripts/nightly.sh` **3 PASS + 1 SKIP** |
| 环境 | Zulu JDK 25.0.3；本机 macOS arm64；bench-host 仍不可达，所有 bench-host pending 项不变 |

## 5. 复现

```bash
cd /Users/kimmking/git/apache/dubbox
bash scripts/soak.sh 30 8 soak-results/soak-20261226-0200.jsonl 256
bash scripts/shadow.sh dry-run shadow-results/dry-run
python3 shadow/shadow.py validate-config --config shadow/services.example.json   # exit=2：配置守卫生效
bash scripts/nightly.sh
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$HOME/.jenv/versions/25.0.3/bin:/opt/homebrew/bin:$PATH" \
  DUBBOX_FUZZ_COUNT=1000 WIRE_FUZZ_N=1000 bash scripts/ci.sh
```

> **诚实边界**：`shadow/` 的 dry-run 与 `nightly.sh` 的 PASS 只证明流水线与门禁可执行；**GA 影子流量退出条件（3 个内部服务 × 14 天真实流量）尚未满足**，须业务侧填 `shadow/services.json`、提供 tap 抓包并连续跑满窗口后方可判定。
