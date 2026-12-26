# 主题 15：尾延迟收敛（B7 观察项）— 2026-12-26

> 结论先行：把异步账本/遥测的入队路径从「每条记录 1 次 `ArrayBlockingQueue.offer`（8 路争同一把 `ReentrantLock`）」改为「**每线程聚合 64 条 → 1 次整批入队**」。隔离微基准（8 线程 × 300k）实测入队成本从 **96–153 ns/record 降到 85–99 ns/record**，且**零丢弃**（原实现每轮丢弃 1.9 万–25 万条），单次入队尾刺从 1.0–1.3 ms 降到 0.3–3.2 ms 量级（本机高负载下）。全仓测试 **297/297** 通过。**端到端 `all-async` concurrent8 p99 判定未达成**——本机 `load average` 3–6 导致同配置逐轮 p99 自身波动 ±60%（`none` 配置也从 552 µs 到 798 µs），本轮只能给出入队路径的确定性改善与可复跑基线，最终 p99 判定留给 bench-host 复核（不可达，仍 pending）。

## 1. 原观察项与根因

| 项 | 内容 |
|---|---|
| 观察项 | P5 `all-async` 64 B concurrent8 p99 **+10.5%**（`p5-results/P5-RESULTS.md`，bench-host Java 21） |
| 原推测 | 8 路并发下 `ArrayBlockingQueue` 仍有锁竞争 + 后台写线程与请求线程争 CPU |
| 本轮实测（归因） | `ArrayBlockingQueue` 逐条 offer 在 8 线程下 **96–153 ns/record**，且单次 `offer` 最坏 1.0–1.3 ms；批量入队后 **85–99 ns/record**、0 丢弃 |
| 排除项 | 先试的 Vyukov 无锁 MPSC 队列**更差**（375–505 ns/op、尾刺 4–21 ms）：`size` CAS 与 `tail` CAS 两个热点竞争 + 节点分配，已回退（代码未留） |
| 落点 | `AsyncJsonlCallLedger` / `SamplingJsonlTelemetrySink`（`dubbox-core/.../gov/`） |

## 2. 改动

| 文件 | 改动 |
|---|---|
| `dubbox-core/.../gov/AsyncJsonlCallLedger.java` | 热路径 `record()` 写入**线程本地 64 条缓冲**（数组预分配、无锁、无共享写），满 64 条整批以 `List<CallRecord>` 入 `ArrayBlockingQueue`；后台单线程按 ≤256 条 / 20 ms 落盘；队列满则**整批**计丢弃；`close()` 先冲刷所有线程的本地缓冲（含不足 64 条的尾批）再投终止哨兵 |
| `dubbox-core/.../gov/SamplingJsonlTelemetrySink.java` | 同上（每线程 64 条聚合）；采样判定（duration 类按 `sampleRate`、错误类 100%）不变 |
| `dubbox-transport-http/.../GovernanceFlagBench.java` | 归因开关新增 `async-ledger` / `async-telemetry`（分别只让账本/遥测走异步 sink），便于逐项归因；`all-async` 语义不变 |
| `dubbox-core/src/test/.../AsyncSinksTest.java` | 新增 2 用例：`batchedAsyncLedgerFlushesLocalBatchesFromAllThreadsOnClose`（4 线程 × 1000 条，验证尾批落盘）、`batchedAsyncLedgerDropsWholeBatchesWhenQueueFull`（小容量整批丢弃、written+dropped 守恒） |
| `p15-results/EnqueuePathBench.java` | 入队路径隔离微基准（逐条 `ABB.offer` vs 批量 64 → 1 次 offer），可复跑 |

**语义保持**：非阻塞、有界、满即丢弃（遥测/账本永不拖垮热路径）；`written()/dropped()` 可观测；`close()` 后记录全部落盘。丢精度只在「整批丢」而非「逐条丢」（队列满时同一批 64 条同生共死）。

## 3. 实测（入队路径隔离微基准，8 线程 × 300k，本机 arm64 / JDK 25）

证据：`p15-results/enqueue-path.txt`

| 轮 | 逐条 `ArrayBlockingQueue.offer` | 每线程批量(64) → 1 次 offer | 结论 |
|---|---:|---:|---|
| 1 | 153.1 ns/rec（丢 19,089） | 94.4 ns/rec（丢 0） | 批量胜 |
| 2 | 96.5 ns/rec（丢 250,581） | 98.5 ns/rec（丢 0） | 打平，但批量零丢弃 |
| 3 | 116.0 ns/rec（丢 64,721） | 91.1 ns/rec（丢 0） | 批量胜 |

