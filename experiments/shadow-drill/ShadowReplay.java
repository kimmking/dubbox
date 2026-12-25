package dev.dubbox.shadow;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Hashes;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.core.gov.JsonlCallLedger;
import dev.dubbox.core.gov.PolicyCache;
import dev.dubbox.core.gov.PolicySnapshot;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 影子流量离线演练（P1 剩余项「影子流量」的本仓库可执行部分，不是 2 周生产影子）。
 *
 * <p>拓扑：回放客户端按目标 QPS 向主服务发请求；主服务响应同步返回，同时把「同一请求」
 * 异步镜像到影子 Dubbox 服务（带治理策略：max_message_bytes=256）。统计主/影子一致率、
 * 影子策略拒绝分类、镜像不一致数、主/影子延迟分位。结果与原始数据脱敏（只含数字，不含主机/IP）。
 *
 * <p>依赖仅 dubbox-core / dubbox-transport-http + JDK；mTLS 使用 dubbox-transport-http/certs。
 */
public final class ShadowReplay {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static final String SERVICE = "shadow.v1.OrderService";
    private static final String GET_ORDER = SERVICE + "/GetOrder";
    private static final String CREATE_ORDER = SERVICE + "/CreateOrder";

    public static void main(String[] args) throws Exception {
        int primaryPort = 19444;
        int shadowPort = 19445;
        int qps = 100;
        int durationSec = 20;
        String certDir = "dubbox-transport-http/certs";
        String outDir = "experiments/shadow-drill/out";
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-primary-port" -> primaryPort = Integer.parseInt(args[++i]);
                case "-shadow-port" -> shadowPort = Integer.parseInt(args[++i]);
                case "-qps" -> qps = Integer.parseInt(args[++i]);
                case "-duration-s" -> durationSec = Integer.parseInt(args[++i]);
                case "-certs" -> certDir = args[++i];
                case "-out" -> outDir = args[++i];
                default -> throw new IllegalArgumentException("unknown arg: " + args[i]);
            }
        }
        Path out = Path.of(outDir);
        Files.createDirectories(out);
        Path shadowLedgerPath = out.resolve("shadow-ledger.jsonl");
        Files.deleteIfExists(shadowLedgerPath);

        javax.net.ssl.SSLContext serverCtx = Pem.context(certDir + "/server.pem", certDir + "/server.key", certDir + "/ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context(certDir + "/client.pem", certDir + "/client.key", certDir + "/ca.pem");

        PolicyCache shadowPolicy = new PolicyCache();
        shadowPolicy.apply(PolicySnapshot.builder(1).maxMessageBytes(256).retryBudgetRatio(0.10).build());
        JsonlCallLedger shadowLedger = new JsonlCallLedger(shadowLedgerPath);

        H2Server primary = new H2Server(primaryPort, HASH, serverCtx, null, null, null);
        H2Server shadow = new H2Server(shadowPort, HASH, serverCtx, shadowPolicy, shadowLedger, null);
        register(primary);
        register(shadow);
        Thread primaryThread = startServer(primary, "primary");
        Thread shadowThread = startServer(shadow, "shadow");
        awaitPort(primaryPort);
        awaitPort(shadowPort);

        HttpClientTransport primaryTransport = new HttpClientTransport("https://127.0.0.1:" + primaryPort, clientCtx);
        HttpClientTransport shadowTransport = new HttpClientTransport("https://127.0.0.1:" + shadowPort, clientCtx);

        ExecutorService mirrorPool = Executors.newFixedThreadPool(4);
        AtomicLong requests = new AtomicLong();
        AtomicLong primaryOk = new AtomicLong();
        AtomicLong primaryErrors = new AtomicLong();
        AtomicLong shadowOk = new AtomicLong();
        AtomicLong mirrorMismatch = new AtomicLong();
        AtomicLong mirrorErrors = new AtomicLong();
        Map<String, AtomicLong> shadowRejected = new ConcurrentHashMap<>();
        List<Long> primaryLatencies = new ArrayList<>();
        List<Long> shadowLatencies = new ArrayList<>();

        long startedNs = System.nanoTime();
        long endNs = startedNs + durationSec * 1_000_000_000L;
        int sent = 0;
        double rndOversizeRate = 0.02;
        while (System.nanoTime() < endNs) {
            long slotNs = startedNs + (long) sent * 1_000_000_000L / qps;
            long nowNs = System.nanoTime();
            if (slotNs > nowNs) {
                long sleepMs = (slotNs - nowNs) / 1_000_000L;
                if (sleepMs > 0) Thread.sleep(sleepMs);
            }
            boolean oversize = ThreadLocalRandom.current().nextDouble() < rndOversizeRate;
            boolean write = !oversize && ThreadLocalRandom.current().nextInt(100) < 12;
            String method = write ? CREATE_ORDER : GET_ORDER;
            byte[] body = oversize ? new byte[400] : (write ? ("create-order-" + sent + "-payload").getBytes(StandardCharsets.UTF_8)
                    : ("get-order-" + sent).getBytes(StandardCharsets.UTF_8));
            CallContext.Builder cb = CallContext.builder(System.currentTimeMillis() + 10_000).schemaHash(HASH);
            if (write) cb.write(true).idempotencyKey("idem-" + sent);
            Request req = new Request("/" + method, cb.build().toHeaders(), body);
            sent++;

            byte[] primaryBody = null;
            boolean primarySuccess = false;
            long t0 = System.nanoTime();
            try {
                Response resp = primaryTransport.send(req);
                primarySuccess = true;
                primaryBody = resp.body();
                primaryOk.incrementAndGet();
            } catch (DubboxException e) {
                primaryErrors.incrementAndGet();
            } finally {
                primaryLatencies.add(System.nanoTime() - t0);
            }
            requests.incrementAndGet();

            final byte[] expected = primaryBody;
            final boolean pOk = primarySuccess;
            mirrorPool.submit(() -> {
                long s0 = System.nanoTime();
                try {
                    Response resp = shadowTransport.send(req);
                    if (!pOk) {
                        mirrorErrors.incrementAndGet();
                    } else if (!Arrays.equals(expected, resp.body())) {
                        mirrorMismatch.incrementAndGet();
                    } else {
                        shadowOk.incrementAndGet();
                    }
                } catch (DubboxException e) {
                    shadowRejected.computeIfAbsent(e.code(), k -> new AtomicLong()).incrementAndGet();
                } catch (RuntimeException e) {
                    mirrorErrors.incrementAndGet();
                } finally {
                    synchronized (shadowLatencies) { shadowLatencies.add(System.nanoTime() - s0); }
                }
            });
        }

        mirrorPool.shutdown();
        if (!mirrorPool.awaitTermination(60, TimeUnit.SECONDS)) mirrorPool.shutdownNow();
        primary.stop();
        shadow.stop();
        primaryThread.join(2000);
        shadowThread.join(2000);
        shadowLedger.close();
        long elapsedMs = (System.nanoTime() - startedNs) / 1_000_000;
        long ledgerLines = Files.exists(shadowLedgerPath) ? Files.lines(shadowLedgerPath).count() : 0;

        StringBuilder rejected = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, AtomicLong> e : new TreeMap<>(shadowRejected).entrySet()) {
            if (!first) rejected.append(',');
            first = false;
            rejected.append('"').append(e.getKey()).append("\":").append(e.getValue().get());
        }
        rejected.append('}');
        String summary = "{\"requests\":" + requests.get()
                + ",\"duration_ms\":" + elapsedMs
                + ",\"target_qps\":" + qps
                + ",\"achieved_qps\":" + (elapsedMs == 0 ? 0 : requests.get() * 1000.0 / elapsedMs)
                + ",\"primary_ok\":" + primaryOk.get()
                + ",\"primary_errors\":" + primaryErrors.get()
                + ",\"shadow_ok\":" + shadowOk.get()
                + ",\"shadow_rejected\":" + rejected
                + ",\"mirror_mismatch\":" + mirrorMismatch.get()
                + ",\"mirror_errors\":" + mirrorErrors.get()
                + ",\"primary_p50_us\":" + percentileMicros(primaryLatencies, 0.50)
                + ",\"primary_p99_us\":" + percentileMicros(primaryLatencies, 0.99)
                + ",\"shadow_p50_us\":" + percentileMicros(shadowLatencies, 0.50)
                + ",\"shadow_p99_us\":" + percentileMicros(shadowLatencies, 0.99)
                + ",\"shadow_ledger_lines\":" + ledgerLines
                + "}";
        Files.writeString(out.resolve("summary.json"), summary + "\n", StandardCharsets.UTF_8);
        System.out.println("SHADOW_SUMMARY " + summary);
    }

    private static void register(H2Server server) {
        server.register(GET_ORDER, (ctx, body) ->
                Hashes.sha256Hex(body == null ? new byte[0] : body).getBytes(StandardCharsets.UTF_8));
        server.registerWrite(CREATE_ORDER, (ctx, body) ->
                Hashes.sha256Hex(body == null ? new byte[0] : body).getBytes(StandardCharsets.UTF_8));
    }

    private static Thread startServer(H2Server server, String name) {
        Thread t = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) {}
        }, "shadow-replay-" + name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void awaitPort(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", port)) { return; }
            catch (IOException e) { Thread.sleep(50); }
        }
        throw new IllegalStateException("port not ready: " + port);
    }

    private static double percentileMicros(List<Long> samples, double p) {
        if (samples == null || samples.isEmpty()) return 0;
        long[] arr = new long[samples.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = samples.get(i);
        Arrays.sort(arr);
        int idx = (int) Math.min(arr.length - 1, Math.ceil(p * arr.length) - 1);
        if (idx < 0) idx = 0;
        return arr[idx] / 1000.0;
    }
}
