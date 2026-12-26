# P8：真实 Istio（istiod 1.24.2）delta xDS 联调结果（bench-host，2026-12-26）

> 对应 `ROADMAP.md` 主题 6「真实控制面联调（Envoy/Istio）」的**联调部分**；影子流量仍待真实业务样本（§6）。
> 环境：bench-host Linux x86_64 32 核（load 0.1），Docker 29.1.3（kindest/node:v1.31.0、istio/pilot:1.24.2、istio/proxyv2:1.24.2 经 docker 镜像站拉取并 `ctr images import` 进 kind 节点），OpenJDK 21.0.13。
> 原始证据：`p20-results/p8/`（client.log / controlplane.log / result.json / static-restart.json / istio-eds-final.log）。
> 一键脚本：`experiments/istio-xds/run.sh`（kind 建集群 → istioctl minimal → port-forward 15010 → 探针）。

## 0. 结论先行

**联调打通，并修掉 1 个真实缺陷**：把 `dubbox-resolver-xds` 的 `XdsEndpointClient` 指向**真实 istiod（delta ADS over plaintext gRPC :15010）**，修正两处协议口径后成功拿到真实 EDS 端点（`https://10.244.0.6:8080`，healthy=true，`acks=1 nacks=0`）；同时回答了「Istio 能否直接下发 `DubboxPolicy`」——**不能**（见 §3）。

| # | 要回答的问题 | 实测答案 |
|---|---|---|
| 1 | istiod 支持 delta ADS 吗？ | **支持**（`AggregatedDiscoveryService/DeltaAggregatedResources`，:15010 明文）；但 **`node.id` 必须是 Sidecar 格式** `sidecar~<ip>~<ns>~<name>.<domain>`，否则 `INVALID_ARGUMENT: missing parts in the service node "<id>"` |
| 2 | 我们的客户端连 istiod 能拿到端点吗？ | **能，但先修 2 个口径**：① EDS 资源名是 **Istio cluster 名**（`outbound|8080||echo.p8.svc.cluster.local`），用 service DNS 名订阅只会拿到 `ClusterLoadAssignment` 且 `localities=0`；② `system_version_info` 是**非数字**时间戳串（`2026-12-26T11:07:04Z/4`），原来的 `Long.parseLong` 直接抛异常并 NACK（`nacks=1, resolve=null`） |
| 3 | Istio 能直接下发 `DubboxPolicy` 吗？ | **不能**：istiod 对 `dubbox.policy.v1.DubboxPolicy` 的订阅回 `resources=0, removed_resources=["default"]`；客户端按「默认资源不允许被 delta 移除」保住 LKG（`removed_ignored=1, acks=1`）。Istio 的 `EnvoyFilter`/`WorkloadEntry` 只承载 Envoy 原生 xDS 类型，无法注入自定义 proto |
| 4 | 端点删除（removed 清空）语义 | istiod 删 EndpointSlice 后用**同一 cluster 资源**推 `ClusterLoadAssignment`（`localities=0`）而不是 `removed_resources`；客户端应用为「空端点集」= 下线语义；恢复 EndpointSlice 后重新推端点（1 → 0 → 1 实测） |
| 5 | E5 四项演练（v1→v2 / stale NACK / removed / kill -9 fail-static） | 在 bench-host 上用 `experiments/e5-xds` Go 控制面重跑**全部通过**（`result.json checks` 8 项全 true；`static-restart.json pass=true`） |

## 1. bench-host 环境搭建（实测记录）

1. `kind create cluster --name dubbox-p8 --config experiments/istio-xds/kind-istio.yaml`（kind v0.24.0 + kindest/node:v1.31.0）——成功。
2. `istioctl 1.24.2 install --set profile=minimal`：**首次失败**（`ImagePullBackOff`，kind 节点里拉不到 `docker.io/istio/pilot:1.24.2`，Docker Hub 直连不可达）。
   解法：宿主机 `docker pull istio/pilot:1.24.2`（经 `/etc/docker/daemon.json` 镜像站）→ `docker save | docker exec -i <node> ctr --namespace=k8s.io images import --no-unpack -` → 再 install 成功（istiod Running）。
   （注意：`kind load image-archive` 对带 digest 的镜像会报 `content digest ... not found`，用 `ctr images import` 管道更稳。）