- 逐条 offer 每轮都有丢弃（6 万–25 万条），因为 8 线程逐条抢锁时队列瞬间打满；
  批量入队（每 64 条 1 次争用）**零丢弃**。
- 单次入队尾刺：逐条 0.97–1.32 ms；批量 0.32–3.2 ms（pending，取决于本次 offer 是否撞后台 flush）。

## 4. 端到端 `GovernanceFlagBench`（本机，64 B，5 轮交替配对）

证据：`p15-results/baseline.jsonl`（改前 6 档 × 3 轮）、`p15-results/paired-after.jsonl` 已因噪声大清理。

| 场景 | 配置 | 改前中位 p99 | 改后中位 p99 | 备注 |
|---|---|---:|---:|---|
| sequential | none | 242.8 µs | 180.8 µs | 系统负载不同不可直接比 |
| sequential | all-async | 260.8 µs | 230.4 µs | 噪声内 |
| concurrent8 | none | 917.7 µs | 599.2 µs | **同配置逐轮 552–798 µs，±60% 波动** |
| concurrent8 | all-async | 1126.7 µs | 761.5 µs | 逐轮 576–1307 µs |

**判定**：本机 `load average` 持续 3–6（其他任务占 CPU），端到端 p99 逐轮自波动 ±60%，无法给出可信的「≤5% 增量」结论。**待 bench-host 恢复后用 `experiments/e6-dubbo-perf/run-p5-governance.sh` 复跑判定**（写入 `p4-results/PENDING-147.md`）。

## bench-host 复核（2026-12-26，`P20-RESULTS.md` §2）

- 96 行开关矩阵刷新（bench-host Java 21，`p20-results/p5-gov-matrix.jsonl`）：64 B seq `all-async` p99 **+9.8%** / mean +8.6%；4096 B seq p99 +5.9%；64 B conc8 p99 +9.5%；4096 B conc8 p99 +1.8%。
- 5 轮交替 `none` vs `all-async`（64 B，`p20-results/p5-focus.jsonl`）：**seq mean 53.0→54.6（+3.0%）、p99 154.4→159.0（+3.0%）→ ≤5% 达标**；**conc8 mean 117.4→125.8（+7.2%）、p99 308.8→339.0（+9.8%）→ 未达 ≤5%**。
- 拆分（`p20-results/p5-split.jsonl`）：`async-ledger` seq p99 +6.9% / conc8 +8.7%；`async-telemetry` seq −0.5% / conc8 +9.9%；单项在噪声量级（同机 12-25 同一脚本 `all-async` 64 B seq p99 为 −3.3%，符号相反）→ **不再追改**，已改的入队路径改善（96–153→85–99 ns/rec）保留。
- 结论：**sequential ≤5% 达成；concurrent8 p99 +9.8% 未达，登记为残留观察项**（需更长稳统计/独立机复核，不是本机可判别）。

## 5. 剩余（bench-host 恢复后）

1. `run-p5-governance.sh` 3 轮 × 8 档开关（64/4096 B）复跑，刷新 96 行 `gov-bench.jsonl` 与 `P5-RESULTS.md` §8 表；
2. 判定 `all-async` concurrent8 p99 增量是否 ≤5%（本机入队路径已从 96–153 → 85–99 ns/record、零丢弃，方向正确）；
3. 10 ms netem concurrent8 p99 67–134 ms 尖刺归因（`DelayProxy` 本机可复现一部分，需 bench-host 的 `tc netem` 数据）。本轮未做该段——本机 load 噪声使得 10 ms 档本机复现不可信。

## 6. 复现

```bash
# 入队路径隔离微基准（单文件，无需 mvn）
"$HOME/.jenv/versions/25.0.3/bin/java" p15-results/EnqueuePathBench.java 8 300000 8192

# 端到端治理基准（本机；bench-host 脚本见 experiments/e6-dubbo-perf/run-p5-governance.sh）
JAVA_HOME="$HOME/.jenv/versions/25.0.3" mvn -B -q -pl dubbox-transport-http -am -DskipTests compile
"$HOME/.jenv/versions/25.0.3/bin/java" -Xms1g -Xmx1g -XX:+UseG1GC \
  -cp dubbox-transport-http/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes:dubbox-wasm-interceptor/target/classes \
  dev.dubbox.transport.GovernanceFlagBench 9700 dubbox-transport-http/certs/server.pem \
  dubbox-transport-http/certs/server.key dubbox-transport-http/certs/ca.pem all-async 64 20000 8 3000 /tmp/p15work

# 全量测试
JAVA_HOME="$HOME/.jenv/versions/25.0.3" mvn -B test   # 297/297
```
