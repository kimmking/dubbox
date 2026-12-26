import dev.dubbox.core.Request;
import dev.dubbox.wasm.WasmInterceptor;
import dev.dubbox.wasm.WasmModule;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 主题 17：WASM 拦截器 onRequest 热路径成本隔离测量（allow-all 模块，64 B 请求）。 */
public final class WasmInterceptorCostBench {
    public static void main(String[] a) {
        int n = a.length > 0 ? Integer.parseInt(a[0]) : 200000;
        // allow-all: (i32,i32,i32)->i32 { i32.const 0; end }
        byte[] allowAll = {
            0x00,0x61,0x73,0x6d,1,0,0,0,
            0x01,0x08,0x01,0x60,0x03,0x7f,0x7f,0x7f,0x01,0x7f,
            0x03,0x02,0x01,0x00,
            0x07,0x0b,0x01,0x07,'o','n','_','c','a','l','l',0x00,0x00,
            0x0a,0x06,0x01,0x04,0x00,0x41,0x00,0x0b
        };
        WasmInterceptor ic = WasmInterceptor.load("allow-all", allowAll);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("dubbox-version", "1");
        h.put("dubbox-principal", "spiffe://dubbox.local/ns/default/sa/web");
        h.put("dubbox-schema-hash", "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc");
        h.put("dubbox-deadline", "4102444800");
        Request req = new Request("/dubbox.bench.v1.Bench/Echo", h, new byte[64]);

        // 预热
        for (int i = 0; i < 20000; i++) ic.onRequest(req);

        long[] lat = new long[n];
        for (int i = 0; i < n; i++) {
            long s = System.nanoTime();
            ic.onRequest(req);
            lat[i] = System.nanoTime() - s;
        }
        java.util.Arrays.sort(lat);
        double mean = 0;
        for (long v : lat) mean += v;
        mean /= n;
        System.out.printf("allow-all onRequest n=%d mean=%.1f ns p50=%.1f ns p99=%.1f ns%n",
                n, mean, lat[n/2] / 1.0, lat[(int)(n*0.99)] / 1.0);
        // 模块字节工具（与 WasmModule 常量同值）
        System.out.println("MAX_MODULE_BYTES=" + WasmModule.MAX_MODULE_BYTES
                + " MAX_MEMORY_PAGES=" + WasmModule.MAX_MEMORY_PAGES
                + " MAX_CALL_DEPTH=" + WasmModule.MAX_CALL_DEPTH);
    }
}
