# P12 洁净室规范缺口清单（SPEC-GAPS）

> 主题 12 验收产物。原始逐条记录见同目录 [`GAPS-RAW.md`](GAPS-RAW.md)（隔离实现者视角，未读 `dubbox-*` 源码）；本文件按验收要求归并为「已修 / 文档待修 / 需设计决策」三类，编号 `GA-01..GA-25` 与 `spec/dubbox-1.md`、`spec/conformance/runner.py`、`spec/conformance/cases.json` 中的引用一致。
>
> 实验环境：隔离代理仅获准读取 `spec/`（`dubbox-1.md`、`schema/`、`registry.json`、`conformance/`），禁止读取 `dubbox-*` 源码、其它实验与 git 历史；实现语言 Node.js 标准库（`node:http2`/`node:net`），产物为同目录 `server.mjs`。规范 0.5 回写后，用修复后的中立 `spec/conformance/runner.py` 对 Java 参考实现与洁净室 Node server 复跑均为 **22/22 PASS**。

## 汇总

| 类别 | 条目 | 数量 |
|---|---|---:|
| 已修（0.5 规范 / 夹具 / runner 已闭环） | GA-02、04、05、06、07、08、09、10、11、12、13、14、15、17、18、20 | 16 |
| 文档待修（已知未覆盖/口径未收敛，不阻塞 22 用例） | GA-01、03、24、25 | 4 |
| 需设计决策（协议/控制面负责人拍板） | GA-16、19、21、22、23 | 5 |
| **合计** | | **25** |

## 一、已修（0.5 已回写规范或修复夹具/runner）

