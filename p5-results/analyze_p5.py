#!/usr/bin/env python3
"""P5 治理开关矩阵汇总：从 gov-bench.jsonl 计算 3 轮中位数并打印 Markdown 表。"""
import json
import statistics as st
import sys

path = sys.argv[1] if len(sys.argv) > 1 else "p5-results/gov-bench.jsonl"
rows = [json.loads(l) for l in open(path, encoding="utf-8")
        if l.startswith("{") and '"scenario"' in l]
g = {}
for r in rows:
    g.setdefault((r["payload_bytes"], r["scenario"], r["flags"]), []).append(r)

FLAGS = ("none", "gov-empty", "policy", "ledger", "telemetry", "interceptor", "all", "all-async")


def med(k, field):
    return st.median([r[field] for r in g[k]])


print("| payload | 场景 | flags | mean (µs) | p50 (µs) | p99 (µs) | p99 增量 | rps |")
print("|---|---|---|---|---|---|---|---|")
for p in (64, 4096):
    for s in ("sequential", "concurrent8"):
        base = med((p, s, "none"), "p99_us")
        for f in FLAGS:
            k = (p, s, f)
            if k not in g:
                continue
            delta = (med(k, "p99_us") / base - 1) * 100
            print(f"| {p} | {s} | {f} | {med(k,'mean_us'):.1f} | {med(k,'p50_us'):.1f} | "
                  f"{med(k,'p99_us'):.1f} | {delta:+.1f}% | {med(k,'rps'):.0f} |")
