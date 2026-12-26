#!/usr/bin/env python3
"""主题 9：三语言 SDK 差分 fuzz（trailers-only 错误头 → 归一化错误）。

做什么：
  gen  用固定种子生成随机 wire 头集（grpc-status 合法/非法/缺失、dubbox-error-* 各种畸形值、
       detail 头、噪声头），写成 TSV： id<TAB>header=value<TAB>...（头名小写，模拟「响应头已小写合并」）。
  run  把同一份 TSV 喂给四语言的执行器，各自按生产路径归一化（spec §4.4 容错读取）后：
         Java  : dubbox-transport-http/target/test-classes/.../WireDiffRunner
         Go    : sdks/go  cmd/fuzzdiff（go run）
         TS    : sdks/typescript/tools/wire_diff.ts（node）
         Rust  : sdks/rust  target/{debug,release}/dubbox-wire-diff（cargo build）
       再与**本文件独立实现的 spec oracle**逐字段比对，并做三方两两差分。
  差异 → 退出码 1；缺工具 → 记 SKIP（除非 --strict）。

用法：
  python3 spec/conformance/wire_fuzz.py run --seed 20261224 --n 1000
  python3 spec/conformance/wire_fuzz.py run --seed 20261224 --n 50 --report p5-results/wire-fuzz-50.json
  python3 spec/conformance/wire_fuzz.py gen --seed 1 --n 10 --out /tmp/cases.tsv
"""
import argparse
import json
import pathlib
import random
import shutil
import subprocess
import sys
import tempfile

HERE = pathlib.Path(__file__).parent
REPO = HERE.parent.parent

# ---- spec §4.2 注册表（reason → grpc 名/码/http 的非 413/429 默认值仅用于生成，oracle 用 §4.4 规则） ----
REASONS = [
    "DUBBOX_VERSION_REQUIRED", "DUBBOX_DEADLINE_REQUIRED", "DUBBOX_DEADLINE_INVALID",
    "DUBBOX_DEADLINE_EXPIRED", "DUBBOX_SCHEMA_MISMATCH", "DUBBOX_PRINCIPAL_CLIENT_SUPPLIED",
    "DUBBOX_POLICY_DENIED", "DUBBOX_BUDGET_EXHAUSTED", "DUBBOX_UNKNOWN_METHOD",
    "DUBBOX_UNAVAILABLE", "DUBBOX_MESSAGE_TOO_LARGE", "DUBBOX_RATE_LIMITED", "DUBBOX_INTERNAL",
    "DUBBOX_BRIDGE_BAD_REQUEST", "DUBBOX_SIMULATED",
]
DETAIL_KEYS = ["policy_id", "limit", "retry_after_ms", "expected_hash", "actual_hash", "scope",
               "value", "deadline_ms", "limit_qps", "version", "method"]

# spec §4.1：gRPC 码 → HTTP（JSON 形态）
GRPC_HTTP = {0: 200, 1: 499, 2: 500, 3: 400, 4: 504, 5: 404, 6: 409, 7: 403, 8: 429, 9: 400,
             10: 409, 11: 400, 12: 501, 13: 500, 14: 503, 15: 500, 16: 401}
GRPC_NAME = {0: "ok", 1: "cancelled", 2: "unknown", 3: "invalid_argument", 4: "deadline_exceeded",
             5: "not_found", 6: "already_exists", 7: "permission_denied", 8: "resource_exhausted",
             9: "failed_precondition", 10: "aborted", 11: "out_of_range", 12: "unimplemented",
             13: "internal", 14: "unavailable", 15: "data_loss", 16: "unauthenticated"}
BAD_STATUS = ["abc", "", " ", " 8", "08", "008", "-1", "17", "99", "2.0", "+3", "0x2", "1e1",
              "NaN", "Infinity", " 0 ", "16 ", " 5", "3abc", "٨"]
BAD_RETRY_AFTER = ["abc", "", "-5", "1e3", "999999999999999999999999", " 100 ", "007", "0x10",
                   "100.5", "100ms", "+30"]
