#!/usr/bin/env python3
"""Dubbox/1 conformance 校验器（spec 0.6）。

做什么：
1. accept/accept_bridge 用例：请求头集必须通过 envelope-headers.schema.json；
   accept_bridge 用例例外——它显式允许空信封（仅声明 bridge 能力的端点）。
2. reject 用例：请求头集必须被 envelope schema 拒绝（或命中客户端禁发头列表），
   且 expected_error 必须通过 error-body.schema.json（含 reason↔基础码↔HTTP 联动）。
3. 黄金帧：按 golden.message_hex 重算 unary gRPC 帧，与 golden/*.hex 逐字节比对。
4. 交叉检查：expected_error.code/grpc/grpc_code 与 §4.1/§4.2 注册表一致。

用法：python3 validate.py（需 jsonschema ≥4，离线可用）
输出：逐用例 PASS/FAIL，最后汇总；退出码非 0 表示夹具自身不一致。
"""
import hashlib
import hmac
import json
import pathlib
import re
import struct
import sys
import time

HERE = pathlib.Path(__file__).parent
ENVELOPE_SCHEMA = HERE.parent / "schema" / "envelope-headers.schema.json"
ERROR_SCHEMA = HERE.parent / "schema" / "error-body.schema.json"

GRPC_TO_HTTP = {
    "ok": 200, "cancelled": 499, "unknown": 500, "invalid_argument": 400,
    "deadline_exceeded": 504, "not_found": 404, "already_exists": 409,
    "permission_denied": 403, "resource_exhausted": 429, "failed_precondition": 400,
    "aborted": 409, "out_of_range": 400, "unimplemented": 501, "internal": 500,
    "unavailable": 503, "data_loss": 500, "unauthenticated": 401,
}
FORBIDDEN_CLIENT_HEADERS = ["dubbox-principal"]


FORBIDDEN_CLIENT_HEADERS = ["dubbox-principal"]

# spec/dubbox-1.md §4.2 注册表：reason -> (grpc 名, grpc 数值[, HTTP 状态])
REGISTRY = {
    "DUBBOX_VERSION_REQUIRED": ("invalid_argument", 3, 400),
    "DUBBOX_VERSION_UNSUPPORTED": ("invalid_argument", 3, 400),
    "DUBBOX_DEADLINE_REQUIRED": ("invalid_argument", 3, 400),
    "DUBBOX_DEADLINE_INVALID": ("invalid_argument", 3, 400),
    "DUBBOX_DEADLINE_EXPIRED": ("deadline_exceeded", 4, 504),
    "DUBBOX_SCHEMA_HASH_REQUIRED": ("invalid_argument", 3, 400),
    "DUBBOX_SCHEMA_MISMATCH": ("invalid_argument", 3, 400),
    "DUBBOX_IDEMPOTENCY_KEY_REQUIRED": ("invalid_argument", 3, 400),
    "DUBBOX_UNKNOWN_HEADER": ("invalid_argument", 3, 400),
    "DUBBOX_PRINCIPAL_CLIENT_SUPPLIED": ("permission_denied", 7, 403),
    "DUBBOX_POLICY_DENIED": ("permission_denied", 7, 403),
    "DUBBOX_BUDGET_EXHAUSTED": ("resource_exhausted", 8, 429),
    "DUBBOX_BUDGET_INVALID": ("invalid_argument", 3, 400),
    "DUBBOX_IDEMPOTENCY_CONFLICT": ("already_exists", 6, 409),
    "DUBBOX_UNKNOWN_METHOD": ("not_found", 5, 404),
    "DUBBOX_UNAVAILABLE": ("unavailable", 14, 503),
    "DUBBOX_MESSAGE_TOO_LARGE": ("resource_exhausted", 8, 413),
    "DUBBOX_RATE_LIMITED": ("resource_exhausted", 8, 429),
    "DUBBOX_INTERNAL": ("internal", 13, 500),
    "DUBBOX_BRIDGE_BAD_REQUEST": ("invalid_argument", 3, 400),
    "DUBBOX_SIMULATED": ("unknown", 2, 500),
}


def load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def validator_errors(validator, instance):
    return list(validator.iter_errors(instance))


BUDGET_VECTORS = HERE / "golden" / "budget-vectors.json"


