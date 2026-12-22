package dubbox.bench.grpc;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import io.grpc.stub.ClientCalls;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static dubbox.bench.grpc.GrpcBenchServer.ECHO;

/** grpc-java 客户端压测：与 JDK h2 客户端完全相同的消息、场景与统计口径。 */
public final class GrpcBenchClient {
    static final byte[] REQ = protobufMessage();

    static byte[] protobufMessage() {
        byte[] b = new byte[68];
        b[0] = 0x08;
        b[1] = 0x01;
        b[2] = 0x12;
        b[3] = 0x40;
        Arrays.fill(b, 4, 68, (byte) 'x');
        return b;
    }

    static SslContext ssl(String cert, String key, String ca) throws Exception {
        return GrpcSslContexts.forClient()
                .keyManager(new File(cert), new File(key))
                .trustManager(new File(ca))
                .build();
    }

    static ManagedChannel channel(int port, SslContext ssl) {
        return NettyChannelBuilder.forAddress("127.0.0.1", port)
                .sslContext(ssl)
                .build();
    }

    static byte[] call(Channel ch) {
        byte[] r = ClientCalls.blockingUnaryCall(ch, ECHO, CallOptions.DEFAULT, REQ);
        if (!Arrays.equals(r, REQ)) throw new IllegalStateException("bad response");
        return r;
    }

    static double pct(double[] sortedUs, double p) {
        int idx = (int) Math.ceil(p / 100.0 * sortedUs.length) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sortedUs.length) idx = sortedUs.length - 1;
        return sortedUs[idx];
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
                "{\"impl\":\"grpc-java\",\"scenario\":\"%s\",\"n\":%d,\"errors\":%d,\"rps\":%.0f,"
                        + "\"mean_us\":%.1f,\"p50_us\":%.1f,\"p90_us\":%.1f,\"p99_us\":%.1f,\"p999_us\":%.1f,\"max_us\":%.1f}",
                scenario, sorted.length, errors, sorted.length / wallSec, sum / sorted.length,
                pct(us, 50), pct(us, 90), pct(us, 99), pct(us, 99.9), us[us.length - 1]);
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String cert = args[1], key = args[2], ca = args[3];
        String out = args[4];
        int seqN = args.length > 5 ? Integer.parseInt(args[5]) : 20000;
        int coldN = args.length > 6 ? Integer.parseInt(args[6]) : 20;
        int threads = 8;
        int perThread = 3000;
        SslContext ssl = ssl(cert, key, ca);
        List<String> lines = new ArrayList<>();

        // 预热服务端（一次丢弃的连接），使 cold 场景只反映客户端新建连接的成本
        {
            ManagedChannel warm = channel(port, ssl);
            call(warm);
            warm.shutdownNow();
        }

        // 1) cold first call
        {
            long[] cold = new long[coldN];
            int errors = 0;
            for (int i = 0; i < coldN; i++) {
                ManagedChannel ch = channel(port, ssl);
                long t0 = System.nanoTime();
                try {
                    call(ch);
                } catch (Exception e) {
                    errors++;
                }
                cold[i] = System.nanoTime() - t0;
                ch.shutdownNow();
            }
            long[] sorted = cold.clone();
            Arrays.sort(sorted);
            lines.add(String.format(Locale.ROOT,
                    "{\"impl\":\"grpc-java\",\"scenario\":\"cold_first_call\",\"n\":%d,\"errors\":%d,\"median_ms\":%.2f,\"p90_ms\":%.2f,\"mean_ms\":%.2f}",
                    coldN, errors, sorted[sorted.length / 2] / 1e6, sorted[(int) (sorted.length * 0.9)] / 1e6,
                    Arrays.stream(cold).average().orElse(0) / 1e6));
        }

        ManagedChannel shared = channel(port, ssl);
        for (int i = 0; i < 3000; i++) call(shared);

        // 2) sequential
        {
            long[] seq = new long[seqN];
            int errors = 0;
            long wall0 = System.nanoTime();
            for (int i = 0; i < seqN; i++) {
                long t0 = System.nanoTime();
                try {
                    call(shared);
                } catch (Exception e) {
                    errors++;
                }
                seq[i] = System.nanoTime() - t0;
            }
            lines.add(statJson("sequential", seq, (System.nanoTime() - wall0) / 1e9, errors));
        }

        // 3) concurrent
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
                            call(shared);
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

        Files.write(Path.of(out), lines);
        for (String l : lines) System.out.println(l);
        shared.shutdownNow();
        System.exit(0);
    }

    @SuppressWarnings("unused")
    private static final String UNUSED = StandardCharsets.UTF_8.name();
}
