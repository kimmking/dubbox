package dev.dubbox.bridge.bench;

import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;

/**
 * ROADMAP 主题 7 验收基准：同机同轮比较「2.7 泛化桥」与「3.3 Triple 直连桥」的端到端桥接延迟。
 * 同一客户端（Dubbox HttpClientTransport，mTLS）→ mTLS H2Server 桥端点 → 后端 provider → 返回 JSON。
 *
 * <p>用法：{@code BridgeBench <portBridge27> <portBridge33> <certDir> <payloadBytes> <seqN> <rounds> <warmup>}；
 * 每轮按交替顺序测两侧（奇偶轮互换先后），每侧 sequential {@code seqN} 次，输出 JSONL
 * （{@code {"bridge":"dubbo27"|"triple33","payload":...,"round":...,"mean_us":...,"p50_us":...,"p99_us":...}}）。</p>
 */
public final class BridgeBench {
    private static final String PATH_27 = "/dubbox.bridge.v1.DubboBridge/Invoke";
    private static final String PATH_33 = "/dubbox.bridge.v1.TripleBridge/Invoke";

    private BridgeBench() { }

    public static void main(String[] args) throws Exception {
        int port27 = Integer.parseInt(args[0]);
        int port33 = Integer.parseInt(args[1]);
        String certDir = args[2];
        int payloadBytes = Integer.parseInt(args[3]);
        int seqN = args.length > 4 ? Integer.parseInt(args[4]) : 2000;
        int rounds = args.length > 5 ? Integer.parseInt(args[5]) : 3;
        int warmup = args.length > 6 ? Integer.parseInt(args[6]) : 500;

        SSLContext clientCtx = Pem.context(certDir + "/client.pem", certDir + "/client.key", certDir + "/ca.pem");
        HttpClientTransport c27 = new HttpClientTransport("https://127.0.0.1:" + port27, clientCtx);
        HttpClientTransport c33 = new HttpClientTransport("https://127.0.0.1:" + port33, clientCtx);

        StringBuilder sb = new StringBuilder(payloadBytes);
        for (int i = 0; i < payloadBytes; i++) sb.append((char) ('a' + (i % 26)));
        String payload = sb.toString();
        byte[] body27 = ("{\"method\":\"echo\",\"types\":[\"java.lang.String\"],\"args\":[\"" + payload + "\"]}")
                .getBytes(StandardCharsets.UTF_8);
        byte[] body33 = ("{\"method\":\"echo\",\"message\":{\"payload\":\"" + payload + "\"}}")
                .getBytes(StandardCharsets.UTF_8);
        Request req27 = new Request(PATH_27, Map.of(), body27);
        Request req33 = new Request(PATH_33, Map.of(), body33);

        // 预热（两侧都跑，等 JIT / 连接建立稳定）
        for (int i = 0; i < warmup; i++) {
            check(c27.send(req27), body27.length, "dubbo27");
            check(c33.send(req33), body33.length, "triple33");
        }

        for (int r = 1; r <= rounds; r++) {
            boolean tripleFirst = (r % 2 == 0);
            if (tripleFirst) {
                measure("triple33", c33, req33, payloadBytes, r, seqN);
                measure("dubbo27", c27, req27, payloadBytes, r, seqN);
            } else {
                measure("dubbo27", c27, req27, payloadBytes, r, seqN);
                measure("triple33", c33, req33, payloadBytes, r, seqN);
            }
        }
    }

    private static void check(Response resp, int bodyLen, String bridge) {
        if (!resp.ok()) throw new IllegalStateException(bridge + " response not ok: " + resp.grpc() + " " + resp.grpcCode());
        if (resp.body() == null || resp.body().length == 0) {
            throw new IllegalStateException(bridge + " empty response body (request " + bodyLen + "B)");
        }
    }

    private static void measure(String bridge, HttpClientTransport client, Request req,
                                int payloadBytes, int round, int seqN) {
        List<Long> lat = new ArrayList<>(seqN);
        int errors = 0;
        for (int i = 0; i < seqN; i++) {
            long t0 = System.nanoTime();
            try {
                Response resp = client.send(req);
                if (!resp.ok()) errors++;
            } catch (RuntimeException e) {
                errors++;
                if (errors <= 3) System.err.println(bridge + " error: " + e);
            }
            lat.add(System.nanoTime() - t0);
        }
        printStats("bridge", bridge, payloadBytes, round, lat, errors);
    }

    /** 统一输出 JSONL：mode=bridge（端到端含共享 hop）/ handler（桥 handler 级）。 */
    static void printStats(String mode, String bridge, int payloadBytes, int round, List<Long> lat, int errors) {
        long[] a = new long[lat.size()];
        for (int i = 0; i < a.length; i++) a[i] = lat.get(i);
        java.util.Arrays.sort(a);
        double mean = 0;
        for (long v : a) mean += v / 1000.0;
        mean /= a.length;
        long p50 = a[a.length / 2] / 1000, p99 = a[(int) Math.min(a.length - 1, Math.ceil(a.length * 0.99) - 1)] / 1000;
        long rps = (long) (a.length / (mean * a.length / 1_000_000.0));
        System.out.printf(
                "{\"mode\":\"%s\",\"bridge\":\"%s\",\"payload\":%d,\"round\":%d,\"n\":%d,\"errors\":%d,"
                        + "\"mean_us\":%.2f,\"p50_us\":%d,\"p99_us\":%d,\"rps\":%d}%n",
                mode, bridge, payloadBytes, round, a.length, errors, mean, p50, p99, rps);
        System.out.flush();
    }
}