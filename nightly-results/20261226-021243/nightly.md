# Nightly 结果 · 20261226-021243

- 总判定：**PASS**（PASS=3 FAIL=0 SKIP=1）
- 输出目录：`nightly-results/20261226-021243`
- 真实影子流量：未启用（3 个内部服务 × 14 天仍需业务侧接入）

| 状态 | 步骤 |
|---|---|
| PASS | ci-nightly (fuzz=1000) |
| PASS | kernel soak 30s/8 |
| PASS | shadow dry-run (synthetic pipeline self-test) |
| SKIP | shadow real replay  (SHADOW_ENABLED != 1 (awaiting 3 real services x 14d)) |

> 复现：`bash scripts/nightly.sh`；cron 示例：`0 2 * * * cd /Users/kimmking/git/apache/dubbox && bash scripts/nightly.sh >> nightly-results/cron.log 2>&1`
