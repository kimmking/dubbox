# P8：真实 Istio / Envoy 控制面联调（bench-host，2026-12-26）

目标：回答 ROADMAP 主题 6 的问题——**真实 Istio（istiod）的 delta xDS 行为与我们的客户端是否一致**，
以及 **istio 能否直接下发 `DubboxPolicy`**。

结论（见 `P21-RESULTS.md` §P8 与 `p20-results/`/`/root/dubbox-p6-results/p8/`）：

| 问题 | 答案 |
|---|---|
| istiod 是否支持 delta ADS（`DeltaAggregatedResources`）？ | **支持**（15010 明文 gRPC）；但 **node.id 必须是 Sidecar 格式** `sidecar~<ip>~<ns>~<name>.<domain>`，否则 `INVALID_ARGUMENT: missing parts in the service node "..."` |
| istiod 的 EDS 资源名是什么？ | **cluster 名** `outbound|<port>||<svc>.<ns>.svc.cluster.local`，**不是**服务的 DNS 名。用 service DNS 名订阅会得到 `ClusterLoadAssignment` 但 `localities=0`（空端点） |
| istiod 的版本串 | `system_version_info` = `<RFC3339 时间戳>/<序号>`（如 `2026-12-26T11:07:04Z/4`），`Resource.version` 为空；**非数字** |
| istiod 能否下发 `DubboxPolicy`（自定义 type URL） | **不能**：对 `dubbox.policy.v1.DubboxPolicy` 的订阅回 `resources=0, removed_resources=["default"]` → 客户端按「默认资源不允许被 delta 移除」保住 LKG（`removed_ignored=1`）；Istio 的 `EnvoyFilter` 只能下发 Envoy 原生 xDS 类型，不能承载自定义 proto |
| 端点删除语义 | 删除 EndpointSlice/Endpoints 后，istiod 用**同一 cluster 资源**推 `ClusterLoadAssignment`（`localities=0`）而不是 `removed_resources`；客户端应用为「空端点集」（下线语义）；恢复后重新下发端点 |

由此落地的两处代码修复（原客户端连不上真实 istiod）：

1. `XdsEndpointClient.parseVersion` 用 `Long.parseLong` 解析版本 → 遇到 istiod 时间戳串直接抛异常并 NACK（`nacks=1, resolve=null`）。
   改为 `rawVersion` + `resolveVersion`：数字版本按 long 比较（回退 NACK），非数字串按「串是否变化」判定新旧并保留原串用于 `initial_resource_versions` 续传；相同串重复下发静默 ACK。
2. 端点订阅的「服务名 → 资源名」映射：Istio 的 EDS 资源名是 cluster 名；调用方 `watch()` 时传入 `outbound|<port>||<svc>.<ns>.svc.cluster.local` 即可（客户端不猜名字，语义不变）。

## 一键复现（bench-host）

```bash
# 1) kind 集群 + Istio minimal（镜像需提前 load 进 kind 节点：docker save | docker exec ... ctr images import -）
kind create cluster --name dubbox-p8 --config experiments/istio-xds/kind-istio.yaml
istioctl install --set profile=minimal -y
kubectl -n istio-system port-forward svc/istiod 15010:15010 &

# 2) 一个带端点的 Service（无 selector + 手写 Endpoints/EndpointSlice，避免拉镜像）
kubectl apply -f experiments/istio-xds/p8-echo.yaml

# 3) 用 Java 客户端订阅真实 istiod 的 EDS（cluster 名）
mvn -q -pl dubbox-resolver-xds -am -DskipTests compile
CP=dubbox-resolver-xds/target/classes:dubbox-core/target/classes:$(cat /tmp/xds-cp.txt)
java -cp "$CP" dev.dubbox.xds.XdsEndpointProbe \
  -addr 127.0.0.1:15010 -service "outbound|8080||echo.p8.svc.cluster.local" -window 6000
# 期望：EVENT ver=1 eps=1 / RESULT ... acks=1 nacks=0 ... ep https://10.244.0.6:8080 healthy=true
```

脚本 `run.sh` 把上述步骤封装（需要提前 `docker pull` 并 `kind load` 镜像）。
