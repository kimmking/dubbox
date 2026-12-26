# P19-RESULTS：生态一致性残余（ProtoJson 官方对照 + 四语对等 + Rust 主线）— 2026-12-26

> 结论先行：**主题 19 三项残余中两项已闭环**：① `ProtoJson`（桥的极简 JSON↔protobuf）与 protobuf 官方 `JsonFormat` 的对照测试落地（7 用例，含 4 项一致 + 3 项已知差异断言）；② 四语 SDK 能力对等表 `SDK-PARITY.md` + Go/TS 预算验签补齐；Rust 条目另见 `rust-sdk-design.md` / `RUST-SERVER-RESULTS.md`。**剩 ③ 官方 MCP/A2A 客户端互操作**未做（需外部 TypeScript SDK / A2A 校验器）。

## 1. ① ProtoJson 对照官方 JsonFormat

| 项 | 内容 |
|---|---|
| 实现 | `dubbox-bridge-dubbo-triple/src/main/java/dev/dubbox/bridge/triple/ProtoJson.java`（227 行，极简子集；字段名 proto/lowerCamel、bytes=base64、enum=名/号、64 位整数接受字符串、repeated/map、未知字段报错） |
| 参照 | `com.google.protobuf.util.JsonFormat`（protobuf-java-util 4.35.0，**仅 test scope**；`protobuf-java` 在 test scope 覆盖到 4.35.0，compile 仍 4.33.4） |
| 测试 | `ProtoJsonOfficialDiffTest`（**7 用例，全过**）：标量 / 枚举+嵌套+repeated+map / lowerCamel 字段名 / bytes base64 / 未知字段双方都拒 / 输出形态差异断言 / WKT 缺口记录 |
| 用例构造 | 手工构建 `FileDescriptorProto`（`s/i/l/d/bo/by/e/nested/xs/m/a,b(oneof)/camelCase` + map entry + 嵌套 N + 枚举 E）→ `DynamicMessage`；官方 `JsonFormat.parser().merge` 与 `ProtoJson.fromJson` 逐字节比较 |

### 一致项（ProtoJson 解析与官方逐字节相同）

| 特性 | 官方案例 | 结果 |
|---|---|---|
| 标量（string/int32/int64 字符串/double/bool） | `{"s":"hi","i":7,"l":"42","bo":true}` | ✅ 字节相同 |
| 枚举（名称）/嵌套消息/重复/map | `{"e":"E_ONE","nested":{"x":"y"},"xs":["a","b"],"m":{"k1":1,"k2":2}}` | ✅ 字节相同 |
| lowerCamel 字段名 | `{"camelCase":"v"}` | ✅ 官方可接受（ProtoJson 按字段名/JSON 名匹配） |
| bytes=标准 base64 | `{"by":"aGVsbG8="}` | ✅ 字节相同 |
| 未知字段拒绝 | `{"nope":1}` | ✅ 双方均拒绝 |

### 已知差异（量化留档；不阻断桥用途）

| 差异 | 官方 JsonFormat | ProtoJson | 影响 |
|---|---|---|---|
| int64 输出 | 字符串 `"42"` | 数字 `42` | 仅输出形态；桥两侧都是同一 Java 实现，无互操作风险 |
| 默认值 | 默认不打印零值 | 输出已设置字段（含零值） | 同上 |
| 字段名输出 | 始终 lowerCamel | proto 原名 | 同上 |
| well-known types（`@type`/`Timestamp`/`Duration`/`FieldMask`/`Any`） | 支持特殊 JSON 形态 | **未实现** | 桥若需 WKT 需补（登记为已知缺口） |
| 未知字段严格性 | 拒绝（默认） | 拒绝 | 一致 |

> 结论：`ProtoJson` 作为 Triple 桥的「最小子集」定位成立；若未来对外承诺「Dubbox JSON 映射 = protobuf 官方 JSON」，需补 WKT 与输出形态（int64 字符串 / lowerCamel / 默认值省略），工作量约为 ProtoJson 现有行数的 50%。

## 2. ② 四语能力对等表

详见 `SDK-PARITY.md`：Java / Go / TS / Rust 在「调用信封、流式、§4.4 容错读取、RFC 9113 头校验、幂等键、预算令牌验签、wire fuzz 执行器、信封 fuzz runner」上**四语对等**；Go/TS 补 `ParseBudget`/`parseBudget`（+2/+3 测试）后预算验签也补齐；治理链（Resolver/Balancer/RetryBudget/ledger/telemetry）仅 Java 内核，属设计边界（Policy = Out-of-process）豁免。

## 3. ③ 官方 MCP/A2A 客户端互操作（未做）

| 项 | 状态 | 原因 |
|---|---|---|
| 官方 MCP TypeScript SDK 对 `dubbox-agent` 的 `McpHttpServer`（Streamable HTTP） | ⏳ 未做 | 需 `@modelcontextprotocol/sdk` 依赖（本机可 npm 装，但属新工作项） |
| A2A 规范校验器对 `A2aServer` | ⏳ 未做 | 需 A2A 校验器/官方样本 |
| 现覆盖 | ✅ 自测（`dubbox-agent` 37 测试，含 MCP Streamable HTTP + A2A 任务协议） | 见 `p2-results/` |

## 4. 复现

```bash
cd /Users/kimmking/git/apache/dubbox
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH" \
  mvn -B -pl dubbox-bridge-dubbo-triple -am test -Dtest=ProtoJsonOfficialDiffTest -Dsurefire.failIfNoSpecifiedTests=false
```

## 5. 边界

- `protobuf-java-util` 4.35.0 仅 test scope；`protobuf-java` compile 仍 4.33.4（test 类路径 4.35.0）——主产物不含 util 依赖。
- 对照只用 `JsonFormat` 默认 parser/printer 配置（未测 `includingDefaultValueFields` / `preservingProtoFieldNames` 等变体）。
- 未引入 protobuf 官方 conformance 套件（其 JSON 用例集为 C++ 驱动，移植成本高）；本轮用 7 个自建对照用例覆盖主要映射点。
