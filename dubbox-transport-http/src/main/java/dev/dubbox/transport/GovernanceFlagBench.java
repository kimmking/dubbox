package dev.dubbox.transport;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.Interceptor;
import dev.dubbox.core.Request;
import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.gov.CallLedger;
import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.GovernedClient;
import dev.dubbox.core.gov.JsonlCallLedger;
import dev.dubbox.core.gov.JsonlTelemetrySink;
import dev.dubbox.core.gov.PickFirstBalancer;
import dev.dubbox.core.gov.PolicyCache;
import dev.dubbox.core.gov.PolicySource;
import dev.dubbox.core.gov.StaticResolver;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;

/**
 * P5 治理热路径开销基准（与 KernelBench 同口径：预热 3000 → sequential 20000 → concurrent8 24000）。
 * 用法：java -cp ... dev.dubbox.transport.GovernanceFlagBench <port> <cert> <key> <ca> <flags>
 *       [payloadBytes=64] [seqN=20000] [concThreads=8] [concPerThread=3000] [workDir=/tmp/dubbox-gov-bench]
 *
 * <p>flags（逗号分隔）：none（裸内核，同 KernelBench）、gov-empty（GovernedClient 全 NOOP）、
 * policy、ledger、telemetry、interceptor、all（策略+账本+遥测+拦截器）、async-ledger / async-telemetry（仅对应 sink 异步）、
 * all-async（策略+拦截器+异步批量账本/采样遥测）。</p>
 */
public final class GovernanceFlagBench {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String cert = args[1], key = args[2], ca = args[3];
        String flags = args[4];
        int payloadBytes = args.length > 5 ? Integer.parseInt(args[5]) : 64;
        int seqN = args.length > 6 ? Integer.parseInt(args[6]) : 20000;
        int concThreads = args.length > 7 ? Integer.parseInt(args[7]) : 8;
        int concPerThread = args.length > 8 ? Integer.parseInt(args[8]) : 3000;
        Path workDir = Path.of(args.length > 9 ? args[9] : "/tmp/dubbox-gov-bench");
        java.nio.file.Files.createDirectories(workDir);

        boolean onPolicy = has(flags, "policy", "all", "all-async");
        boolean onLedger = has(flags, "ledger", "async-ledger", "all", "all-async");
        boolean onTelemetry = has(flags, "telemetry", "async-telemetry", "all", "all-async");
        boolean onInterceptor = has(flags, "interceptor", "all", "all-async");
        boolean asyncLedger = has(flags, "async-ledger", "all-async");
        boolean asyncTelemetry = has(flags, "async-telemetry", "all-async");
        boolean bare = "none".equals(flags);

        SSLContext serverCtx = Pem.context(cert, key, ca);
        java.nio.file.Path certDir = java.nio.file.Path.of(cert).toAbsolutePath().getParent();
        String clientCert = java.nio.file.Files.exists(certDir.resolve("client.pem"))
                ? certDir.resolve("client.pem").toString() : cert;
        String clientKey = java.nio.file.Files.exists(certDir.resolve("client.key"))
                ? certDir.resolve("client.key").toString() : key;
        SSLContext clientCtx = Pem.context(clientCert, clientKey, ca);

        PolicySource policy = onPolicy ? new PolicyCache() : null;
        CallLedger ledger = onLedger ? newLedger(workDir.resolve("ledger-" + flags + ".jsonl"), asyncLedger) : CallLedger.NOOP;
        TelemetrySink telemetry = onTelemetry ? newTelemetry(workDir.resolve("telemetry-" + flags + ".jsonl"), asyncTelemetry) : TelemetrySink.NOOP;
        List<Interceptor> interceptors = onInterceptor ? List.of(allowAllWasmInterceptor()) : List.of();

