# P4：跨机 RTT 与 TLS 公平基准（2026-12-25）

> 结论先行：在**同 TLS（mTLS）**条件下，Dubbox 在 0.1 / 1 ms RTT 的 64 B、4 KiB、256 KiB 三档 payload 上 mean/p50/p99 全面优于 Dubbo 3.3 Triple；10 ms RTT 下 sequential 三者收敛至 ~10.7–11.5 ms（RTT 主导），但 Dubbox concurrent8 出现 67–134 ms p99 尖刺，列为观察项。P3 主题 1 中「Dubbo 明文 vs Dubbox mTLS 不可比」的缺口已由同 CA mTLS 公平数据闭环。

## 1. 实验口径

| 项 | 设置 |
|---|---|
| 主机 | 147（`192.168.3.147`）本机 loopback + `tc netem` 注入单向延迟 `d`，额外 RTT = `2d` |
| RTT 档 | `d = 0.05 / 0.5 / 5 ms` ⇒ 额外 RTT `0.1 / 1 / 10 ms`；每档结束 `tc qdisc del dev lo root` |
| 证书 | 统一 CA `/root/dubbox-p3/certs-p4`，SAN 覆盖 `localhost`、`127.0.0.1`、`192.168.3.147`、`192.168.3.157`；TLS 1.3 mTLS + ALPN h2 |
| 对端 | `FairBenchServer/Client`（Dubbox mTLS）、`DubboTripleBenchServer/Client`（`-Dssl=false|true`，`ProtocolConfig.setSslEnabled(true)` + `DubboBootstrap.ssl(SslConfig)`，URI `?ssl-enabled=true`） |
| 契约 | 与 `KernelBench` 同口径：预热 `warmupN` → sequential `seqN` → concurrent8 `concPerThread × 8`，三实现共享 `KernelBenchHash` schema hash 与 `Bench/Echo` 方法名 |
| 样本量/轮 | 0.1 ms `warmup=1000, seq=2000, conc=250`；1 ms `500 / 1000 / 125`；10 ms `200 / 400 / 50` |
| 矩阵 | 3 RTT × 3 payload（64 / 4096 / 262144 B）× 3 实现 × 2 场景 × 3 轮 |
| 汇总 | `experiments/e6-dubbo-perf/analyze_p4.py` 按 `(rtt,payload,impl,dubbo_tls,round,scenario)` 去重后取 3 轮中位数 |

原始输出：`p4-results/p4-rtt-tls.jsonl`（216 行）、`p4-results/p4-run.log`。一键脚本：`experiments/e6-dubbo-perf/run-p4-rtt-tls.sh`。

> 脚本注记：`run-p4-rtt-tls.sh` 在当前 `DTLS` 双层循环内启动 Dubbox，故 Dubbox 每轮会输出两条相同记录；`analyze_p4.py` 已按主键去重，不影响中位数。

## 2. RTT 0.1 ms（额外，mean / p50 / p99，µs）

| payload | 场景 | Dubbox mTLS | Dubbo 明文 | Dubbo mTLS |
|---|---|---|---|---|
| 64 B | sequential | **208.2 / 189.0 / 359.4** | 362.1 / 329.8 / 729.7 | 418.1 / 396.0 / 775.0 |
| 64 B | concurrent8 | **432.3 / 315.1 / 841.4** | 605.5 / 563.3 / 1359.8 | 803.2 / 698.7 / 2044.7 |
| 4096 B | sequential | **215.5 / 206.1 / 358.3** | 366.2 / 327.9 / 775.6 | 462.1 / 433.0 / 819.0 |
| 4096 B | concurrent8 | **472.4 / 357.7 / 749.0** | 648.3 / 583.7 / 2117.8 | 952.2 / 840.5 / 4063.7 |
| 262144 B | sequential | **594.4 / 553.4 / 991.7** | 658.4 / 605.9 / 1329.3 | 871.2 / 806.2 / 1527.3 |
| 262144 B | concurrent8 | **1720.6 / 1405.7 / 4705.6** | 2212.7 / 2137.9 / 4661.6 | 4064.0 / 3483.0 / 10830.7 |

同 TLS 对比（Dubbox mTLS vs Dubbo mTLS）：256 KiB sequential mean **−31.8%**（594.4 vs 871.2）、p99 **−35.1%**（991.7 vs 1527.3）；64 B sequential mean **−50.2%**（208.2 vs 418.1）。相对 Dubbo 明文 256 KiB sequential mean 仍 **−9.7%**——P3 的「同 TLS 下大包已反超」结论成立。

## 3. RTT 1 ms（额外，mean / p50 / p99，µs）

