#!/usr/bin/env python3
"""Dubbox/1 三语言差分 fuzz 夹具生成器（固定种子、可复现、离线计算预期）。

用法：python3 spec/conformance/fuzz.py --count 1000 --seed 20261225 --out /tmp/fuzz-cases.json
生成与 cases.json 同风格的用例集：合法回显（含随机头顺序/帧边界/可选信封头）、
非法信封变异（未知 dubbox-* 头、deadline/version/schema/principal/幂等键）、
服务端模拟错误（Deny / Budget / Passthrough）。预期由规则离线推导，三语言 runner
输出规范化结果 JSON 后由 fuzz_diff.py 做三方 diff。
"""

import argparse
import hashlib
import hmac
import json
import random

# spec 0.6 §5（GA-16）：fuzz 的合法预算令牌使用与 golden/budget-vectors.json 相同的固定测试密钥
TEST_BUDGET_KEY = bytes.fromhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
BUDGET_EXP = 4102444800

HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc"
FUTURE_DEADLINE = "1799999999000"  # 2027-01-15，相对实验日期足够远
EXPIRED_DEADLINE = "1000"
ECHO = "/dubbox.conformance.v1.Echo/Echo"
CREATE = "/dubbox.conformance.v1.Echo/Create"

# 帧边界及常见长度偏好
EDGE_SIZES = [0, 1, 4, 5, 16, 64, 68, 255, 1024, 4095, 4096, 4097,
              16383, 16384, 16385, 32768, 65535, 65536, 131072]
EXTRA_HEADERS = ["x-fz-alpha", "x-fz-beta", "x-fz-gamma", "x-request-id", "user-agent"]
OPTIONAL_HEADERS = ["dubbox-tenant", "dubbox-intent", "dubbox-budget",
                    "dubbox-retry-budget", "dubbox-idempotency-key"]
UNKNOWN_HEADERS = ["dubbox-fuzz-unknown", "dubbox-extra", "dubbox-policy-id",
                   "dubbox-budget-owner", "dubbox-new-field"]
ERRORS = {
    "missing_deadline": ("DUBBOX_DEADLINE_REQUIRED", 3),
    "expired_deadline": ("DUBBOX_DEADLINE_EXPIRED", 4),
    "invalid_deadline": ("DUBBOX_DEADLINE_INVALID", 3),
    "missing_version": ("DUBBOX_VERSION_REQUIRED", 3),
    "unsupported_version": ("DUBBOX_VERSION_UNSUPPORTED", 3),
    "unknown_header": ("DUBBOX_UNKNOWN_HEADER", 3),
    "principal_client_supplied": ("DUBBOX_PRINCIPAL_CLIENT_SUPPLIED", 7),
    "missing_schema_hash": ("DUBBOX_SCHEMA_HASH_REQUIRED", 3),
    "schema_hash_mismatch": ("DUBBOX_SCHEMA_MISMATCH", 3),
    "write_no_idempotency_key": ("DUBBOX_IDEMPOTENCY_KEY_REQUIRED", 3),
    "message_too_large": ("DUBBOX_MESSAGE_TOO_LARGE", 8),
    "policy_denied": ("DUBBOX_POLICY_DENIED", 7),
    "budget_exhausted": ("DUBBOX_BUDGET_EXHAUSTED", 8),
    "budget_invalid": ("DUBBOX_BUDGET_INVALID", 3),
    "passthrough": ("DUBBOX_SIMULATED", 2),
}
SPECIAL_PATHS = {
    "policy_denied": "/dubbox.conformance.v1.Echo/Deny",
    "budget_exhausted": "/dubbox.conformance.v1.Echo/Budget",
    "passthrough": "/dubbox.conformance.v1.Echo/Passthrough",
}


def budget_token(token_id):
    payload = (f"v1;id={token_id};calls=100;bytes=16777216;cost=1000000;depth=8;"
               f"exp={BUDGET_EXP};kid=k1")
    sig = hmac.new(TEST_BUDGET_KEY, payload.encode("ascii"), hashlib.sha256).hexdigest()
    return payload + ";sig=" + sig


def base_headers(rng):
    h = {
        "dubbox-version": "1",
        "dubbox-deadline": FUTURE_DEADLINE,
        "dubbox-schema-hash": HASH,
    }
    for k in rng.sample(OPTIONAL_HEADERS, rng.randint(0, 3)):
        if k == "dubbox-budget":
            h[k] = budget_token("fz-tok-" + "".join(rng.choices("abcdefghijklmnopqrstuvwxyz0123456789", k=8)))
        else:
            h[k] = "fz-" + "".join(rng.choices("abcdefghijklmnopqrstuvwxyz0123456789", k=rng.randint(1, 12)))
    for k in rng.sample(EXTRA_HEADERS, rng.randint(0, 3)):
        h[k] = "".join(rng.choices("abcXYZ0123_- .", k=rng.randint(1, 24)))
    items = list(h.items())
    rng.shuffle(items)  # 随机头顺序
    return dict(items)


def body_bytes(rng):
    size = rng.choice(EDGE_SIZES) if rng.random() < 0.65 else rng.randint(0, 4096)
    return bytes(rng.getrandbits(8) for _ in range(size))


