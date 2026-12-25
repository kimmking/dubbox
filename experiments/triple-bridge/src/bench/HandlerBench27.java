package dev.dubbox.bridge.bench;

import dev.dubbox.bridge.dubbo.DubboBridge;
import dev.dubbox.bridge.dubbo.DubboBridgeServer;
import dev.dubbox.core.CallContext;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.dubbo.rpc.service.GenericService;

/**
 * 桥 handler 级延迟（2.7 泛化桥）：不含客户端→桥端点的共享 mTLS H2Server hop，只测
 * 「JSON 请求 → DubboBridge.handle → 2.7 provider → JSON 响应」。
 * 用法：{@code HandlerBench27 <dubboUrl> <payloadBytes> <warmup> <seqN> <rounds>}；
 * 每次启动跑 warmup 后输出 rounds 个窗口的 JSONL（mean/p50/p99）。
 */
public final class HandlerBench27 {
    private HandlerBench27() { }

    public static void main(String[] args) {
        String url = args.length > 0 ? args[0] : "dubbo://127.0.0.1:20881";
        int payload = args.length > 1 ? Integer.parseInt(args[1]) : 64;
        int warmup = args.length > 2 ? Integer.parseInt(args[2]) : 2000;
        int seqN = args.length > 3 ? Integer.parseInt(args[3]) : 1000;
        int rounds = args.length > 4 ? Integer.parseInt(args[4]) : 3;

        GenericService svc = DubboBridgeServer.genericReference("dev.dubbox.bridge.bench.EchoService27", url);
        DubboBridge bridge = new DubboBridge(svc);
        StringBuilder sb = new StringBuilder(payload);
        for (int i = 0; i < payload; i++) sb.append((char) ('a' + (i % 26)));
        byte[] req = ("{\"method\":\"echo\",\"types\":[\"java.lang.String\"],\"args\":[\"" + sb + "\"]}")
                .getBytes(StandardCharsets.UTF_8);
        CallContext ctx = CallContext.builder(System.currentTimeMillis() + 3_600_000).build();

        for (int i = 0; i < warmup; i++) bridge.handle(ctx, req);
        for (int r = 1; r <= rounds; r++) {
            measure(bridge, ctx, req, payload, r, seqN);
        }
    }

    private static void measure(DubboBridge bridge, CallContext ctx, byte[] req, int payload, int round, int seqN) {
        List<Long> lat = new ArrayList<>(seqN);
        int errors = 0;
        for (int i = 0; i < seqN; i++) {
            long t0 = System.nanoTime();
            try {
                bridge.handle(ctx, req);
            } catch (RuntimeException e) {
                errors++;
                if (errors <= 3) System.err.println("dubbo27 handler error: " + e);
            }
            lat.add(System.nanoTime() - t0);
        }
        BridgeBench.printStats("handler", "dubbo27", payload, round, lat, errors);
    }
}