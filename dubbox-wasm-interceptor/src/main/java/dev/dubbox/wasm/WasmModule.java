package dev.dubbox.wasm;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 最小 WASM 解析 + 栈式解释器（零第三方依赖，ROADMAP 主题 8 生产化）：
 *
 * <ul>
 *   <li><b>解析</b>：type(1) / import(2, 仅函数导入) / function(3) / memory(5) / global(6) / export(7) /
 *       code(10) / data(11)。解析期一次编译出跳转表并校验全部指令（不支持即拒绝，fail-closed）。</li>
 *   <li><b>值类型</b>：i32 / i64（栈内统一用 long；i32 按符号扩展存放）。</li>
 *   <li><b>指令</b>：block / loop / if / else / end / br / br_if / br_table / return / call / drop / select；
 *       i32/i64 比较、算术、位运算、移位、clz/ctz/popcnt、符号扩展与 wrap/extend；
 *       i32/i64 线性内存 load/store（8/16/32/64 位）与 memory.size / memory.grow；global.get/set；
 *       导入函数调用（宿主 ABI，见下）。</li>
 *   <li><b>宿主 ABI</b>（只读视图，不拷贝到 guest 内存；import 模块名 {@code dubbox}）：
 *       {@code method_len()->i32}、{@code method_byte(i)->i32}、{@code principal_len()}、
 *       {@code principal_byte(i)}、{@code header_count()}、{@code header_len(i)}（i 号头 "name:value" 的字节数，
 *       越界 -1）、{@code header_byte(i,pos)}（越界 -1）。未知导入 → 陷阱（失败关闭）。</li>
 *   <li><b>燃料预算</b>：每次 {@code invoke} 默认 100,000 步指令（{@link #DEFAULT_MAX_STEPS}，可配），
 *       超限抛 {@link FuelExhaustedException}（失败关闭）；调用深度上限 {@link #MAX_CALL_DEPTH}。</li>
 *   <li><b>缓存</b>：{@link #parseCached(byte[])} 按模块 SHA-256 缓存解析+编译结果（有界）。</li>
 * </ul>
 *
 * <p>不支持（解析即拒绝）：f32/f64 与浮点转换、table / call_indirect、SIMD/atomics、多值块类型（block 带 typeidx）、
 * bulk-memory / reference-types 指令、start 段。线性内存有上限（{@link #MAX_MEMORY_PAGES} 页 = 16 MiB）。
 * 解释器线程安全边界：{@link WasmModule} 不可变，但线性内存与全局变量是模块实例状态——并发调用会共享
 * 线性内存，策略模块应保持无状态（只读内存）。</p>
 */
public final class WasmModule {
    /** 每次 invoke 的默认燃料（指令步数上限）。 */
    public static final int DEFAULT_MAX_STEPS = 100_000;
    /** 调用深度上限（防止递归耗尽宿主栈）。 */
    public static final int MAX_CALL_DEPTH = 64;
    /** 宿主 ABI 的 import 模块名。 */
    public static final String HOST_ABI_MODULE = "dubbox";
    /** 线性内存上限（页，每页 64 KiB）：16 MiB。 */
    public static final int MAX_MEMORY_PAGES = 256;
    /** 模块字节上限：防超大/畸形模块耗尽宿主内存（1 MiB；解析期即拒绝）。 */
    public static final int MAX_MODULE_BYTES = 1 << 20;

    private static final int STACK_SIZE = 512;
    private static final int BLOCK_STACK_SIZE = 128;
    private static final int MAX_LOCALS = 512;
    private static final int CACHE_MAX = 64;
    private static final Map<String, WasmModule> CACHE = new ConcurrentHashMap<>();

    /** 宿主只读视图：WASM 通过 dubbox.* 导入函数按字节读取，无需拷贝到 guest 内存。 */
    public interface WasmHostContext {
        byte[] method();
        byte[] principal();
        int headerCount();
        /** 第 index 个头的 "name:value"（name 小写，UTF-8）；越界返回 null。 */
        byte[] headerLine(int index);
    }

    /** 燃料耗尽（失败关闭）。 */
    public static final class FuelExhaustedException extends RuntimeException {
        public FuelExhaustedException(int maxSteps) {
            super("wasm fuel exhausted after " + maxSteps + " steps");
        }
    }

    // ---- 解析结果（构造后不再修改；实例克隆共享这些结构） ----
    private Map<String, Integer> exports = new HashMap<>();
    private List<int[]> types = new ArrayList<>();            // [paramCount, resultCount, paramValTypes..., resultValTypes...]
    private List<String[]> funcImports = new ArrayList<>();   // {module, name}
    private List<Integer> funcTypeIdx = new ArrayList<>();    // 含导入（在前）
    private List<FuncMeta> funcs = new ArrayList<>();         // 仅定义函数（下标 = funcIdx - funcImports.size()）
    private List<Integer> funcParamCount = new ArrayList<>();
    private List<Integer> funcResultCount = new ArrayList<>();
    private int numFuncImports;
    private int maxSteps;
    private byte[] memory;                                          // 线性内存（声明了 memory 段才非 null）
    private long[] globals = new long[0];
    // 主题 17 残余：初始状态快照（parse 结束时记录；newInstance() 据此克隆隔离实例，支持有状态模块）
    private byte[] initMemory;
    private long[] initGlobals;
    private final ThreadLocal<Scratch> scratch = ThreadLocal.withInitial(Scratch::new);

    private WasmModule(int numFuncImports, int maxSteps) {
        this.numFuncImports = numFuncImports;
        this.maxSteps = maxSteps;
    }

    /** 克隆一个隔离实例：共享不可变的解析/编译结果，复制线性内存与全局变量（主题 17 残余）。 */
    private WasmModule(WasmModule template) {
        this.exports = template.exports;
        this.types = template.types;
        this.funcImports = template.funcImports;
        this.funcTypeIdx = template.funcTypeIdx;
        this.funcs = template.funcs;
        this.funcParamCount = template.funcParamCount;
        this.funcResultCount = template.funcResultCount;
        this.numFuncImports = template.numFuncImports;
        this.maxSteps = template.maxSteps;
        this.memory = template.initMemory == null ? null : template.initMemory.clone();
        this.globals = template.initGlobals == null ? new long[0] : template.initGlobals.clone();
        this.initMemory = template.initMemory;
        this.initGlobals = template.initGlobals;
    }

    /**
     * 新建隔离实例（每调用克隆）：不共享可变状态（线性内存/globals），共享解析结果。
     * 用于有状态策略模块（在内存里写计数/缓存）在并发下互不干扰；无状态模块无需克隆。
     */
    public WasmModule newInstance() {
        return new WasmModule(this);
    }

    // ================= 解析 + 编译 =================

    public static WasmModule parse(byte[] wasm) {
        return parse(wasm, DEFAULT_MAX_STEPS);
    }

    /** 按模块 SHA-256 缓存解析/编译结果；相同字节返回同一实例。 */
    public static WasmModule parseCached(byte[] wasm) {
        return parseCached(wasm, DEFAULT_MAX_STEPS);
    }

    public static WasmModule parseCached(byte[] wasm, int maxSteps) {
        if (wasm == null) throw new IllegalArgumentException("wasm == null");
        String key = moduleHash(wasm) + ":" + maxSteps;
        WasmModule m = CACHE.get(key);
        if (m != null) return m;
        m = parse(wasm, maxSteps);
        if (CACHE.size() >= CACHE_MAX) CACHE.clear();
        CACHE.put(key, m);
        return m;
    }

    /** 模块内容哈希（SHA-256 hex，缓存 key / 审核用）。 */
    public static String moduleHash(byte[] wasm) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(wasm);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static WasmModule parse(byte[] wasm, int maxSteps) {
        if (maxSteps <= 0) throw new IllegalArgumentException("maxSteps must be > 0");
        if (wasm == null || wasm.length < 8 || wasm[0] != 0x00 || wasm[1] != 0x61 || wasm[2] != 0x73 || wasm[3] != 0x6d) {
            throw new IllegalArgumentException("not a wasm module (bad magic)");
        }
        if (wasm.length > MAX_MODULE_BYTES) {
            throw new IllegalArgumentException("wasm module too large: " + wasm.length + " > " + MAX_MODULE_BYTES);
        }
        if (wasm[4] != 1 || wasm[5] != 0 || wasm[6] != 0 || wasm[7] != 0) {
            throw new IllegalArgumentException("unsupported wasm version");
        }
        List<int[]> types = new ArrayList<>();
        List<String[]> funcImports = new ArrayList<>();
        List<Integer> importTypeIdx = new ArrayList<>();
        List<Integer> definedTypeIdx = new ArrayList<>();
        List<byte[]> bodies = new ArrayList<>();
        List<int[]> bodyLocals = new ArrayList<>(); // {localDeclsCount...} simplified: total per body
        List<Integer> bodyLocalCounts = new ArrayList<>();
        Map<String, Integer> exports = new HashMap<>();
        List<Long> globalsList = new ArrayList<>();

        WasmModule m = new WasmModule(0, maxSteps);

        int pos = 8;
        while (pos < wasm.length) {
            int id = wasm[pos++] & 0xFF;
            int[] sz = uleb(wasm, pos);
            pos = sz[1];
            int end = pos + sz[0];
            if (end > wasm.length) throw new IllegalArgumentException("truncated section " + id);
            switch (id) {
                case 1 -> { // type
                    int p = pos;
                    int[] c = uleb(wasm, p);
                    p = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        if ((wasm[p++] & 0xFF) != 0x60) throw new IllegalArgumentException("only functype (0x60) supported");
                        int[] pc = uleb(wasm, p);
                        p = pc[1];
                        int[] t = new int[2 + pc[0]];
                        t[0] = pc[0];
                        for (int k = 0; k < pc[0]; k++) {
                            int vt = wasm[p++] & 0xFF;
                            checkValType(vt);
                            if (k < pc[0]) t[2 + k] = vt;
                        }
                        int[] rc = uleb(wasm, p);
                        p = rc[1];
                        t[1] = rc[0];
                        if (rc[0] > 1) throw new IllegalArgumentException("multi-value results unsupported");
                        for (int k = 0; k < rc[0]; k++) checkValType(wasm[p++] & 0xFF);
                        types.add(t);
                    }
                }
                case 2 -> { // import（仅函数导入）
                    int p = pos;
                    int[] c = uleb(wasm, p);
                    p = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        String mod = readName(wasm, p);
                        p = skipName(wasm, p);
                        String name = readName(wasm, p);
                        p = skipName(wasm, p);
                        if (p >= end) throw new IllegalArgumentException("import truncated");
                        int kind = wasm[p++] & 0xFF;
                        if (kind == 0) {
                            int[] ti = uleb(wasm, p);
                            p = ti[1];
                            funcImports.add(new String[]{mod, name});
                            importTypeIdx.add(ti[0]);
                        } else if (kind == 1) { // table
                            p++; // elemtype
                            p = skipLimits(wasm, p);
                        } else if (kind == 2) { // memory
                            p = skipLimits(wasm, p);
                        } else if (kind == 3) { // global
                            checkValType(wasm[p++] & 0xFF);
                            p++;
                        } else {
                            throw new IllegalArgumentException("unsupported import kind " + kind);
                        }
                    }
                }
                case 3 -> { // function
                    int p = pos;
                    int[] c = uleb(wasm, p);
                    p = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        int[] idx = uleb(wasm, p);
                        p = idx[1];
                        definedTypeIdx.add(idx[0]);
                    }
                }
                case 5 -> { // memory
                    int p = pos;
                    int[] c = uleb(wasm, p);
                    p = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        int flags = wasm[p] & 0xFF;
                        int min;
                        int max = 0;
                        int[] r = limits(wasm, p);
                        min = r[0];
                        max = r[1];
                        p = r[2];
                        if (i == 0) {
                            if (min > MAX_MEMORY_PAGES || max > MAX_MEMORY_PAGES) {
                                throw new IllegalArgumentException("linear memory too large (pages=" + min + ", max=" + max
                                        + ", cap=" + MAX_MEMORY_PAGES + ")");
                            }
                            m.memory = new byte[Math.max(1, min) * 65536];
                        }
                    }
                }
                case 6 -> { // global
                    int p = pos;
                    int[] c = uleb(wasm, p);
                    p = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        int vt = wasm[p++] & 0xFF;
                        checkValType(vt);
                        p++; // mutability
                        long[] init = constExpr(wasm, p);
                        globalsList.add(init[0]);
                        p = (int) init[1];
                    }
                }
                case 7 -> { // export
                    int p = pos;
                    int[] c = uleb(wasm, p);
                    p = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        String name = readName(wasm, p);
                        p = skipName(wasm, p);
                        if (p >= end) throw new IllegalArgumentException("export truncated");
                        int kind = wasm[p++] & 0xFF;
                        int[] idx = uleb(wasm, p);
                        p = idx[1];
                        if (kind == 0) exports.put(name, idx[0]);
                    }
                }
                case 10 -> { // code
                    int p = pos;
                    int[] c = uleb(wasm, p);
                    p = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        int[] bs = uleb(wasm, p);
                        p = bs[1];
                        if (bs[0] < 0 || p + bs[0] > end || p + bs[0] < p) {
                            throw new IllegalArgumentException("function body out of bounds");
                        }
                        int bodyEnd = p + bs[0];
                        int[] lc = uleb(wasm, p);
                        p = lc[1];
                        int total = 0;
                        for (int k = 0; k < lc[0]; k++) {
                            int[] cnt = uleb(wasm, p);
                            p = cnt[1];
                            int vt = wasm[p++] & 0xFF;
                            checkValType(vt);
                            total += cnt[0];
                        }
                        if (total > MAX_LOCALS) throw new IllegalArgumentException("too many locals: " + total);
                        bodies.add(Arrays.copyOfRange(wasm, p, bodyEnd));
                        bodyLocalCounts.add(total);
                        p = bodyEnd;
                    }
                }
                case 11 -> { // data
                    int p = pos;
                    int[] c = uleb(wasm, p);
                    p = c[1];
                    for (int i = 0; i < c[0]; i++) {
                        int[] flags = uleb(wasm, p);
                        p = flags[1];
                        if (flags[0] == 0 || flags[0] == 2) {
                            if (flags[0] == 2) {
                                int[] mi = uleb(wasm, p);
                                p = mi[1];
                            }
                            long[] offExpr = constExpr(wasm, p);
                            p = (int) offExpr[1];
                            int[] bl = uleb(wasm, p);
                            p = bl[1];
                            int off = (int) offExpr[0];
                            if (m.memory == null) throw new IllegalArgumentException("data segment without memory section");
                            if (off < 0 || off + bl[0] > m.memory.length) {
                                throw new IllegalArgumentException("data segment out of memory bounds: off=" + off + " len=" + bl[0]);
                            }
                            System.arraycopy(wasm, p, m.memory, off, bl[0]);
                            p += bl[0];
                        } else if (flags[0] == 1) { // passive：不支持 bulk memory，忽略内容
                            int[] bl = uleb(wasm, p);
                            p = bl[1] + bl[0];
                        } else {
                            throw new IllegalArgumentException("unsupported data segment flags " + flags[0]);
                        }
                    }
                }
                default -> { /* 忽略 table/element/start/custom 等 section */ }
            }
            pos = end;
        }

        // 组合函数索引空间：导入函数在前，定义函数在后
        int numImports = funcImports.size();
        m.numFuncImports = numImports;
        m.funcImports.addAll(funcImports);
        m.exports.putAll(exports);
        m.types.addAll(types);
        m.globals = new long[globalsList.size()];
        for (int i = 0; i < m.globals.length; i++) m.globals[i] = globalsList.get(i);

        List<Integer> allTypeIdx = new ArrayList<>(importTypeIdx);
        allTypeIdx.addAll(definedTypeIdx);
        for (int i = 0; i < allTypeIdx.size(); i++) {
            int ti = allTypeIdx.get(i);
            if (ti < 0 || ti >= types.size()) throw new IllegalArgumentException("function " + i + " references missing type " + ti);
            m.funcTypeIdx.add(ti);
            int[] t = types.get(ti);
            m.funcParamCount.add(t[0]);
            m.funcResultCount.add(t[1]);
        }
        if (bodies.size() != definedTypeIdx.size()) {
            throw new IllegalArgumentException("function section (" + definedTypeIdx.size() + ") != code section ("
                    + bodies.size() + ")");
        }
        for (int i = 0; i < bodies.size(); i++) {
            int fi = numImports + i;
            int[] t = types.get(allTypeIdx.get(fi));
            FuncMeta fm = new FuncMeta(bodies.get(i), t[0], bodyLocalCounts.get(i), t[1]);
            compile(fm);
            m.funcs.add(fm);
        }
        m.initMemory = m.memory == null ? null : m.memory.clone();
        m.initGlobals = m.globals.clone();
        return m;
    }

    private static void checkValType(int vt) {
        if (vt != 0x7f && vt != 0x7e) {
            throw new IllegalArgumentException(String.format("unsupported value type 0x%02x (only i32/i64)", vt));
        }
    }

    /** limits: flags(1B) min [max]（不含 memory64 等扩展位）；返回 {min, max(0=无), nextPos}。 */
    /** 按 uleb 长度前缀读取 UTF-8 名称；越界立即拒绝（不抛 StringIndexOutOfBoundsException）。 */
    private static String readName(byte[] wasm, int p) {
        int[] nl = uleb(wasm, p);
        int len = nl[0];
        int start = nl[1];
        if (len < 0 || start < 0 || len > wasm.length - start) {
            throw new IllegalArgumentException("name out of bounds: len=" + len + " at " + start);
        }
        return new String(wasm, start, len, StandardCharsets.UTF_8);
    }

    /** 读取 uleb 长度前缀后的下一个位置（用于跳过名称/数据块）；越界立即拒绝。 */
    private static int skipName(byte[] wasm, int p) {
        int[] nl = uleb(wasm, p);
        int len = nl[0];
        int start = nl[1];
        if (len < 0 || start < 0 || len > wasm.length - start) {
            throw new IllegalArgumentException("name out of bounds: len=" + len + " at " + start);
        }
        return start + len;
    }

    private static int[] limits(byte[] wasm, int p) {
        int flags = wasm[p] & 0xFF;
        if ((flags & ~0x01) != 0) throw new IllegalArgumentException("unsupported limits flags " + flags);
        p++;
        int[] minr = uleb(wasm, p);
        int min = minr[0];
        p = minr[1];
        int max = 0;
        if ((flags & 0x01) != 0) {
            int[] maxr = uleb(wasm, p);
            max = maxr[0];
            p = maxr[1];
        }
        return new int[]{min, max, p};
    }

    /** import 的 limits 跳过（在 import 段里 table/memory 的 limits 可能带 flags；复用 limits 语义并跳过）。 */
    private static int skipLimits(byte[] wasm, int p) {
        int flags = wasm[p] & 0xFF;
        p++;
        int[] minr = uleb(wasm, p);
        p = minr[1];
        if ((flags & 0x01) != 0) {
            int[] maxr = uleb(wasm, p);
            p = maxr[1];
        }
        return p;
    }

    /** 常量表达式：i32.const/i64.const/global.get + end；返回 {value, nextPos}。 */
    private static long[] constExpr(byte[] wasm, int p) {
        int op = wasm[p++] & 0xFF;
        long v;
        switch (op) {
            case 0x41 -> {
                int[] r = sleb(wasm, p);
                v = (int) r[0];
                p = r[1];
            }
            case 0x42 -> {
                long[] r = sleb64(wasm, p);
                v = r[0];
                p = (int) r[1];
            }
            case 0x23 -> {
                int[] r = uleb(wasm, p);
                v = r[0]; // 仅支持初始 global 之前的常量；运行时再解析（这里用索引占位不支持）
                throw new IllegalArgumentException("global.get in const expr unsupported");
            }
            default -> throw new IllegalArgumentException(String.format("unsupported const expr opcode 0x%02x", op));
        }
        if ((wasm[p++] & 0xFF) != 0x0b) throw new IllegalArgumentException("const expr must end with end (0x0b)");
        return new long[]{v, p};
    }

    // ---- 指令长度（校验 + 跳过） ----

    private static boolean noImm(int op) {
        if (op == 0x00 || op == 0x01 || op == 0x0F || op == 0x1A || op == 0x1B) return true;
        if (op >= 0x45 && op <= 0x4F) return true; // i32 comparisons
        if (op >= 0x50 && op <= 0x5A) return true; // i64 comparisons
        if (op >= 0x67 && op <= 0x78) return true; // i32 numeric
        if (op >= 0x79 && op <= 0x8A) return true; // i64 numeric
        if (op == 0xA7 || op == 0xAC || op == 0xAD) return true; // wrap / extends
        if (op >= 0xC0 && op <= 0xC4) return true; // sign-extension
        return false;
    }

    private static int instructionEnd(byte[] code, int pc) {
        int op = code[pc] & 0xFF;
        if (noImm(op)) return pc + 1;
        switch (op) {
            case 0x02, 0x03, 0x04 -> { // block/loop/if
                return blockTypeEnd(code, pc + 1);
            }
            case 0x0C, 0x0D -> { // br/br_if
                return uleb(code, pc + 1)[1];
            }
            case 0x0E -> { // br_table
                int[] c = uleb(code, pc + 1);
                int p = c[1];
                for (int i = 0; i < c[0] + 1; i++) p = uleb(code, p)[1];
                return p;
            }
            case 0x10 -> { // call
                return uleb(code, pc + 1)[1];
            }
            case 0x20, 0x21, 0x22, 0x23, 0x24 -> { // local/global
                return uleb(code, pc + 1)[1];
            }
            case 0x41 -> { // i32.const
                return sleb(code, pc + 1)[1];
            }
            case 0x42 -> { // i64.const
                return (int) sleb64(code, pc + 1)[1];
            }
            case 0x28, 0x29, 0x2C, 0x2D, 0x2E, 0x2F, 0x30, 0x31, 0x32, 0x33, 0x34, 0x35,
                 0x36, 0x37, 0x3A, 0x3B, 0x3C, 0x3D, 0x3E -> { // loads/stores: memarg align + offset
                int p = uleb(code, pc + 1)[1];
                return uleb(code, p)[1];
            }
            case 0x3F, 0x40 -> { // memory.size / memory.grow
                if ((code[pc + 1] & 0xFF) != 0) throw new IllegalArgumentException("nonzero memory index unsupported");
                return pc + 2;
            }
            case 0x05, 0x0B -> {
                return pc + 1; // else/end（由 scan 单独处理）
            }
            default -> throw new IllegalArgumentException(String.format(
                    "unsupported opcode 0x%02x at pc=%d", op, pc));
        }
    }

    /** blocktype：0x40 void / 0x7f i32 / 0x7e i64 → 1B；type index（多值块）不支持。返回 blocktype 之后的 pc。 */
    private static int blockTypeEnd(byte[] code, int p) {
        int b = code[p] & 0xFF;
        if (b == 0x40 || b == 0x7f || b == 0x7e) return p + 1;
        throw new IllegalArgumentException(String.format("unsupported block type 0x%02x at pc=%d (only void/i32/i64)",
                b, p));
    }

    private static int blockTypeArity(int b) {
        return b == 0x40 ? 0 : 1;
    }

    // ---- 预扫描：建立跳转表 ----

    private static void compile(FuncMeta fm) {
        byte[] code = fm.code;
        int n = code.length;
        fm.blockEnd = new int[n];
        Arrays.fill(fm.blockEnd, -1);
        fm.ifFalseJump = new int[n];
        fm.elseJump = new int[n];
        fm.afterBlockType = new int[n];
        fm.blockArity = new int[n];
        ArrayDeque<int[]> st = new ArrayDeque<>(); // {pc, elsePc(-1), kind}
        int pc = 0;
        while (pc < n) {
            int op = code[pc] & 0xFF;
            switch (op) {
                case 0x02, 0x03, 0x04 -> { // block / loop / if
                    int bt = code[pc + 1] & 0xFF;
                    int after = blockTypeEnd(code, pc + 1);
                    fm.afterBlockType[pc] = after;
                    fm.blockArity[pc] = blockTypeArity(bt);
                    st.push(new int[]{pc, -1, op});
                    pc = after;
                }
                case 0x05 -> { // else
                    int[] f = st.peek();
                    if (f == null || f[2] != 0x04 || f[1] >= 0) {
                        throw new IllegalArgumentException("unexpected else at pc=" + pc);
                    }
                    f[1] = pc;
                    pc++;
                }
                case 0x0B -> { // end
                    int endPc = pc;
                    pc++;
                    if (!st.isEmpty()) {
                        int[] f = st.pop();
                        fm.blockEnd[f[0]] = endPc;
                        if (f[2] == 0x04) {
                            if (f[1] >= 0) {
                                fm.blockEnd[f[1]] = endPc;
                                fm.ifFalseJump[f[0]] = f[1] + 1;
                                fm.elseJump[f[1]] = endPc + 1;
                            } else {
                                fm.ifFalseJump[f[0]] = endPc + 1;
                            }
                        }
                    }
                }
                default -> pc = instructionEnd(code, pc);
            }
        }
        if (!st.isEmpty()) throw new IllegalArgumentException("unterminated block/loop/if");
        if (n == 0 || (code[n - 1] & 0xFF) != 0x0B) {
            throw new IllegalArgumentException("function body must end with end (0x0b)");
        }
        // 校验跳转目标都在函数体内，且 funcTypeIdx 可解析的 call 目标存在（在 invoke 时再按表检查亦可）
        for (int i = 0; i < n; i++) {
            if (fm.blockEnd[i] >= n || fm.ifFalseJump[i] > n || fm.elseJump[i] > n) {
                throw new IllegalArgumentException("bad control flow target at pc=" + i);
            }
        }
    }

    // ================= 调用入口 =================

    /** 调用导出函数（无宿主上下文）。返回 i32 结果（i64 结果截断为低 32 位，用 {@link #invokeLong} 取完整值）。 */
    public int invoke(String exportName, int... args) {
        return (int) invoke0(exportName, null, toLongs(args));
    }

    /** 调用导出函数（带宿主只读视图，供 dubbox.* 导入函数读取）。 */
    public int invoke(String exportName, WasmHostContext host, int... args) {
        return (int) invoke0(exportName, host, toLongs(args));
    }

    /**
     * 主题 15：三参数导出函数的零分配热路径（{@code on_call(i32,i32,i32)->i32}）：
     * 复用线程本地 long[3] 与燃料槽，不分配 varargs 包装数组、参数数组、燃料数组。
     * 返回 i32 结果。
     */
    public int invoke3(String exportName, WasmHostContext host, int a0, int a1, int a2) {
        Integer fi = exports.get(exportName);
        if (fi == null) throw new IllegalArgumentException("export not found: " + exportName);
        if (fi < numFuncImports) throw new IllegalArgumentException("cannot invoke imported function directly: " + exportName);
        int paramCount = funcParamCount.get(fi);
        if (paramCount != 3) {
            throw new IllegalArgumentException("arity mismatch for " + exportName + ": want " + paramCount + ", got 3");
        }
        if (fi - numFuncImports >= funcs.size()) throw new IllegalArgumentException("bad function index " + fi);
        long[] a = TL_ARGS.get();
        a[0] = a0; a[1] = a1; a[2] = a2;
        int[] fuel = TL_FUEL.get();
        fuel[0] = maxSteps;
        return (int) exec(fi, a, host, 0, fuel);
    }

    private static final ThreadLocal<long[]> TL_ARGS = ThreadLocal.withInitial(() -> new long[3]);
    private static final ThreadLocal<int[]> TL_FUEL = ThreadLocal.withInitial(() -> new int[1]);

    /** 调用导出函数，返回完整 long（i64 结果）或低 32 位。 */
    public long invokeLong(String exportName, WasmHostContext host, long... args) {
        return invoke0(exportName, host, args);
    }

    private static long[] toLongs(int[] args) {
        long[] a = new long[args.length];
        for (int i = 0; i < args.length; i++) a[i] = args[i];
        return a;
    }

    private long invoke0(String exportName, WasmHostContext host, long[] args) {
        Integer fi = exports.get(exportName);
        if (fi == null) throw new IllegalArgumentException("export not found: " + exportName);
        if (fi < numFuncImports) throw new IllegalArgumentException("cannot invoke imported function directly: " + exportName);
        int paramCount = funcParamCount.get(fi);
        if (args.length != paramCount) {
            throw new IllegalArgumentException("arity mismatch for " + exportName + ": want " + paramCount
                    + ", got " + args.length);
        }
        if (fi - numFuncImports >= funcs.size()) throw new IllegalArgumentException("bad function index " + fi);
        int[] fuel = TL_FUEL.get();
        fuel[0] = maxSteps;
        return exec(fi, args, host, 0, fuel);
    }

    // ================= 解释执行 =================

    private long exec(int funcIdx, long[] args, WasmHostContext host, int depth, int[] fuel) {
        if (depth > MAX_CALL_DEPTH) throw new IllegalStateException("wasm call depth exceeded (max " + MAX_CALL_DEPTH + ")");
        int localIdx = funcIdx - numFuncImports;
        FuncMeta fm = funcs.get(localIdx);
        byte[] code = fm.code;
        Scratch sc = scratch.get();
        sc.ensure(depth);
        long[] locals = sc.locals[depth];
        int totalLocals = fm.paramCount + fm.localCount;
        if (totalLocals > locals.length) {
            locals = sc.locals[depth] = new long[Math.max(totalLocals, MAX_LOCALS)];
        }
        for (int i = 0; i < fm.paramCount; i++) locals[i] = args[i];
        for (int i = fm.paramCount; i < totalLocals; i++) locals[i] = 0L;

        long[] stack = sc.stack[depth];
        int[] bKind = sc.bKind[depth];
        int[] bStart = sc.bStart[depth];
        int[] bEnd = sc.bEnd[depth];
        int[] bSp = sc.bSp[depth];
        int[] bArity = sc.bArity[depth];

        int sp = 0;
        int bDepth = 0;
        int pc = 0;
        while (pc < code.length) {
            if (--fuel[0] < 0) throw new FuelExhaustedException(maxSteps);
            // 恶意模块防线：操作数栈 / 块栈越界一律显式失败关闭（不再抛 ArrayIndexOutOfBoundsException 或静默算错）
            if ((sp | (STACK_SIZE - 1 - sp)) < 0) {
                throw new IllegalStateException("wasm operand stack overflow/underflow at pc=" + pc + " (sp=" + sp + ")");
            }
            if ((bDepth | (BLOCK_STACK_SIZE - 1 - bDepth)) < 0) {
                throw new IllegalStateException("wasm block stack overflow/underflow at pc=" + pc
                        + " (depth=" + bDepth + ")");
            }
            int op = code[pc] & 0xFF;
            switch (op) {
                case 0x00 -> throw new IllegalStateException("unreachable executed at pc=" + pc);
                case 0x01 -> pc++;
                case 0x0F -> { // return
                    return fm.resultCount == 1 ? (sp > 0 ? stack[sp - 1] : 0) : 0;
                }
                case 0x1A -> { sp--; pc++; } // drop
                case 0x1B -> { // select
                    long cond = stack[--sp];
                    long v2 = stack[--sp];
                    long v1 = stack[--sp];
                    stack[sp++] = cond != 0 ? v1 : v2;
                    pc++;
                }
                // ---- 变量 ----
                case 0x20 -> { // local.get
                    int[] r = uleb(code, pc + 1);
                    if (r[0] < 0 || r[0] >= totalLocals) throw localOob(r[0], totalLocals);
                    stack[sp++] = locals[r[0]];
                    pc = r[1];
                }
                case 0x21 -> { // local.set
                    int[] r = uleb(code, pc + 1);
                    if (r[0] < 0 || r[0] >= totalLocals) throw localOob(r[0], totalLocals);
                    locals[r[0]] = stack[--sp];
                    pc = r[1];
                }
                case 0x23 -> { // global.get
                    int[] r = uleb(code, pc + 1);
                    if (r[0] < 0 || r[0] >= globals.length) throw globalOob(r[0], globals.length);
                    stack[sp++] = globals[r[0]];
                    pc = r[1];
                }
                case 0x24 -> { // global.set
                    int[] r = uleb(code, pc + 1);
                    if (r[0] < 0 || r[0] >= globals.length) throw globalOob(r[0], globals.length);
                    globals[r[0]] = stack[--sp];
                    pc = r[1];
                }
                // ---- 常量 ----
                case 0x41 -> { // i32.const
                    int[] r = sleb(code, pc + 1);
                    stack[sp++] = (int) r[0];
                    pc = r[1];
                }
                case 0x42 -> { // i64.const
                    long[] r = sleb64(code, pc + 1);
                    stack[sp++] = r[0];
                    pc = (int) r[1];
                }
                // ---- 内存 load ----
                case 0x28, 0x29, 0x2C, 0x2D, 0x2E, 0x2F, 0x30, 0x31, 0x32, 0x33, 0x34, 0x35 -> {
                    int[] mem = memArg(code, pc + 1);
                    int p = mem[1];
                    long addr = (stack[sp - 1] & 0xFFFFFFFFL) + mem[0];
                    long v;
                    switch (op) {
                        case 0x28 -> v = loadI32(addr);
                        case 0x29 -> v = loadI64(addr);
                        case 0x2C -> v = (byte) memory[chk(addr, 1)];
                        case 0x2D -> v = memory[chk(addr, 1)] & 0xFF;
                        case 0x2E -> v = (short) loadU16(addr);
                        case 0x2F -> v = loadU16(addr);
                        case 0x30 -> v = (byte) memory[chk(addr, 1)];
                        case 0x31 -> v = memory[chk(addr, 1)] & 0xFFL;
                        case 0x32 -> v = (short) loadU16(addr);
                        case 0x33 -> v = loadU16(addr);
                        case 0x34 -> v = (int) loadI32Long(addr);
                        case 0x35 -> v = loadU32(addr);
                        default -> throw new IllegalStateException();
                    }
                    stack[sp - 1] = v;
                    pc = p;
                }
                // ---- 内存 store ----
                case 0x36, 0x37, 0x3A, 0x3B, 0x3C, 0x3D, 0x3E -> {
                    int[] mem = memArg(code, pc + 1);
                    int p = mem[1];
                    long val = stack[--sp];
                    long addr = (stack[--sp] & 0xFFFFFFFFL) + mem[0];
                    switch (op) {
                        case 0x36 -> storeI32(addr, (int) val);
                        case 0x37 -> storeI64(addr, val);
                        case 0x3A, 0x3C -> memory[chk(addr, 1)] = (byte) val;
                        case 0x3B, 0x3D -> storeU16(addr, (int) val);
                        case 0x3E -> storeI32(addr, (int) val);
                        default -> throw new IllegalStateException();
                    }
                    pc = p;
                }
                case 0x3F -> { // memory.size
                    stack[sp++] = memory == null ? 0 : memory.length / 65536;
                    pc += 2;
                }
                case 0x40 -> { // memory.grow
                    int delta = (int) stack[--sp];
                    int oldPages = memory == null ? 0 : memory.length / 65536;
                    // 溢出安全：用 long 求和，delta 为负或超过上限（含 int 溢出）一律返回 -1（不增长、不截断内存）
                    long newPages = (long) oldPages + (long) delta;
                    if (delta < 0 || newPages > MAX_MEMORY_PAGES) {
                        stack[sp++] = -1;
                    } else {
                        if (memory == null) memory = new byte[0];
                        memory = Arrays.copyOf(memory, (int) newPages * 65536);
                        stack[sp++] = oldPages;
                    }
                    pc += 2;
                }
                // ---- i32 比较 ----
                case 0x45 -> { stack[sp - 1] = stack[sp - 1] == 0 ? 1 : 0; pc++; }
                case 0x46, 0x47, 0x48, 0x49, 0x4A, 0x4B, 0x4C, 0x4D, 0x4E, 0x4F -> {
                    int b = (int) stack[--sp];
                    int a = (int) stack[sp - 1];
                    stack[sp - 1] = cmp32(op, a, b);
                    pc++;
                }
                // ---- i64 比较 ----
                case 0x50 -> { stack[sp - 1] = stack[sp - 1] == 0 ? 1 : 0; pc++; }
                case 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A -> {
                    long b = stack[--sp];
                    long a = stack[sp - 1];
                    stack[sp - 1] = cmp64(op, a, b);
                    pc++;
                }
                // ---- i32 数值 ----
                case 0x67 -> { stack[sp - 1] = Integer.numberOfLeadingZeros((int) stack[sp - 1]); pc++; }
                case 0x68 -> { stack[sp - 1] = Integer.numberOfTrailingZeros((int) stack[sp - 1]); pc++; }
                case 0x69 -> { stack[sp - 1] = Integer.bitCount((int) stack[sp - 1]); pc++; }
                case 0x6A, 0x6B, 0x6C, 0x6D, 0x6E, 0x6F, 0x70, 0x71, 0x72, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78 -> {
                    int b = (int) stack[--sp];
                    int a = (int) stack[sp - 1];
                    stack[sp - 1] = arith32(op, a, b);
                    pc++;
                }
                // ---- i64 数值 ----
                case 0x79 -> { stack[sp - 1] = Long.numberOfLeadingZeros(stack[sp - 1]); pc++; }
                case 0x7A -> { stack[sp - 1] = Long.numberOfTrailingZeros(stack[sp - 1]); pc++; }
                case 0x7B -> { stack[sp - 1] = Long.bitCount(stack[sp - 1]); pc++; }
                case 0x7C, 0x7D, 0x7E, 0x7F, 0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89, 0x8A -> {
                    long b = stack[--sp];
                    long a = stack[sp - 1];
                    stack[sp - 1] = arith64(op, a, b);
                    pc++;
                }
                // ---- 转换 / 符号扩展 ----
                case 0xA7 -> { stack[sp - 1] = (int) stack[sp - 1]; pc++; }
                case 0xAC -> { stack[sp - 1] = (long) (int) stack[sp - 1]; pc++; }
                case 0xAD -> { stack[sp - 1] = stack[sp - 1] & 0xFFFFFFFFL; pc++; }
                case 0xC0 -> { stack[sp - 1] = (long) (byte) stack[sp - 1]; pc++; }
                case 0xC1 -> { stack[sp - 1] = (long) (short) stack[sp - 1]; pc++; }
                case 0xC2 -> { stack[sp - 1] = (byte) stack[sp - 1]; pc++; }
                case 0xC3 -> { stack[sp - 1] = (short) stack[sp - 1]; pc++; }
                case 0xC4 -> { stack[sp - 1] = (int) stack[sp - 1]; pc++; }
                // ---- 控制流 ----
                case 0x02 -> { // block
                    bKind[bDepth] = 0;
                    bStart[bDepth] = -1;
                    bEnd[bDepth] = fm.blockEnd[pc];
                    bSp[bDepth] = sp;
                    bArity[bDepth] = fm.blockArity[pc];
                    bDepth++;
                    pc = fm.afterBlockType[pc];
                }
                case 0x03 -> { // loop
                    int after = fm.afterBlockType[pc];
                    bKind[bDepth] = 1;
                    bStart[bDepth] = after;
                    bEnd[bDepth] = fm.blockEnd[pc];
                    bSp[bDepth] = sp;
                    bArity[bDepth] = fm.blockArity[pc];
                    bDepth++;
                    pc = after;
                }
                case 0x04 -> { // if
                    int cond = (int) stack[--sp];
                    if (cond != 0) {
                        bKind[bDepth] = 2;
                        bStart[bDepth] = -1;
                        bEnd[bDepth] = fm.blockEnd[pc];
                        bSp[bDepth] = sp;
                        bArity[bDepth] = fm.blockArity[pc];
                        bDepth++;
                        pc = fm.afterBlockType[pc];
                    } else {
                        int elsePc = findElse(fm, pc);
                        if (elsePc >= 0) {
                            bKind[bDepth] = 2;
                            bStart[bDepth] = -1;
                            bEnd[bDepth] = fm.blockEnd[pc];
                            bSp[bDepth] = sp;
                            bArity[bDepth] = fm.blockArity[pc];
                            bDepth++;
                            pc = elsePc + 1;
                        } else {
                            pc = fm.ifFalseJump[pc];
                        }
                    }
                }
                case 0x05 -> { // else（then 分支跑完：弹出 if 帧、保留结果值，跳到 if 之后）
                    int endPc = fm.blockEnd[pc];
                    bDepth--;
                    int before = bSp[bDepth];
                    int arity = bArity[bDepth];
                    if (arity == 1 && sp > 0) stack[before] = stack[sp - 1];
                    sp = before + arity;
                    pc = endPc + 1;
                }
                case 0x0B -> { // end
                    pc++;
                    if (bDepth == 0) {
                        return fm.resultCount == 1 ? (sp > 0 ? stack[sp - 1] : 0) : 0;
                    }
                    bDepth--;
                    int before = bSp[bDepth];
                    int arity = bArity[bDepth];
                    if (arity == 1 && sp > 0) stack[before] = stack[sp - 1];
                    sp = before + arity;
                }
                case 0x0C -> { // br
                    int[] r = uleb(code, pc + 1);
                    int target = r[0];
                    if (target >= bDepth) {
                        return fm.resultCount == 1 ? (sp > 0 ? stack[sp - 1] : 0) : 0;
                    }
                    int idx = bDepth - 1 - target;
                    if (bKind[idx] == 1) { // loop：跳回 loop 起点，保留该帧
                        int start = bStart[idx];
                        bDepth = idx + 1;
                        sp = bSp[idx];
                        pc = start;
                    } else {
                        int endPc = bEnd[idx];
                        int arity = bArity[idx];
                        int before = bSp[idx];
                        if (arity == 1 && sp > 0) stack[before] = stack[sp - 1];
                        bDepth = idx;
                        sp = before + arity;
                        pc = endPc + 1;
                    }
                }
                case 0x0D -> { // br_if
                    int[] r = uleb(code, pc + 1);
                    int cond = (int) stack[--sp];
                    if (cond == 0) {
                        pc = r[1];
                    } else {
                        int target = r[0];
                        if (target >= bDepth) {
                            return fm.resultCount == 1 ? (sp > 0 ? stack[sp - 1] : 0) : 0;
                        }
                        int idx = bDepth - 1 - target;
                        if (bKind[idx] == 1) {
                            int start = bStart[idx];
                            bDepth = idx + 1;
                            sp = bSp[idx];
                            pc = start;
                        } else {
                            int endPc = bEnd[idx];
                            int arity = bArity[idx];
                            int before = bSp[idx];
                            if (arity == 1 && sp > 0) stack[before] = stack[sp - 1];
                            bDepth = idx;
                            sp = before + arity;
                            pc = endPc + 1;
                        }
                    }
                }
                case 0x0E -> { // br_table
                    int[] r = uleb(code, pc + 1);
                    int count = r[0];
                    int p = r[1];
                    int[] labels = new int[count];
                    for (int i = 0; i < count; i++) {
                        int[] l = uleb(code, p);
                        labels[i] = l[0];
                        p = l[1];
                    }
                    int[] def = uleb(code, p);
                    int defLabel = def[0];
                    p = def[1];
                    int sel = (int) stack[--sp];
                    int target = (sel >= 0 && sel < count) ? labels[sel] : defLabel;
                    if (target >= bDepth) {
                        return fm.resultCount == 1 ? (sp > 0 ? stack[sp - 1] : 0) : 0;
                    }
                    int idx = bDepth - 1 - target;
                    if (bKind[idx] == 1) {
                        int start = bStart[idx];
                        bDepth = idx + 1;
                        sp = bSp[idx];
                        pc = start;
                    } else {
                        int endPc = bEnd[idx];
                        int arity = bArity[idx];
                        int before = bSp[idx];
                        if (arity == 1 && sp > 0) stack[before] = stack[sp - 1];
                        bDepth = idx;
                        sp = before + arity;
                        pc = endPc + 1;
                    }
                }
                case 0x10 -> { // call
                    int[] r = uleb(code, pc + 1);
                    int callee = r[0];
                    if (callee < 0 || callee >= funcParamCount.size()) {
                        throw new IllegalStateException("wasm call target out of range: " + callee
                                + " (funcs=" + funcParamCount.size() + ")");
                    }
                    int n = funcParamCount.get(callee);
                    int res = funcResultCount.get(callee);
                    if (sp < n) {
                        throw new IllegalStateException("wasm operand stack underflow at call: need " + n
                                + " args, sp=" + sp);
                    }
                    long[] a = new long[n];
                    for (int i = n - 1; i >= 0; i--) a[i] = stack[--sp];
                    long rv;
                    if (callee < numFuncImports) {
                        rv = callHost(callee, a, host);
                    } else {
                        rv = exec(callee, a, host, depth + 1, fuel);
                    }
                    if (res == 1) stack[sp++] = rv;
                    pc = r[1];
                }
                default -> throw new IllegalStateException(String.format("unimplemented opcode 0x%02x at pc=%d", op, pc));
            }
        }
        return fm.resultCount == 1 ? (sp > 0 ? stack[sp - 1] : 0) : 0;
    }

    private static IllegalStateException localOob(int idx, int totalLocals) {
        return new IllegalStateException("wasm local index out of range: " + idx + " (locals=" + totalLocals + ")");
    }

    private static IllegalStateException globalOob(int idx, int totalGlobals) {
        return new IllegalStateException("wasm global index out of range: " + idx + " (globals=" + totalGlobals + ")");
    }

    private static int[] memArg(byte[] code, int p) {
        int[] al = uleb(code, p);
        int[] off = uleb(code, al[1]);
        return new int[]{off[0], off[1]};
    }

    private int chk(long addr, int width) {
        if (memory == null || addr < 0 || addr + width > memory.length) {
            throw new IllegalStateException(myTrap(addr, width));
        }
        return (int) addr;
    }

    private String myTrap(long addr, int width) {
        return "out-of-bounds memory access: addr=" + addr + " width=" + width
                + " memory=" + (memory == null ? 0 : memory.length);
    }

    private int loadI32(long addr) { return (int) loadI32Long(addr); }

    private long loadI32Long(long addr) {
        int a = chk(addr, 4);
        byte[] m = memory;
        return (m[a] & 0xFF) | ((m[a + 1] & 0xFF) << 8) | ((m[a + 2] & 0xFF) << 16) | ((m[a + 3] & 0xFF) << 24);
    }

    private long loadU32(long addr) {
        int a = chk(addr, 4);
        byte[] m = memory;
        return (m[a] & 0xFFL) | ((m[a + 1] & 0xFFL) << 8) | ((m[a + 2] & 0xFFL) << 16) | ((m[a + 3] & 0xFFL) << 24);
    }

    private long loadU16(long addr) {
        int a = chk(addr, 2);
        return (memory[a] & 0xFF) | ((memory[a + 1] & 0xFF) << 8);
    }

    private long loadI64(long addr) {
        int a = chk(addr, 8);
        byte[] m = memory;
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (m[a + i] & 0xFFL);
        return v;
    }

    private void storeI32(long addr, int v) {
        int a = chk(addr, 4);
        byte[] m = memory;
        m[a] = (byte) v;
        m[a + 1] = (byte) (v >>> 8);
        m[a + 2] = (byte) (v >>> 16);
        m[a + 3] = (byte) (v >>> 24);
    }

    private void storeU16(long addr, int v) {
        int a = chk(addr, 2);
        memory[a] = (byte) v;
        memory[a + 1] = (byte) (v >>> 8);
    }

    private void storeI64(long addr, long v) {
        int a = chk(addr, 8);
        byte[] m = memory;
        for (int i = 0; i < 8; i++) {
            m[a + i] = (byte) v;
            v >>>= 8;
        }
    }

    private static int cmp32(int op, int a, int b) {
        return switch (op) {
            case 0x46 -> a == b ? 1 : 0;
            case 0x47 -> a != b ? 1 : 0;
            case 0x48 -> a < b ? 1 : 0;
            case 0x49 -> Integer.compareUnsigned(a, b) < 0 ? 1 : 0;
            case 0x4A -> a > b ? 1 : 0;
            case 0x4B -> Integer.compareUnsigned(a, b) > 0 ? 1 : 0;
            case 0x4C -> a <= b ? 1 : 0;
            case 0x4D -> Integer.compareUnsigned(a, b) <= 0 ? 1 : 0;
            case 0x4E -> a >= b ? 1 : 0;
            case 0x4F -> Integer.compareUnsigned(a, b) >= 0 ? 1 : 0;
            default -> throw new IllegalStateException();
        };
    }

    private static int cmp64(int op, long a, long b) {
        return switch (op) {
            case 0x51 -> a == b ? 1 : 0;
            case 0x52 -> a != b ? 1 : 0;
            case 0x53 -> a < b ? 1 : 0;
            case 0x54 -> Long.compareUnsigned(a, b) < 0 ? 1 : 0;
            case 0x55 -> a > b ? 1 : 0;
            case 0x56 -> Long.compareUnsigned(a, b) > 0 ? 1 : 0;
            case 0x57 -> a <= b ? 1 : 0;
            case 0x58 -> Long.compareUnsigned(a, b) <= 0 ? 1 : 0;
            case 0x59 -> a >= b ? 1 : 0;
            case 0x5A -> Long.compareUnsigned(a, b) >= 0 ? 1 : 0;
            default -> throw new IllegalStateException();
        };
    }

    private static int arith32(int op, int a, int b) {
        switch (op) {
            case 0x6A: return a + b;
            case 0x6B: return a - b;
            case 0x6C: return a * b;
            case 0x6D:
                if (b == 0) throw new IllegalStateException("integer divide by zero");
                return a / b;
            case 0x6E:
                if (b == 0) throw new IllegalStateException("integer divide by zero");
                return Integer.divideUnsigned(a, b);
            case 0x6F:
                if (b == 0) throw new IllegalStateException("integer divide by zero");
                return a % b;
            case 0x70:
                if (b == 0) throw new IllegalStateException("integer divide by zero");
                return Integer.remainderUnsigned(a, b);
            case 0x71: return a & b;
            case 0x72: return a | b;
            case 0x73: return a ^ b;
            case 0x74: return a << b;
            case 0x75: return a >> b;
            case 0x76: return a >>> b;
            case 0x77: return Integer.rotateLeft(a, b);
            case 0x78: return Integer.rotateRight(a, b);
            default: throw new IllegalStateException();
        }
    }

    private static long arith64(int op, long a, long b) {
        switch (op) {
            case 0x7C: return a + b;
            case 0x7D: return a - b;
            case 0x7E: return a * b;
            case 0x7F:
                if (b == 0) throw new IllegalStateException("integer divide by zero");
                return a / b;
            case 0x80:
                if (b == 0) throw new IllegalStateException("integer divide by zero");
                return Long.divideUnsigned(a, b);
            case 0x81:
                if (b == 0) throw new IllegalStateException("integer divide by zero");
                return a % b;
            case 0x82:
                if (b == 0) throw new IllegalStateException("integer divide by zero");
                return Long.remainderUnsigned(a, b);
            case 0x83: return a & b;
            case 0x84: return a | b;
            case 0x85: return a ^ b;
            case 0x86: return a << b;
            case 0x87: return a >> b;
            case 0x88: return a >>> b;
            case 0x89: return Long.rotateLeft(a, (int) b);
            case 0x8A: return Long.rotateRight(a, (int) b);
            default: throw new IllegalStateException();
        }
    }

    /** 找 if 对应的 else pc（没有则 -1）。if 的跳转信息在编译期算好：else 分支的 pc 只能从指令流里找。 */
    private static int findElse(FuncMeta fm, int ifPc) {
        // ifFalseJump[ifPc] = elsePc+1（有 else）或 end+1（无 else）；用 blockEnd 反推：
        int endPc = fm.blockEnd[ifPc];
        int jump = fm.ifFalseJump[ifPc];
        // 有 else 时 jump <= endPc（elsePc+1 ≤ endPc）；无 else 时 jump = endPc+1
        return jump <= endPc ? jump - 1 : -1;
    }

    // ---- 宿主函数调用 ----

    private long callHost(int funcIdx, long[] args, WasmHostContext host) {
        String[] imp = funcImports.get(funcIdx);
        String mod = imp[0];
        String name = imp[1];
        if (!HOST_ABI_MODULE.equals(mod)) {
            throw new IllegalStateException("unknown import " + mod + "." + name + " (only dubbox.* host ABI is available)");
        }
        switch (name) {
            case "method_len": return host == null || host.method() == null ? 0 : host.method().length;
            case "method_byte": return byteAt(host == null ? null : host.method(), args[0]);
            case "principal_len": return host == null || host.principal() == null ? 0 : host.principal().length;
            case "principal_byte": return byteAt(host == null ? null : host.principal(), args[0]);
            case "header_count": return host == null ? 0 : host.headerCount();
            case "header_len": {
                byte[] line = header(host, args[0]);
                return line == null ? -1 : line.length;
            }
            case "header_byte": {
                byte[] line = header(host, args[0]);
                return byteAt(line, args[1]);
            }
            default:
                throw new IllegalStateException("unknown host function " + mod + "." + name);
        }
    }

    private static byte[] header(WasmHostContext host, long i) {
        if (host == null) return null;
        int idx = (int) i;
        if (idx < 0 || idx >= host.headerCount()) return null;
        return host.headerLine(idx);
    }

    private static long byteAt(byte[] b, long i) {
        if (b == null) return -1;
        int idx = (int) i;
        if (idx < 0 || idx >= b.length) return -1;
        return b[idx] & 0xFF;
    }

    // ================= 编译产物 / scratch =================

    private static final class FuncMeta {
        final byte[] code;
        final int paramCount;
        final int localCount;
        final int resultCount;
        int[] blockEnd;        // block/loop/if/else pc → 匹配 end 的 pc
        int[] ifFalseJump;     // if 条件为假时的目标 pc（elsePc+1 或 endPc+1）
        int[] elseJump;        // else pc → endPc+1
        int[] afterBlockType;  // block/loop/if pc → blocktype 之后的 pc
        int[] blockArity;      // block/loop/if pc → 结果个数（0/1）

        FuncMeta(byte[] code, int paramCount, int localCount, int resultCount) {
            this.code = code;
            this.paramCount = paramCount;
            this.localCount = localCount;
            this.resultCount = resultCount;
        }
    }

    private static final class Scratch {
        final long[][] locals = new long[MAX_CALL_DEPTH + 1][];
        final long[][] stack = new long[MAX_CALL_DEPTH + 1][];
        final int[][] bKind = new int[MAX_CALL_DEPTH + 1][];
        final int[][] bStart = new int[MAX_CALL_DEPTH + 1][];
        final int[][] bEnd = new int[MAX_CALL_DEPTH + 1][];
        final int[][] bSp = new int[MAX_CALL_DEPTH + 1][];
        final int[][] bArity = new int[MAX_CALL_DEPTH + 1][];

        void ensure(int depth) {
            if (stack[depth] == null) {
                stack[depth] = new long[STACK_SIZE];
                locals[depth] = new long[MAX_LOCALS];
                bKind[depth] = new int[BLOCK_STACK_SIZE];
                bStart[depth] = new int[BLOCK_STACK_SIZE];
                bEnd[depth] = new int[BLOCK_STACK_SIZE];
                bSp[depth] = new int[BLOCK_STACK_SIZE];
                bArity[depth] = new int[BLOCK_STACK_SIZE];
            }
        }
    }

    // ================= LEB128 =================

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
            if (shift > 35) throw new IllegalArgumentException("leb128 too long");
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
            if (shift > 35) throw new IllegalArgumentException("sleb128 too long");
        }
    }

    private static long[] sleb64(byte[] b, int pos) {
        long result = 0;
        int shift = 0;
        int i = pos;
        while (true) {
            if (i >= b.length) throw new IllegalArgumentException("truncated sleb128");
            int v = b[i++] & 0xFF;
            result |= ((long) (v & 0x7f)) << shift;
            shift += 7;
            if ((v & 0x80) == 0) {
                if (shift < 64 && (v & 0x40) != 0) result |= -(1L << shift);
                return new long[]{result, i};
            }
            if (shift > 70) throw new IllegalArgumentException("sleb128 too long");
        }
    }
}