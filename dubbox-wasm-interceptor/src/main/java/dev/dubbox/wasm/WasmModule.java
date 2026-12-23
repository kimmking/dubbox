package dev.dubbox.wasm;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 最小 WASM 模块解析 + 栈式解释器（零第三方依赖，原型）：
 * 解析 magic/version 与 type(1) / function(3) / export(7) / code(10) 四个 section；
 * 只支持 i32 值类型、单结果函数与如下指令子集：
 * {@code i32.const, local.get/set/tee, i32.add/sub/mul, i32.and/or/xor, eq/ne/lt_s/gt_s/le_s/ge_s, eqz,
 * drop, return, if/else/end, call, nop}。
 * 不支持：内存/表/全局、i64/f32/f64、loop/block/br、浮点与陷阱指令（遇到即抛 {@link IllegalArgumentException}）。
 */
public final class WasmModule {
    private final Map<String, Integer> exports = new HashMap<>();
    private final List<int[]> types = new ArrayList<>(); // [paramCount, resultCount, paramValTypes...]
    private final List<Integer> funcTypeIdx = new ArrayList<>();
    private final List<byte[]> funcCode = new ArrayList<>();
    private final List<Integer> funcLocalCount = new ArrayList<>();

    private WasmModule() { }

    public static WasmModule parse(byte[] wasm) {
        if (wasm == null || wasm.length < 8 || wasm[0] != 0x00 || wasm[1] != 0x61 || wasm[2] != 0x73 || wasm[3] != 0x6d) {
            throw new IllegalArgumentException("not a wasm module (bad magic)");
        }
        if (wasm[4] != 1 || wasm[5] != 0 || wasm[6] != 0 || wasm[7] != 0) {
            throw new IllegalArgumentException("unsupported wasm version");
        }
        WasmModule m = new WasmModule();
        int pos = 8;
        while (pos < wasm.length) {
            int id = wasm[pos++] & 0xFF;
            int[] sz = uleb(wasm, pos);
            pos = sz[1];
            int end = pos + sz[0];
            if (end > wasm.length) throw new IllegalArgumentException("truncated section " + id);
            switch (id) {
                case 1 -> {
                    int[] c = uleb(wasm, pos);
                    pos = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        if ((wasm[pos++] & 0xFF) != 0x60) throw new IllegalArgumentException("only functype (0x60) supported");
                        int[] pc = uleb(wasm, pos);
                        pos = pc[1];
                        int[] t = new int[2 + pc[0]];
                        t[0] = pc[0];
                        for (int k = 0; k < pc[0]; k++) {
                            int vt = wasm[pos++] & 0xFF;
                            if (vt != 0x7f) throw new IllegalArgumentException("only i32 (0x7f) params supported");
                            t[2 + k] = vt;
                        }
                        int[] rc = uleb(wasm, pos);
                        pos = rc[1];
                        t[1] = rc[0];
                        if (rc[0] > 1) throw new IllegalArgumentException("multi-value results unsupported");
                        for (int k = 0; k < rc[0]; k++) {
                            int vt = wasm[pos++] & 0xFF;
                            if (vt != 0x7f) throw new IllegalArgumentException("only i32 (0x7f) results supported");
                        }
                        m.types.add(t);
                    }
                }
                case 3 -> {
                    int[] c = uleb(wasm, pos);
                    pos = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        int[] idx = uleb(wasm, pos);
                        pos = idx[1];
                        m.funcTypeIdx.add(idx[0]);
                    }
                }
                case 7 -> {
                    int[] c = uleb(wasm, pos);
                    pos = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        int[] nl = uleb(wasm, pos);
                        pos = nl[1];
                        String name = new String(wasm, pos, nl[0], StandardCharsets.UTF_8);
                        pos += nl[0];
                        int kind = wasm[pos++] & 0xFF;
                        int[] idx = uleb(wasm, pos);
                        pos = idx[1];
                        if (kind == 0) m.exports.put(name, idx[0]);
                    }
                }
                case 10 -> {
                    int[] c = uleb(wasm, pos);
                    pos = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        int[] bs = uleb(wasm, pos);
                        pos = bs[1];
                        int bodyEnd = pos + bs[0];
                        int[] lc = uleb(wasm, pos);
                        pos = lc[1];
                        int total = 0;
                        for (int k = 0; k < lc[0]; k++) {
                            int[] cnt = uleb(wasm, pos);
                            pos = cnt[1];
                            pos++; // valtype
                            total += cnt[0];
                        }
                        m.funcLocalCount.add(total);
                        m.funcCode.add(Arrays.copyOfRange(wasm, pos, bodyEnd));
                        pos = bodyEnd;
                    }
                }
                default -> { /* 忽略其他 section（import/memory/global/custom 等） */ }
            }
            pos = end;
        }
        return m;
    }

    public int invoke(String exportName, int... args) {
        Integer fi = exports.get(exportName);
        if (fi == null) throw new IllegalArgumentException("export not found: " + exportName);
        return exec(fi, args);
    }

    private int exec(int fi, int... args) {
        int[] type = types.get(funcTypeIdx.get(fi));
        int paramCount = type[0];
        if (args.length != paramCount) {
            throw new IllegalArgumentException("arity mismatch for function " + fi + ": want " + paramCount + ", got " + args.length);
        }
        int[] locals = new int[paramCount + funcLocalCount.get(fi)];
        System.arraycopy(args, 0, locals, 0, paramCount);
        byte[] code = funcCode.get(fi);
        Map<Integer, Integer> ifElse = new HashMap<>();
        Map<Integer, Integer> ifEnd = new HashMap<>();
        Map<Integer, Integer> elseEnd = new HashMap<>();
        scan(code, ifElse, ifEnd, elseEnd);
        int[] stack = new int[64];
        int sp = 0;
        int pc = 0;
        while (pc < code.length) {
            int op = code[pc] & 0xFF;
            switch (op) {
                case 0x00 -> throw new IllegalStateException("unreachable executed");
                case 0x01 -> pc++;
                case 0x0f -> { return sp > 0 ? stack[sp - 1] : 0; } // return
                case 0x1a -> { sp--; pc++; } // drop
                case 0x20 -> { stack[sp++] = locals[code[pc + 1] & 0xFF]; pc += 2; } // local.get
                case 0x21 -> { locals[code[pc + 1] & 0xFF] = stack[--sp]; pc += 2; } // local.set
                case 0x22 -> { locals[code[pc + 1] & 0xFF] = stack[sp - 1]; pc += 2; } // local.tee
                case 0x41 -> { // i32.const (sleb128)
                    int[] r = sleb(code, pc + 1);
                    stack[sp++] = r[0];
                    pc = r[1];
                }
                case 0x45 -> { stack[sp - 1] = stack[sp - 1] == 0 ? 1 : 0; pc++; } // i32.eqz
                case 0x46 -> { int b = stack[--sp]; stack[sp - 1] = stack[sp - 1] == b ? 1 : 0; pc++; } // eq
                case 0x47 -> { int b = stack[--sp]; stack[sp - 1] = stack[sp - 1] != b ? 1 : 0; pc++; } // ne
                case 0x48 -> { int b = stack[--sp]; stack[sp - 1] = stack[sp - 1] < b ? 1 : 0; pc++; } // lt_s
                case 0x4a -> { int b = stack[--sp]; stack[sp - 1] = stack[sp - 1] > b ? 1 : 0; pc++; } // gt_s
                case 0x4c -> { int b = stack[--sp]; stack[sp - 1] = stack[sp - 1] <= b ? 1 : 0; pc++; } // le_s
                case 0x4e -> { int b = stack[--sp]; stack[sp - 1] = stack[sp - 1] >= b ? 1 : 0; pc++; } // ge_s
                case 0x6a -> { int b = stack[--sp]; stack[sp - 1] += b; pc++; } // add
                case 0x6b -> { int b = stack[--sp]; stack[sp - 1] -= b; pc++; } // sub
                case 0x6c -> { int b = stack[--sp]; stack[sp - 1] *= b; pc++; } // mul
                case 0x71 -> { int b = stack[--sp]; stack[sp - 1] &= b; pc++; } // and
                case 0x72 -> { int b = stack[--sp]; stack[sp - 1] |= b; pc++; } // or
                case 0x73 -> { int b = stack[--sp]; stack[sp - 1] ^= b; pc++; } // xor
                case 0x04 -> { // if (blocktype 0x40 | 0x7f)
                    int cond = stack[--sp];
                    if (cond != 0) {
                        pc += 2;
                    } else {
                        int elsePc = ifElse.getOrDefault(pc, -1);
                        pc = elsePc >= 0 ? elsePc + 1 : ifEnd.getOrDefault(pc, code.length - 1) + 1;
                    }
                }
                case 0x05 -> pc = elseEnd.getOrDefault(pc, code.length - 1) + 1; // else：跳到 if 的 end 之后
                case 0x0b -> pc++; // end
                case 0x10 -> { // call（模块内函数）
                    int fi2 = code[pc + 1] & 0xFF;
                    int n = types.get(funcTypeIdx.get(fi2))[0];
                    int[] a = new int[n];
                    for (int i = n - 1; i >= 0; i--) a[i] = stack[--sp];
                    stack[sp++] = exec(fi2, a);
                    pc += 2;
                }
                default -> throw new IllegalArgumentException(String.format("unsupported opcode 0x%02x at pc=%d", op, pc));
            }
        }
        return sp > 0 ? stack[sp - 1] : 0;
    }

    /** 预扫描：建立 if → (else, end) 与 else → end 的跳转表；遇到 block/loop 等不支持的控制指令直接报错。 */
    private static void scan(byte[] code, Map<Integer, Integer> ifElse, Map<Integer, Integer> ifEnd,
                             Map<Integer, Integer> elseEnd) {
        ArrayDeque<int[]> st = new ArrayDeque<>();
        int pc = 0;
        while (pc < code.length) {
            int op = code[pc] & 0xFF;
            switch (op) {
                case 0x41 -> pc = sleb(code, pc + 1)[1];
                case 0x20, 0x21, 0x22, 0x10 -> pc += 2;
                case 0x02, 0x03, 0x0c, 0x0d -> throw new IllegalArgumentException(
                        String.format("unsupported control opcode 0x%02x at pc=%d (loop/block/br)", op, pc));
                case 0x04 -> {
                    st.push(new int[]{pc, -1});
                    pc += 2;
                }
                case 0x05 -> {
                    if (st.isEmpty()) throw new IllegalArgumentException("else without if at pc=" + pc);
                    st.peek()[1] = pc;
                    pc++;
                }
                case 0x0b -> {
                    int endPc = pc;
                    pc++;
                    if (!st.isEmpty()) {
                        int[] f = st.pop();
                        ifEnd.put(f[0], endPc);
                        if (f[1] >= 0) {
                            ifElse.put(f[0], f[1]);
                            elseEnd.put(f[1], endPc);
                        }
                    }
                }
                default -> pc++;
            }
        }
        if (!st.isEmpty()) throw new IllegalArgumentException("unterminated if/else");
    }

    private static int[] uleb(byte[] b, int pos) {
        int result = 0;
        int shift = 0;
        int i = pos;
        while (true) {
            if (i >= b.length) throw new IllegalArgumentException("truncated leb128");
            int v = b[i++] & 0xFF;
            result |= (v & 0x7f) << shift;
            if ((v & 0x80) == 0) return new int[]{result, i};
            shift += 7;
        }
    }

    private static int[] sleb(byte[] b, int pos) {
        int result = 0;
        int shift = 0;
        int i = pos;
        while (true) {
            if (i >= b.length) throw new IllegalArgumentException("truncated sleb128");
            int v = b[i++] & 0xFF;
            result |= (v & 0x7f) << shift;
            shift += 7;
            if ((v & 0x80) == 0) {
                if (shift < 32 && (v & 0x40) != 0) result |= -(1 << shift);
                return new int[]{result, i};
            }
        }
    }
}