| ID | 缺口（原始编号） | 处置与落点 |
|---|---|---|
| GA-02 | reject 用例目标 `endpoint` 未定义，执行器只能猜测（G18/runner 旧注释） | `cases.json` 0.5 为所有 reject 用例补 `endpoint`；`runner.py` 不再回落猜测，docstring 标注 GA-02 关闭 |
| GA-04 | `message_too_large` 的 `actual_bytes` 是否含 5 字节 gRPC 前缀、服务端何时拒绝未定义（G10） | `spec/dubbox-1.md` §2 规则 5 与 §4.5 第 1 条：按 HTTP 请求体实收原始字节计（不含帧头、不扣 gRPC 前缀），超限块丢弃不累积，观察到 END_STREAM/RST 后按完整实收长度报错 |
| GA-05 | `DUBBOX_IDEMPOTENCY_KEY_REQUIRED` 的 `details.method` 是带 `/` 路径还是全限定名（G05） | §4.2 明确全限定方法名、无前导 `/`（如 `shop.v1.OrderService/CreateOrder`） |
| GA-06 | 夹具缺陷：`runner.py` 发送 5 字节 SETTINGS 载荷（`struct.pack(">BI", 0x04, 16<<20)`），违反 RFC 9113 §6.5，Node/nghttp2 返回 `GOAWAY(FRAME_SIZE_ERROR)`（G06） | 修复 `runner.py` 为 6 字节 `struct.pack(">HI", ...)`（SETTINGS id 2B + value 4B）；修复后 Node 洁净室与 Java 参考实现均 22/22。洁净室 `server.mjs` 为保持原始隔离产物仍保留仅修复 5 字节帧的 loopback 前端，对合法 6 字节帧透明 |
| GA-07 | `fix_hint` 在 gRPC 错误响应里的 trailer 头名未规定（G07） | §4.4 明确写出口径为 `dubbox-error-fix-hint` |
| GA-08 | `retry_after_ms` 是否同时写顶层头与 `details`、取值是否一致未定义（G08） | §4.4 明确限流/预算错误同时写入 `dubbox-error-retry-after-ms` 与 `dubbox-error-details-retry_after_ms`，同值字符串化 |
| GA-09 | `DUBBOX_SIMULATED` 出现在 `error-body.schema.json` enum 与用例中，但 §4.2 注册表没有该 reason 行（G09） | §4.2 新增一行：`UNKNOWN`(2) / 500 / metadata —；§8 约定 `Passthrough` 固定返回 message/retryable/retry_after_ms |
| GA-10 | Echo 演示端点（Deny/RateLimit/TooLarge/Budget/BudgetCalls/Passthrough/StreamN/Hang/Slow/Collect/Chat/ChatDuplex）行为只写在 `echo.proto` 注释和 `runner.py` 断言里（G20） | §8 新增「0.5 Echo 演示端点语义」逐项规范化（与 `echo.proto` 注释一致） |
| GA-11 | `StreamStats` 的 `active` 是否含当前请求自身、`cancelled` 何时累加、计数作用域未定义（G11） | §8 明确进程内计数、含当前 `StreamStats` 请求、流关闭时递减/遇 `RST_STREAM(CANCEL=8)` 累加；取消回收由 `runner.py cancel_stream_ok` 校验 |
| GA-12 | `Collect` 汇总 `count=<N>;bytes=<M>` 的 `<M>` 是否含 5 字节帧前缀未定义（G12） | §8 明确 `<M>` 为各消息 payload 字节数之和（不含每消息 5 字节 gRPC 帧前缀） |
| GA-13 | `grpc-timeout` 未在规范出现，且与 `dubbox-deadline` 并存时如何取值、`Slow` 超时错误码未定义（G13） | §3 `dubbox-deadline` 行明确有效截止时间取两者更早者；§8 `Slow` 到期只发 `grpc-status: 4` trailers-only |
| GA-14 | 成功流式响应以 DATA END_STREAM 还是 trailing HEADERS 结束未规定，`runner.py` 只认 trailing HEADERS（G14） | §4.4 明确成功响应必须 trailing HEADERS 携带 `grpc-status: 0` |
| GA-15 | 预算错误的 `details.policy_id` 推导与 `retry_after_ms` 取值未写入 §5（G15） | §5 第 5 条明确一致性夹具口径：`policy_id="budget:<token-id>"`、`retry_after_ms=1000`；`Budget` 恒拒绝 |
| GA-17 | `BudgetCalls` 对同一令牌 id 的计数作用域（端点共享还是独立、进程内还是持久化）未定义（G17） | §5 第 5 条明确夹具口径为「端点 × 令牌 id」进程内计数；生产跨进程/重放作用域留待 GA-16 设计决策 |
| GA-18 | `--port`/`--bridge-port` CLI 契约、桥/原生行为分工、`DUBBOX_BRIDGE_BAD_REQUEST` metadata 取值未定义（G18） | §8 明确 `runner.py` 用法与目标服务端双端口契约（原生完整校验、桥接端点收无信封请求，均为 loopback 明文 h2c）；§7.4 明确 `backend` 为目标服务全限定名、`bridge` 为请求路径 |
| GA-20 | 演示端点限流参数（50 qps、无 principal 匿名计数键）与各端点固定策略值散落在注释/用例（G17/G20） | §4.5 第 2 条明确无 principal 使用统一匿名计数键；§8 汇总各演示端点策略参数（`pol-deny-pii-region`、50 qps、4 MiB 等） |

> 另：原始 G01（信封头集合）、G02（错误 reason↔gRPC 码↔metadata）、G03（schema hash 期望/实参方向）、G04（deadline 校验）由既有规范 §3/§4 与 JSON Schema 已足以确定，不计入缺口（详见 `GAPS-RAW.md`）。

## 二、文档待修（已知限制，建议后续补齐，不阻塞当前 22 用例）

