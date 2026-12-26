# dubbox-controlplane（主题 16：预算令牌控制面）

> 结论先行：**只签发、不验签**的控制面参考实现（spec 0.8 §5.1/§5.2，932 行 / 6 文件，仅 JDK + `dubbox-core`/`dubbox-transport-http`）。数据面仍只读 `kid → 密钥` 验签表，不依赖控制面在线。16 个测试覆盖签发/授权/审计/鉴权/轮换/吊销 + 端到端封闭演练。

## 1. 职责边界

| 职责 | 归属 |
|---|---|
| 签发 `dubbox-budget` 令牌（HMAC-SHA256，与 §5 共用 `Budget.canonical`/`sign`） | 本模块 |
| 签发前授权（principal 允许列表 + 额度上限，默认全部拒绝） | 本模块 `IssuePolicy` |
| 密钥环（≥32 字节随机密钥、多 `kid` 并存、`rotate`/`retire`、重叠窗口 24h） | 本模块 `KeyRing` |
| 签发/拒绝审计（结构化 JSONL，不落令牌原文与密钥） | 本模块 `BudgetIssuer` |
| 验签、扣减、`DUBBOX_BUDGET_INVALID` / `DUBBOX_BUDGET_EXHAUSTED` | 数据面（`Budget` / `H2Server`），**不在本模块** |

## 2. HTTP 端点（`ControlPlaneServer`）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/v1/budget/issue` | 签发；`{"principal","id","calls","bytes","cost","depth","ttl_seconds"}` → `{"token","token_id","kid","exp","canonical"}` |
| POST | `/v1/keys/rotate` | `{"kid"}`：生成新密钥并设为签发用；旧 `kid` 留在验签集合 |
| POST | `/v1/keys/retire` | `{"kid"}`：从验签集合移除（之后该 `kid` 回落 `unknown_kid`） |
| GET | `/v1/keys` | `{"active","kids"}`；**不返回密钥材料** |
| GET | `/v1/audit` | `application/x-ndjson` 审计记录 |
| GET | `/v1/health` | 无需管理令牌 |

错误码：`CP_ISSUE_INVALID`(400)、`CP_ISSUE_DENIED`(403)、`CP_NO_ACTIVE_KEY`(503)、`CP_UNAUTHORIZED`(401)、`CP_METHOD_NOT_ALLOWED`(405)、`CP_NOT_FOUND`(404)。

配置 `adminToken` 后除 `/v1/health` 外所有端点要求 `Authorization: Bearer <token>`（常量时间比较）；服务只监听 `127.0.0.1`。

## 3. 轮换演练

```bash
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH" \
  mvn -B -q -pl dubbox-controlplane -am -DskipTests compile
CP="dubbox-controlplane/target/classes:dubbox-core/target/classes:dubbox-transport-http/target/classes:dubbox-codec-proto/target/classes"
"$JAVA_HOME/bin/java" -cp "$CP" dev.dubbox.controlplane.ControlPlaneMain rotate-demo --key-store /tmp/dubbox-cp-keys.properties
```

预期输出要点：两枚令牌分别由 `k1` / `k2` 签发；`k1_overlap_verifies=true k2_verifies=true k1_after_retire=false`（吊销后旧令牌 `DUBBOX_BUDGET_INVALID/unknown_kid`）；重启从 `--key-store` 恢复 `active=k2`。

端到端（真实 `H2Server` + mTLS）：`RotationDrillTest` 覆盖「签发 → 数据面通过 → 轮换 → 旧 kid 可验 → 吊销 → 旧 kid unknown_kid、新 kid 通过」以及过期令牌 `cause=expired`。

## 4. 规范依据

- `spec/dubbox-1.md` §5.1（签发端点契约）、§5.2（密钥轮换与吊销）、§5 规则 1/2（签发只发生控制面、数据面只验签）。
- `spec/schema/controlplane-api.schema.json`（请求/响应结构，`validate.py` 自检）。
- `spec/compliance.json` C53–C61（9 条，全部 covered）。

## 5. 边界与未做

- 跨副本预算扣减存储（Redis/DB）不在本模块：数据面仍为单实例进程内扣减（spec §5 规则 6 说明）。
- 密钥材料的生产分发（KMS/HSM、mTLS 下发到数据面）未做；`H2Server.budgetKeys(...)` 为手工装配接口，`KeyRing.save` 为 0600 文件参考实现。
- 审计落盘为内存 + `auditJsonl()` 输出；未接集中日志系统。
- HTTP 端点无 TLS 与限流（仅回环 + 管理令牌），生产应置于网关/内网之后。