3. `kubectl -n istio-system port-forward svc/istiod 15010:15010` 建立，`ss -ltn` 可见 127.0.0.1:15010。
4. 端点来源：集群拉不到 nginx 镜像，改用手工 `Service`（无 selector）+ 手写 `Endpoints`/`EndpointSlice`（`experiments/istio-xds/p8-echo.yaml`，IP 10.244.0.6:8080）。
   istiod 的 `/debug/endpointz` 能看到该端点（`Shards.Kubernetes` 地址 10.244.0.6）。

## 2. 联调结果

### 2.1 第一次尝试（修复前）：直接 NACK

用生产 `XdsEndpointClient` 指向 `127.0.0.1:15010`，订阅 `echo.p8.svc.cluster.local`：

```
RESULT resolve=null acks=0 nacks=1 updates=0 removals=0
```

原因链（逐层排查）：
1. `node.id="sidecar~10.244.0.6~default~diag-2.default"` 必须，否则 istiod 直接 `INVALID_ARGUMENT: missing parts in the service node "diag-1"`。
2. 换成 Sidecar 格式后 istiod 才发 `DeltaDiscoveryResponse`（`system_version_info=2026-12-26T11:07:04Z/4`、`nonce=<timestamp>/<uuid>`、`Resource.version=""`）。
3. 客户端 `parseVersion(resourceVersion, systemVersion)` → `Long.parseLong("2026-12-26T11:07:04Z/4")` 抛 `NumberFormatException` → 进 `catch (Exception e)` → `invalid ClusterLoadAssignment payload` → **NACK** → 端点未应用。
4. 即使版本修好，用 service DNS 名订阅得到的 `ClusterLoadAssignment` 也是 **`localities=0`**（Istio 的 EDS 资源名是 cluster 名）→ 必须用 `outbound|8080||echo.p8.svc.cluster.local` 订阅。

### 2.2 修复后：真实端点落地

```
EVENT ver=1 eps=1
RESULT eps=1 acks=1 nacks=0 updates=1 removals=0
  ep https://10.244.0.6:8080 zone= healthy=true weight=1
```

`XdsEndpointProbe -addr 127.0.0.1:15010 -service "outbound|8080||echo.p8.svc.cluster.local" -window 6000` 可复跑（原始输出 `p20-results/p8/istio-eds-final.log`）。

### 2.3 端点下线 / 恢复（实测 1 → 0 → 1）

- 删除 `Endpoints` + `EndpointSlice`：istiod 推同一个 cluster 资源（`localities=0`）；重新探测 `eps=0`、`acks=1 nacks=0 updates=1 removals=0`（空端点集 = 下线语义）。
- 重新 apply EndpointSlice：`eps=1`，端点回到 `https://10.244.0.6:8080`。
- 注意：istiod 在这个场景**没有**用 `removed_resources`，而是把同一资源内容置空；客户端的 `removed_resources` 清空路径由假控制面测试覆盖（`XdsEndpointClientTest`）。

### 2.4 自定义策略 type URL：Istio 不支持

对 `dubbox.policy.v1.DubboxPolicy`（资源名 `default`）订阅真实 istiod：

```
RESP type=dubbox.policy.v1.DubboxPolicy n=0 removed=[default]
```

用生产 `XdsPolicyClient` 连过去：`version=0 updates=0 acks=1 nacks=0 removed_ignored=1` —— 正确保 LKG（不会把版本清零）。

**结论**：`DubboxPolicy` 是 Dubbox 自有 typed 策略，Istio 的 CRD/EnvoyFilter 不能承载；要下发它必须由**独立控制面**（或经 Istio 的扩展点外挂一个 delta ADS 服务），这与主题 6 原设想的「Istio 直接下发」不符 —— 记录为设计结论，不暗示 Istio 能替我们做策略控制面。

## 3. 代码修复（2 处，`dubbox-resolver-xds`）