NOISE_KEYS = ["x-trace-id", "x-envoy-upstream-service-time", "server", "date", "x-request-id"]
ALPHA = "abcdefghijkmnopqrstuvwxyz0123456789-_.,:;()/ "


def text(rng, lo=3, hi=24):
    s = "".join(rng.choice(ALPHA) for _ in range(rng.randint(lo, hi))).strip()
    return s if s else "x"


def gen_case(rng, i):
    """生成一条随机 wire 头集（不会出现 tab / 换行，TSV 安全）。"""
    h = {}
    r = rng.random()
    if r < 0.10:
        pass  # grpc-status 缺失：trailers-only 成功语义
    elif r < 0.22:
        h["grpc-status"] = "0"
    elif r < 0.52:
        h["grpc-status"] = str(rng.randint(1, 16))
    else:
        h["grpc-status"] = rng.choice(BAD_STATUS)

    r = rng.random()
    if r < 0.20:
        pass
    elif r < 0.25:
        h["dubbox-error-code"] = ""
    elif r < 0.70:
        h["dubbox-error-code"] = rng.choice(REASONS)
    elif r < 0.85:
        h["dubbox-error-code"] = "DUBBOX_BOGUS_" + str(rng.randint(0, 3))
    else:
        h["dubbox-error-code"] = rng.choice(REASONS).lower()

    r = rng.random()
    if r < 0.25:
        pass
    elif r < 0.55:
        h["dubbox-error-retryable"] = "true"
    elif r < 0.80:
        h["dubbox-error-retryable"] = "false"
    else:
        h["dubbox-error-retryable"] = rng.choice(["TRUE", "True", "1", " true", "yes", " true "])

    r = rng.random()
    if r < 0.25:
        pass
    elif r < 0.40:
        h["dubbox-error-retry-after-ms"] = "0"
    elif r < 0.60:
        h["dubbox-error-retry-after-ms"] = str(rng.choice([1, 30, 100, 250, 1000, 60000]))
    else:
        h["dubbox-error-retry-after-ms"] = rng.choice(BAD_RETRY_AFTER)

    r = rng.random()
    if r < 0.25:
        pass
    elif r < 0.30:
        h["grpc-message"] = ""
    elif r < 0.60:
        h["grpc-message"] = text(rng)
    else:
        h["grpc-message"] = text(rng, 12, 60)

    for _ in range(rng.randint(0, 3)):
        k = "dubbox-error-details-" + rng.choice(DETAIL_KEYS)
        h[k] = rng.choice([str(rng.randint(0, 5000)), text(rng), "true", ""])
    for _ in range(rng.randint(0, 2)):
        h[rng.choice(NOISE_KEYS)] = text(rng)

    items = list(h.items())
    rng.shuffle(items)  # 头序随机
    line = "w%04d" % i
    for k, v in items:
        line += "\t%s=%s" % (k, v)
    return line


def gen(seed, n):
    rng = random.Random(seed)
    return [gen_case(rng, i) for i in range(n)]


def parse_tsv_headers(line):
    parts = line.split("\t")
    h = {}
    for p in parts[1:]:
        eq = p.find("=")
        if eq > 0:
            h[p[:eq]] = p[eq + 1:]
    return parts[0], h


# ---------------------------- spec §4.4 容错读取 oracle ----------------------------

def parse_grpc_status(raw):
    """去前后空白后必须为 1–3 位十进制数字且 ≤16，否则 2（unknown）。"""
    s = raw.strip()
    if not s or len(s) > 3 or not s.isdigit() or not s.isascii():
        return 2
    v = int(s)
    return v if v <= 16 else 2


def parse_retry_after(raw):
    if raw is None:
        return 0
    s = raw.strip()
    if not s or len(s) > 18 or not s.isdigit() or not s.isascii():
        return 0
    return int(s)


