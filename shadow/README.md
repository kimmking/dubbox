# C 类：3 个内部服务 × 2 周真实影子流量脚手架

> 结论先行：**本目录交付的是可执行脚手架与退出门槛，不是真实业务影子流量结果。** 真实 2 周影子流量必须由业务侧提供 3 个内部服务的 tap/镜像端点、真实抓包与 Dubbox 目标适配器；在配置含 `REPLACE_ME` 时，`record`/`replay`/`report` 全部拒绝执行，防止把合成样本误当 GA 证据。`dry-run` 仅验证流水线本身，产物强制标注 `synthetic=true`。

## 1. 退出条件（真实模式，尚未满足）

| # | 条件 | 当前状态 |
|---|---|---|
| 1 | 3 个内部服务接入真实流量镜像（源 tap 不改动线上响应） | `pending`：需业务侧填写 `shadow/services.json` |
| 2 | 连续 14 天、每日每服务 ≥ 1,000 条去重样本 | `pending`：窗口未满 |
| 3 | 状态一致率 ≥ 99.5%；`compare_body=true` 服务响应体一致率 ≥ 99.0% | `pending` |
| 4 | Δp99 ≤ +5.0 ms、Δ5xx/传输错误率 ≤ +0.005 | `pending` |
| 5 | 授权/Cookie/密钥/身份证/手机号等敏感字段 100% 脱敏落盘 | `pending`：脚手架已内置规则并强制校验 |
| 6 | 全部门槛 PASS 且报告经业务方签字 | `pending` |

## 2. 配置

复制模板并填真实值：

```bash
cp shadow/services.example.json shadow/services.json   # 该文件不纳入 git（见 .gitignore）
python3 shadow/shadow.py validate-config --config shadow/services.json
```

每个服务字段：

| 字段 | 含义 |
|---|---|
| `id` / `status` | 服务标识；真实模式必须为 `"real"` |
| `source_endpoint` | 业务侧 tap/镜像代理地址（仅描述，脚手架不直接抓包） |
| `target_endpoint` | Dubbox HTTP/JSON 网关地址（`transport=http`） |
| `transport` / `adapter_cmd` | `http` 走标准库 POST JSON；`cmd` 走用户提供的适配器命令（stdin 一行 JSON → stdout 一行 JSON，可接 Go/TS/Java Dubbox 客户端） |
| `methods` / `sample_rate` | 关注的方法列表与采样率 |
| `compare_body` | 非确定性响应（含时间戳/随机 ID）设 `false`，只比状态与错误率 |
| `headers_ignore` / `sla_p99_ms` | 忽略的头与延迟预算 |

**tap 抓包输入格式**（每行一条 JSON，由业务侧镜像代理产出）：

```json
{"seq":1,"ts_ms":1798000000000,"service":"svc-order","method":"shop.v1.OrderService/GetOrder","headers":{"content-type":"application/json","authorization":"Bearer ..."},"body_b64":"e30=","source_status":200,"source_ms":3.42,"source_error":null}
```

## 3. 执行

```bash
# 流水线自测（合成样本，非真实业务数据）
python3 shadow/shadow.py dry-run --config shadow/services.example.json --out shadow-results/dry-run

# 真实模式（配置就绪后）
python3 shadow/shadow.py record  --config shadow/services.json --input capture.jsonl --out shadow-results/20261226
python3 shadow/shadow.py replay  --config shadow/services.json --recordings shadow-results/20261226/recordings.jsonl --out shadow-results/20261226
python3 shadow/shadow.py report  --config shadow/services.json --replays shadow-results/20261226/replays.jsonl --out shadow-results/20261226
```

或统一入口 `bash scripts/shadow.sh dry-run` / `bash scripts/shadow.sh real <capture.jsonl> <out_dir>`。

`dry-run` 同时做一次负向自测：人为注入响应体差分并断言门槛判 FAIL；并断言全部样本已脱敏。

## 4. 产物与边界

- `recordings.jsonl`：脱敏后的请求与源响应摘要（只存 `body_raw_sha256` 与脱敏后 `body_b64`）。
- `replays.jsonl`：逐条目标响应、延迟与错误。
- `report.json` / `report.md`：按服务汇总状态/响应体一致率、p99 增量、错误率增量与门槛判定；模板见 `REPORT-TEMPLATE.md`。
- **安全边界**：`shadow.py` 只做字段级脱敏，不替代业务侧合规评审；如请求体为非 JSON（protobuf 二进制等），需在 tap 侧做字段脱敏或设 `compare_body=false` 并核对敏感字段。
- **不伪造数据**：仓库内不提交任何真实业务抓包，也不把 `dry-run` 结果写进 GA 结论。