| 修复 | 文件 | 说明 |
|---|---|---|
| 非数字版本串兼容 | `XdsEndpointClient.java` | `parseVersion` → `rawVersion` + `resolveVersion`：数字版本仍按 long 比较（回退 NACK）；非数字串（istiod 时间戳）按「原串是否变化」判定新旧，单调 +1 赋给 `EndpointSet.version`，并**保留原串** `ServiceState.rawVersion` 用于 `initial_resource_versions` 续传；相同串重复下发 → 静默 ACK（不重复上抛、不 NACK） |
| 续传用原始版本串 | 同上 | `subscribe`/`connect` 的 `putInitialResourceVersions` 改为发 `rawVersion`（原来发 `Long.toString(version)`，对 istiod 无意义） |

新增测试：`XdsEndpointClientTest.acceptsIstiodTimestampSystemVersionAndContinuesWithRawString`（istiod 风格版本串 → 应用/不 NACK；重复串 → 不重复上抛；新串 → 单调 +1）。
`dubbox-resolver-xds` 全量 4/4 通过（原 3 + 新 1）。

## 4. E5 四项演练在 bench-host 重跑（Go 控制面，非 Istio）

`experiments/e5-xds` 的 `controlplane`/`policyclient` 在 bench-host 构建并跑一遍（原始 `p20-results/p8/`）：

- `pre`：v1（retry 0.10 / max 4194304 / 不拒）→ v2 热更新（retry 0.25 / max 2097152 / RefundOrder deny + `pol-deny-refund-2026-12`）→ 回退 v1 被拒（`stale_rejected=1`、`version_after_rollback=2`）。
- `post`：`saw_disconnect=true`、`source=last-known-good`、`version=2`、`total_checks=60`、`fail_static_checks=60`、`allowed_get_order=30`、`denied_refund=30`（policy_id / fix_hint 一致）。
- `checks`：`calls_continued_during_outage`、`deny_rule_still_enforced`、`disconnect_observed`、`no_policy_rollback`、`policy_survived`、`stale_rollback_rejected`、`v1_applied`、`v2_hot_updated` **全 true**。
- 离线重启 `-mode probe-static`：`pass=true`、`source=disk-lkg`、version 2、GetOrder allowed、RefundOrder denied。

## 5. 验收对照（`ROADMAP.md` 主题 6）

| 验收项 | 结果 |
|---|---|
| Istio 下 v1→v2 热更新 | **Istio 不下发 `DubboxPolicy`**（§2.4）；该演练用 E5 Go 控制面通过（§4） |
| stale NACK | E5 Go 控制面：`stale_rejected=1` + NACK 带 `ErrorDetail` 通过；Istio 侧验证「时间戳版本串重复/变化」语义（§2.2/§2.3） |
| removed 清空 | 假控制面消化 `removed_resources`（单测）；真实 istiod 用「同资源空 localities」表达下线（§2.3） |
| 控制面 `kill -9` fail-static | E5 Go 控制面：`fail_static_checks=60/60`（§4） |
| 影子差异率 0 报告 | **仍未做**（需 3 个真实业务服务样本 + 2 周日历） |

## 6. 仍未做 / 结论边界

- **影子流量（P9/P10）**：仍需真实业务样本与 2 周日历，本次未动。
- **Istio `EnvoyFilter`/`WorkloadEntry` 承载自定义策略**：实测不可行（§2.4）；设计上 `DubboxPolicy` 需要独立控制面（Go `controlplane` 或后续管理面）。
- **istiod 的 `removed_resources` 路径**：真实 istiod 在端点删除时用「空 localities」而不是 removed（§2.3），所以客户端的 removed 路径仍只有单测覆盖。
- **istiod 的 SotW（非 delta）**：未测（设计只选 delta）。
- 一次性环境（kind 集群、istio）留在 bench-host（`/root/kind`、`/root/istio-1.24.2`）；复现脚本 `experiments/istio-xds/run.sh` 需先 `docker pull` 并 `ctr images import` 两个镜像（脚本注释已写明）。
