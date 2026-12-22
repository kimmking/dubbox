package dubbox.bench;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;

/**
 * JDK HttpClient(HTTP/2 + mTLS) 压测客户端：
 * cold_first_call（新连接含 TLS 握手）、sequential、concurrent8 三个场景。
 */
public final class BenchClient {
    static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";
    static final byte[] REQ = protobufMessage();

    // 一个 68 字节的 protobuf 消息：field1(seq=1) + field2(64 字节 payload)
    static byte[] protobufMessage() {
        byte[] b = new byte[68];
        b[0] = 0x08;
        b[1] = 0x01;
        b[2] = 0x12;
        b[3] = 0x40;
        Arrays.fill(b, 4, 68, (byte) 'x');
        return b;
    }

    static HttpRequest request(int port) {
        return HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/dubbox/bench.v1.Bench/Echo"))
                .version(HttpClient.Version.HTTP_2)
                .timeout(Duration.ofSeconds(5))
                .header("dubbox-version", "1")
                .header("dubbox-deadline", String.valueOf(System.currentTimeMillis() + 3_600_000L))
                .header("dubbox-schema-hash", HASH)
                .header("dubbox-tenant", "acme")
                .header("content-type", "application/dubbox+proto")
                .POST(HttpRequest.BodyPublishers.ofByteArray(REQ))
                .build();
    }

    static HttpClient client(SSLContext ctx) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .sslContext(ctx)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    static void check(HttpResponse<byte[]> resp) {
        if (resp.statusCode() != 200 || !Arrays.equals(resp.body(), REQ)) {
            throw new IllegalStateException("bad response status=" + resp.statusCode() + " len=" + resp.body().length + " ver=" + resp.version());
        }
    }

    static String statJson(String scenario, long[] nanos, double wallSec, int errors) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        double[] us = new double[sorted.length];
        double sum = 0;
        for (int i = 0; i < sorted.length; i++) {
            us[i] = sorted[i] / 1000.0;
            sum += us[i];
        }
        return String.format(Locale.ROOT,
                "{\"impl\":\"jdk-h2\",\"scenario\":\"%s\",\"n\":%d,\"errors\":%d,\"rps\":%.0f,"
                        + "\"mean_us\":%.1f,\"p50_us\":%.1f,\"p90_us\":%.1f,\"p99_us\":%.1f,\"p999_us\":%.1f,\"max_us\":%.1f}",
                scenario, sorted.length, errors, sorted.length / wallSec, sum / sorted.length,
                pct(us, 50), pct(us, 90), pct(us, 99), pct(us, 99.9), us[us.length - 1]);
    }

    static double pct(double[] sortedUs, double p) {
        int idx = (int) Math.ceil(p / 100.0 * sortedUs.length) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sortedUs.length) idx = sortedUs.length - 1;
        return sortedUs[idx];
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String cert = args[1], key = args[2], ca = args[3];
        String out = args[4];
        int seqN = args.length > 5 ? Integer.parseInt(args[5]) : 20000;
        int coldN = args.length > 6 ? Integer.parseInt(args[6]) : 20;
        int threads = 8;
        int perThread = 3000;
        SSLContext ctx = Pem.context(cert, key, ca);
        List<String> lines = new ArrayList<>();

        // 预热服务端（一次丢弃的连接），使 cold 场景只反映客户端新建连接的成本
        {
            HttpClient warm = client(ctx);
            check(warm.send(request(port), HttpResponse.BodyHandlers.ofByteArray()));
        }

        // 1) cold first call：每次新建 HttpClient（含 TCP + TLS1.3 mTLS 握手）
        {
            long[] cold = new long[coldN];
            long[] build = new long[coldN];
            int errors = 0;
            for (int i = 0; i < coldN; i++) {
                long b0 = System.nanoTime();
                HttpClient c = client(ctx);
                HttpRequest r = request(port);
                long t0 = System.nanoTime();
                build[i] = t0 - b0;
                try {
                    check(c.send(r, HttpResponse.BodyHandlers.ofByteArray()));
                } catch (Exception e) {
                    errors++;
                }
                cold[i] = System.nanoTime() - t0;
            }
            long[] sorted = cold.clone();
            Arrays.sort(sorted);
            long[] bSorted = build.clone();
            Arrays.sort(bSorted);
            lines.add(String.format(Locale.ROOT,
                    "{\"impl\":\"jdk-h2\",\"scenario\":\"cold_first_call\",\"n\":%d,\"errors\":%d,\"median_ms\":%.2f,\"p90_ms\":%.2f,\"mean_ms\":%.2f,\"client_build_ms\":%.3f,\"connect_and_first_rpc_ms\":%.2f}",
                    coldN, errors, sorted[sorted.length / 2] / 1e6, sorted[(int) (sorted.length * 0.9)] / 1e6,
                    Arrays.stream(cold).average().orElse(0) / 1e6, bSorted[bSorted.length / 2] / 1e6, sorted[sorted.length / 2] / 1e6));
        }

        HttpClient shared = client(ctx);
        HttpRequest req = request(port);

        // 2) sequential：预热 3000 次后测 seqN 次
        long[] seq;
        int seqErrors = 0;
        for (int i = 0; i < 3000; i++) {
            check(shared.send(req, HttpResponse.BodyHandlers.ofByteArray()));
        }
        {
            seq = new long[seqN];
            long wall0 = System.nanoTime();
            for (int i = 0; i < seqN; i++) {
                long t0 = System.nanoTime();
                try {
                    check(shared.send(req, HttpResponse.BodyHandlers.ofByteArray()));
                } catch (Exception e) {
                    seqErrors++;
                }
                seq[i] = System.nanoTime() - t0;
            }
            lines.add(statJson("sequential", seq, (System.nanoTime() - wall0) / 1e9, seqErrors));
        }

        // 3) concurrent: threads 个线程共享一个 HttpClient（HTTP/2 多路复用）
        {
            long[][] per = new long[threads][perThread];
            AtomicInteger errors = new AtomicInteger();
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            Thread[] ts = new Thread[threads];
            long wall0 = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                ts[t] = new Thread(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    for (int i = 0; i < perThread; i++) {
                        long t0 = System.nanoTime();
                        try {
                            check(shared.send(req, HttpResponse.BodyHandlers.ofByteArray()));
                        } catch (Exception e) {
                            errors.incrementAndGet();
                        }
                        per[tid][i] = System.nanoTime() - t0;
                    }
                });
                ts[t].start();
            }
            ready.await();
            go.countDown();
            for (Thread t : ts) t.join();
            double wallSec = (System.nanoTime() - wall0) / 1e9;
            long[] all = new long[threads * perThread];
            for (int t = 0; t < threads; t++) System.arraycopy(per[t], 0, all, t * perThread, perThread);
            lines.add(statJson("concurrent8", all, wallSec, errors.get()));
        }

        java.nio.file.Files.write(java.nio.file.Path.of(out), lines);
        for (String l : lines) System.out.println(l);
        System.exit(0);
    }

    @SuppressWarnings("unused")
    private static final String[] UNUSED = {"x", StandardCharsets.UTF_8.name()};

    @SuppressWarnings("unused")
    private static byte[] unused(ByteArrayOutputStream b) { return b.toByteArray(); }
}
