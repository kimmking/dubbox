package dubbox.bench.v1;

import dev.dubbox.codec.Proto;
import dev.dubbox.core.Request;
import dev.dubbox.transport.HttpClientTransport;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;

/**
 * P4 公平基准：独立 Dubbox 客户端（与 KernelBench 同口径：预热 3000 → sequential 20000 → concurrent8 24000）。
 * 用法：java -cp ... dubbox.bench.v1.FairBenchClient <host> <port> <tls|plain>
 *       [payloadBytes=64] [seqN=20000] [concThreads=8] [concPerThread=3000] [certDir] [warmupN=3000]
 * 连接池由 -Ddubbox.http.pool=N 指定（1/4/8）。
 */
public final class FairBenchClient {
    private static final String HASH = KernelBenchHash.HASH;
    private static final Map<String, String> HEADERS = new LinkedHashMap<>();

    static {
        HEADERS.put("dubbox-version", "1");
        HEADERS.put("dubbox-schema-hash", HASH);
        HEADERS.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 3600_000L));
    }

    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        boolean tls = "tls".equals(args[2]);
        int payloadBytes = args.length > 3 ? Integer.parseInt(args[3]) : 64;
        int seqN = args.length > 4 ? Integer.parseInt(args[4]) : 20000;
        int concThreads = args.length > 5 ? Integer.parseInt(args[5]) : 8;
        int concPerThread = args.length > 6 ? Integer.parseInt(args[6]) : 3000;
        String certDir = args.length > 7 ? args[7] : "/root/dubbox-p3/certs";
        int warmupN = args.length > 8 ? Integer.parseInt(args[8]) : 3000;

        SSLContext ctx = tls ? PemContext.load(certDir + "/client.pem", certDir + "/client.key", certDir + "/ca.pem") : null;
        String scheme = tls ? "https" : "http";
        HttpClientTransport client = new HttpClientTransport(scheme + "://" + host + ":" + port, ctx);
        byte[] body = new Proto.Writer().varint(1, 1).bytes(2, new byte[payloadBytes]).toBytes();
        Request template = new Request("/dubbox.bench.v1.Bench/Echo", new LinkedHashMap<>(HEADERS), body);

        for (int i = 0; i < warmupN; i++) client.send(template);

        // ROADMAP 主题 15 残余（10 ms netem concurrent8 p99 62–76 ms 尖刺归因）：
        // HttpClientTransport 的连接池是「每线程绑定」，单线程 warmup 只打通 1 条连接；
        // 并发阶段的其余 7 个线程会各自新建 HTTP/2 连接（TLS 握手在 10 ms RTT 下 ~60–76 ms），
        // 落在测量窗口内形成 p99 尖刺。先以 concThreads 个线程各跑 1 次把池内连接全部建好并完成握手。
        ExecutorService pre = Executors.newFixedThreadPool(concThreads);
        CountDownLatch preDone = new CountDownLatch(concThreads);
        for (int t = 0; t < concThreads; t++) {
            pre.submit(() -> {
                try { client.send(template); } finally { preDone.countDown(); }
            });
        }
        preDone.await();
        pre.shutdown();

        List<Long> seq = new ArrayList<>(seqN);
        for (int i = 0; i < seqN; i++) {
            long s = System.nanoTime();
            client.send(template);
            seq.add(System.nanoTime() - s);
        }
        printStats("sequential", seq, payloadBytes);

        List<Long> conc = Collections.synchronizedList(new ArrayList<>(concThreads * concPerThread));
        ExecutorService pool = Executors.newFixedThreadPool(concThreads);
        CountDownLatch done = new CountDownLatch(concThreads);
        for (int t = 0; t < concThreads; t++) {
            pool.submit(() -> {
                try {
                    Request req = new Request("/dubbox.bench.v1.Bench/Echo", new LinkedHashMap<>(HEADERS), body);
                    for (int i = 0; i < concPerThread; i++) {
                        long s = System.nanoTime();
                        client.send(req);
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
    }

    private static void printStats(String scenario, List<Long> ns, int payloadBytes) {
        ns.sort(Long::compare);
        int n = ns.size();
        double p50 = ns.get(n / 2) / 1000.0;
        double p99 = ns.get((int) (n * 0.99)) / 1000.0;
        double mean = ns.stream().mapToLong(Long::longValue).average().orElse(0) / 1000.0;
        int poolSize = Integer.getInteger("dubbox.http.pool", 4);
        System.out.printf("{\"scenario\":\"%s\",\"payload_bytes\":%d,\"n\":%d,\"pool\":%d,\"mean_us\":%.1f,\"p50_us\":%.1f,\"p99_us\":%.1f,\"rps\":%.0f}%n",
                scenario, payloadBytes, n, poolSize, mean, p50, p99,
                n / (ns.stream().mapToLong(Long::longValue).sum() / 1e9));
    }
}
