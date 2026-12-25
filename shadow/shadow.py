#!/usr/bin/env python3
"""C 类影子流量执行脚手架（Python 标准库，零第三方依赖）。

严格区分两种模式：
  * DRY_RUN（--dry-run）：用显式标注 synthetic=true 的合成样本跑通
    「归一化 → 脱敏 → 回放 → 差分 → 门槛 → 报告」全链路，只用于自测，
    绝不产生真实业务结论；
  * REAL：必须提供已填真实端点的配置（无 REPLACE_ME、3 个服务齐备），
    且输入为业务侧 tap 导出的真实抓包 JSONL。缺任一条件直接拒绝执行。

用法：
  python3 shadow/shadow.py validate-config --config shadow/services.json
  python3 shadow/shadow.py dry-run --config shadow/services.example.json --out shadow-results/dry-run
  python3 shadow/shadow.py record  --config shadow/services.json --input capture.jsonl --out shadow-results/run1
  python3 shadow/shadow.py replay  --config shadow/services.json --recordings shadow-results/run1/recordings.jsonl --out shadow-results/run1
  python3 shadow/shadow.py report  --config shadow/services.json --replays shadow-results/run1/replays.jsonl --out shadow-results/run1
"""

import argparse
import base64
import hashlib
import json
import random
import shlex
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

PLACEHOLDER = "REPLACE_ME"
REDACTED = "[REDACTED]"
DUBBOX_HEADER_PREFIXES = ("dubbox-", "content-type", "grpc-timeout", "x-dubbox-")


def b64e(data):
    return base64.b64encode(data).decode("ascii")


def b64d(text):
    return base64.b64decode(text.encode("ascii")) if text else b""


def sha256_hex(data):
    return hashlib.sha256(data).hexdigest()


def pct(values, p):
    if not values:
        return 0.0
    s = sorted(values)
    idx = max(0, min(len(s) - 1, (len(s) * p + 99) // 100 - 1))
    return s[idx]


def read_jsonl(path):
    rows = []
    with open(path, "r", encoding="utf-8") as f:
        for lineno, line in enumerate(f, 1):
            line = line.strip()
            if not line:
                continue
            try:
                rows.append(json.loads(line))
            except json.JSONDecodeError as e:
                raise ValueError(f"{path}:{lineno}: invalid JSON: {e}") from e
    return rows


def write_jsonl(path, rows):
    Path(path).parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False, separators=(",", ":")) + "\n")


def load_config(path):
    with open(path, "r", encoding="utf-8") as f:
        cfg = json.load(f)
    for key in ("services", "gates", "redaction", "window_days"):
        if key not in cfg:
            raise ValueError(f"config missing required key: {key}")
    if not isinstance(cfg["services"], list) or len(cfg["services"]) != 3:
        raise ValueError("config must declare exactly 3 internal services")
    return cfg


def real_config_check(cfg):
    """返回 (ok, reasons)：真实模式配置守卫，禁止占位符混入。"""
    reasons = []
    for svc in cfg["services"]:
        sid = svc.get("id", "?")
        for key in ("id", "source_endpoint", "target_endpoint", "transport"):
            val = str(svc.get(key, ""))
            if not val or PLACEHOLDER in val:
                reasons.append(f"{sid}.{key}: missing or placeholder")
        if svc.get("status") != "real":
            reasons.append(f"{sid}.status: expected 'real', got {svc.get('status')}")
        methods = svc.get("methods") or []
        if not methods or any(PLACEHOLDER in str(m) for m in methods):
            reasons.append(f"{sid}.methods: missing or placeholder")
        if svc.get("transport") not in ("http", "cmd"):
            reasons.append(f"{sid}.transport: must be http or cmd")
        if svc.get("transport") == "cmd" and not svc.get("adapter_cmd"):
            reasons.append(f"{sid}.adapter_cmd: required for cmd transport")
    return (len(reasons) == 0, reasons)


