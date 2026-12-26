#!/usr/bin/env python3
"""多语言差分 fuzz 结果归一与比对：逐 id 校验预期 + 各方输出一致性（0 差异才退出 0）。

用法：python3 spec/conformance/fuzz_diff.py --cases /tmp/fuzz-cases.json \
      --java /tmp/fuzz-java.jsonl --go /tmp/fuzz-go.jsonl --ts /tmp/fuzz-ts.jsonl [--rust /tmp/fuzz-rust.jsonl]
"""

import argparse
import json
import sys


def load_jsonl(path):
    out = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            d = json.loads(line)
            out[d["id"]] = d
    return out


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--cases", required=True)
    for lang in ("java", "go", "ts"):
        p.add_argument("--" + lang, required=True)
    p.add_argument("--rust", required=False, default=None)
    a = p.parse_args()

    cases = json.load(open(a.cases, encoding="utf-8"))["cases"]
    langs = [l for l in ("java", "go", "ts", "rust") if getattr(a, l, None)]
    results = {lang: load_jsonl(getattr(a, lang)) for lang in langs}
    diffs = []
    counts = {"ok": 0, "error": 0}
    for c in cases:
        cid = c["id"]
        exp = c["expect"]
        vals = {lang: results[lang].get(cid) for lang in results}
        missing = [lang for lang, v in vals.items() if v is None]
        if missing:
            diffs.append((cid, "missing", missing))
            continue
        # 三方一致性
        keys = ("ok", "body_sha256", "error_code", "grpc_code")
        sigs = {lang: tuple(v.get(k) for k in keys) for lang, v in vals.items()}
        if len(set(sigs.values())) != 1:
            diffs.append((cid, "cross-language", sigs))
            continue
        got = vals["java"]
        if exp.get("transport_error"):
            if all(not v["ok"] and v.get("error_code") == "TRANSPORT_ERROR" for v in vals.values()):
                counts["error"] += 1
            else:
                diffs.append((cid, "expect-transport-error", {"expect": exp, "got": vals}))
            continue
        if exp["ok"]:
            if got["ok"] and got.get("body_sha256") == exp["body_sha256"]:
                counts["ok"] += 1
            else:
                diffs.append((cid, "expect-ok", {"expect": exp, "got": got}))
        else:
            if (not got["ok"] and got.get("error_code") == exp["error_code"]
                    and got.get("grpc_code") == exp["grpc_code"]):
                counts["error"] += 1
            else:
                diffs.append((cid, "expect-error", {"expect": exp, "got": got}))

    total = len(cases)
    print(f"fuzz diff: {total} cases, ok={counts['ok']}, error={counts['error']}, diffs={len(diffs)}")
    for cid, kind, detail in diffs[:20]:
        print(f"  DIFF {cid} {kind}: {detail}")
    if len(diffs) > 20:
        print(f"  ... {len(diffs) - 20} more")
    return 0 if not diffs else 1


if __name__ == "__main__":
    sys.exit(main())
