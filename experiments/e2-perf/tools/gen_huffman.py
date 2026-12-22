#!/usr/bin/env python3
"""从 RFC 7541 Appendix B 生成 Java Huffman 表（构建期工具，运行期零依赖）。"""
import re, sys

rfc = sys.argv[1]
out = sys.argv[2]
codes = [None] * 257
lens = [None] * 257
pat = re.compile(r"^\s*(?:'.'|[A-Z]+)?\s*\(\s*(\d+)\)\s+\|([01|]+)\s+[0-9a-f]+\s+\[\s*(\d+)\]")
for line in open(rfc, encoding="utf-8", errors="ignore"):
    m = pat.match(line)
    if not m:
        continue
    sym = int(m.group(1))
    bits = m.group(2).replace("|", "")
    length = int(m.group(3))
    assert len(bits) == length, (sym, bits, length)
    codes[sym] = int(bits, 2)
    lens[sym] = length
assert all(c is not None for c in codes), [i for i, c in enumerate(codes) if c is None]
with open(out, "w", encoding="utf-8") as f:
    f.write("// Generated from RFC 7541 Appendix B by tools/gen_huffman.py. DO NOT EDIT.\n")
    f.write("package dubbox.bench;\n\nfinal class Huffman {\n    private Huffman() {}\n")
    f.write("    static final int[] CODES = {\n")
    for i in range(0, 257, 8):
        f.write("        " + ", ".join("0x%x" % c for c in codes[i:i+8]) + ",\n")
    f.write("    };\n    static final byte[] LENS = {\n")
    for i in range(0, 257, 16):
        f.write("        " + ", ".join(str(l) for l in lens[i:i+16]) + ",\n")
    f.write("    };\n}\n")
print("generated", out, "entries", len(codes))
