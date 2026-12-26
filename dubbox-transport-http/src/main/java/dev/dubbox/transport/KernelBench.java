package dev.dubbox.transport;

import dev.dubbox.codec.Proto;
import dev.dubbox.core.CallContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 内核级 p99 验收（P0 退出条件：单路稳态与 8 路并发 p99 ≤ grpc-java +10%，同轮对照）。
 * 用法：java -cp ... dev.dubbox.transport.KernelBench <port> <cert> <key> <ca>
 * 输出 JSON：sequential（20000 次）与 concurrent8（24000 次，8 路同连接多路复用）。
 * 对照基准：E2 jdk17-opt 119.7µs / 353.6µs，grpc-java 184.7µs / 274.3µs（同机同口径）。
 */
public final class KernelBench {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static final int DEFAULT_PAYLOAD_BYTES = 64;
    private static byte[] BODY = body(DEFAULT_PAYLOAD_BYTES);

    private static byte[] body(int payloadBytes) {
        return new Proto.Writer().varint(1, 1).bytes(2, new byte[payloadBytes]).toBytes();
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        // 可选第 5 参数：payload 字节数（默认 64；E6 大包对照用）
        int payloadBytes = args.length > 4 ? Integer.parseInt(args[4]) : DEFAULT_PAYLOAD_BYTES;
        BODY = body(payloadBytes);
        // ROADMAP 主题 4：客户端可指向中间代理（DelayProxy / netem 等效），服务端仍在本进程端口
        int clientPort = Integer.getInteger("kb.clientPort", port);
        // ROADMAP 主题 4：RTT 扫描时可用 -Dkb.seqN / -Dkb.concPerThread 缩短每点时长（默认仍是 20000 / 3000）
        int seqN = Integer.getInteger("kb.seqN", 20000);
        int concPerThread = Integer.getInteger("kb.concPerThread", 3000);
        javax.net.ssl.SSLContext serverCtx = Pem.context(args[1], args[2], args[3]);
        // P1：H2Server 强制 mTLS 后，客户端使用同目录的 client.pem / client.key（存在时）
        java.nio.file.Path certDir = java.nio.file.Path.of(args[1]).toAbsolutePath().getParent();
        String clientCert = java.nio.file.Files.exists(certDir.resolve("client.pem"))
                ? certDir.resolve("client.pem").toString() : args[1];
        String clientKey = java.nio.file.Files.exists(certDir.resolve("client.key"))
                ? certDir.resolve("client.key").toString() : args[2];
        javax.net.ssl.SSLContext clientCtx = Pem.context(clientCert, clientKey, args[3]);

        H2Server server = new H2Server(port, HASH, serverCtx);
        server.register("dubbox.bench.v1.Bench/Echo", (ctx, body) -> body);

        Thread serverThread = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) {}
        });
        serverThread.setDaemon(true);
        long t0 = System.nanoTime();
        serverThread.start();
        // 等就绪（固定截止时刻；用两个 currentTimeMillis() 比较会恒为真→服务端失败时永久卡死）
        long readyDeadline = System.currentTimeMillis() + 8000;
        boolean ready = false;
        while (System.currentTimeMillis() < readyDeadline && !ready) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", port)) { ready = true; }
            catch (Exception e) { Thread.sleep(20); }
        }
        if (!ready) throw new IllegalStateException("H2Server not ready on port " + port);
        long startupMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("{\"startup_ms\":" + startupMs + "}");

        // 主题 14：客户端可选（-Dkb.client=h2tls 用直连 H2TlsTransport；默认 httpclient 走 JDK HttpClient）
        String clientKind = System.getProperty("kb.client", "httpclient");
        boolean useH2Tls = "h2tls".equalsIgnoreCase(clientKind);
        HttpClientTransport jdkClient = useH2Tls ? null
                : new HttpClientTransport("https://127.0.0.1:" + clientPort, clientCtx);
        H2TlsTransport h2Client = useH2Tls
                ? new H2TlsTransport("https://127.0.0.1:" + clientPort, clientCtx) : null;
        if (h2Client != null && Boolean.getBoolean("kb.preconnect")) {
            // 主题 15 残余（10 ms netem p99 尖刺）：把池内 TLS 握手移到测量窗口之外
            h2Client.preConnect();
        }
        System.out.println("{\"client\":\"" + (useH2Tls ? "h2tls" : "httpclient") + "\"}");
        // 预热 3000 次（E2 实证：100 次不足以让 HttpClient 路径 JIT 完全优化，p99 尾巴含编译暂停）
        for (int i = 0; i < Math.min(3000, Math.max(200, seqN)); i++) call(jdkClient, h2Client);

        // sequential：20000 次顺序 unary
        List<Long> seq = new ArrayList<>(seqN);
        for (int i = 0; i < seqN; i++) {
            long s = System.nanoTime();
            call(jdkClient, h2Client);
            seq.add(System.nanoTime() - s);
        }
        printStats("sequential", seq, payloadBytes);

        // concurrent8：8 路同连接多路复用，24000 次
        List<Long> conc = java.util.Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch done = new CountDownLatch(8);
        for (int t = 0; t < 8; t++) {
            pool.submit(() -> {
                try {
                    dev.dubbox.core.Request req = prebuiltRequest(); // 每线程复用一个 Request（E2 实证）
                    for (int i = 0; i < concPerThread; i++) {
                        long s = System.nanoTime();
                        if (h2Client != null) h2Client.send(req); else jdkClient.send(req);
                        conc.add(System.nanoTime() - s);
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();
        pool.shutdown();
        printStats("concurrent8", conc, payloadBytes);
        if (h2Client != null) h2Client.close();
        server.stop();
    }

    // 客户端复用：预构建 headers 模板，每调用只原地更新 deadline（避免 CallContext/头集每调用分配）
    private static final java.util.Map<String, String> HEADERS = new java.util.LinkedHashMap<>();

    static {
        HEADERS.put("dubbox-version", "1");
        HEADERS.put("dubbox-schema-hash", HASH);
    }

    private static void call(HttpClientTransport client, H2TlsTransport h2) {
        // 每调用新建头集（并发场景下共享可变 HashMap 的 put 会竞争/损坏）
        Map<String, String> h = new LinkedHashMap<>(HEADERS);
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 60_000));
        dev.dubbox.core.Request req = new dev.dubbox.core.Request("/dubbox.bench.v1.Bench/Echo", h, BODY);
        if (h2 != null) h2.send(req); else client.send(req);
    }

    // 预建 Request 模板：每线程复用一个（deadline 不更新，bench 场景可接受）
    private static dev.dubbox.core.Request prebuiltRequest() {
        Map<String, String> h = new LinkedHashMap<>(HEADERS);
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 3600_000));
        return new dev.dubbox.core.Request("/dubbox.bench.v1.Bench/Echo", h, BODY);
    }

    private static void printStats(String scenario, List<Long> ns, int payloadBytes) {
        ns.sort(Long::compare);
        int n = ns.size();
        double p50 = ns.get(n / 2) / 1000.0;
        double p99 = ns.get((int) (n * 0.99)) / 1000.0;
        double mean = ns.stream().mapToLong(Long::longValue).average().orElse(0) / 1000.0;
        System.out.printf("{\"scenario\":\"%s\",\"payload_bytes\":%d,\"n\":%d,\"mean_us\":%.1f,\"p50_us\":%.1f,\"p99_us\":%.1f,\"rps\":%.0f}%n",
                scenario, payloadBytes, n, mean, p50, p99, n / (ns.stream().mapToLong(Long::longValue).sum() / 1e9));
    }
}
