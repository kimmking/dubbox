package dev.dubbox.wasm;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 主题 8 解释器扩展测试：block/loop/if/br/br_if/br_table/return、线性内存（load/store/data/memory.grow）、
 * i64、符号扩展、select、global、宿主只读 ABI（dubbox.* 导入）、燃料预算截断（死循环）、未知导入失败关闭、
 * 模块 SHA-256 缓存，以及真实 Rust（wasm32-unknown-unknown）策略模块互操作。
 */
class WasmExtendedTest {
    private static final int I32 = 0x7f;
    private static final int I64 = 0x7e;

    // ---- wasm 字节构造 ----

    private static byte[] bytes(int... b) {
        byte[] out = new byte[b.length];
        for (int i = 0; i < b.length; i++) out[i] = (byte) b[i];
        return out;
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    private static byte[] uleb(int v) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        do {
            int b = v & 0x7f;
            v >>>= 7;
            out.write(v != 0 ? b | 0x80 : b);
        } while (v != 0);
        return out.toByteArray();
    }

    private static byte[] sleb(int v) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean more = true;
        while (more) {
            int b = v & 0x7f;
            v >>= 7;
            if ((v == 0 && (b & 0x40) == 0) || (v == -1 && (b & 0x40) != 0)) more = false;
            else b |= 0x80;
            out.write(b);
        }
        return out.toByteArray();
    }

    private static byte[] lenPrefixed(byte[] s) {
        return concat(uleb(s.length), s);
    }

    private static byte[] section(int id, byte[] payload) {
        return concat(bytes(id), uleb(payload.length), payload);
    }

    /** parts = [pCount, pTypes..., rCount, rTypes...] */
    private static byte[] type(int... parts) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.write(0x60);
        int i = 0;
        int pc = parts[i++];
        p.writeBytes(uleb(pc));
        for (int k = 0; k < pc; k++) p.write(parts[i++]);
        int rc = parts[i++];
        p.writeBytes(uleb(rc));
        for (int k = 0; k < rc; k++) p.write(parts[i++]);
        return p.toByteArray();
    }

    private static byte[] typeSection(byte[]... ts) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(ts.length));
        for (byte[] t : ts) p.writeBytes(t);
        return section(1, p.toByteArray());
    }

    private static byte[] importFunc(String module, String name, int typeIdx) {
        return concat(lenPrefixed(ascii(module)), lenPrefixed(ascii(name)), bytes(0x00), uleb(typeIdx));
    }

    private static byte[] importSection(byte[]... entries) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(entries.length));
        for (byte[] e : entries) p.writeBytes(e);
        return section(2, p.toByteArray());
    }

    private static byte[] functionSection(int... typeIdxs) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(typeIdxs.length));
        for (int t : typeIdxs) p.writeBytes(uleb(t));
        return section(3, p.toByteArray());
    }

    private static byte[] memorySection(int minPages) {
        return section(5, concat(uleb(1), bytes(0x00), uleb(minPages)));
    }

    private static byte[] globalSection(int valType, boolean mutable, int init) {
        return section(6, concat(uleb(1), bytes(valType, mutable ? 0x01 : 0x00, 0x41), sleb(init), bytes(0x0b)));
    }

    private static byte[] exportEntry(String name, int kind, int idx) {
        return concat(lenPrefixed(ascii(name)), bytes(kind), uleb(idx));
    }

    private static byte[] exportSection(byte[]... entries) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(entries.length));
        for (byte[] e : entries) p.writeBytes(e);
        return section(7, p.toByteArray());
    }

    private static byte[] dataSection(int offset, byte[] data) {
        byte[] seg = concat(bytes(0x00, 0x41), sleb(offset), bytes(0x0b), uleb(data.length), data);
        return section(11, concat(uleb(1), seg));
    }

    /** 函数体：localGroups 为 {count, valtype} 组；自动补 0 个 local 组。 */
    private static byte[] code(byte[] instrs, int[]... localGroups) {
        ByteArrayOutputStream l = new ByteArrayOutputStream();
        l.writeBytes(uleb(localGroups.length));
        for (int[] g : localGroups) {
            l.writeBytes(uleb(g[0]));
            l.write(g[1]);
        }
        byte[] full = concat(l.toByteArray(), instrs);
        return concat(uleb(full.length), full);
    }

    private static byte[] codeSection(byte[]... codes) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(codes.length));
        for (byte[] c : codes) p.writeBytes(c);
        return section(10, p.toByteArray());
    }

    private static byte[] wasm(byte[]... sections) {
        return concat(bytes(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00), concat(sections));
    }

    private static WasmModule module(byte[] wasm) {
        return WasmModule.parse(wasm);
    }

    // ---- 控制流 ----

    @Test
    void loopWithBrIfComputesSum() {
        // (i32 n) -> sum(1..n)  （签名沿用 3 个 i32 参数，方便和 on_call 口径一致）
        byte[] body = bytes(
                0x41, 0x00, 0x21, 0x03,             // sum = 0
                0x41, 0x01, 0x21, 0x04,             // i = 1
                0x02, 0x40,                         // block
                0x03, 0x40,                         //   loop
                0x20, 0x04, 0x20, 0x00, 0x4a,       //     i > n ?
                0x0d, 0x01,                         //     br_if 1 (break block)
                0x20, 0x03, 0x20, 0x04, 0x6a, 0x21, 0x03, // sum += i
                0x20, 0x04, 0x41, 0x01, 0x6a, 0x21, 0x04, // i += 1
                0x0c, 0x00,                         //     br 0 (continue loop)
                0x0b,                               //   end loop
                0x0b,                               // end block
                0x20, 0x03,                         // return sum
                0x0b);
        WasmModule m = module(wasm(
                typeSection(type(3, I32, I32, I32, 1, I32)),
                functionSection(0),
                exportSection(exportEntry("sum", 0, 0)),
                codeSection(code(body, new int[]{2, I32}))));
        assertEquals(5050, m.invoke("sum", 100, 0, 0));
        assertEquals(0, m.invoke("sum", 0, 0, 0));
        assertEquals(1, m.invoke("sum", 1, 0, 0));
    }

    @Test
    void blockWithResultAndBrCarriesValue() {
        byte[] body = bytes(
                0x02, 0x7f,       // block (result i32)
                0x41, 0x07,       //   i32.const 7
                0x0c, 0x00,       //   br 0
                0x41, 0x09,       //   i32.const 9（不可达）
                0x0b,             // end block
                0x0b);
        WasmModule m = module(wasm(
                typeSection(type(3, I32, I32, I32, 1, I32)),
                functionSection(0),
                exportSection(exportEntry("f", 0, 0)),
                codeSection(code(body))));
        assertEquals(7, m.invoke("f", 0, 0, 0));
    }

    @Test
    void brTableDispatchesToLabelsAndDefault() {
        byte[] body = bytes(
                0x02, 0x40,                   // block b2
                0x02, 0x40,                   // block b1
                0x02, 0x40,                   // block b0
                0x20, 0x00,                   // local.get 0
                0x0e, 0x02, 0x00, 0x01, 0x02, // br_table [0, 1] default 2
                0x0b,                         // end b0
                0x41, 0x0a, 0x0f,             // return 10
                0x0b,                         // end b1
                0x41, 0x14, 0x0f,             // return 20
                0x0b,                         // end b2
                0x41, 0x1e, 0x0f,             // return 30
                0x0b);
        WasmModule m = module(wasm(
                typeSection(type(1, I32, 1, I32)),
                functionSection(0),
                exportSection(exportEntry("switch3", 0, 0)),
                codeSection(code(body))));
        assertEquals(10, m.invoke("switch3", 0));
        assertEquals(20, m.invoke("switch3", 1));
        assertEquals(30, m.invoke("switch3", 2));
        assertEquals(30, m.invoke("switch3", 99));
    }

    // ---- 内存 ----

    @Test
    void memoryDataSegmentLoadsAndStoresRoundTrip() {
        byte[] read8 = bytes(0x20, 0x00, 0x2d, 0x00, 0x00, 0x0b); // local.get 0; i32.load8_u; end
        byte[] rw32 = bytes(0x20, 0x00, 0x20, 0x01, 0x36, 0x02, 0x00, // store(addr, val)
                0x20, 0x00, 0x28, 0x02, 0x00, 0x0b);                 // load(addr)
        WasmModule m = module(wasm(
                typeSection(type(1, I32, 1, I32), type(2, I32, I32, 1, I32)),
                functionSection(0, 1),
                memorySection(1),
                exportSection(exportEntry("read8", 0, 0), exportEntry("rw32", 0, 1), exportEntry("memory", 2, 0)),
                codeSection(code(read8), code(rw32)),
                dataSection(16, ascii("dubbox!"))));
        assertEquals('d', m.invoke("read8", 16));
        assertEquals('!', m.invoke("read8", 22));
        assertEquals(0, m.invoke("read8", 15));               // 未初始化 → 0
        assertEquals(0x12345678, m.invoke("rw32", 0x1000, 0x12345678));
        assertEquals(0x78, m.invoke("read8", 0x1000));
    }

    @Test
    void memoryOutOfBoundsAndGrowAndSize() {
        byte[] read = bytes(0x20, 0x00, 0x28, 0x00, 0x00, 0x0b);       // i32.load
        byte[] pages = bytes(0x3f, 0x00, 0x0b);                        // memory.size
        byte[] grow = bytes(0x41, 0x01, 0x40, 0x00, 0x0b);             // memory.grow(1)
        WasmModule m = module(wasm(
                typeSection(type(1, I32, 1, I32), type(0, 1, I32)),
                functionSection(0, 1, 1),
                memorySection(1),
                exportSection(exportEntry("read", 0, 0), exportEntry("pages", 0, 1), exportEntry("grow1", 0, 2)),
                codeSection(code(read), code(pages), code(grow))));
        IllegalStateException oob = assertThrows(IllegalStateException.class, () -> m.invoke("read", 65536 - 2));
        assertTrue(oob.getMessage().contains("out-of-bounds"), oob.getMessage());
        assertEquals(1, m.invoke("pages"));
        assertEquals(1, m.invoke("grow1"));   // 返回旧页数
        assertEquals(2, m.invoke("pages"));
        assertEquals(0, m.invoke("read", 70000)); // grow 后可访问
    }

    // ---- i64 / 符号扩展 / select / global ----

    @Test
    void i64ArithmeticComparisonsAndConversions() {
        byte[] mul2 = bytes(0x20, 0x00, 0x42, 0x02, 0x7e, 0x0b);       // i64.mul
        byte[] isNegOne = bytes(0x20, 0x00, 0xac, 0x42, 0x7f, 0x51, 0x0b); // extend_i32_s; i64.const -1; i64.eq
        byte[] wrap = bytes(0x20, 0x00, 0xa7, 0x0b);                   // i32.wrap_i64
        byte[] ltu = bytes(0x20, 0x00, 0x20, 0x01, 0x54, 0x0b);        // i64.lt_u
        WasmModule m = module(wasm(
                typeSection(type(1, I64, 1, I64), type(1, I32, 1, I32), type(1, I64, 1, I32), type(2, I64, I64, 1, I32)),
                functionSection(0, 1, 2, 3),
                exportSection(exportEntry("mul2", 0, 0), exportEntry("isNegOne", 0, 1),
                        exportEntry("wrap", 0, 2), exportEntry("ltu", 0, 3)),
                codeSection(code(mul2), code(isNegOne), code(wrap), code(ltu))));
        assertEquals(6_000_000_000L, m.invokeLong("mul2", null, 3_000_000_000L));
        assertEquals(1, m.invoke("isNegOne", -1));
        assertEquals(0, m.invoke("isNegOne", 1));
        assertEquals(0x12345678, m.invokeLong("wrap", null, 0x1_1234_5678L));
        assertEquals(1, m.invokeLong("ltu", null, 1L, -1L));   // unsigned: 1 < 2^64-1
        assertEquals(0, m.invokeLong("ltu", null, -1L, 1L));
    }

    @Test
    void signExtensionAndSelectOps() {
        byte[] ext8 = bytes(0x20, 0x00, 0xc0, 0x0b);   // i32.extend8_s
        byte[] ext16 = bytes(0x20, 0x00, 0xc1, 0x0b);  // i32.extend16_s
        byte[] sel = bytes(0x41, 0x0b, 0x41, 0x16, 0x20, 0x00, 0x1b, 0x0b); // cond ? 11 : 22
        WasmModule m = module(wasm(
                typeSection(type(1, I32, 1, I32)),
                functionSection(0, 0, 0),
                exportSection(exportEntry("ext8", 0, 0), exportEntry("ext16", 0, 1), exportEntry("sel", 0, 2)),
                codeSection(code(ext8), code(ext16), code(sel))));
        assertEquals(0x2c, m.invoke("ext8", 0x12C));
        assertEquals(-1, m.invoke("ext8", 0xFF));
        assertEquals(-32768, m.invoke("ext16", 0x18000));
        assertEquals(11, m.invoke("sel", 1));
        assertEquals(22, m.invoke("sel", 0));
    }

    @Test
    void globalGetSetState() {
        byte[] get = bytes(0x23, 0x00, 0x0b);
        byte[] add = bytes(0x20, 0x00, 0x23, 0x00, 0x6a, 0x24, 0x00, 0x23, 0x00, 0x0b);
        WasmModule m = module(wasm(
                typeSection(type(0, 1, I32), type(1, I32, 1, I32)),
                functionSection(0, 1),
                globalSection(I32, true, 5),
                exportSection(exportEntry("get", 0, 0), exportEntry("add", 0, 1)),
                codeSection(code(get), code(add))));
        assertEquals(5, m.invoke("get"));
        assertEquals(8, m.invoke("add", 3));
        assertEquals(10, m.invoke("add", 2));
        assertEquals(10, m.invoke("get"));
    }

    /** 主题 17 残余：有状态模块的实例隔离（newInstance 克隆线性内存与 globals，并发/多次调用互不串扰）。 */
    @Test
    void statefulModuleInstancesAreIsolatedByNewInstance() {
        byte[] add = bytes(0x20, 0x00, 0x23, 0x00, 0x6a, 0x24, 0x00, 0x23, 0x00, 0x0b);
        WasmModule template = module(wasm(
                typeSection(type(1, I32, 1, I32)),
                functionSection(0),
                globalSection(I32, true, 5),
                exportSection(exportEntry("add", 0, 0)),
                codeSection(code(add))));
        WasmModule a = template.newInstance();
        WasmModule b = template.newInstance();
        assertEquals(8, a.invoke("add", 3));   // 5 + 3
        assertEquals(10, a.invoke("add", 2));  // 8 + 2
        assertEquals(6, b.invoke("add", 1), "另一实例从初始 globals(5) 开始（5+1），不受 a 的状态影响");
        assertEquals(7, b.invoke("add", 1));
        assertEquals(10, a.invoke("add", 0), "a 的状态保持独立");
        // 模板本身未被污染（仍是初始值 5 → 5+1=6）
        assertEquals(6, template.invoke("add", 1));
    }

    /** 主题 17 残余：线性内存同样按实例隔离（data 段初始内容在克隆副本中可见，写不串扰）。 */
    @Test
    void memoryIsolatedBetweenInstances() {
        byte[] rw32 = bytes(0x20, 0x00, 0x20, 0x01, 0x36, 0x02, 0x00, 0x20, 0x00, 0x28, 0x02, 0x00, 0x0b);
        byte[] read8 = bytes(0x20, 0x00, 0x2d, 0x00, 0x00, 0x0b);
        WasmModule template = module(wasm(
                typeSection(type(2, I32, I32, 1, I32), type(1, I32, 1, I32)),
                functionSection(0, 1),
                memorySection(1),
                exportSection(exportEntry("rw32", 0, 0), exportEntry("read8", 0, 1)),
                codeSection(code(rw32), code(read8)),
                dataSection(16, new byte[]{'A', 'B', 'C'})));
        WasmModule a = template.newInstance();
        WasmModule b = template.newInstance();
        assertEquals(0x41, a.invoke("read8", 16), "初始 data 段在克隆副本中可见");
        assertEquals(0x42, b.invoke("read8", 17));
        a.invoke("rw32", 16, 0x12345678);
        assertEquals(0x41, b.invoke("read8", 16), "a 的写不影响 b");
        assertEquals(0x12345678, a.invoke("rw32", 16, 0x12345678), "a 自己可见写入结果");
    }

    // ---- 燃料预算 / 失败关闭 ----

    @Test
    void infiniteLoopIsTruncatedByFuelBudget() {
        byte[] body = bytes(0x03, 0x40, 0x0c, 0x00, 0x0b, 0x41, 0x00, 0x0b); // loop { br 0 } end
        byte[] wasm = wasm(
                typeSection(type(3, I32, I32, I32, 1, I32)),
                functionSection(0),
                exportSection(exportEntry("on_call", 0, 0)),
                codeSection(code(body)));
        WasmModule m = WasmModule.parse(wasm, 500);
        WasmModule.FuelExhaustedException e = assertThrows(WasmModule.FuelExhaustedException.class,
                () -> m.invoke("on_call", 0, 0, 0));
        assertTrue(e.getMessage().contains("500"), e.getMessage());
        // 默认预算（100k 步）同样截断，且拦截器把它变成 DUBBOX_INTERNAL（失败关闭）
        WasmInterceptor ic = new WasmInterceptor("dead-loop", WasmModule.parse(wasm));
        DubboxException de = assertThrows(DubboxException.class, () -> ic.onRequest(
                new Request("m", Map.of("dubbox-principal", "p"), new byte[1])));
        assertEquals("DUBBOX_INTERNAL", de.code());
        assertTrue(de.fixHint().contains("fuel"), de.fixHint());
    }

    @Test
    void unknownImportFailsClosed() {
        byte[] wasm = wasm(
                typeSection(type(0, 1, I32), type(3, I32, I32, I32, 1, I32)),
                importSection(importFunc("env", "mystery", 0)),
                functionSection(1),
                exportSection(exportEntry("on_call", 0, 1)),
                codeSection(code(bytes(0x10, 0x00, 0x0b))));   // call import 0
        WasmModule m = module(wasm);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> m.invoke("on_call", 0, 0, 0));
        assertTrue(e.getMessage().contains("unknown import env.mystery"), e.getMessage());
        WasmInterceptor ic = new WasmInterceptor("bad-import", m);
        DubboxException de = assertThrows(DubboxException.class, () -> ic.onRequest(
                new Request("m", Map.of(), new byte[0])));
        assertEquals("DUBBOX_INTERNAL", de.code());
    }

    @Test
    void moduleCacheReusesParsedInstanceBySha256() {
        byte[] a = wasm(typeSection(type(3, I32, I32, I32, 1, I32)), functionSection(0),
                exportSection(exportEntry("on_call", 0, 0)), codeSection(code(bytes(0x41, 0x00, 0x0b))));
        byte[] b = wasm(typeSection(type(3, I32, I32, I32, 1, I32)), functionSection(0),
                exportSection(exportEntry("on_call", 0, 0)), codeSection(code(bytes(0x41, 0x01, 0x0b))));
        WasmModule m1 = WasmModule.parseCached(a);
        WasmModule m2 = WasmModule.parseCached(a);
        assertSame(m1, m2);
        assertNotSame(m1, WasmModule.parseCached(b));
        assertEquals(64, WasmModule.moduleHash(a).length());
        assertEquals(WasmModule.moduleHash(a), WasmModule.moduleHash(a));
        assertNotEquals(WasmModule.moduleHash(a), WasmModule.moduleHash(b));
        assertSame(WasmInterceptor.load("x", a).module(), WasmInterceptor.load("x", a).module());
    }

    // ---- 宿主只读 ABI（dubbox.* 导入） ----

    private static byte[] hostAbiModule() {
        byte[] methodLen = bytes(0x10, 0x00, 0x0b);              // call 0 (method_len)
        byte[] firstByte = bytes(0x41, 0x00, 0x10, 0x01, 0x0b);  // method_byte(0)
        byte[] principalLen = bytes(0x10, 0x02, 0x0b);           // call 2 (principal_len)
        byte[] headerCount = bytes(0x10, 0x03, 0x0b);            // call 3 (header_count)
        byte[] headerLen0 = bytes(0x41, 0x00, 0x10, 0x04, 0x0b); // header_len(0)
        byte[] headerByte0 = bytes(0x41, 0x00, 0x41, 0x00, 0x10, 0x05, 0x0b); // header_byte(0,0)
        return wasm(
                typeSection(type(0, 1, I32), type(1, I32, 1, I32), type(2, I32, I32, 1, I32)),
                importSection(
                        importFunc("dubbox", "method_len", 0),
                        importFunc("dubbox", "method_byte", 1),
                        importFunc("dubbox", "principal_len", 0),
                        importFunc("dubbox", "header_count", 0),
                        importFunc("dubbox", "header_len", 1),
                        importFunc("dubbox", "header_byte", 2)),
                functionSection(0, 0, 0, 0, 0, 0),
                exportSection(
                        exportEntry("methodLen", 0, 6),
                        exportEntry("firstByte", 0, 7),
                        exportEntry("principalLen", 0, 8),
                        exportEntry("headerCount", 0, 9),
                        exportEntry("headerLen0", 0, 10),
                        exportEntry("headerByte00", 0, 11)),
                codeSection(code(methodLen), code(firstByte), code(principalLen), code(headerCount),
                        code(headerLen0), code(headerByte0)));
    }

    @Test
    void hostAbiExposesReadOnlyRequestView() {
        WasmModule m = module(hostAbiModule());
        Request req = new Request("shop.v1.OrderService/GetOrder",
                Map.of("dubbox-principal", "spiffe://x", "a", "1"), new byte[3]);
        WasmModule.WasmHostContext host = new WasmInterceptor.RequestHostView(req);
        assertEquals("shop.v1.OrderService/GetOrder".length(), m.invoke("methodLen", host));
        assertEquals('s', m.invoke("firstByte", host));
        assertEquals("spiffe://x".length(), m.invoke("principalLen", host));
        assertEquals(2, m.invoke("headerCount", host));      // a:1 + dubbox-principal:spiffe://x
        assertEquals("a:1".length(), m.invoke("headerLen0", host));
        assertEquals('a', m.invoke("headerByte00", host));

        // 越界读取 → -1（不拷贝进 guest 内存，只按字节读）
        Request empty = new Request("m", Map.of(), new byte[0]);
        WasmModule.WasmHostContext emptyHost = new WasmInterceptor.RequestHostView(empty);
        assertEquals(1, m.invoke("methodLen", emptyHost));
        assertEquals(0, m.invoke("principalLen", emptyHost));
        assertEquals(0, m.invoke("headerCount", emptyHost));
        assertEquals(-1, m.invoke("headerLen0", emptyHost));
    }

    // ---- 真实 Rust wasm32-unknown-unknown 策略模块 ----

    private static byte[] resource(String name) throws Exception {
        try (InputStream in = WasmExtendedTest.class.getResourceAsStream(name)) {
            assertNotNull(in, "missing test resource " + name);
            return in.readAllBytes();
        }
    }

    @Test
    void realRustPolicyModuleAllowsAndDeniesByBodyLength() throws Exception {
        byte[] wasm = resource("/wasm/policy_body.wasm");
        WasmModule m = WasmModule.parseCached(wasm);
        assertEquals(0, m.invoke("on_call", 0, 0, 64));
        assertEquals(1, m.invoke("on_call", 0, 0, 4097));
        assertEquals(2, m.invoke("on_call", 0, 0, -1));

        WasmInterceptor ic = new WasmInterceptor("rust-body-4096", m);
        Request ok = new Request("shop.v1.OrderService/GetOrder", Map.of("dubbox-principal", "spiffe://x"), new byte[64]);
        assertSame(ok, ic.onRequest(ok));
        DubboxException denied = assertThrows(DubboxException.class, () -> ic.onRequest(
                new Request("shop.v1.OrderService/GetOrder", Map.of("dubbox-principal", "spiffe://x"), new byte[4097])));
        assertEquals("DUBBOX_POLICY_DENIED", denied.code());
        assertEquals("wasm:rust-body-4096", denied.details().get("policy_id"));
        assertTrue(denied.fixHint().contains("decision=1"), denied.fixHint());
    }

    @Test
    void realRustPolicyModuleCallsHostAbiImports() throws Exception {
        byte[] wasm = resource("/wasm/policy_host.wasm");
        WasmModule m = WasmModule.parseCached(wasm);
        WasmInterceptor ic = new WasmInterceptor("rust-host-abi", m);
        Request ok = new Request("shop.v1.OrderService/GetOrder",
                Map.of("dubbox-principal", "spiffe://x"), new byte[16]);
        assertSame(ok, ic.onRequest(ok));

        // 无 principal（principal_len()==0）→ decision=2
        DubboxException noPrincipal = assertThrows(DubboxException.class, () -> ic.onRequest(
                new Request("shop.v1.OrderService/GetOrder", Map.of(), new byte[16])));
        assertEquals("DUBBOX_POLICY_DENIED", noPrincipal.code());
        assertTrue(noPrincipal.fixHint().contains("decision=2"), noPrincipal.fixHint());

        // 无 method（method_len()==0）→ decision=3
        DubboxException noMethod = assertThrows(DubboxException.class, () -> ic.onRequest(
                new Request(null, Map.of("dubbox-principal", "spiffe://x"), new byte[16])));
        assertEquals("DUBBOX_POLICY_DENIED", noMethod.code());
        assertTrue(noMethod.fixHint().contains("decision=3"), noMethod.fixHint());

        // body 超限 → decision=1（优先于 host 读取）
        DubboxException tooLarge = assertThrows(DubboxException.class, () -> ic.onRequest(
                new Request("shop.v1.OrderService/GetOrder", Map.of("dubbox-principal", "spiffe://x"), new byte[8192])));
        assertTrue(tooLarge.fixHint().contains("decision=1"), tooLarge.fixHint());
    }
}