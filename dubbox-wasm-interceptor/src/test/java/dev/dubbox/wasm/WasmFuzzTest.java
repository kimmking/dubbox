package dev.dubbox.wasm;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * 主题 17：WASM 解析/执行随机字节 fuzz（固定种子，可复现）。
 *
 * <p>口径与 wire fuzz 一致：任何字节输入只能产出两类受控结果——
 * ① 解析成功且调用成功（合法/恰好合法的模块）；② 抛 {@link IllegalArgumentException} 或
 * {@link DubboxException}（经 {@link WasmInterceptor} 口径）。**绝不允许**未受检的
 * {@code ArrayIndexOutOfBoundsException} / {@code NegativeArraySizeException} / {@code OutOfMemoryError}
 * 或死循环（燃料上限兜底）。</p>
 */
class WasmFuzzTest {
    private static final int CASES = Integer.getInteger("dubbox.wasm.fuzz", 300);
    private static final long SEED = Long.getLong("dubbox.wasm.seed", 20261226L);

    private static final WasmModule.WasmHostContext CTX = new WasmModule.WasmHostContext() {
        @Override public byte[] method() { return new byte[]{'a'}; }
        @Override public byte[] principal() { return new byte[]{'p'}; }
        @Override public int headerCount() { return 1; }
        @Override public byte[] headerLine(int i) { return i == 0 ? new byte[]{'h', ':', 'v'} : null; }
    };

    @Test
    void randomBytesNeverEscapeAsUncheckedException() {
        Random rnd = new Random(SEED);
        int parsed = 0, rejected = 0;
        for (int i = 0; i < CASES; i++) {
            byte[] wasm = randomModule(rnd, i);
            try {
                WasmModule m = WasmModule.parse(wasm);
                parsed++;
                // 解析成功也必须保证调用是受控的：拿不到导出 / 参数不符 → IllegalArgumentException
                try {
                    m.invoke("on_call", CTX, 0, 0, 0);
                } catch (RuntimeException e) {
                    assertTrue(e instanceof IllegalArgumentException || e instanceof IllegalStateException
                            || e instanceof WasmModule.FuelExhaustedException,
                            "call must fail with controlled exception, got " + e.getClass().getName() + ": " + e.getMessage());
                }
            } catch (IllegalArgumentException e) {
                rejected++;
            } catch (RuntimeException e) {
                fail("uncontrolled exception on case " + i + ": " + e.getClass().getName() + ": " + e.getMessage());
            }
        }
        // 固定种子下两者都非零（既有可解析的变异模块，也有被拒绝的）
        assertTrue(parsed > 0, "expected some parsable mutants, got 0 (cases=" + CASES + ")");
        assertTrue(rejected > 0, "expected some rejected mutants, got 0 (cases=" + CASES + ")");
    }

    @Test
    void randomBytesThroughInterceptorAlwaysControlled() {
        Random rnd = new Random(SEED ^ 0x9E3779B97F4A7C15L);
        int acceptedRequests = 0, denied = 0, internal = 0;
        Request req = new Request("/svc/M", Map.of("dubbox-principal", "u1"), new byte[]{1, 2, 3});
        for (int i = 0; i < CASES; i++) {
            byte[] wasm = randomModule(rnd, i);
            try {
                WasmInterceptor ic = WasmInterceptor.load("fuzz", wasm);
                ic.onRequest(req);
                acceptedRequests++;
            } catch (DubboxException e) {
                if ("DUBBOX_POLICY_DENIED".equals(e.code())) denied++;
                else if ("DUBBOX_INTERNAL".equals(e.code())) internal++;
                else fail("unexpected error code: " + e.code());
            } catch (RuntimeException e) {
                fail("unchecked exception escaped interceptor on case " + i + ": "
                        + e.getClass().getName() + ": " + e.getMessage());
            }
        }
        assertEquals(CASES, acceptedRequests + denied + internal);
        // 至少有一部分模块以失败关闭（内部错误）或拒绝收尾，证明 fuzz 真的覆盖到恶意路径
        assertTrue(denied + internal > 0, "expected some rejected/denied cases");
    }

    /** 以「合法骨架 + 随机变异」生成样本：既保证能进到解析/执行深处，又不是纯噪声。 */
    private static byte[] randomModule(Random rnd, int i) {
        if (i % 7 == 0) {
            // 纯随机字节（含坏 magic）
            byte[] raw = new byte[8 + rnd.nextInt(64)];
            rnd.nextBytes(raw);
            return raw;
        }
        // 合法骨架：(i32,i32,i32)->i32 export on_call
        byte[] base = skeleton();
        byte[] out = base.clone();
        int mutations = 1 + rnd.nextInt(6);
        for (int k = 0; k < mutations && out.length > 8; k++) {
            int pos = 8 + rnd.nextInt(out.length - 8);
            out[pos] = (byte) rnd.nextInt(256);
        }
        return out;
    }

    private static byte[] skeleton() {
        // magic + version
        byte[] head = {0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00};
        // type section: 1 type (i32,i32,i32)->i32
        byte[] type = {0x01, 0x08, 0x01, 0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f};
        // function section: 1 func type 0
        byte[] func = {0x03, 0x02, 0x01, 0x00};
        // memory 1 page
        byte[] mem = {0x05, 0x03, 0x01, 0x00, 0x01};
        // export on_call func 0
        String name = "on_call";
        java.io.ByteArrayOutputStream expBuf = new java.io.ByteArrayOutputStream();
        expBuf.write(0x07);
        expBuf.write(1 + 1 + name.length() + 2); // payload size: count(1) + namelen(1) + name + kind(1) + idx(1)
        expBuf.write(0x01);                        // 1 export
        expBuf.write(name.length());
        expBuf.writeBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        expBuf.write(0x00);                        // func kind
        expBuf.write(0x00);                        // func index 0
        byte[] exp = expBuf.toByteArray();
        // code: local.get 0; local.get 1; i32.add; local.get 2; i32.add; end
        byte[] code = {0x0a, 0x0b, 0x01, 0x09, 0x00, 0x20, 0x00, 0x20, 0x01, 0x6a, 0x20, 0x02, 0x6a, 0x0b};
        byte[] out = new byte[head.length + type.length + func.length + mem.length + exp.length + code.length];
        int o = 0;
        for (byte[] part : new byte[][]{head, type, func, mem, exp, code}) {
            System.arraycopy(part, 0, out, o, part.length);
            o += part.length;
        }
        return out;
    }
}
