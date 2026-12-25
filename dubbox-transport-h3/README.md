# dubbox-transport-h3（HTTP/3 映射契约 artifact）

> 状态：**资料性契约（spec 0.6 附录 A），不含 QUIC/QPACK 实现**。0 运行时传递依赖（仅 `dubbox-core`）。

## 为什么单独成 artifact

B 类残余项要求「HTTP/3 有独立 artifact」，而 0.6 的设计决策是**不预付 QUIC/QPACK 实现成本**：
将附录 A 的常量、头字段规则与 0-RTT 幂等要求固化成独立模块，供未来 h3 实现与跨语言对拍复用，
同时不把任何 QUIC 依赖引入内核（`dubbox-core` / `dubbox-codec-proto` / `dubbox-transport-http`）。

## 映射要点（对齐 `spec/dubbox-1.md` 附录 A）

| 项 | 约定 |
|---|---|
| ALPN | `h3`（草案阶段可额外接受 `h3-29`） |
| 路径与形态 | 沿用 §2 表三条路径规则与 Content-Type |
| 头字段 | 全小写 HTTP token、禁连接专用头、合法伪头前置；`MAX_FIELD_SECTION_SIZE=16384` |
| 流与过载 | `initial_max_streams_bidi=100`；过载 `H3_EXCESSIVE_LOAD(0x0102)` ↔ H2 `ENHANCE_YOUR_CALM` |
| 信封与错误 | §3/§4 不变；gRPC 形态 `:status` 恒 200，JSON 形态按 §4.1 映射 |
| 预算与幂等 | §5/§6.1 不变；0-RTT 写请求必须携带 `dubbox-idempotency-key` |
| 验证范围 | **不纳入** 28 用例 conformance 与 `runner.py` |

## 升级为实现的退出条件

1. 收集真实 h3 实现对 `:status 200`、trailers-only、QPACK 头块上限的互通数据；
2. 附录 A 由资料性升级为规范性条款并补跨语言 conformance 用例；
3. 再引入独立 QUIC/QPACK 传输实现（本 artifact 的 `H3Mapping.implemented()` 当时改返 `true`）。
