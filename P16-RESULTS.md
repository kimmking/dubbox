# P16：控制面预算令牌签发与密钥轮换结果（主题 16）— 2026-12-26

> 结论先行：**spec 0.8 §5.1/§5.2 落地，参考实现 `dubbox-controlplane` 交付（932 行主代码 / 6 文件，16 测试）。** 控制面只签发不验签；签发前授权 fail-closed；每次签发/拒绝写结构化审计且不落令牌原文与密钥；密钥环支持多 `kid` 并存、24h 重叠窗口、`rotate`/`retire` 与 0600 文件持久化。端到端演练（真实 `H2Server` + mTLS）验证：签发→数据面通过→轮换（旧 `kid` 可验）→吊销（旧令牌 `DUBBOX_BUDGET_INVALID/unknown_kid`，新令牌通过）。符合性矩阵 **61/61 covered**，Java **288/288**。

## 1. 交付物

| 文件 | 说明 |
|---|---|
| `dubbox-controlplane/` | 新模块（第 13 个子模块）；`pom.xml` 依赖 `dubbox-core` + `dubbox-transport-http` + 测试 JUnit |
| `…/BudgetIssuer.java` | 签发/授权/审计；`issueAt` 注入时间；`sign` 复用 §5 口径；拒绝时返回 `CP_ISSUE_DENIED`（403）/`CP_ISSUE_INVALID`（400）/`CP_NO_ACTIVE_KEY`（503） |
| `…/IssuePolicy.java` | 签发授权（允许全名/前缀 + 额度上限），默认全部拒绝 |
| `…/KeyRing.java` | 密钥环：≥32 字节随机密钥、`rotate`/`add`/`activate`/`retire`、`verificationKeys()`、`save/load`（0600） |
| `…/ControlPlaneServer.java` | JDK `HttpServer`：`/v1/budget/issue`、`/v1/keys/rotate`、`/v1/keys/retire`、`/v1/keys`、`/v1/audit`、`/v1/health`；`Bearer` 管理令牌常量时间校验 |
| `…/ControlPlaneMain.java` | CLI：`serve`、`sign`、`rotate-demo`（演练入口） |
| `…/CpJson.java` | 单层 JSON 解析/转义（零依赖） |
| `dubbox-core/…/Budget.java` | 新增 `canonical(...)` 与 `sign(...)`：控制面签发与数据面验签共用同一规范串与 HMAC 口径 |
| `spec/dubbox-1.md` 0.8 | §5.1 签发端点契约、§5.2 密钥轮换与吊销、§9 变更记录 |
| `spec/schema/controlplane-api.schema.json` | 请求/成功响应/错误响应/轮换/吊销/keys 查询的 JSON Schema 定义 |
| `spec/conformance/validate.py` | 新增控制面 schema 自检（`$defs` 全部 `check_schema`；golden 令牌通过 `issueResponse`；`token` 正则与 golden 令牌一致） |
| `spec/compliance.json` | 52 → 61 条（C53–C61，§5.1/§5.2 全部 MUST/MUST NOT） |
| `dubbox-controlplane/README.md` | 职责边界、端点表、轮换演练命令、边界与未做 |

## 2. 关键语义（spec 0.8）

| 规则 | 内容 |
|---|---|
| 签发 | `POST /v1/budget/issue` → `{principal,id,calls,bytes,cost,depth,ttl_seconds}`；`exp = now + ttl`；`sig = HMAC-SHA256(key[kid], canonical)` 小写 hex |
| 授权 | MUST 先授权后签发；未登记 principal / 超上限（calls/bytes/cost/depth/ttl）→ 拒绝（fail-closed） |
| 无密钥 | 无 active `kid` → `CP_NO_ACTIVE_KEY`（503），不得签发无签名令牌 |
| 审计 | 每次签发与拒绝写结构化条目（`ts_ms/action/principal/token_id/kid/ok/error/reason`）；**不落令牌原文与密钥** |
| 鉴权 | 配置管理令牌后除 `/v1/health` 外 MUST 校验 `Authorization: Bearer`（常量时间）；仅监听回环 |
| 轮换 | `POST /v1/keys/rotate` 新 `kid` 设为签发用；旧 `kid` 仍在验签集合（建议重叠 ≥24h） |
| 吊销 | `POST /v1/keys/retire` 移除 `kid` → 携该 `kid` 的令牌在数据面回落 `DUBBOX_BUDGET_INVALID/cause=unknown_kid` |
| 查询 | `GET /v1/keys` 返回 `active` + `kids`；MUST NOT 返回密钥材料 |