def make_case(i, rng):
    cseed = rng.randrange(1 << 31)
    r = random.Random(cseed)
    path = ECHO
    headers = base_headers(r)
    body = body_bytes(r)
    kind = "echo"
    code, grpc = 0, 0
    expect_body_sha = None

    roll = r.random()
    if roll < 0.62:
        # 合法回显（含随机头顺序、可选头、帧边界 body）
        pass
    elif roll < 0.92:
        # 非法信封变异
        kind = "envelope_error"
        mut = r.choice([k for k in ERRORS if k not in
                        ("policy_denied", "budget_exhausted", "passthrough", "message_too_large")])
        code, grpc = ERRORS[mut]
        if mut == "missing_deadline":
            headers.pop("dubbox-deadline", None)
        elif mut == "expired_deadline":
            headers["dubbox-deadline"] = EXPIRED_DEADLINE
        elif mut == "invalid_deadline":
            headers["dubbox-deadline"] = r.choice(["not-a-number", "", "1799999999.5", "99999999999999999999999"])
        elif mut == "missing_version":
            headers.pop("dubbox-version", None)
        elif mut == "unsupported_version":
            headers["dubbox-version"] = r.choice(["0", "2", "v1"])
        elif mut == "unknown_header":
            headers[r.choice(UNKNOWN_HEADERS)] = "fz"
        elif mut == "principal_client_supplied":
            headers["dubbox-principal"] = "spiffe://dubbox.local/ns/default/sa/forged"
        elif mut == "missing_schema_hash":
            headers.pop("dubbox-schema-hash", None)
        elif mut == "schema_hash_mismatch":
            headers["dubbox-schema-hash"] = ("0" * 64) if r.random() < 0.5 else "deadbeef"
        elif mut == "write_no_idempotency_key":
            path = CREATE
            headers.pop("dubbox-idempotency-key", None)
        elif mut == "budget_invalid":
            headers["dubbox-budget"] = r.choice([
                "fz-not-a-token",
                "v1;id=fz-bad;calls=1;bytes=1;cost=1;depth=1;exp=4102444800;kid=k1;sig=" + "0" * 64,
                "v1;id=fz-k9;calls=1;bytes=1;cost=1;depth=1;exp=4102444800;kid=k9;sig=" + "0" * 64,
            ])
    elif roll < 0.94:
        # 服务端策略/错误透传
        kind = "special_error"
        mut = r.choice(["policy_denied", "budget_exhausted", "passthrough"])
        path = SPECIAL_PATHS[mut]
        code, grpc = ERRORS[mut]
    elif roll < 0.985:
        # 超 4 MiB 消息（客户端预检或服务端拒绝，同一错误码）；覆盖 4 MiB 精确边界
        kind = "envelope_error"
        code, grpc = ERRORS["message_too_large"]
        body = bytes(r.getrandbits(8) for _ in range((4 << 20) + r.randint(1, 1024)))
    else:
        # wire 边界：非 ASCII 头值、超长头值、非法控制字符、大写头名
        kind = "wire_boundary"
        mut = r.choice(["utf8_value", "long_value", "control_char", "uppercase_header", "empty_extra"])
        if mut == "utf8_value":
            headers["dubbox-intent"] = "中文意图-fz"
        elif mut == "long_value":
            headers["x-fz-long"] = "a" * 8192
        elif mut == "control_char":
            headers["x-fz-ctrl"] = "a\nb"
        elif mut == "uppercase_header":
            headers["DUBBOX-INTENT"] = "upper"
        else:
            headers["x-fz-empty"] = ""

    if kind == "wire_boundary":
        # 控制字符与非 ASCII 头值在三语言客户端层一致拒绝（RFC 9113 §8.2.1 严格 ASCII）；
        # 大写头名由 HTTP/2 规范化为小写后按普通头处理
        expect = {"ok": False, "transport_error": True} if mut in ("control_char", "utf8_value") else {
            "ok": True, "body_sha256": hashlib.sha256(body).hexdigest()}
    elif code == 0:
        expect_body_sha = hashlib.sha256(body).hexdigest()
        expect = {"ok": True, "body_sha256": expect_body_sha}
    else:
        expect = {"ok": False, "error_code": code, "grpc_code": grpc}

    return {
        "id": f"fz-{i:04d}",
        "seed": cseed,
        "kind": kind,
        "path": path,
        "headers": headers,
        "body_hex": body.hex(),
        "expect": expect,
    }


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--count", type=int, default=1000)
    p.add_argument("--seed", type=int, default=20261225)
    p.add_argument("--out", required=True)
    a = p.parse_args()
    rng = random.Random(a.seed)
    cases = [make_case(i, rng) for i in range(a.count)]
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump({"seed": a.seed, "count": len(cases), "cases": cases}, f, separators=(",", ":"))
    # Java runner 零 JSON 依赖：同目录附带 TSV（id/path/body_hex/headers_json）
    with open(a.out + ".tsv", "w", encoding="utf-8") as f:
        for c in cases:
            f.write(f"{c['id']}\t{c['path']}\t{c['body_hex']}\t"
                    f"{json.dumps(c['headers'], separators=(',', ':'))}\n")
    counts = {}
    for c in cases:
        k = ("TRANSPORT_ERROR" if c["expect"].get("transport_error")
             else c["expect"].get("error_code", "OK") if not c["expect"]["ok"] else "OK")
        counts[k] = counts.get(k, 0) + 1
    print(f"generated {len(cases)} fuzz cases -> {a.out}")
    for k in sorted(counts):
        print(f"  {k}: {counts[k]}")


if __name__ == "__main__":
    main()
