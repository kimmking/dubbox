package dev.dubbox.transport;

import dev.dubbox.codec.Proto;
import dev.dubbox.core.CallContext;
import java.util.ArrayList;
import java.util.List;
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
    private static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";
    private static final byte[] BODY = new Proto.Writer().varint(1, 1).bytes(2, new byte[64]).toBytes();

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        javax.net.ssl.SSLContext serverCtx = Pem.context(args[1], args[2], args[3]);
        javax.net.ssl.SSLContext clientCtx = Pem.context(args[1], args[2], args[3]);

        H2Server server = new H2Server(port, HASH, serverCtx);
        server.register("dubbox.bench.v1.Bench/Echo", (ctx, body) -> body);
        Thread serverThread = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) {}
        });
        long t0 = System.nanoTime();
        serverThread.start();
        // 等就绪
        while (System.currentTimeMillis() < System.currentTimeMillis() + 5000) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(20); }
        }
        long startupMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("{\"startup_ms\":" + startupMs + "}");

        HttpClientTransport client = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
        // 预热 100 次
        for (int i = 0; i < 100; i++) call(client);

        // sequential：20000 次顺序 unary
        List<Long> seq = new ArrayList<>(20000);
        for (int i = 0; i < 20000; i++) {
            long s = System.nanoTime();
            call(client);
            seq.add(System.nanoTime() - s);
        }
        printStats("sequential", seq);

        // concurrent8：8 路同连接多路复用，24000 次
        List<Long> conc = java.util.Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch done = new CountDownLatch(8);
        for (int t = 0; t < 8; t++) {
            pool.submit(() -> {
                try {
                    for (int i = 0; i < 3000; i++) {
                        long s = System.nanoTime();
                        call(client);
                        conc.add(System.nanoTime() - s);
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();
        pool.shutdown();
        printStats("concurrent8", conc);
        server.stop();
    }

    private static void call(HttpClientTransport client) {
        CallContext ctx = CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH).build();
        client.call("dubbox.bench.v1.Bench/Echo", ctx, BODY);
    }

    private static void printStats(String scenario, List<Long> ns) {
        ns.sort(Long::compare);
        int n = ns.size();
        double p50 = ns.get(n / 2) / 1000.0;
        double p99 = ns.get((int) (n * 0.99)) / 1000.0;
        double mean = ns.stream().mapToLong(Long::longValue).average().orElse(0) / 1000.0;
        System.out.printf("{\"scenario\":\"%s\",\"n\":%d,\"mean_us\":%.1f,\"p50_us\":%.1f,\"p99_us\":%.1f,\"rps\":%.0f}%n",
                scenario, n, mean, p50, p99, n / (ns.stream().mapToLong(Long::longValue).sum() / 1e9));
    }
}
