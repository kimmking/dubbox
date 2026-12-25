package dev.dubbox.transport;

import dev.dubbox.core.CallContext;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 长稳压测工具（B8）：在进程内启动 H2Server + HttpClientTransport，按固定并发持续发调用，
 * 每秒采样堆内存、活跃连接/流/线程与延迟分位，输出 JSONL 供趋势与泄漏分析。
 *
 * <p>用法：{@code KernelSoak <durationSec> <concurrency> <out.jsonl> [bodyBytes]}；
 * 默认 30 s / 8 并发 / 256 B 请求体；不依赖外部组件，不写入内核热路径。</p>
 */
public final class KernelSoak {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static final String METHOD = "dubbox.soak.v1.Echo/Echo"; // 无前导 /：HttpClientTransport.call 会补 /

    public static void main(String[] args) throws Exception {
        int durationSec = args.length > 0 ? Integer.parseInt(args[0]) : 30;
        int concurrency = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        Path out = Path.of(args.length > 2 ? args[2] : "soak-results/soak-" + System.currentTimeMillis() + ".jsonl");
        int bodyBytes = args.length > 3 ? Integer.parseInt(args[3]) : 256;
        String certDir = args.length > 4 ? args[4] : "dubbox-transport-http/certs";
        if (durationSec < 1 || concurrency < 1 || bodyBytes < 0) {
            throw new IllegalArgumentException("durationSec/concurrency >= 1, bodyBytes >= 0");
        }
        // 与 ConformanceTest 同口径：TLSv1.3 + ALPN h2 + mTLS；明文 http:// 下
        // JDK HttpClient 会走 HTTP/1.1 Upgrade 而非 HTTP/2 prior-knowledge。
        javax.net.ssl.SSLContext serverCtx = Pem.context(
                certDir + "/server.pem", certDir + "/server.key", certDir + "/ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context(
                certDir + "/client.pem", certDir + "/client.key", certDir + "/ca.pem");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        Files.createDirectories(out.toAbsolutePath().getParent());
        H2Server server = new H2Server(port, HASH, serverCtx);
        server.register(METHOD, (c, b) -> b);
        Thread st = new Thread(() -> {
            try { server.start(); } catch (IOException ignored) { }
        });
        st.setDaemon(true);
        st.start();
        long ready = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < ready) {
            try (Socket probe = new Socket("127.0.0.1", port)) { break; }
            catch (IOException e) { Thread.sleep(20); }
        }

        HttpClientTransport client = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
        byte[] body = new byte[bodyBytes];
        Arrays.fill(body, (byte) 'x');
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong ok = new AtomicLong();
        AtomicLong err = new AtomicLong();
        java.util.concurrent.atomic.AtomicReference<String> firstError = new java.util.concurrent.atomic.AtomicReference<>();
        long[] latencies = new long[200_000]; // 环形延迟样本（~1.6 MiB，避免影响堆趋势）
        AtomicInteger latIdx = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        long end = System.currentTimeMillis() + durationSec * 1000L;
        for (int i = 0; i < concurrency; i++) {
            pool.submit(() -> {
                while (running.get() && System.currentTimeMillis() < end) {
                    long t0 = System.nanoTime();
                    try {
                        CallContext ctx = CallContext.builder(System.currentTimeMillis() + 5000)
                                .schemaHash(HASH).build();
                        byte[] resp = client.call(METHOD, ctx, body);
                        if (resp.length != body.length) err.incrementAndGet();
                        else ok.incrementAndGet();
                    } catch (RuntimeException e) {
                        err.incrementAndGet();
                        firstError.compareAndSet(null, e + (e.getCause() == null ? "" : " <- " + e.getCause()));
                    }
                    long us = (System.nanoTime() - t0) / 1000;
                    latencies[latIdx.getAndIncrement() % latencies.length] = us;
                }
            });
        }
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            for (int sec = 1; sec <= durationSec; sec++) {
                Thread.sleep(1000);
                int count = Math.min(latIdx.get(), latencies.length);
                long[] sample = Arrays.copyOf(latencies, count);
                Arrays.sort(sample);
                int n = 0;
                while (n < sample.length && sample[n] == 0) n++; // 跳过尚未填充的环槽
                int valid = sample.length - n;
                long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
                String line = String.format(java.util.Locale.ROOT,
                        "{\"sec\":%d,\"ok\":%d,\"err\":%d,\"heap_mb\":%.1f,\"active_conn\":%d,"
                                + "\"rejected_conn\":%d,\"active_streams\":%d,\"global_streams\":%d,"
                                + "\"p50_us\":%d,\"p99_us\":%d}",
                        sec, ok.get(), err.get(), heap / 1048576.0, server.activeConnections(),
                        server.rejectedConnections(), server.activeStreams(), server.activeGlobalStreams(),
                        valid == 0 ? 0 : sample[n + valid / 2],
                        valid == 0 ? 0 : sample[Math.min(sample.length - 1, n + (int) (valid * 0.99))]);
                w.write(line);
                w.newLine();
                w.flush();
            }
        }
        running.set(false);
        pool.shutdownNow();
        pool.awaitTermination(2, TimeUnit.SECONDS);
        server.stop();
        System.out.printf(java.util.Locale.ROOT,
                "SOAK duration=%ds concurrency=%d body=%dB ok=%d err=%d firstError=%s out=%s%n",
                durationSec, concurrency, bodyBytes, ok.get(), err.get(), firstError.get(), out);
    }
}
