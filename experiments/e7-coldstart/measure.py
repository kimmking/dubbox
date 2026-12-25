#!/usr/bin/env python3
"""ROADMAP 主题 10：五形态（JVM G1/ZGC/Serial、jlink 裁剪运行时、GraalVM native-image）对比度量。

每形态：
  * 用 /usr/bin/time -l 包裹 server 进程：进程从 launch 到打印 {"ready_ms":...} 的 wall 时间 + 进程内 ready_ms；
  * 用同一 JVM 客户端（ColdStartClient，mTLS HttpClientTransport）测 64 B 与 256 KiB 的 mean/p50/p99；
  * server 到点 System.exit(0) → /usr/bin/time -l 输出 maximum resident set size。
输出 results/startup-matrix.jsonl（每行一个形态）。
用法：measure.py <out.jsonl> <certDir> <clientCp> <appJar> <zuluJava> <jlinkJava> <nativeBin> [rounds=2]
"""
import json
import os
import re
import subprocess
import sys
import time

outfile, certs, cp, jar, zulu, jlink_java, native_bin = sys.argv[1:8]
rounds = int(sys.argv[8]) if len(sys.argv) > 8 else 2
port = 19588
life_ms = 12000

forms = [
    ("jvm-g1", [zulu, "-Xms64m", "-Xmx256m", "-XX:+UseG1GC", "-cp", jar,
                "dev.dubbox.coldstart.ColdStartServer"]),
    ("jvm-zgc", [zulu, "-Xms64m", "-Xmx256m", "-XX:+UseZGC", "-cp", jar,
                 "dev.dubbox.coldstart.ColdStartServer"]),
    ("jvm-serial", [zulu, "-Xms64m", "-Xmx256m", "-XX:+UseSerialGC", "-cp", jar,
                    "dev.dubbox.coldstart.ColdStartServer"]),
    ("jlink-g1", [jlink_java, "-Xms64m", "-Xmx256m", "-XX:+UseG1GC", "-cp", jar,
                  "dev.dubbox.coldstart.ColdStartServer"]),
    ("native-image", [native_bin]),
]

payloads = [(64, 2000, 2000), (262144, 400, 200)]


def run_client(payload, seq, warmup):
    cmd = [zulu, "-cp", cp, "dev.dubbox.coldstart.ColdStartClient",
           str(port), certs, str(payload), str(seq), str(warmup)]
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=120)
    if r.returncode != 0:
        raise RuntimeError(f"client failed: {r.stderr[-500:]}")
    line = [l for l in r.stdout.splitlines() if l.startswith("{")][-1]
    return json.loads(line)


with open(outfile, "w") as out:
    for rnd in range(1, rounds + 1):
        for name, cmd in forms:
            full = ["/usr/bin/time", "-l"] + cmd + [str(port), certs, str(life_ms)]
            t0 = time.monotonic()
            proc = subprocess.Popen(full, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                    text=True, bufsize=1, start_new_session=True)
            ready_wall = None
            ready_inproc = None
            try:
                for line in proc.stdout:
                    if "ready_ms" in line:
                        ready_wall = (time.monotonic() - t0) * 1000.0
                        ready_inproc = json.loads(line.strip())["ready_ms"]
                        break
                if ready_wall is None:
                    raise RuntimeError("no ready line; stderr tail: " + str(proc.stderr.read()[-500:]))
                res = {"form": name, "round": rnd,
                       "ready_wall_ms": round(ready_wall, 1), "ready_inproc_ms": ready_inproc}
                for payload, seq, warmup in payloads:
                    lat = run_client(payload, seq, warmup)
                    res[f"p{payload}_mean_us"] = lat["mean_us"]
                    res[f"p{payload}_p50_us"] = lat["p50_us"]
                    res[f"p{payload}_p99_us"] = lat["p99_us"]
                proc.wait(timeout=30)
                err = proc.stderr.read()
                m = re.search(r"(\d+)\s+maximum resident set size", err)
                res["rss_mb"] = round(int(m.group(1)) / 1e6, 1) if m else None
                res["rc"] = proc.returncode
            finally:
                if proc.poll() is None:
                    proc.kill()
            out.write(json.dumps(res, separators=(",", ":")) + "\n")
            out.flush()
            print(json.dumps(res, separators=(",", ":")), flush=True)
            time.sleep(0.3)
print("DONE ->", outfile, file=sys.stderr)