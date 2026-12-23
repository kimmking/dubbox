# E5 外置治理：结论

**通过。** 客户端（`internal/policycache` 289 行 + `gate` 45 行）只通过标准 **delta xDS ADS** 流（`envoy.service.discovery.v3.AggregatedDiscoveryService/DeltaAggregatedResources`，`TypeUrl=dubbox.policy.v1.DubboxPolicy`）拉策略：热更新生效、版本回退被拒绝并 NACK、控制面被 SIGKILL 后 3 秒窗口内 60/60 次策略判定继续按 last-known-good 执行，进程重启后也能仅凭磁盘 LKG 按 v2 策略服务。

## 测了什么

| 组件 | 说明 |
|---|---|
| 控制面 `cmd/controlplane` | 30 行级最小 ADS 服务：一条流上依次下发 v1（retry=0.10，RefundOrder 允许）→ v2（retry=0.25，RefundOrder 拒绝，`policy_id=pol-deny-refund-2026-12`）→ 回退 v1（验证被拒） |
| 客户端 `internal/policycache`（289 行） | delta 流、ACK/NACK（`ErrorDetail`）、`InitialResourceVersions` 断线续传、版本严格递增、资源级 Version 与策略体一致性校验、LKG 原子落盘 |
| 执行点 `internal/gate`（45 行） | 每次调用只读缓存快照做 allow/deny；无策略时默认拒绝 |
| 复现 | `./run.sh` → `results/result.json`、`results/static-restart.json`、`results/*.log` |

## 时间线（实测 2026-12-22 09:45:21–23）

| 时刻 | 事件 |
|---|---|
| 21.578 | 应用 v1：retry=0.10，max_bytes=4,194,304，RefundOrder 允许 |
| 22.379 | **热更新** v2：retry=0.25，max_bytes=2,097,152，RefundOrder 拒绝（`pol-deny-refund-2026-12`） |
| 23.178 | 控制面下发回退的 v1 → 客户端 `stale_rejected=1`，版本仍为 2；控制面日志收到带 `ErrorDetail="stale policy version 1 rejected (current 2)"` 的 NACK |
| 23.182 | `SIGKILL` 控制面 |
| 23.18–26.26 | 3 秒窗口：`connected=false`、`source=last-known-good`、`updates=2`、`stale_rejected=1`、60 次判定全部按 v2 执行：GetOrder 30 次允许、RefundOrder 30 次拒绝且带同一 `policy_id` 与 `fix_hint` |
| 重启 | `-mode probe-static` 仅从 `results/policy-lkg.bin` 启动：version=2、source=disk-lkg、RefundOrder 仍被 v2 规则拒绝 |

## 通过标准对照（白皮书 8.1）

| 通过标准 | 实测 |
|---|---|
| 策略热生效 | v1→v2 间隔约 0.8 s 自动生效，无需重启进程 |
| 控制面消失后调用继续、策略保持 last-known-good | 断连后 `fail_static_checks=60/60`、`allowed_get_order=30`、`denied_refund=30`、`retry_budget_ratio=0.25`、`max_message_bytes=2097152` |
| 版本单调（6.6 PolicyCache 约束） | 回退 v1 被拒（`stale_rejected=1`），`updates=2` 不增加；重连请求携带 `InitialResourceVersions={"default":"2"}` |

## 关键观察

1. **治理外置是可证的**：SDK 侧没有 Router/Cluster/Directory/规则引擎，只有一个 289 行的缓存 + 按版本单调替换的快照；策略语义全部来自控制面下发的 typed proto。
2. **fail-static 不等于 fail-open**：控制面消失后，拒绝规则依然生效（RefundOrder 继续被拒），不是回退到「全允许」。
3. **回退版本必须显式拒绝并 NACK**：只静默忽略会让控制面误以为客户端已应用；带上 `ErrorDetail` 的控制面日志能直接定位。
4. **LKG 落盘让 fail-static 跨进程重启成立**，这对 Serverless / 冷启动场景是必要条件。

## 边界与未验证项

- 使用真实 Envoy xDS proto 消息，但控制面是实验级实现，未对接 Istio / Envoy；未测 SotW xDS（设计只选 delta）。
- 未包含 mTLS / 控制面认证（P1 范围）；未测 TTL 过期语义与 `RemovedResources` 正常删除路径（本实验只验证「删除被忽略以保 LKG」的计数路径）。
- 单 TypeUrl、单资源 `default`；多资源、按主体分区策略留待 P1。

## P1.3 补充：控制面 EDS 分发（2026-12-23）

`cmd/controlplane` 现在按首个 `DeltaDiscoveryRequest.type_url` 分派脚本：策略流行为不变（v1→v2→stale v1）；
EDS（`ClusterLoadAssignment`）流下发 v1（zone-a 8443 HEALTHY w3 / 8444 UNHEALTHY w2、zone-b 8445 UNKNOWN w1）→
v2（zone-c 9443 单端点）→ stale v1 → removed（清空资源）。Java 侧由 `dubbox-resolver-xds` 的 `XdsEndpointProbe` 消费，
演练结果见 `P1-RESULTS.md` §2.1 与 `p1-results/eds-drill/`。
