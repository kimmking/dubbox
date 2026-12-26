package dev.dubbox.wasm;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 主题 17：恶意 / 畸形 WASM 模块健壮性矩阵（失败关闭，不抛未受检异常到调用方）。
 *
 * <p>覆盖：操作数栈溢出、块栈溢出、局部变量索引越界、全局变量越界、memory.grow int 溢出、
 * 模块体积超限、截断段、非法 magic/version、不支持段（start/table）、燃料耗尽、递归深度、
 * 除零与越界内存访问。全部通过 {@link WasmInterceptor} 口径验证：抛出 {@code DUBBOX_POLICY_DENIED}
 * （策略拒绝）或 {@code DUBBOX_INTERNAL}（失败关闭），绝不向上冒 {@code ArrayIndexOutOfBoundsException}
 * 等未受检异常。</p>
 */
class WasmMalformedModuleTest {
    private static final int I32 = 0x7f;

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

    private static byte[] section(int id, byte[] payload) {
        return concat(bytes(id), uleb(payload.length), payload);
    }

    private static byte[] lenPrefixed(byte[] s) {
        return concat(uleb(s.length), s);
    }

    private static byte[] magic() {
        return bytes(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00);
    }

    /** 最小模块骨架：(i32,i32,i32)->i32 的 export {@code on_call}，函数体由调用方提供（已含 end）。 */
    private static byte[] onCallModule(byte[] body, byte[]... extraSections) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(magic());
        p.writeBytes(section(1, concat(uleb(1), bytes(0x60, 3, I32, I32, I32, 1, I32))));
        p.writeBytes(section(3, concat(uleb(1), uleb(0))));
        p.writeBytes(section(7, concat(uleb(1), lenPrefixed(ascii("on_call")), bytes(0x00), uleb(0))));
        for (byte[] s : extraSections) p.writeBytes(s);
        byte[] full = concat(bytes(0x00), body); // 0 个 local 组
        p.writeBytes(section(10, concat(uleb(1), uleb(full.length), full)));
        return p.toByteArray();
    }

    private static final WasmModule.WasmHostContext CTX = new WasmModule.WasmHostContext() {
        @Override public byte[] method() { return "svc/M".getBytes(StandardCharsets.UTF_8); }
        @Override public byte[] principal() { return new byte[0]; }
        @Override public int headerCount() { return 0; }
        @Override public byte[] headerLine(int i) { return null; }
    };

    /** 走 WasmInterceptor 口径：模块加载或调用失败都必须映射为受控 DubboxException，不得冒出未受检异常。 */
    private static DubboxException interceptFailure(byte[] wasm) {
        Request req = new Request("/dubbox.bench.v1.Bench/Echo", Map.of("dubbox-principal", "u1"), new byte[]{1});
        DubboxException e = assertThrows(DubboxException.class, () -> {
            WasmInterceptor ic = WasmInterceptor.load("malicious", wasm);
            ic.onRequest(req);
        });
        assertTrue(e.code().equals("DUBBOX_INTERNAL") || e.code().equals("DUBBOX_POLICY_DENIED"),
                "must fail closed with controlled error, got " + e.code());
        return e;
    }

    // ---- 1. 操作数栈溢出（512 上限，恶意模块把 600 个常量压栈）----

    @Test
    void operandStackOverflowFailsClosed() {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < 600; i++) { body.write(0x41); body.write(1); } // i32.const 1 ×600
        body.write(0x0b); // end
        DubboxException e = interceptFailure(onCallModule(body.toByteArray()));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertTrue(String.valueOf(e.getMessage()).contains("operand stack"), e.getMessage());
    }

    // ---- 2. 块栈溢出（128 上限，200 层嵌套 block）----

    @Test
    void blockStackOverflowFailsClosed() {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < 200; i++) { body.write(0x02); body.write(0x40); } // block void
        for (int i = 0; i < 200; i++) body.write(0x0b); // end ×200
        body.write(0x41); body.write(1); // i32.const 1
        body.write(0x0b); // end func
        DubboxException e = interceptFailure(onCallModule(body.toByteArray()));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertTrue(String.valueOf(e.getMessage()).contains("block stack"), e.getMessage());
    }

    // ---- 3. 局部变量索引越界（0 个 local 却 local.get 99，修复前静默返回 0）----

    @Test
    void localIndexOutOfRangeFailsClosed() {
        byte[] body = bytes(0x20, 99, 0x0b); // local.get 99; end
        DubboxException e = interceptFailure(onCallModule(body));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertTrue(String.valueOf(e.getMessage()).contains("local index"), e.getMessage());
    }

    // ---- 4. 全局变量越界（0 个 global 却 global.get 5，修复前抛 ArrayIndexOutOfBounds）----

    @Test
    void globalIndexOutOfRangeFailsClosed() {
        byte[] body = bytes(0x23, 5, 0x0b); // global.get 5; end
        DubboxException e = interceptFailure(onCallModule(body));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertTrue(String.valueOf(e.getMessage()).contains("global index"), e.getMessage());
    }

    // ---- 5. memory.grow int 溢出（修复前静默把线性内存截断为 0 并返回旧页数）----

    @Test
    void memoryGrowIntegerOverflowReturnsMinusOneAndKeepsMemory() {
        // (i32 delta)->i32: memory.grow ；内存 1 页
        byte[] wasm = concat(magic(),
                section(1, concat(uleb(1), bytes(0x60, 1, I32, 1, I32))),
                section(3, concat(uleb(1), uleb(0))),
                section(5, concat(uleb(1), bytes(0x00), uleb(1))),      // memory min=1 页
                section(7, concat(uleb(1), lenPrefixed(ascii("g")), bytes(0x00), uleb(0))),
                section(10, concat(uleb(1), uleb(6), bytes(0x00, 0x20, 0x00, 0x40, 0x00, 0x0b))));
        WasmModule m = WasmModule.parse(wasm);
        // 溢出值：0x7fffffff + 1 页 → int 溢出；必须返回 -1（失败），不得静默截断内存
        assertEquals(-1, m.invoke("g", CTX, 0x7fffffff));
        // 正常增长仍可用：0 → 1 页（返回旧页数 1）
        assertEquals(1, m.invoke("g", CTX, 1));
    }

    // ---- 6. 模块体积超限（MAX_MODULE_BYTES = 1 MiB）----

    @Test
    void oversizedModuleRejectedAtParse() {
        byte[] big = new byte[WasmModule.MAX_MODULE_BYTES + 1];
        System.arraycopy(magic(), 0, big, 0, 8);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(big));
        assertTrue(e.getMessage().contains("too large"), e.getMessage());
        interceptFailure(big);
    }

    // ---- 7. 截断段 / 非法 magic / 非法 version / 空模块 ----

    @Test
    void truncatedAndMalformedHeadersRejected() {
        // 段长度超出文件
        byte[] trunc = concat(magic(), bytes(0x01), uleb(999));
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(trunc));
        // 坏 magic
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(bytes(1, 2, 3, 4, 5, 6, 7, 8)));
        // 不支持的 version
        byte[] badVer = magic();
        badVer[4] = 2;
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(badVer));
        // 空
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(new byte[0]));
        // 过短
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(new byte[]{0, 0x61, 0x73}));
        // 走拦截器口径：全部 → DUBBOX_INTERNAL（失败关闭）
        for (byte[] w : new byte[][]{trunc, bytes(1, 2, 3, 4, 5, 6, 7, 8), badVer, new byte[0]}) {
            interceptFailure(w);
        }
    }

    // ---- 8. 燃料耗尽（无限循环）----

    @Test
    void fuelExhaustionFailsClosed() {
        // loop (br 0) —— 永远循环直到燃料耗尽
        byte[] body = bytes(0x03, 0x40, 0x0c, 0x00, 0x0b, 0x41, 0x00, 0x0b); // loop void; br 0; end; i32.const 0; end
        DubboxException e = interceptFailure(onCallModule(body));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertTrue(String.valueOf(e.getMessage()).contains("fuel"), e.getMessage());
    }

    // ---- 9. 递归深度（自调用超过 MAX_CALL_DEPTH=64）----

    @Test
    void recursionDepthFailsClosed() {
        // 函数 0：local.get 0..2; call 0; end —— 无限自递归（3 参数从栈上取齐，确保走到递归而非栈下溢）
        byte[] body = bytes(0x20, 0, 0x20, 1, 0x20, 2, 0x10, 0x00, 0x0b);
        DubboxException e = interceptFailure(onCallModule(body));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertTrue(String.valueOf(e.getMessage()).contains("depth") || String.valueOf(e.getMessage()).contains("fuel"),
                e.getMessage());
    }

    // ---- 10. 除零与越界内存访问 ----

    @Test
    void divideByZeroAndOutOfBoundsMemoryFailClosed() {
        // div by zero: local.get 0; i32.const 0; i32.div_s; end
        byte[] div0 = onCallModule(bytes(0x20, 0x00, 0x41, 0x00, 0x6d, 0x0b));
        DubboxException e1 = interceptFailure(div0);
        assertEquals("DUBBOX_INTERNAL", e1.code());

        // out-of-bounds load: i32.const 0x7fffffff; i32.load offset=0; end（无 memory 段 → 必越界）
        byte[] oob = onCallModule(bytes(0x41, 0x7f, 0x28, 0x02, 0x00, 0x0b));
        DubboxException e2 = interceptFailure(oob);
        assertEquals("DUBBOX_INTERNAL", e2.code());
    }

    // ---- 11. 不支持的段（start / table / call_indirect / f32）----

    @Test
    void unsupportedConstructsRejected() {
        // 不支持的指令（f32.const 0x43）
        byte[] f32 = onCallModule(bytes(0x43, 0, 0, 0, 0, 0x0b));
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(f32));

        // table section（id=4）含 call_indirect（0x11）→ 解析期拒绝
        byte[] callIndirect = onCallModule(bytes(0x41, 0x00, 0x11, 0x00, 0x00, 0x0b));
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(callIndirect));

        // start 段（id=8, 指向函数 0）→ 不支持（parse 忽略未知段，但 start 语义不会执行；确认解析不崩）
        byte[] withStart = concat(onCallModule(bytes(0x41, 0x00, 0x0b)),
                section(8, uleb(0)));
        // 可解析、可调用，且 start 不会被隐式执行（fail-safe：不产生副作用）
        WasmModule m = WasmModule.parse(withStart);
        assertEquals(0, m.invoke("on_call", CTX, 0, 0, 0));
    }

    // ---- 12. 畸形 LEB128 / 非法局部变量数量 ----

    @Test
    void malformedLebAndTooManyLocalsRejected() {
        // LEB128 超长（连续 0x80）
        byte[] badLeb = onCallModule(bytes(0x41, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, (byte) 0x80, 0x0b));
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(badLeb));

        // 超过 MAX_LOCALS 的 local 组（600 个 i32 local）
        byte[] manyLocals = concat(magic(),
                section(1, concat(uleb(1), bytes(0x60, 3, I32, I32, I32, 1, I32))),
                section(3, concat(uleb(1), uleb(0))),
                section(7, concat(uleb(1), lenPrefixed(ascii("on_call")), bytes(0x00), uleb(0))),
                section(10, concat(uleb(1), uleb(7), bytes(0x01, 0x80, 0x05, I32, 0x41, 0x00, 0x0b))));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(manyLocals));
        assertTrue(e.getMessage().contains("too many locals"), e.getMessage());
    }

    // ---- 13. 正常模块仍可运行（回归：修复未误伤合法模块）----

    @Test
    void legitimateModuleStillWorksAfterHardening() {
        // (i32,i32,i32)->i32 { return 0; } （允许）
        byte[] allow = onCallModule(bytes(0x41, 0x00, 0x0b));
        Request req = new Request("/svc/M", Map.of("dubbox-principal", "u1"), new byte[]{1});
        assertNotNull(WasmInterceptor.load("allow", allow).onRequest(req));

        // 拒绝：返回 1
        byte[] deny = onCallModule(bytes(0x41, 0x01, 0x0b));
        DubboxException e = assertThrows(DubboxException.class,
                () -> WasmInterceptor.load("deny", deny).onRequest(req));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
    }
}