| ID | 缺口（原始编号） | 现状与建议 |
|---|---|---|
| GA-01 | 22 用例与 `runner.py` 只覆盖 gRPC binary 形态（h2c 明文）；Binary、JSON/SSE、Connect、gRPC-Web 形态矩阵未由中立执行器验证（G24） | `runner.py` docstring 与 `spec/dubbox-1.md` §8 已声明范围限制；各形态由各实现 `*Compat` 单测覆盖。建议后续补多形态 fixture/第二执行器，或明确将形态矩阵排除在 P-1 互认范围外 |
| GA-03 | `rate_limited_per_principal` 的 `dubbox-error-retry-after-ms` 头允许 `1..20`，但 fixture `details.retry_after_ms` 仍精确断言 `"20"`，存在双重标准（G08） | spec 0.5 §4.5 已记录当前口径（空桶 20 ms、顺序打点可观察部分补充）；建议后续将 runner 的 details 断言也统一为 `1..20` 或明确「客户端可重试时间上界」语义，并同步 cases/validate |
| GA-24 | 「真实未参与设计的工程师 1 天内写出互通 server」尚未做真实人员复验；本次实现者是隔离 AI 代理 | `P12-RESULTS.md` 已如实声明代理非真人；建议条件允许时找一名未读源码的工程师按同一流程限时复验并记录用时/卡点 |
| GA-25 | §2 规则 6 的 mTLS/`plaintext-dev` 契约与 §2 规则 5 抗 DoS 帧率限额不在 22 用例与 `runner.py` 范围（只由 Java `H2HardeningTest`/P11 实验覆盖） | `runner.py` 仅 h2c loopback，无法覆盖 TLS 与 DoS 限额。建议后续补 TLS 执行模式与跨语言 H2 攻击/限额用例，或在规范中明确这些条款由实现级测试（而非 P-1 conformance）验收 |

## 三、需设计决策（协议/控制面负责人拍板，本次不擅自定论）

| ID | 缺口（原始编号） | 待决策内容 | 建议归属 |
|---|---|---|---|
| GA-16 | §5 定义 `sig = HMAC-SHA256(控制面密钥, 前述字段规范序列化)`，但密钥分发/KDF/`kid` 轮换/过期与规范序列化字节序未定；夹具令牌 `sig` 实际填 schema hash，无法验签（G16） | 固定令牌签名规范序列化、测试密钥与固定向量夹具；明确数据面验签失败 reason（当前 §4.2 无 `DUBBOX_BUDGET_SIGNATURE_INVALID`） | 主题 16 控制面规范与预算签发 |
| GA-19 | §6.1 称写方法「由 descriptor 注解声明」，但 `echo.proto` 无该 annotation，`Create` 仅靠注释；`schema` 称 `x-dubbox-method-kind` 是夹具辅助字段，`runner.py` 却实际作为 HTTP 头发送（G19） | 定义 proto method option / descriptor 标记写方法的正式扩展与生成器读取规则；决定夹具是否继续发送 `x-dubbox-method-kind`（当前服务端必须忽略它，属非 `dubbox-` 头） | 主题 12 后续 / descriptor 生成器 |
| GA-21 | gRPC 形态错误响应 `:status` 未规定：trailers-only 用 200 还是按 §4.1 映射 400/413/429（G21） | 确定 gRPC/Connect/gRPC-Web 错误响应的 HTTP `:status` 口径并决定 `runner.py` 是否强制断言 | 规范 §4.4 下一修订 |
| GA-22 | 多个信封违规同时出现时（如缺 version + 未知头 + 缺幂等键）的 reason/判定优先级未规定；现有用例每次只违反一条（G22） | 定义确定性校验顺序（洁净室实现采用：未知头 → 客户端 principal → version → deadline→schema → method → 幂等键 → deny → size → rate → handler，仅供参考，未写回规范） | 规范 §3/§4.2 下一修订 |
| GA-23 | 幂等重放缓存的键作用域（方法/主体/租户/路径）、TTL、并发同键互斥与 payload 不一致时行为未定义；夹具因 Echo/Create 无状态字节回显而通过，未真正暴露缓存语义（G23） | 定义幂等存储契约（作用域、TTL、冲突 409/`ALREADY_EXISTS` 或重放首结果）与可执行夹具 | 规范 §6.1 + 新 conformance 用例 |
