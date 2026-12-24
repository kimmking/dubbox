# governance-bench：治理热路径开销基准（ROADMAP 主题 5）

- `../../dubbox-transport-http/src/main/java/dev/dubbox/transport/GovernanceBench.java`：同 KernelBench 口径的小包 loopback 基准，
  开关 `cgov` / `policy` / `telemetry` / `ledger` / `async-ledger` / `interceptor` / `all` / `all-async`（`+` 可组合）。
- `run.sh`：每个配置独立 JVM × 3 轮（消除跨配置 JIT 顺序偏差）；结果写 `p4-results/p4.2-governance-local-*.txt`。
- 结果与成本表见 `p4-results/P4-RESULTS.md` §2。