        H2Server server = new H2Server(port, HASH, serverCtx, policy, ledger, telemetry);
        server.register("dubbox.bench.v1.Bench/Echo", (ctx, body) -> body);
        Thread serverThread = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) {}
        });
        serverThread.setDaemon(true);
        serverThread.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(20); }
        }

        byte[] body = new dev.dubbox.codec.Proto.Writer().varint(1, 1)
                .bytes(2, new byte[payloadBytes]).toBytes();
        String url = "https://127.0.0.1:" + port;
        HttpClientTransport raw = bare ? new HttpClientTransport(url, clientCtx) : null;
        GovernedClient gov = bare ? null : newGovernedClient(url, clientCtx, policy, ledger, telemetry, interceptors);

        // 预热 3000
        for (int i = 0; i < 3000; i++) call(raw, gov, body, System.currentTimeMillis() + 3600_000L);

        List<Long> seq = new ArrayList<>(seqN);
        for (int i = 0; i < seqN; i++) {
            long s = System.nanoTime();
            call(raw, gov, body, System.currentTimeMillis() + 3600_000L);
            seq.add(System.nanoTime() - s);
        }
        printStats("sequential", flags, seq, payloadBytes);

        List<Long> conc = Collections.synchronizedList(new ArrayList<>(concThreads * concPerThread));
        ExecutorService pool = Executors.newFixedThreadPool(concThreads);
        CountDownLatch done = new CountDownLatch(concThreads);
        for (int t = 0; t < concThreads; t++) {
            pool.submit(() -> {
                try {
                    long dl = System.currentTimeMillis() + 3600_000L;
                    for (int i = 0; i < concPerThread; i++) {
                        long s = System.nanoTime();
                        call(raw, gov, body, dl);
                        conc.add(System.nanoTime() - s);
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();
        pool.shutdown();
        printStats("concurrent8", flags, conc, payloadBytes);
        if (ledger instanceof AutoCloseable ac) ac.close();
        if (telemetry instanceof AutoCloseable ac) ac.close();
        server.stop();
    }

    private static boolean has(String flags, String... names) {
        for (String n : names) for (String f : flags.split(",")) if (f.trim().equals(n)) return true;
        return false;
    }

    private static CallLedger newLedger(Path path, boolean async) throws Exception {
        if (async) {
            Class<?> c = Class.forName("dev.dubbox.core.gov.AsyncJsonlCallLedger");
            return (CallLedger) c.getConstructor(Path.class).newInstance(path);
        }
        return new JsonlCallLedger(path);
    }

    private static TelemetrySink newTelemetry(Path path, boolean async) throws Exception {
        if (async) {
            Class<?> c = Class.forName("dev.dubbox.core.gov.SamplingJsonlTelemetrySink");
            return (TelemetrySink) c.getConstructor(Path.class).newInstance(path);
        }
        return new JsonlTelemetrySink(path);
    }

    private static Interceptor allowAllWasmInterceptor() throws Exception {
        // allow-all WASM 模块：(i32,i32,i32)->i32 { i32.const 0; end }
        byte[] wasm = {
            0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            0x01, 0x08, 0x01, 0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f,
            0x03, 0x02, 0x01, 0x00,
            0x07, 0x0b, 0x01, 0x07, 'o', 'n', '_', 'c', 'a', 'l', 'l', 0x00, 0x00,
            0x0a, 0x06, 0x01, 0x04, 0x00, 0x41, 0x00, 0x0b
        };
        Class<?> mod = Class.forName("dev.dubbox.wasm.WasmModule");
        Object parsed = mod.getMethod("parse", byte[].class).invoke(null, (Object) wasm);
        Class<?> ic = Class.forName("dev.dubbox.wasm.WasmInterceptor");
        return (Interceptor) ic.getConstructor(String.class, mod).newInstance("allow-all", parsed);
    }

    private static GovernedClient newGovernedClient(String url, SSLContext clientCtx,
                                                    PolicySource policy, CallLedger ledger,
                                                    TelemetrySink telemetry, List<Interceptor> interceptors) {
        StaticResolver resolver = new StaticResolver()
                .put("dubbox.bench.v1.Bench", Endpoint.of(url));
        GovernedClient.Builder b = GovernedClient.builder(resolver,
                        ep -> new HttpClientTransport(ep.address(), clientCtx))
                .balancer(new PickFirstBalancer())
                .backoff(0, 0);
        if (policy != null) b.policySource(policy);
        if (ledger != CallLedger.NOOP) b.ledger(ledger);
        if (telemetry != TelemetrySink.NOOP) b.telemetry(telemetry);
        if (!interceptors.isEmpty()) b.interceptors(interceptors);
        return b.build();
    }

    private static void call(HttpClientTransport raw, GovernedClient gov, byte[] body, long deadlineMs) {
        if (raw != null) {
            java.util.Map<String, String> h = new java.util.LinkedHashMap<>();
            h.put("dubbox-version", "1");
            h.put("dubbox-schema-hash", HASH);
            h.put("dubbox-deadline", Long.toString(deadlineMs));
            raw.send(new Request("/dubbox.bench.v1.Bench/Echo", h, body));
        } else {
            gov.call("dubbox.bench.v1.Bench/Echo",
                    CallContext.builder(deadlineMs).schemaHash(HASH).build(), body);
        }
    }

    private static void printStats(String scenario, String flags, List<Long> ns, int payloadBytes) {
        ns.sort(Long::compare);
        int n = ns.size();
        double p50 = ns.get(n / 2) / 1000.0;
        double p99 = ns.get((int) (n * 0.99)) / 1000.0;
        double mean = ns.stream().mapToLong(Long::longValue).average().orElse(0) / 1000.0;
        System.out.printf("{\"scenario\":\"%s\",\"flags\":\"%s\",\"payload_bytes\":%d,\"n\":%d,\"mean_us\":%.1f,\"p50_us\":%.1f,\"p99_us\":%.1f,\"rps\":%.0f}%n",
                scenario, flags, payloadBytes, n, mean, p50, p99,
                n / (ns.stream().mapToLong(Long::longValue).sum() / 1e9));
    }
}