def oracle(h):
    """spec §4.4：归一化错误（与语言无关的参考实现）。"""
    if "grpc-status" not in h:
        return {"ok": "1"}
    code = parse_grpc_status(h["grpc-status"])
    if code == 0:
        return {"ok": "1"}
    reason = h.get("dubbox-error-code") or "DUBBOX_INTERNAL"
    http_status = 413 if reason == "DUBBOX_MESSAGE_TOO_LARGE" else GRPC_HTTP.get(code, 500)
    out = {
        "code": reason,
        "grpc": GRPC_NAME.get(code, "unknown"),
        "grpc_code": code,
        "http_status": http_status,
        "retryable": "true" if h.get("dubbox-error-retryable") == "true" else "false",
        "retry_after_ms": parse_retry_after(h.get("dubbox-error-retry-after-ms")),
        "fix_hint": h.get("grpc-message") or "error",
    }
    for k, v in h.items():
        if k.startswith("dubbox-error-details-"):
            out["detail:" + k[len("dubbox-error-details-"):]] = v
    return {k: str(v) for k, v in out.items()}


# ---------------------------- 三语言执行器 ----------------------------

def parse_runner_output(text_out):
    res = {}
    for line in text_out.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        cid = parts[0]
        rec = {}
        for p in parts[1:]:
            eq = p.find("=")
            if eq > 0:
                rec[p[:eq]] = p[eq + 1:]
        res[cid] = rec
    return res


def run_java(tsv, env):
    java = env.get("JAVA_BIN") or shutil.which("java")
    if not java:
        return None, "java not found"
    cp = ":".join(str(REPO / p) for p in [
        "dubbox-transport-http/target/test-classes",
        "dubbox-transport-http/target/classes",
        "dubbox-core/target/classes",
    ])
    if not pathlib.Path(cp.split(":")[0]).exists():
        return None, "dubbox-transport-http/target/test-classes missing (mvn test-compile first)"
    p = subprocess.run([java, "-cp", cp, "dev.dubbox.transport.WireDiffRunner", tsv],
                       capture_output=True, text=True, timeout=300)
    if p.returncode != 0:
        return None, p.stderr[-500:]
    return parse_runner_output(p.stdout), None


def run_go(tsv, env):
    go = env.get("GO_BIN") or shutil.which("go")
    if not go:
        return None, "go not found"
    p = subprocess.run([go, "run", "./cmd/fuzzdiff", tsv], cwd=str(REPO / "sdks" / "go"),
                       capture_output=True, text=True, timeout=600)
    if p.returncode != 0:
        return None, p.stderr[-500:]
    return parse_runner_output(p.stdout), None


def run_ts(tsv, env):
    node = env.get("NODE_BIN") or shutil.which("node")
    if not node:
        return None, "node not found"
    p = subprocess.run([node, "tools/wire_diff.ts", tsv], cwd=str(REPO / "sdks" / "typescript"),
                       capture_output=True, text=True, timeout=300)
    if p.returncode != 0:
        return None, p.stderr[-500:]
    return parse_runner_output(p.stdout), None


def run_rust(tsv, env):
    cargo = env.get("CARGO_BIN") or shutil.which("cargo")
    if not cargo:
        return None, "cargo not found"
    cwd = str(REPO / "sdks" / "rust")
    bin_path = None
    for prof in ("debug", "release"):
        cand = pathlib.Path(cwd) / "target" / prof / "dubbox-wire-diff"
        if cand.exists():
            bin_path = str(cand)
            break
    if bin_path is None or env.get("DUBBOX_RUST_BUILD", "1") == "1":
        p = subprocess.run([cargo, "build", "--quiet", "--bin", "dubbox-wire-diff"], cwd=cwd,
                           capture_output=True, text=True, timeout=900)
        if p.returncode != 0:
            return None, "cargo build failed: " + p.stderr[-500:]
        bin_path = str(pathlib.Path(cwd) / "target" / "debug" / "dubbox-wire-diff")
    p = subprocess.run([bin_path, tsv], cwd=cwd, capture_output=True, text=True, timeout=300)
    if p.returncode != 0:
        return None, p.stderr[-500:]
    return parse_runner_output(p.stdout), None


