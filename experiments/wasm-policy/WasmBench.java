package dev.dubbox.wasm;

import dev.dubbox.core.Request;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

/**
 * ROADMAP 主题 8 验收：单次判定 < 1 µs（3 次 fnv1a + 简单比较路径）。
 * 用法：java -cp <classes> dev.dubbox.wasm.WasmBench <policy_body.wasm> [policy_host.wasm]
 */
public final class WasmBench {
    public static void main(String[] args) throws Exception {
        byte[] rustBody = Files.readAllBytes(Path.of(args[0]));
        WasmModule m = WasmModule.parseCached(rustBody);
        WasmInterceptor ic = new WasmInterceptor("rust-body-4096", m);
        Request req = new Request("shop.v1.OrderService/GetOrder",
                Map.of("dubbox-principal", "spiffe://dubbox.local/ns/default/sa/client"), new byte[64]);
        bench("rust policy_body (allow, body=64B)", () -> ic.onRequest(req), 1_000_000);

        if (args.length > 1) {
            WasmInterceptor ic2 = new WasmInterceptor("rust-host-abi",
                    WasmModule.parseCached(Files.readAllBytes(Path.of(args[1]))));
            bench("rust policy_host (host ABI imports)", () -> ic2.onRequest(req), 1_000_000);
        }

        // 合成最小模块：常量放行（纯解释器 + 3 次 fnv1a 路径）
        byte[] wasm = new byte[]{
                0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
                0x01, 0x08, 0x01, 0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f,
                0x03, 0x02, 0x01, 0x00,
                0x07, 0x0b, 0x01, 0x07, 'o', 'n', '_', 'c', 'a', 'l', 'l', 0x00, 0x00,
                0x0a, 0x06, 0x01, 0x04, 0x00, 0x41, 0x00, 0x0b};
        WasmInterceptor const0 = new WasmInterceptor("const-allow", WasmModule.parseCached(wasm));
        bench("synthetic const allow (intercept + 3x fnv1a)", () -> const0.onRequest(req), 1_000_000);
    }

    private static void bench(String label, Runnable r, int n) {
        for (int i = 0; i < 200_000; i++) r.run();
        long[] lat = new long[n];
        for (int i = 0; i < n; i++) {
            long t0 = System.nanoTime();
            r.run();
            lat[i] = System.nanoTime() - t0;
        }
        Arrays.sort(lat);
        double mean = 0;
        for (long v : lat) mean += v;
        mean /= n;
        System.out.printf("{\"case\":\"%s\",\"n\":%d,\"mean_ns\":%.1f,\"p50_ns\":%d,\"p99_ns\":%d}%n",
                label, n, mean, lat[n / 2], lat[(int) Math.ceil(n * 0.99) - 1]);
    }
}
