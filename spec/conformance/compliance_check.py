#!/usr/bin/env python3
"""ROADMAP 主题 13：规范 ↔ 实现符合性矩阵门禁（spec/compliance.json）。

校验规则：
  1) 每条 entry 字段完整、level/status 合法；spec_quote 必须逐字出现在 `spec/dubbox-1.md`；
  2) entry 引用的 impl / tests 路径（`path#symbol` 取 # 前）必须存在；
  3) status=covered 必须有 tests；status=gap/partial 必须有 note；
  4) 规范正文中每一条含 MUST / MUST NOT 的行（RFC 2119 说明行除外）至少被一条 entry 的 spec_quote 覆盖；
  5) 规范 §8 声明的 `cases.json` 用例数必须与 `spec/conformance/cases.json` 实际数量一致；
  6) 至少存在 1 条 entry（防空矩阵）。
另支持 `--list` 打印矩阵摘要（id / level / status / 实现 / 测试数）。

用法：python3 spec/conformance/compliance_check.py [--list]
退出码：0 全部通过；1 有违规。
"""
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
SPEC = ROOT / "spec" / "dubbox-1.md"
COMP = ROOT / "spec" / "compliance.json"
CASES = ROOT / "spec" / "conformance" / "cases.json"

LEVELS = {"MUST", "MUST NOT", "SHOULD", "MAY"}
STATUSES = {"covered", "partial", "gap"}
REQUIRED = ("id", "section", "level", "spec_quote", "requirement", "status")


def main() -> int:
    errors = []
    spec_text = SPEC.read_text(encoding="utf-8")
    spec_lines = spec_text.splitlines()
    data = json.loads(COMP.read_text(encoding="utf-8"))
    entries = data.get("entries", [])
    if not entries:
        errors.append("compliance.json 没有任何 entry")

    ids = set()
    for e in entries:
        eid = e.get("id", "<no-id>")
        if eid in ids:
            errors.append(f"{eid}: id 重复")
        ids.add(eid)
        for k in REQUIRED:
            if not e.get(k):
                errors.append(f"{eid}: 缺少字段 {k}")
        if e.get("level") not in LEVELS:
            errors.append(f"{eid}: level 非法 {e.get('level')!r}")
        if e.get("status") not in STATUSES:
            errors.append(f"{eid}: status 非法 {e.get('status')!r}")
        quote = e.get("spec_quote", "")
        if quote and quote not in spec_text:
            errors.append(f"{eid}: spec_quote 未逐字出现在规范正文：{quote!r}")
        for p in e.get("impl", []):
            path = p.split("#", 1)[0]
            if not (ROOT / path).exists():
                errors.append(f"{eid}: impl 路径不存在：{path}")
        for p in e.get("tests", []):
            path = p.split("#", 1)[0]
            if not (ROOT / path).exists():
                errors.append(f"{eid}: tests 路径不存在：{path}")
        if e.get("status") == "covered" and not e.get("tests"):
            errors.append(f"{eid}: covered 但 tests 为空")
        if e.get("status") in ("gap", "partial") and not e.get("note"):
            errors.append(f"{eid}: {e.get('status')} 必须写 note")

    # 每条含 MUST 的规范行（除 RFC 2119 说明行）必须被某条 quote 覆盖
    quotes = [e["spec_quote"] for e in entries if e.get("spec_quote") and e["spec_quote"] in spec_text]
    uncovered = []
    for i, line in enumerate(spec_lines, 1):
        if "MUST" not in line:
            continue
        if "依 RFC 2119 解释" in line:
            continue
        if not any(q in line for q in quotes):
            uncovered.append((i, line.strip()[:100]))
    for i, line in uncovered:
        errors.append(f"规范第 {i} 行含 MUST/MUST NOT 但未被任何 compliance entry 覆盖：{line}")

    # §8 声明的用例数与夹具一致
    cases = json.loads(CASES.read_text(encoding="utf-8")).get("cases", [])
    m = re.search(r"cases\.json`：(\d+) 个规范性用例", spec_text)
    if not m:
        errors.append("规范 §8 未声明 `cases.json` 用例数")
    elif int(m.group(1)) != len(cases):
        errors.append(f"规范 §8 声明 {m.group(1)} 个用例，cases.json 实际 {len(cases)} 个")

    if "--list" in sys.argv:
        for e in entries:
            print(f"{e.get('id')}  {e.get('section'):6}  {e.get('level'):9}  {e.get('status'):8}  "
                  f"impl={len(e.get('impl', []))} tests={len(e.get('tests', []))}  {e.get('requirement', '')[:60]}")

    covered = sum(1 for e in entries if e.get("status") == "covered")
    partial = sum(1 for e in entries if e.get("status") == "partial")
    gap = sum(1 for e in entries if e.get("status") == "gap")
    print(f"compliance: entries={len(entries)} covered={covered} partial={partial} gap={gap} "
          f"must_lines_covered={sum(1 for l in spec_lines if 'MUST' in l and '依 RFC 2119 解释' not in l) - len(uncovered)}")
    if errors:
        print("FAIL:")
        for err in errors:
            print("  - " + err)
        return 1
    print("PASS: 规范 ↔ 实现符合性矩阵全部通过（MUST 行全覆盖、路径存在、用例数一致）")
    return 0


if __name__ == "__main__":
    sys.exit(main())