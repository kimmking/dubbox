#!/usr/bin/env python3
"""P7 汇总：handler 级 / 端到端 两类 JSONL → 3 轮 × 2 pass 中位（跳过第 1 轮 JIT 未稳窗口）。"""
import json, statistics, sys, collections

def load(path):
    rows = []
    with open(path) as f:
        for line in f:
            line = line.strip()
            if line.startswith("{"):
                rows.append(json.loads(line))
    return rows

def summarize(rows, mode):
    # 每个 pass 的最后一轮（round == 该 pass 最大 round；默认 3）作为稳态窗口：2 pass → 每格 2 个样本取中位
    max_round = max((r.get("round", 1) for r in rows if r.get("mode") == mode), default=1)
    g = collections.defaultdict(list)
    for r in rows:
        if r.get("mode") != mode or r.get("round", 1) < max_round:
            continue
        g[(r["payload"], r["bridge"])].append(r)
    out = {}
    for (payload, bridge), rs in sorted(g.items()):
        out[(payload, bridge)] = {
            "n": len(rs),
            "mean_us": round(statistics.median(x["mean_us"] for x in rs), 1),
            "p50_us": int(statistics.median(x["p50_us"] for x in rs)),
            "p99_us": int(statistics.median(x["p99_us"] for x in rs)),
            "errors": sum(x["errors"] for x in rs),
        }
    return out

def report(s, label):
    print(f"\n== {label} ==")
    print(f"{'payload':>8} | {'2.7 泛化桥 mean/p50/p99 µs':>30} | {'3.3 Triple 桥 mean/p50/p99 µs':>30} | {'mean 变化':>8} | {'p50 变化':>8}")
    for payload in sorted(set(k[0] for k in s)):
        a = s.get((payload, "dubbo27"))
        b = s.get((payload, "triple33"))
        if not a or not b:
            continue
        dm = (a["mean_us"] - b["mean_us"]) / a["mean_us"] * 100
        dp = (a["p50_us"] - b["p50_us"]) / a["p50_us"] * 100
        print(f"{payload:>8} | {a['mean_us']:>8.1f} / {a['p50_us']:>6} / {a['p99_us']:>6}      | "
              f"{b['mean_us']:>8.1f} / {b['p50_us']:>6} / {b['p99_us']:>6}      | {dm:>+7.1f}% | {dp:>+7.1f}%")

if __name__ == "__main__":
    d = sys.argv[1] if len(sys.argv) > 1 else "results"
    h = summarize(load(f"{d}/handler-bench.jsonl"), "handler")
    e = summarize(load(f"{d}/bridge-bench.jsonl"), "bridge")
    report(h, "handler 级（不含客户端→桥端点的共享 mTLS hop）")
    report(e, "端到端（含共享 hop）")
    print("\n（每格 = 2 pass × 最后一轮共 2 个稳态窗口取中位；payload 单位 B；变化 = (2.7 - 3.3)/2.7，正值为 3.3 更快）")