def redact_value(obj, sensitive_keys, counter):
    if isinstance(obj, dict):
        out = {}
        for k, v in obj.items():
            if str(k).lower() in sensitive_keys:
                out[k] = REDACTED
                counter[0] += 1
            else:
                out[k] = redact_value(v, sensitive_keys, counter)
        return out
    if isinstance(obj, list):
        return [redact_value(v, sensitive_keys, counter) for v in obj]
    return obj


def redact_record(rec, cfg):
    """归一化 + 脱敏：原始 body 仅保留 SHA-256 用于相关性校验，不落明文。"""
    headers = dict(rec.get("headers") or {})
    body = b64d(rec.get("body_b64"))
    counter = [0]
    sensitive_headers = {h.lower() for h in cfg["redaction"]["headers"]}
    for k in list(headers):
        if k.lower() in sensitive_headers:
            headers[k] = REDACTED
            counter[0] += 1
    sensitive_keys = {k.lower() for k in cfg["redaction"]["json_keys"]}
    redacted_body = body
    if body:
        try:
            parsed = json.loads(body.decode("utf-8"))
            redacted = redact_value(parsed, sensitive_keys, counter)
            redacted_body = json.dumps(redacted, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        except (UnicodeDecodeError, json.JSONDecodeError):
            pass  # 非 JSON 负载原样保留，敏感字段由 tap 侧负责
    out = {
        "seq": rec.get("seq"),
        "ts_ms": rec.get("ts_ms"),
        "service": rec.get("service"),
        "method": rec.get("method"),
        "headers": headers,
        "body_b64": b64e(redacted_body),
        "body_raw_sha256": sha256_hex(body),
        "body_redacted_sha256": sha256_hex(redacted_body),
        "source_status": rec.get("source_status"),
        "source_ms": rec.get("source_ms"),
        "source_error": rec.get("source_error"),
        "redacted": counter[0] > 0,
        "redaction_count": counter[0],
        "synthetic": bool(rec.get("synthetic", False)),
    }
    return out


def cmd_replay(adapter_cmd, rec):
    payload = json.dumps({
        "service": rec["service"],
        "method": rec["method"],
        "headers": rec["headers"],
        "body_b64": rec["body_b64"],
        "deadline_ms": 5000,
    }, ensure_ascii=False, separators=(",", ":"))
    t0 = time.perf_counter()
    proc = subprocess.run(
        shlex.split(adapter_cmd), input=payload, text=True,
        capture_output=True, timeout=15,
    )
    elapsed = (time.perf_counter() - t0) * 1000.0
    if proc.returncode != 0:
        return {"target_status": None, "target_ms": elapsed,
                "target_body_b64": "", "target_error": f"adapter_exit_{proc.returncode}: {proc.stderr[:200]}"}
    try:
        resp = json.loads(proc.stdout)
    except json.JSONDecodeError:
        return {"target_status": None, "target_ms": elapsed,
                "target_body_b64": "", "target_error": "adapter_bad_json"}
    return {
        "target_status": resp.get("status"),
        "target_ms": resp.get("ms", elapsed),
        "target_body_b64": resp.get("body_b64", ""),
        "target_error": resp.get("error"),
    }


def http_replay(endpoint, rec):
    headers = {k: v for k, v in rec["headers"].items()
               if k.lower().startswith(DUBBOX_HEADER_PREFIXES) and v != REDACTED}
    payload = json.dumps({
        "method": rec["method"],
        "headers": headers,
        "body_b64": rec["body_b64"],
    }, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    req = urllib.request.Request(
        endpoint, data=payload, method="POST",
        headers={"Content-Type": "application/json"},
    )
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            body = resp.read()
            status = resp.status
            err = None
    except urllib.error.HTTPError as e:
        body = e.read()
        status = e.code
        err = None  # HTTP 错误码参与 status 差分，不当作传输失败
    except Exception as e:
        return {"target_status": None, "target_ms": (time.perf_counter() - t0) * 1000.0,
                "target_body_b64": "", "target_error": type(e).__name__ + ": " + str(e)[:160]}
    elapsed = (time.perf_counter() - t0) * 1000.0
    return {"target_status": status, "target_ms": elapsed,
            "target_body_b64": b64e(body), "target_error": err}


def oracle_replay(rec, rng):
    """仅用于 DRY_RUN：进程内确定性参考端，零网络。"""
    jitter = rng.uniform(0.0, 0.8)
    target_ms = max(0.2, float(rec["source_ms"]) * 0.72 + jitter)
    return {"target_status": rec["source_status"], "target_ms": round(target_ms, 3),
            "target_body_b64": rec["body_b64"], "target_error": rec["source_error"]}


def replay_all(cfg, recs, out_dir, dry_run=False):
    svc_map = {s["id"]: s for s in cfg["services"]}
    rng = random.Random(20261226)
    replays = []
    for rec in recs:
        svc = svc_map.get(rec["service"])
        if svc is None:
            raise ValueError(f"unknown service in recording: {rec['service']}")
        if dry_run:
            res = oracle_replay(rec, rng)
        elif svc["transport"] == "cmd":
            res = cmd_replay(svc["adapter_cmd"], rec)
        else:
            res = http_replay(svc["target_endpoint"], rec)
        row = dict(rec)
        row.update(res)
        replays.append(row)
    write_jsonl(Path(out_dir) / "replays.jsonl", replays)
    return replays


def evaluate(cfg, replays, mode, synthetic):
    gates = cfg["gates"]
    per_service = {}
    for svc in cfg["services"]:
        sid = svc["id"]
        rows = [r for r in replays if r["service"] == sid]
        n = len(rows)
        status_ok = sum(1 for r in rows if r["target_status"] == r["source_status"])
        body_eligible = [r for r in rows if svc.get("compare_body", False)
                         and r["target_error"] is None and r["source_error"] is None]
        body_ok = sum(1 for r in body_eligible
                      if r["target_body_b64"] == r["body_b64"])
        src_ms = [float(r["source_ms"]) for r in rows if r.get("source_ms") is not None]
        tgt_ms = [float(r["target_ms"]) for r in rows if r.get("target_ms") is not None]
        src_p99 = pct(src_ms, 99)
        tgt_p99 = pct(tgt_ms, 99)
        src_err = sum(1 for r in rows if (r["source_error"] is not None or (r["source_status"] or 0) >= 500)) / max(n, 1)
        tgt_err = sum(1 for r in rows if (r["target_error"] is not None or (r["target_status"] or 0) >= 500)) / max(n, 1)
        redaction_ok = all("redacted" in r and "redaction_count" in r for r in rows)
        checks = {
            "coverage": (n / max(n, 1)) if n else 0.0,
            "status_match": status_ok / max(n, 1) if n else 0.0,
            "body_match": (body_ok / max(len(body_eligible), 1)) if svc.get("compare_body", False) else None,
            "p99_delta_ms": round(tgt_p99 - src_p99, 3),
            "err_rate_delta": round(tgt_err - src_err, 5),
            "redaction_ok": redaction_ok,
        }
        passed = (
            n > 0
            and checks["status_match"] >= gates["min_status_match"]
            and (not svc.get("compare_body", False) or checks["body_match"] >= gates["min_body_match"])
            and checks["p99_delta_ms"] <= gates["max_p99_regression_ms"]
            and checks["err_rate_delta"] <= gates["max_error_rate_delta"]
            and (not gates["redaction_required"] or redaction_ok)
        )
        per_service[sid] = {
            "samples": n, "status_match": status_ok,
            "body_eligible": len(body_eligible), "body_match": body_ok,
            "source_p99_ms": round(src_p99, 3), "target_p99_ms": round(tgt_p99, 3),
            "source_error_rate": round(src_err, 5), "target_error_rate": round(tgt_err, 5),
            "checks": checks, "pass": passed,
        }
    overall_pass = all(v["pass"] for v in per_service.values()) and len(per_service) == 3
    return {
        "mode": mode,
        "synthetic": synthetic,
        "generated_ts_ms": int(time.time() * 1000),
        "window_days": cfg["window_days"],
        "services": per_service,
        "gates": gates,
        "pass": overall_pass,
        "real_traffic_valid": False if synthetic else True,
    }


def render_report(report, out_dir):
    lines = [
        "# 影子流量差分报告" + ("（DRY_RUN · 合成样本，非真实业务结论）" if report["synthetic"] else ""),
        "",
        f"- 模式：`{report['mode']}` · `synthetic={str(report['synthetic']).lower()}` · 窗口 {report['window_days']} 天",
        f"- 总判定：**{'PASS' if report['pass'] else 'FAIL'}**",
        "",
        "| 服务 | 样本 | 状态一致 | 响应体一致 | 源 p99 (ms) | 目标 p99 (ms) | Δp99 (ms) | Δ错误率 | 判定 |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---|",
    ]
    for sid, v in report["services"].items():
        c = v["checks"]
        body_str = "n/a" if c["body_match"] is None else f"{c['body_match']:.3%}"
        lines.append(
            f"| {sid} | {v['samples']:,} | {c['status_match']:.3%} | {body_str} "
            f"| {v['source_p99_ms']:.3f} | {v['target_p99_ms']:.3f} | {c['p99_delta_ms']:+.3f} "
            f"| {c['err_rate_delta']:+.5f} | {'PASS' if v['pass'] else 'FAIL'} |"
        )
    lines += [
        "",
        "## 门槛",
        "",
        f"- 状态一致率 ≥ {report['gates']['min_status_match']:.3%}；响应体一致率 ≥ {report['gates']['min_body_match']:.3%}（仅 `compare_body=true` 服务）",
        f"- Δp99 ≤ +{report['gates']['max_p99_regression_ms']:.1f} ms；Δ错误率 ≤ +{report['gates']['max_error_rate_delta']:.5f}",
        f"- 强制脱敏：`{report['gates']['redaction_required']}`",
        "",
        "> 退出条件：3 个内部服务连续 14 天真实影子流量、每日每服务 ≥ `min_samples_per_day` 条、全部门槛 PASS，且无未脱敏敏感字段落盘。",
    ]
    if report["synthetic"]:
        lines.insert(1, "> ⚠️ 本文件由 `--dry-run` 生成，全部样本为合成数据，仅验证流水线正确性，**不构成 GA 退出证据**。")
    (Path(out_dir) / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    (Path(out_dir) / "report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def synthetic_captures(cfg, per_service=40):
    rng = random.Random(20261226)
    rows = []
    seq = 0
    for svc in cfg["services"]:
        for i in range(per_service):
            seq += 1
            status = 503 if i % 23 == 0 else 200
            body = json.dumps({
                "id": seq, "name": "item-%d" % i,
                "token": "synthetic-secret-%d" % seq,
                "mobile": "13800000000",
                "payload": "x" * (32 + (i % 5) * 16),
            }, separators=(",", ":")).encode("utf-8")
            rows.append({
                "seq": seq,
                "ts_ms": 1798000000000 + seq * 1000,
                "service": svc["id"],
                "method": svc["methods"][0],
                "headers": {
                    "content-type": "application/json",
                    "authorization": "Bearer synthetic-token-%d" % seq,
                    "x-request-id": "req-%d" % seq,
                },
                "body_b64": b64e(body),
                "source_status": status,
                "source_ms": round(rng.uniform(1.0, 6.0), 3),
                "source_error": None,
                "synthetic": True,
            })
    return rows


def cmd_dry_run(args):
    cfg = load_config(args.config)
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    caps = synthetic_captures(cfg)
    recs = [redact_record(r, cfg) for r in caps]
    write_jsonl(out / "recordings.jsonl", recs)
    replays = replay_all(cfg, recs, out, dry_run=True)
    report = evaluate(cfg, replays, "DRY_RUN", True)
    render_report(report, out)

    # 负向自测：注入响应体差分，确认门槛能正确判 FAIL
    bad = [dict(r) for r in replays if r["service"] == cfg["services"][0]["id"]]
    for r in bad[:5]:
        r["target_body_b64"] = b64e(b"MISMATCH")
    neg = evaluate(cfg, bad[:1] + replays[len(bad):], "DRY_RUN_SELF_CHECK", True)
    assert not neg["pass"], "dry-run negative self-check failed: gate did not detect mismatch"
    assert all(r["redacted"] for r in recs), "dry-run redaction self-check failed"

    print("DRY_RUN ONLY — synthetic samples; NOT real shadow traffic, NOT GA evidence.")
    print(f"out={out} samples={len(replays)} redacted={sum(1 for r in recs if r['redacted'])} "
          f"gate={'PASS' if report['pass'] else 'FAIL'} negative_check=DETECTED")
    return 0 if report["pass"] else 1


def cmd_validate_config(args):
    cfg = load_config(args.config)
    ok, reasons = real_config_check(cfg)
    if ok:
        print(f"CONFIG OK: 3 real services, window={cfg['window_days']}d")
        return 0
    print("CONFIG NOT READY FOR REAL SHADOW TRAFFIC:")
    for r in reasons:
        print("  -", r)
    return 2


def cmd_record(args):
    cfg = load_config(args.config)
    ok, reasons = real_config_check(cfg)
    if not ok:
        print("REFUSE REAL RECORD: config not ready:\n  - " + "\n  - ".join(reasons), file=sys.stderr)
        return 2
    caps = read_jsonl(args.input)
    if any(r.get("synthetic") for r in caps):
        print("REFUSE REAL RECORD: synthetic sample found in capture input", file=sys.stderr)
        return 2
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    recs = [redact_record(r, cfg) for r in caps]
    write_jsonl(out / "recordings.jsonl", recs)
    print(f"RECORD real={len(recs)} redacted={sum(1 for r in recs if r['redacted'])} out={out / 'recordings.jsonl'}")
    return 0


def cmd_replay(args):
    cfg = load_config(args.config)
    ok, reasons = real_config_check(cfg)
    if not ok:
        print("REFUSE REAL REPLAY: config not ready:\n  - " + "\n  - ".join(reasons), file=sys.stderr)
        return 2
    recs = read_jsonl(args.recordings)
    if any(r.get("synthetic") for r in recs):
        print("REFUSE REAL REPLAY: synthetic sample found in recordings", file=sys.stderr)
        return 2
    replays = replay_all(cfg, recs, args.out, dry_run=False)
    print(f"REPLAY real={len(replays)} out={Path(args.out) / 'replays.jsonl'}")
    return 0


def cmd_report(args):
    cfg = load_config(args.config)
    replays = read_jsonl(args.replays)
    synthetic = any(r.get("synthetic") for r in replays)
    mode = "DRY_RUN" if synthetic else "REAL"
    if not synthetic:
        ok, reasons = real_config_check(cfg)
        if not ok:
            print("REFUSE REAL REPORT: config not ready:\n  - " + "\n  - ".join(reasons), file=sys.stderr)
            return 2
    report = evaluate(cfg, replays, mode, synthetic)
    render_report(report, args.out)
    print(f"REPORT mode={mode} gate={'PASS' if report['pass'] else 'FAIL'} out={Path(args.out) / 'report.md'}")
    return 0 if report["pass"] else 1


def main():
    ap = argparse.ArgumentParser(description="Dubbox shadow traffic scaffolding (C1/C2)")
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("validate-config")
    p.add_argument("--config", default="shadow/services.example.json")
    p.set_defaults(fn=cmd_validate_config)

    p = sub.add_parser("dry-run")
    p.add_argument("--config", default="shadow/services.example.json")
    p.add_argument("--out", default="shadow-results/dry-run")
    p.set_defaults(fn=cmd_dry_run)

    p = sub.add_parser("record")
    p.add_argument("--config", required=True)
    p.add_argument("--input", required=True)
    p.add_argument("--out", required=True)
    p.set_defaults(fn=cmd_record)

    p = sub.add_parser("replay")
    p.add_argument("--config", required=True)
    p.add_argument("--recordings", required=True)
    p.add_argument("--out", required=True)
    p.set_defaults(fn=cmd_replay)

    p = sub.add_parser("report")
    p.add_argument("--config", required=True)
    p.add_argument("--replays", required=True)
    p.add_argument("--out", required=True)
    p.set_defaults(fn=cmd_report)

    args = ap.parse_args()
    return args.fn(args)


if __name__ == "__main__":
    sys.exit(main())
