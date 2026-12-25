#!/usr/bin/env python3
"""P4 结果汇总：从 p4-results/p4-rtt-tls.jsonl 计算 3 轮中位数并打印 Markdown 表格。"""
import json
import statistics as st
import sys

path = sys.argv[1] if len(sys.argv) > 1 else "p4-results/p4-rtt-tls.jsonl"
rows = [json.loads(l) for l in open(path, encoding="utf-8")]
seen = set()
uniq = []
for r in rows:
    key = (r["rtt_ms"], r["payload_bytes"], r["impl"], r["dubbo_tls"], r["round"], r["scenario"])
    if key in seen:
        continue
    seen.add(key)
    uniq.append(r)

groups = {}
for r in uniq:
    k = (r["rtt_ms"], r["payload_bytes"], r["scenario"], r["impl"], r["dubbo_tls"])
    groups.setdefault(k, []).append(r)


def med(k, field):
    return st.median([r[field] for r in groups[k]])


print("| RTT 额外 | payload | 场景 | Dubbox mTLS mean / p50 / p99 (µs) | Dubbo 明文 mean / p50 / p99 | Dubbo mTLS mean / p50 / p99 |")
print("|---|---|---|---|---|---|")
for rtt in (0.1, 1.0, 10.0):
    for payload in (64, 4096, 262144):
        for scenario in ("sequential", "concurrent8"):
            kd = (rtt, payload, scenario, "dubbox", "mtls")
            kp = (rtt, payload, scenario, "dubbo", "false")
            kt = (rtt, payload, scenario, "dubbo", "true")
            def fmt(k):
                return f"{med(k,'mean_us'):.1f} / {med(k,'p50_us'):.1f} / {med(k,'p99_us'):.1f}"
            print(f"| {rtt:g} ms | {payload} B | {scenario} | {fmt(kd)} | {fmt(kp)} | {fmt(kt)} |")
