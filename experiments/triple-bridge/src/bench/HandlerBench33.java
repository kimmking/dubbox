package dev.dubbox.bridge.bench;

import dev.dubbox.bridge.triple.GrpcTripleClient;
import dev.dubbox.bridge.triple.ProtoSchema;
import dev.dubbox.bridge.triple.TripleBridge;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 桥 handler 级延迟（3.3 Triple 直连桥）：不含客户端→桥端点的共享 hop，只测
 * 「JSON 请求 → TripleBridge.handle → Dubbo 3.3.8 Triple provider（gRPC 兼容 h2c）→ JSON 响应」。
 * 用法：{@code HandlerBench33 <triPort> <protoset> <payloadBytes> <warmup> <seqN> <rounds>}。
 */
public final class HandlerBench33 {
    private HandlerBench33() { }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        ProtoSchema schema = ProtoSchema.load(Path.of(args[1]));
        int payload = Integer.parseInt(args[2]);
        int warmup = args.length > 3 ? Integer.parseInt(args[3]) : 2000;
        int seqN = args.length > 4 ? Integer.parseInt(args[4]) : 1000;
        int rounds = args.length > 5 ? Integer.parseInt(args[5]) : 3;

        GrpcTripleClient client = new GrpcTripleClient("http://127.0.0.1:" + port);
        TripleBridge bridge = new TripleBridge(schema, client, "dubbox.bridge.triple.v1.BridgeEcho");
        StringBuilder sb = new StringBuilder(payload);
        for (int i = 0; i < payload; i++) sb.append((char) ('a' + (i % 26)));
        byte[] req = ("{\"method\":\"echo\",\"message\":{\"payload\":\"" + sb + "\"}}")
                .getBytes(StandardCharsets.UTF_8);

        for (int i = 0; i < warmup; i++) bridge.handle(null, req);
        for (int r = 1; r <= rounds; r++) {
            List<Long> lat = new ArrayList<>(seqN);
            int errors = 0;
            for (int i = 0; i < seqN; i++) {
                long t0 = System.nanoTime();
                try {
                    bridge.handle(null, req);
                } catch (RuntimeException e) {
                    errors++;
                    if (errors <= 3) System.err.println("triple33 handler error: " + e);
                }
                lat.add(System.nanoTime() - t0);
            }
            BridgeBench.printStats("handler", "triple33", payload, r, lat, errors);
        }
    }
}