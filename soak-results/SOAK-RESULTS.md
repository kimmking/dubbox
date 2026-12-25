# B8：内核 30 s 长稳压测结果 — 2026-12-26

> 结论先行：**30 s / 8 并发 / 256 B 请求体，1,826,637 次调用全部成功、0 错误**；稳态 p50 116 µs、p99 198–210 µs，活跃连接恒定 4、活跃流与全局流归零、堆内存呈 12–156 MiB 锯齿（GC 回收正常，无单调增长）。此前 `ok=0 / DUBBOX_UNAVAILABLE` 的原因已定位并修复：`KernelSoak` 以明文 `http://` 启动，JDK HttpClient 走 HTTP/1.1 Upgrade:h2c，而 `H2Server` 明文模式仅支持 HTTP/2 prior-knowledge；改为与 `ConformanceTest` 同口径的 TLSv1.3 + ALPN h2 + mTLS 后全通。

## 1. 环境与方法

| 项 | 值 |
|---|---|
| 机器 | 本机 macOS / arm64（非 bench-host） |
| JDK | Zulu 25.0.3，`-Xmx512m` |
| 服务端 | 进程内 `H2Server(port, HASH, serverCtx)`，mTLS `needClientAuth`，echo handler |
| 客户端 | `HttpClientTransport("https://127.0.0.1:<port>", clientCtx)`，默认 pool=4 |
| 证书 | `dubbox-transport-http/certs/{server,client,ca}.pem`（`gen_certs.sh` 生成） |
| 参数 | `duration=30s concurrency=8 body=256B` |
| 入口 | `bash scripts/soak.sh 30 8 soak-results/soak-20261226-0200.jsonl 256` |

## 2. 实测结果

| 指标 | 第 1 s | 第 10 s | 第 20 s | 第 30 s | 判断 |
|---|---:|---:|---:|---:|---|
| 累计成功 | 11,203 | 513,293 | 1,175,583 | 1,826,637 | 稳定吞吐 ≈ 60,888 call/s |
| 累计错误 | 0 | 0 | 0 | 0 | 全通 |
| p50 (µs) | 499 | 115 | 117 | 116 | 热身后收敛，无漂移 |
| p99 (µs) | 1,798 | 207 | 210 | 198 | 热身后收敛，无漂移 |
| 活跃连接 | 4 | 4 | 4 | 4 | 连接池稳定 |
| 拒绝连接 / 活跃流 / 全局流 | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 | 无泄漏、无积压 |
| 堆占用 (MiB) | 93.4 | 97.8 | 26.0 | 41.0 | 12–156 MiB 锯齿，无单调增长 |

短探针（3 s / 2 并发）：67,276 ok / 0 err。

## 3. 修复说明

`KernelSoak` 原使用 `new H2Server(port, HASH)` + `new HttpClientTransport("http://127.0.0.1:" + port)`：
- JDK 11+ `HttpClient` 对明文 `http://` 默认先发 HTTP/1.1 `Upgrade: h2c`；
- `H2Server` 仅支持 HTTP/2 prior-knowledge（PREFACE），不处理 HTTP/1.1 升级；
- 结果每次调用都得到传输层错误 → `GovernedClient`/`Transport` 映射为 `DUBBOX_UNAVAILABLE`。

修复：`KernelSoak` 通过 `Pem.context(...)` 加载 mTLS 上下文，以 `H2Server(port, HASH, serverCtx)` 与 `HttpClientTransport("https://...", clientCtx)` 启动，监听就绪改为 TCP 探针轮询；新增第 5 参数 `certDir`（默认 `dubbox-transport-http/certs`）。

## 4. 边界与后续

- 本结果只覆盖本机 loopback + mTLS + 单方法 echo；**不代表 bench-host 或真实业务负载下的长稳结论**。
- 30 s 只足以观察连接/流泄漏与堆趋势；小时级 GC 抖动、慢客户端与 Rapid Reset 混合场景留待后续主题 15 / 真实影子流量。
- 复现：`bash scripts/soak.sh 30 8 soak-results/soak-20261226-0200.jsonl 256`；JSONL 逐秒样本见同目录 `soak-20261226-0200.jsonl`。
