package dev.dubbox.wasm;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WASM 拦截器原型测试：手写最小 wasm 模块字节（type/function/export/code），
 * 验证解释器（常量返回、if/else 参数比较、内部函数调用、非法模块/不支持指令）
 * 与 {@link WasmInterceptor} 的 onRequest 决策（放行 / DUBBOX_POLICY_DENIED / 失败关闭）。
 */
class WasmInterceptorTest {
    private static final int I32 = 0x7f;

    // ---- 最小 wasm 字节构造辅助 ----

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

    private static byte[] bytes(int... b) {
        byte[] out = new byte[b.length];
        for (int i = 0; i < b.length; i++) out[i] = (byte) b[i];
        return out;
    }

    private static byte[] section(int id, byte[] payload) {
        return concat(bytes(id), uleb(payload.length), payload);
    }

    /** 一个 (i32 × params) → (i32 × results) 的 functype。 */
    private static byte[] typeSection(int params, int results) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(1)); // 1 type
        p.write(0x60);
        p.writeBytes(uleb(params));
        for (int i = 0; i < params; i++) p.write(I32);
        p.writeBytes(uleb(results));
        for (int i = 0; i < results; i++) p.write(I32);
        return section(1, p.toByteArray());
    }

    private static byte[] functionSection(int... typeIdxs) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(typeIdxs.length));
        for (int t : typeIdxs) p.writeBytes(uleb(t));
        return section(3, p.toByteArray());
    }

    private static byte[] exportSection(String name, int funcIdx) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(1));
        byte[] n = name.getBytes(StandardCharsets.UTF_8);
        p.writeBytes(uleb(n.length));
        p.writeBytes(n);
        p.write(0x00); // func
        p.writeBytes(uleb(funcIdx));
        return section(7, p.toByteArray());
    }

    private static byte[] codeSection(byte[]... bodies) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.writeBytes(uleb(bodies.length));
        for (byte[] body : bodies) {
            byte[] full = concat(uleb(0), body); // 0 local decls
            p.writeBytes(uleb(full.length));
            p.writeBytes(full);
        }
        return section(10, p.toByteArray());
    }

    private static byte[] wasm(byte[]... sections) {
        return concat(bytes(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00), concat(sections));
    }

    /** (i32,i32,i32) -> i32，函数体为常量返回 v。 */
    private static WasmModule constModule(int v) {
        return WasmModule.parse(wasm(
                typeSection(3, 1),
                functionSection(0),
                exportSection("on_call", 0),
                codeSection(bytes(0x41, v, 0x0b)))); // i32.const v; end
    }

    /** (i32,i32,i32) -> i32：local.get 2 (body 长度) > 10 ? 1 : 0。 */
    private static WasmModule bodyLenThresholdModule() {
        return WasmModule.parse(wasm(
                typeSection(3, 1),
                functionSection(0),
                exportSection("on_call", 0),
                codeSection(bytes(
                        0x20, 0x02,       // local.get 2
                        0x41, 0x0a,       // i32.const 10
                        0x4a,             // i32.gt_s
                        0x04, 0x7f,       // if (result i32)
                        0x41, 0x01,       //   i32.const 1
                        0x05,             // else
                        0x41, 0x00,       //   i32.const 0
                        0x0b,             // end if
                        0x0b))));         // end func
    }

    private static Request request(String method, String principal, int bodyLen) {
        return new Request(method, Map.of("dubbox-principal", principal), new byte[bodyLen]);
    }

    // ---- 测试 ----

    @Test
    void allowsWhenExportReturnsZero() {
        WasmInterceptor ic = new WasmInterceptor("allow-all", constModule(0));
        Request req = request("shop.v1.OrderService/GetOrder", "spiffe://dubbox.local/ns/default/sa/c", 68);
        assertSame(req, ic.onRequest(req));
    }

    @Test
    void deniesWhenExportReturnsNonZero() {
        WasmInterceptor ic = new WasmInterceptor("deny-all", constModule(1));
        DubboxException e = assertThrows(DubboxException.class,
                () -> ic.onRequest(request("shop.v1.OrderService/GetOrder", "spiffe://x", 68)));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
        assertEquals(7, e.grpcCode());
        assertEquals(403, e.httpStatus());
        assertFalse(e.retryable());
        assertEquals("wasm:deny-all", e.details().get("policy_id"));
    }

    @Test
    void blocksByBodyLengthThreshold() {
        WasmInterceptor ic = new WasmInterceptor("max-body-10", bodyLenThresholdModule());
        Request ok = request("shop.v1.OrderService/GetOrder", "spiffe://x", 5);
        assertSame(ok, ic.onRequest(ok));
        DubboxException e = assertThrows(DubboxException.class,
                () -> ic.onRequest(request("shop.v1.OrderService/GetOrder", "spiffe://x", 11)));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
        assertEquals("wasm:max-body-10", e.details().get("policy_id"));
        assertTrue(e.fixHint().contains("decision=1"), "fix_hint: " + e.fixHint());
    }

    @Test
    void callsInternalFunction() {
        // func0: local.get 0; call 1; end   （func1: local.get 0; i32.const 1; i32.add; end）
        WasmModule m = WasmModule.parse(wasm(
                typeSection(3, 1),
                functionSection(0, 0),
                exportSection("on_call", 0),
                codeSection(
                        // func0: 压 3 个参数（同 type 0）后 call 1
                        bytes(0x20, 0x00, 0x20, 0x00, 0x20, 0x00, 0x10, 0x01, 0x0b),
                        // func1: local.get 0; i32.const 1; i32.add; end
                        bytes(0x20, 0x00, 0x41, 0x01, 0x6a, 0x0b))));
        assertEquals(42, m.invoke("on_call", 41, 0, 0));
        assertEquals(-1, m.invoke("on_call", -2, 0, 0));
    }

    @Test
    void rejectsUnsupportedOpcodeAtParseAndFailsClosedOnFuelExhaustion() {
        // f32.const（0x43）等浮点指令仍不支持：解析/编译期即拒绝（fail-closed，不支持即报错）
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(wasm(
                typeSection(3, 1),
                functionSection(0),
                exportSection("on_call", 0),
                codeSection(bytes(0x43, 0x00, 0x00, 0x00, 0x00, 0x0b)))));
        // 死循环（loop; br 0; end）被燃料预算截断 → 解释失败 → 拦截器 DUBBOX_INTERNAL 失败关闭
        WasmModule m = WasmModule.parse(wasm(
                typeSection(3, 1),
                functionSection(0),
                exportSection("on_call", 0),
                codeSection(bytes(0x03, 0x40, 0x0c, 0x00, 0x0b, 0x41, 0x00, 0x0b))));
        assertThrows(WasmModule.FuelExhaustedException.class, () -> m.invoke("on_call", 0, 0, 0));
        WasmInterceptor ic = new WasmInterceptor("dead-loop", m);
        DubboxException e = assertThrows(DubboxException.class, () -> ic.onRequest(request("m", "p", 0)));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertEquals(13, e.grpcCode());
        assertTrue(e.fixHint().contains("fuel"), "fix_hint: " + e.fixHint());
    }

    @Test
    void rejectsInvalidModuleAndMissingExport() {
        assertThrows(IllegalArgumentException.class, () -> WasmModule.parse(bytes(0x00, 0x61, 0x73)));
        WasmModule m = constModule(0);
        assertThrows(IllegalArgumentException.class, () -> m.invoke("nope", 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> m.invoke("on_call", 0, 0)); // arity 不匹配
    }

    @Test
    void fnv1aIsStableAndDeterministic() {
        assertEquals(0x811c9dc5, WasmInterceptor.fnv1a(""));
        assertEquals(0xe40c292c, WasmInterceptor.fnv1a("a"));
        assertEquals(WasmInterceptor.fnv1a("shop.v1.OrderService/GetOrder"),
                WasmInterceptor.fnv1a("shop.v1.OrderService/GetOrder"));
    }
}