## 3. 端到端演练

`RotationDrillTest`（真实 `H2Server` + mTLS + `HttpClientTransport`）：

1. k1 签发 → 数据面通过（call OK）；
2. `rotate k2` → k2 签发 → 数据面重装配验签集合 → 旧 k1 令牌与新 k2 令牌均可通过（重叠窗口）；
3. `retire k1` → 数据面重装配 → 旧 k1 令牌 → `DUBBOX_BUDGET_INVALID` + `cause=unknown_kid`；新 k2 令牌仍通过；
4. 以过去时间点签发（`issueAt`）→ 数据面拒绝 `cause=expired`。

CLI 演练（`ControlPlaneMain rotate-demo`）实测输出：

```text
issued kid=k1 token=v1;id=tok-demo-1;calls=3;bytes=1048576;cost=500000;depth=3;exp=1798000600;kid=k1;sig=ad7f94…
issued kid=k2 token=v1;id=tok-demo-2;calls=3;bytes=1048576;cost=500000;depth=3;exp=1798000600;kid=k2;sig=c38f27…
retired k1 -> DUBBOX_BUDGET_INVALID: Request a fresh dubbox-budget token from the control plane; do not edit or reuse expired tokens.
k1_overlap_verifies=true k2_verifies=true k1_after_retire=false
restored active=k2 kids=[k2]
```

## 4. 测试与门禁

| 测试类 | 用例数 | 覆盖 |
|---|---:|---|
| `BudgetIssuerTest` | 8 | 签发可验、拒绝未授权、超上限、无 active kid fail-closed、轮换重叠/吊销 unknown_kid、0600 持久化与恢复、审计不含令牌/密钥、签发与 golden 向量逐字一致 |
| `ControlPlaneServerTest` | 6 | health 免鉴权、issue 需管理令牌、issue 令牌可验、未知 principal 403、rotate/retire/keys/audit 端点、坏 JSON 400 |
| `RotationDrillTest` | 2 | 端到端轮换演练、过期令牌 `cause=expired` |
| **合计** | **16** | 模块 `mvn test` 16/16 |

- 全量：Java **288/288**（13 子模块 + 根 POM）；`spec/conformance/validate.py` 28 用例 + 控制面 schema 自检 ALL PASS；`compliance_check.py` **61/61 covered**（52 行 MUST 全覆盖）；`scripts/ci.sh` 8/8 PASS。

## 5. 复现

```bash
cd /Users/kimmking/git/apache/dubbox
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH" \
  mvn -B -q -pl dubbox-controlplane -am test          # 16/16
CP="dubbox-controlplane/target/classes:dubbox-core/target/classes:dubbox-transport-http/target/classes:dubbox-codec-proto/target/classes"
"$JAVA_HOME/bin/java" -cp "$CP" dev.dubbox.controlplane.ControlPlaneMain rotate-demo --key-store /tmp/dubbox-cp-keys.properties
"$JAVA_HOME/bin/java" -cp "$CP" dev.dubbox.controlplane.ControlPlaneMain serve 18080 --admin-token secret
python3 spec/conformance/compliance_check.py
PYTHONPATH=/opt/homebrew/Cellar/glances/4.5.8/libexec/lib/python3.15/site-packages /opt/homebrew/bin/python3.15 spec/conformance/validate.py
```

## 6. 边界与未做

- **跨副本预算扣减**（Redis/DB 等共享存储）尚未实现；数据面仍为单实例进程内扣减（spec §5 规则 6 已声明属控制面/存储设计）。这是主题 16 收口后唯一的控制面前置剩余项。
- **密钥分发**：`H2Server.budgetKeys(...)` 仍为手工装配接口；KMS/HSM 签发、mTLS/xDS 下发到数据面未做（`KeyRing.save/load` 为 0600 文件参考实现）。
- **审计集中化**：仅内存 + `auditJsonl()`；未接集中日志/审计系统。
- **控制面传输安全**：HTTP 端点仅回环 + 管理令牌，未加 TLS/限流（生产应置于网关后）。
- bench-host 相关复核项仍 `pending`（不可达），不在本轮结论内。