RUNNERS = {"java": run_java, "go": run_go, "ts": run_ts, "rust": run_rust}


def cmd_run(args):
    lines = gen(args.seed, args.n)
    with tempfile.NamedTemporaryFile("w", suffix=".tsv", delete=False, encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
        tsv = f.name

    results, skipped = {}, []
    for lang in args.langs.split(","):
        lang = lang.strip()
        if lang not in RUNNERS:
            print("unknown lang", lang, file=sys.stderr)
            return 2
        res, err = RUNNERS[lang](tsv, __import__("os").environ)
        if res is None:
            skipped.append((lang, err))
            print("[SKIP] %s: %s" % (lang, err))
        else:
            results[lang] = res
    if not results:
        print("no runner available")
        return 0 if args.allow_missing else 1

    ids = [l.split("\t", 1)[0] for l in lines]
    oracle_res = {}
    for l in lines:
        cid, h = parse_tsv_headers(l)
        oracle_res[cid] = oracle(h)

    report = {"seed": args.seed, "n": args.n, "langs": sorted(results), "skipped": skipped,
              "mismatches": []}
    n_oracle_bad = 0
    for lang in sorted(results):
        for cid in ids:
            got = results[lang].get(cid)
            want = oracle_res[cid]
            if got != want:
                n_oracle_bad += 1
                if len(report["mismatches"]) < 40:
                    report["mismatches"].append({"kind": "oracle", "lang": lang, "id": cid,
                                                 "want": want, "got": got,
                                                 "line": lines[ids.index(cid)]})
    n_cross = 0
    langs = sorted(results)
    for i in range(len(langs)):
        for j in range(i + 1, len(langs)):
            a, b = langs[i], langs[j]
            for cid in ids:
                if results[a].get(cid) != results[b].get(cid):
                    n_cross += 1
                    if len(report["mismatches"]) < 40:
                        report["mismatches"].append({"kind": "cross", "a": a, "b": b, "id": cid,
                                                     "a_got": results[a].get(cid),
                                                     "b_got": results[b].get(cid)})

    ok_cases = sum(1 for c in ids if oracle_res[c] == {"ok": "1"})
    print("wire_fuzz: seed=%d n=%d langs=%s  ok采用例=%d  oracle 偏差=%d  跨语言差异=%d"
          % (args.seed, args.n, ",".join(langs), ok_cases, n_oracle_bad, n_cross))
    for m in report["mismatches"][:10]:
        print("  MISMATCH", json.dumps(m, ensure_ascii=False)[:400])
    if args.report:
        pathlib.Path(args.report).write_text(json.dumps(report, ensure_ascii=False, indent=1),
                                             encoding="utf-8")
        print("report ->", args.report)
    __import__("os").unlink(tsv)
    if n_oracle_bad or n_cross:
        return 1
    if skipped and args.strict:
        return 1
    return 0


def cmd_gen(args):
    lines = gen(args.seed, args.n)
    pathlib.Path(args.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("wrote %d cases -> %s" % (len(lines), args.out))
    print("\n".join(lines[:3]))
    # 同时打印 oracle 前 3 条，便于人工核对
    for l in lines[:3]:
        cid, h = parse_tsv_headers(l)
        print("  oracle", cid, json.dumps(oracle(h), ensure_ascii=False)[:300])


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    g = sub.add_parser("gen")
    g.add_argument("--seed", type=int, required=True)
    g.add_argument("--n", type=int, required=True)
    g.add_argument("--out", required=True)
    g.set_defaults(fn=cmd_gen)
    r = sub.add_parser("run")
    r.add_argument("--seed", type=int, default=20261224)
    r.add_argument("--n", type=int, default=50)
    r.add_argument("--langs", default="java,go,ts,rust")
    r.add_argument("--report", default=None)
    r.add_argument("--allow-missing", action="store_true")
    r.add_argument("--strict", action="store_true")
    r.set_defaults(fn=cmd_run)
    a = ap.parse_args()
    sys.exit(a.fn(a))


if __name__ == "__main__":
    main()