| payload | 场景 | Dubbox mTLS | Dubbo 明文 | Dubbo mTLS |
|---|---|---|---|---|
| 64 B | sequential | **1119.5 / 1089.9 / 1314.3** | 1337.4 / 1319.0 / 1764.7 | 1399.5 / 1367.4 / 1844.2 |
| 64 B | concurrent8 | **1440.1 / 1227.4 / 2306.8** | 1546.9 / 1459.1 / 2956.1 | 1885.5 / 1717.9 / 3007.8 |
| 4096 B | sequential | **1133.5 / 1114.7 / 1346.1** | 1364.5 / 1333.4 / 1942.7 | 1516.4 / 1471.8 / 2185.7 |
| 4096 B | concurrent8 | **1496.3 / 1243.6 / 2484.5** | 1532.3 / 1425.2 / 4275.7 | 1906.8 / 1776.3 / 3366.5 |
| 262144 B | sequential | **1609.5 / 1547.1 / 2059.4** | 1742.1 / 1656.5 / 2740.0 | 1970.8 / 1876.7 / 3231.9 |
| 262144 B | concurrent8 | **2778.3 / 2127.4 / 7509.9** | 3658.3 / 3548.9 / 6661.9 | 5272.7 / 4804.1 / 12233.1 |

1 ms 档同 TLS 下 Dubbox 全面领先：256 KiB sequential mean **−18.3%**（1609.5 vs 1970.8）、p99 **−36.3%**（2059.4 vs 3231.9）；256 KiB concurrent8 mean **−47.3%**（2778.3 vs 5272.7）。

## 4. RTT 10 ms（额外，mean / p50 / p99，µs）

| payload | 场景 | Dubbox mTLS | Dubbo 明文 | Dubbo mTLS |
|---|---|---|---|---|
| 64 B | sequential | **10724.3 / 10693.4 / 11386.7** | 10824.5 / 10755.3 / 11676.4 | 10897.9 / 10827.8 / 11764.0 |
| 64 B | concurrent8 | 11268.4 / 10383.1 / **67674.9** | **10816.4 / 10680.3 / 12893.1** | 11145.9 / 10942.4 / 12309.8 |
| 4096 B | sequential | **10716.6 / 10684.2 / 11263.6** | 10830.0 / 10758.4 / 12056.5 | 11039.9 / 10983.5 / 11920.7 |
| 4096 B | concurrent8 | 11185.5 / 10355.5 / **67225.2** | **10854.4 / 10719.2 / 11955.9** | 11244.0 / 11103.5 / 12723.2 |
| 262144 B | sequential | **10887.6 / 10841.9 / 11614.7** | 11241.3 / 11088.4 / 14019.3 | 11531.8 / 11328.6 / 15018.5 |
| 262144 B | concurrent8 | 21121.4 / 11435.8 / **134404.7** | **12799.1 / 12264.2 / 22018.8** | 14507.5 / 13442.0 / 33539.5 |

10 ms 档 sequential 三者 mean 收敛至 10.7–11.5 ms（额外 RTT 10 ms + 单次处理/序列化 ~0.7–1.5 ms），说明跨机高 RTT 下框架差异被网络时延稀释；256 KiB sequential Dubbox 仍最优（p99 11614.7 vs Dubbo mTLS 15018.5）。

### 观察项：10 ms concurrent8 p99 尖刺

Dubbox 在 10 ms concurrent8 下 p99 出现 67–134 ms 长尾（64 B 67674.9、4 KiB 67225.2、256 KiB 134404.7 µs），而 p50 仅 10.3–11.4 ms，两者相差 6–12×；同轮 Dubbo 明文 p99 12.9–22.0 ms、Dubbo mTLS 12.3–33.5 ms。候选根因：
1. `tc netem` 在 loopback 上的排队/调度（8 路并发 × 10 ms 时延放大了 burst 排队）；
2. JDK `HttpClient` 多路复用在长 RTT 下的连接级队头阻塞 / 写线程调度。

该尖刺与 payload 无关（64 B 与 4 KiB p99 同为 ~67 ms），指向排队/调度而非序列化或 TLS 解密；需在真实跨机（非 netem loopback）环境复核，暂记观察项，不据此修改内核。

## 5. 归因与结论

| 因素 | 结论 |
|---|---|
| 同 TLS 公平性 | Dubbox mTLS vs Dubbo mTLS：0.1 ms RTT 256 KiB seq mean −31.8%、64 B seq −50.2%；1 ms RTT 256 KiB seq −18.3%，全面领先 |
| TLS 成本 | Dubbo 开 mTLS 相对自身明文：0.1 ms RTT 256 KiB seq mean 658.4 → 871.2（+32.3%），64 B seq 362.1 → 418.1（+15.5%）；与 P3 JFR 观测「客户端 JDK TLS 解密 ~33%」一致 |
| 序列化/framing | 0.1 ms RTT 下 64 B vs 4 KiB 的 Dubbox seq mean 仅 208.2 → 215.5 µs（+3.5%），协议开销稳定 |
| RTT 主导 | 10 ms RTT 下三者 seq mean 收敛到 ~10.7–11.5 ms，框架内耗时占比 < 15% |
| 未解观察项 | 10 ms netem concurrent8 Dubbox p99 67–134 ms 尖刺；需真实跨机复核 |

验收清单：3 档 RTT 曲线已给出（§2–§4）；TLS 公平与逐因素归因已给出（§5）；结论同步至 `ROADMAP.md` / `README.md`。