def verify_budget_vectors(cases):
    """0.6 GA-16：重算 golden/budget-vectors.json 的 HMAC（固定测试密钥），并核对 cases.json 的预算令牌自洽。"""
    problems = []
    doc = load(BUDGET_VECTORS)
    key = bytes.fromhex(doc["key_hex"])
    known_kids = {doc["kid"]}
    now = int(time.time())

    def evaluate(token):
        if ";sig=" not in token:
            return "malformed"
        payload, sig = token.rsplit(";sig=", 1)
        parts = payload.split(";")
        if not parts or parts[0] != "v1" or len(parts) != 8:
            return "malformed"
        fields = {}
        for part, name in zip(parts[1:], ("id", "calls", "bytes", "cost", "depth", "exp", "kid")):
            if "=" not in part:
                return "malformed"
            k, v = part.split("=", 1)
            if k != name:
                return "malformed"
            fields[k] = v
        if len(sig) != 64 or any(c not in "0123456789abcdef" for c in sig):
            return "malformed"
        if not (1 <= len(fields["id"]) <= 128) or not re.fullmatch(r"[A-Za-z0-9._-]{1,32}", fields["kid"]):
            return "malformed"
        if not all(fields[k].isdigit() and len(fields[k]) <= 18
                   for k in ("calls", "bytes", "cost", "depth", "exp")):
            return "malformed"
        if fields["kid"] not in known_kids:
            return "unknown_kid"
        want = hmac.new(key, payload.encode("ascii"), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(want, sig):
            return "bad_signature"
        if now > int(fields["exp"]) + 30:
            return "expired"
        return "valid"

    for v in doc["vectors"]:
        got = evaluate(v["token"])
        if got != v["expect"]:
            problems.append(f"budget vector {v['name']}: got {got}, expect {v['expect']}")
        fields = dict(p.split("=", 1) for p in v["token"].split(";")[:8] if "=" in p)
        if v.get("id") and fields.get("id") != v["id"]:
            problems.append(f"budget vector {v['name']}: id field {fields.get('id')} != {v['id']}")
        if v.get("exp") and int(fields.get("exp", -1)) != int(v["exp"]):
            problems.append(f"budget vector {v['name']}: exp field mismatch")

    for case in cases:
        tok = (case.get("request") or {}).get("headers", {}).get("dubbox-budget")
        if tok is None:
            continue
        if case.get("id") in ("budget_invalid_signature", "budget_expired", "budget_unknown_kid"):
            continue  # 负向用例令牌故意非法/过期/未知 kid
        got = evaluate(tok)
        if got != "valid":
            problems.append(f"case {case['id']}: dubbox-budget token not valid under conformance test key ({got})")
    return problems


def main() -> int:
    try:
        import jsonschema
    except ImportError:
        print("需要 jsonschema 库（pip install jsonschema）")
        return 2

    root = HERE.parent
    env_schema = json.loads((root / "schema" / "envelope-headers.schema.json").read_text())
    err_schema = json.loads((root / "schema" / "error-body.schema.json").read_text())
    cp_schema = json.loads((root / "schema" / "controlplane-api.schema.json").read_text())
    spec = json.loads((HERE / "cases.json").read_text())

    # 0.8（主题 16）：控制面 API schema 自检 + 与预算令牌闭包向量/文法对齐
    for dname, ddef in cp_schema["$defs"].items():
        jsonschema.Draft202012Validator.check_schema({**ddef, "components": cp_schema["$defs"]})
    issue_resp = cp_schema["$defs"]["issueResponse"]["properties"]
    bv = load(BUDGET_VECTORS)["vectors"][0]["token"]
    probe = {"token": bv, "token_id": "tok-budget-3", "kid": "k1", "exp": 4102444800,
             "canonical": bv.rsplit(";sig=", 1)[0]}
    cp_errs = list(jsonschema.Draft202012Validator(cp_schema["$defs"]["issueResponse"]).iter_errors(probe))
    failures = []
    if cp_errs:
        failures.append(f"controlplane-api.schema.json: golden 令牌未通过 issueResponse 校验: {cp_errs[0].message}")
    if not re.fullmatch(issue_resp["token"]["pattern"], bv):
        failures.append("controlplane-api.schema.json: issueResponse.token 模式与 golden 令牌不一致")
    cp_err = {"code": "CP_ISSUE_DENIED", "reason": "principal_not_allowed"}
    if list(jsonschema.Draft202012Validator(cp_schema["$defs"]["errorResponse"]).iter_errors(cp_err)):
        failures.append("controlplane-api.schema.json: errorResponse 拒绝合法控制面错误体")

    forbidden = env_schema.get("x-dubbox-forbidden-client-headers", [])
    results, failures = [], []

    for case in spec["cases"]:
        cid, kind = case["id"], case["kind"]
        headers = dict(case.get("request", {}).get("headers", {}))
        # x-dubbox-method-kind 是夹具辅助字段（声明在 schema properties 里），
        # 必须留在 headers 中供 if/then 写方法联动规则触发。
        msgs = []

        if kind in ("accept", "accept_stream"):
            errs = sorted(jsonschema.Draft202012Validator(env_schema).iter_errors(headers), key=str)
            if errs:
                msgs.append(f"合法用例未通过信封校验: {errs[0].message}")
            if forbidden and any(h in headers for h in forbidden):
                msgs.append(f"合法用例不得携带禁发头: {forbidden}")
            if kind == "accept_stream":
                # 流式用例 expect 契约：grpc 状态名合法、stream 形态为 server/client/bidi
                exp = case.get("expect") or {}
                if exp.get("grpc") not in GRPC_TO_HTTP:
                    msgs.append(f"accept_stream expect.grpc 非法: {exp.get('grpc')}")
                if exp.get("stream") not in ("server", "client", "bidi"):
                    msgs.append(f"accept_stream expect.stream 非法: {exp.get('stream')}")
                if "min_messages" in exp and not isinstance(exp["min_messages"], int):
                    msgs.append("accept_stream expect.min_messages 应为整数")
        elif kind == "accept_bridge":
            pass  # 空信封放行，仅在桥端点
        elif kind == "reject":
            server_side = bool(case.get("request", {}).get("server_side"))
            hits_forbidden = any(h in headers for h in forbidden)
            try:
                jsonschema.validate(headers, env_schema)
                schema_rejects = False
            except jsonschema.ValidationError:
                schema_rejects = True
            # 运行时语义拒绝（schema 表达不了的）：过期 deadline / hash 漂移。
            semantic_rejects = False
            if not server_side:
                exp0 = case.get("expected_error") or {}
                import time as _time
                if exp0.get("code") == "DUBBOX_DEADLINE_EXPIRED":
                    dl = headers.get("dubbox-deadline")
                    if dl is not None and int(dl) < int(_time.time() * 1000):
                        semantic_rejects = True
                    else:
                        msgs.append("DEADLINE_EXPIRED 用例的 deadline 未过期")
                if exp0.get("code") == "DUBBOX_SCHEMA_MISMATCH":
                    det = exp0.get("details", {})
                    if headers.get("dubbox-schema-hash") != det.get("actual_hash"):
                        msgs.append("SCHEMA_MISMATCH 用例的 actual_hash 与请求头不一致")
                    if det.get("expected_hash") != det.get("actual_hash"):
                        semantic_rejects = True
                    else:
                        msgs.append("SCHEMA_MISMATCH 用例 expected_hash 与 actual_hash 相同")
            if server_side:
                # 服务端错误（策略/预算/透传）：请求本身合法，错误来自服务端。
                if schema_rejects:
                    msgs.append("server_side 用例请求头集不应被信封 schema 拒绝")
            elif not (schema_rejects or hits_forbidden or semantic_rejects):
                msgs.append("reject 用例未被信封 schema 拒绝（夹具缺陷：violation 未被表达）")
            exp = case.get("expected_error")
            if exp:
                validator = jsonschema.Draft202012Validator(err_schema)
                for e in sorted(validator_errors(validator, exp), key=lambda x: list(x.absolute_path).__str__()):
                    msgs.append(f"expected_error 不合 error-body schema: {list(e.absolute_path)} {e.message}")
                # 注册表交叉检查
                reg = REGISTRY.get(exp["code"])
                if reg and (exp["grpc"], exp["grpc_code"]) != reg[:2]:
                    msgs.append(f"{exp['code']} 与基础码不一致: expect {reg[:2]}, got {exp['grpc']}/{exp['grpc_code']}")
                if reg and len(reg) == 3 and exp.get("http_status") != reg[2]:
                    msgs.append(f"{exp['code']} HTTP 映射应为 {reg[2]}")
            else:
                msgs.append("reject 用例缺少 expected_error")
        elif kind == "client_reject":
            exp = case.get("expect", {})
            if exp.get("transport_error") is not True:
                msgs.append("client_reject 用例 expect.transport_error 必须为 true")
            vals = list(case["request"]["headers"].values()) + [case["request"].get("path", "")]
            if not any(any(c in v for c in "\r\n\0") or any(ord(ch) > 0x7e for ch in v) for v in vals):
                msgs.append("client_reject 用例须含非法 HTTP/2 头值（CR/LF/NUL 或非 ASCII）")
        else:
            msgs.append(f"未知用例类型 {kind}")

        ok = not msgs
        results.append((cid, kind, ok, "; ".join(msgs)))
        if msgs:
            failures.append((cid, msgs))

    # 预算令牌测试向量与用例令牌（0.6 GA-16）
    bv = verify_budget_vectors(spec["cases"])
    for msg in bv:
        print("FAIL:", msg)
    failures.extend(bv)

    # 黄金帧
    g = spec["golden"]
    msg = bytes.fromhex(g["message_hex"])
    if len(msg) != 68:
        failures.append(f"golden.message_hex 应为 68 字节，实际 {len(msg)}")
    frame = b"\x00" + struct.pack(">I", len(msg)) + msg
    for name in ("unary-request-frame.hex", "unary-response-frame.hex"):
        want = (HERE / "golden" / f"{name}").read_text().strip()
        if frame.hex() != want:
            failures.append(f"golden/{name} 与 golden.message_hex 不一致")

    print(f"budget vectors: {len(load(BUDGET_VECTORS)['vectors'])} vectors checked")
    print(f"{'case':34s} {'kind':14s} result")
    print("-" * 60)
    for cid, kind, ok, msg in results:
        print(f"{cid:34s} {kind:14s} {'PASS' if ok else 'FAIL'}" + (f"  <- {msg}" if msg else ""))
    print("-" * 60)
    n = len(results)
    print(f"夹具自检: {n} 用例 + 2 黄金帧 | 通过 {n - sum(1 for r in results if r[2] is False)}")
    if failures:
        print("FAILURES:")
        for f in failures:
            print(" -", f)
        return 1
    print("ALL PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
