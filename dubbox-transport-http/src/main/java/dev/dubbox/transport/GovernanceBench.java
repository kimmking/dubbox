package dev.dubbox.transport;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Interceptor;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.gov.AsyncCallLedger;
import dev.dubbox.core.gov.CallLedger;
import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.GovernedClient;
import dev.dubbox.core.gov.JsonlCallLedger;
import dev.dubbox.core.gov.PickFirstBalancer;
import dev.dubbox.core.gov.PolicySnapshot;
import dev.dubbox.core.gov.PolicySource;
import dev.dubbox.core.gov.StaticResolver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 治理热路径开销基准（ROADMAP 主题 5）：同进程 loopback，H2Server + HttpClientTransport 同 KernelBench 口径，
 * 在 64 B 小包上逐项打开治理开关，输出 sequential 的 mean/p50/p99 与相对 base 的增量。
 *
 * <p>开关（用 {@code +} 连接）：{@code cgov}（客户端走 GovernedClient）、{@code policy}（双端 PolicySource）、
 * {@code telemetry}（双端 TelemetrySink）、{@code ledger}（双端 JsonlCallLedger，逐条 flush）、
 * {@code interceptor}（服务端 Interceptor 钩子，3×fnv1a 模拟 WASM 拦截器）、{@code async-ledger}（AsyncCallLedger
 * 包裹 JSONL）。预设：{@code all} = cgov+policy+telemetry+ledger+interceptor；{@code all-async} 把 ledger 换成异步。
 *
 * <p>用法：{@code GovernanceBench <port> <server.pem> <server.key> <ca.pem> [payloadBytes=64] [configs=base,cgov,policy,telemetry,ledger,interceptor,all,all-async]}
 * <br>可选：{@code -Dgov.seqN=20000}（每个配置的 sequential 次数）。
 */
public final class GovernanceBench {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static final String SERVICE = "dubbox.bench.v1.Bench";
    private static final String METHOD = "dubbox.bench.v1.Bench/Echo";
    private static byte[] BODY = body(64);
    private static final AtomicLong TELEMETRY_COUNT = new AtomicLong();

    private static final TelemetrySink COUNTING_TELEMETRY =
            (name, unit, value, attrs) -> TELEMETRY_COUNT.incrementAndGet();

    /** 模拟 WASM 拦截器成本（与 WasmInterceptor 同款：method/principal 两次 fnv1a + body 长度）。 */
    private static final Interceptor HASH_INTERCEPTOR = new Interceptor() {
        @Override
        public Request onRequest(Request request) {
            int methodCode = fnv1a(request.method());
            int principalCode = fnv1a(request.headers() == null ? ""
                    : request.headers().getOrDefault("dubbox-principal", ""));
            int bodyLen = request.body() == null ? 0 : request.body().length;
            if ((methodCode ^ principalCode ^ bodyLen) == 0x5A5A5A5A) {
                throw DubboxException.policyDenied("wasm:bench", "Blocked by bench interceptor");
            }
            return request;
        }

        @Override
        public Response onResponse(Response response) {
            return response;
        }
    };

    private static int fnv1a(String s) {
        int h = 0x811c9dc5;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xFF;
            h *= 0x01000193;
        }
        return h;
    }

    private static byte[] body(int payloadBytes) {
        return new dev.dubbox.codec.Proto.Writer().varint(1, 1).bytes(2, new byte[payloadBytes]).toBytes();
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        int payloadBytes = args.length > 4 ? Integer.parseInt(args[4]) : 64;
        String configs = args.length > 5 ? args[5]
                : "base,cgov,policy,telemetry,ledger,interceptor,all,all-async";
        int seqN = Integer.getInteger("gov.seqN", 20000);
        BODY = body(payloadBytes);

        javax.net.ssl.SSLContext serverCtx = Pem.context(args[1], args[2], args[3]);
        Path certDir = Path.of(args[1]).toAbsolutePath().getParent();
        String clientCert = Files.exists(certDir.resolve("client.pem"))
                ? certDir.resolve("client.pem").toString() : args[1];
        String clientKey = Files.exists(certDir.resolve("client.key"))
                ? certDir.resolve("client.key").toString() : args[2];
        javax.net.ssl.SSLContext clientCtx = Pem.context(clientCert, clientKey, args[3]);

        for (String cfg : configs.split(",")) {
            runConfig(port, cfg.trim(), payloadBytes, seqN, serverCtx, clientCtx);
        }
    }

    private static void runConfig(int port, String cfg, int payloadBytes, int seqN,
                                  javax.net.ssl.SSLContext serverCtx, javax.net.ssl.SSLContext clientCtx)
            throws Exception {
        Set<String> t = new HashSet<>(Arrays.asList(cfg.split("\\+")));
        boolean all = t.contains("all") || t.contains("all-async");
        boolean governed = t.contains("cgov") || all;
        boolean policy = t.contains("policy") || all;
        boolean telemetry = t.contains("telemetry") || all;
        boolean ledger = t.contains("ledger") || t.contains("async-ledger") || all;
        boolean interceptor = t.contains("interceptor") || all;
        boolean asyncLedger = t.contains("async-ledger") || t.contains("all-async");

        PolicySource policySource = policy ? (() -> PolicySnapshot.defaults()) : null;

        CallLedger serverLedger = null;
        CallLedger clientLedger = null;
        JsonlCallLedger rawServer = null;
        JsonlCallLedger rawClient = null;
        if (ledger) {
            Path dir = Path.of(System.getProperty("java.io.tmpdir"));
            rawServer = new JsonlCallLedger(dir.resolve("gov-bench-server-" + port + ".jsonl"));
            rawClient = new JsonlCallLedger(dir.resolve("gov-bench-client-" + port + ".jsonl"));
            if (asyncLedger) {
                serverLedger = new AsyncCallLedger(rawServer);
                clientLedger = new AsyncCallLedger(rawClient);
            } else {
                serverLedger = rawServer;
                clientLedger = rawClient;
            }
        }

        H2Server server = new H2Server(port, HASH, serverCtx, policySource, serverLedger,
                telemetry ? COUNTING_TELEMETRY : null);
        if (interceptor) server.interceptor(HASH_INTERCEPTOR);
        server.register(METHOD, (ctx, body) -> body);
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

        CallContext ctx = CallContext.builder(System.currentTimeMillis() + 3_600_000L)
                .schemaHash(HASH)
                .build();
        GovernedClient governedClient = null;
        HttpClientTransport direct = null;
        if (governed) {
            // 每次配置新建 resolver/transport（连接池随新 HttpClientTransport 建立）
            StaticResolver resolver = new StaticResolver().put(SERVICE, Endpoint.of("https://127.0.0.1:" + port));
            GovernedClient.Builder b = GovernedClient.builder(resolver,
                            ep -> new HttpClientTransport(ep.address(), clientCtx))
                    .balancer(new PickFirstBalancer())
                    .backoff(0, 0);
            if (policySource != null) b.policySource(policySource);
            if (telemetry) b.telemetry(COUNTING_TELEMETRY);
            if (clientLedger != null) b.ledger(clientLedger);
            governedClient = b.build();
        } else {
            direct = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
        }

        int warmup = Math.min(3000, Math.max(200, seqN / 2));
        if (governed) {
            for (int i = 0; i < warmup; i++) governedClient.call(METHOD, ctx, BODY);
        } else {
            for (int i = 0; i < warmup; i++) directCall(direct);
        }

        List<Long> ns = new ArrayList<>(seqN);
        for (int i = 0; i < seqN; i++) {
            long s = System.nanoTime();
            if (governed) governedClient.call(METHOD, ctx, BODY);
            else directCall(direct);
            ns.add(System.nanoTime() - s);
        }
        printStats(cfg, "sequential", ns, payloadBytes);

        server.stop();
        if (serverLedger != null) serverLedger.close();
        if (clientLedger != null && clientLedger != serverLedger) clientLedger.close();
        if (rawServer != null && rawServer != serverLedger) rawServer.close();
        if (rawClient != null && rawClient != clientLedger) rawClient.close();
        if (serverLedger instanceof AsyncCallLedger a) {
            System.out.println("{\"config\":\"" + cfg + "\",\"ledger\":\"server\",\"written\":" + a.written()
                    + ",\"dropped\":" + a.dropped() + "}");
        }
        if (clientLedger instanceof AsyncCallLedger a) {
            System.out.println("{\"config\":\"" + cfg + "\",\"ledger\":\"client\",\"written\":" + a.written()
                    + ",\"dropped\":" + a.dropped() + "}");
        }
        Thread.sleep(30);
    }

    private static void directCall(HttpClientTransport client) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("dubbox-version", "1");
        h.put("dubbox-schema-hash", HASH);
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 60_000));
        client.send(new Request("/" + METHOD, h, BODY));
    }

    private static void printStats(String cfg, String scenario, List<Long> ns, int payloadBytes) {
        ns.sort(Long::compare);
        int n = ns.size();
        double p50 = ns.get(n / 2) / 1000.0;
        double p99 = ns.get((int) (n * 0.99)) / 1000.0;
        double mean = ns.stream().mapToLong(Long::longValue).average().orElse(0) / 1000.0;
        double rps = n / (ns.stream().mapToLong(Long::longValue).sum() / 1e9);
        System.out.printf("{\"config\":\"%s\",\"scenario\":\"%s\",\"payload_bytes\":%d,\"n\":%d,"
                        + "\"mean_us\":%.1f,\"p50_us\":%.1f,\"p99_us\":%.1f,\"rps\":%.0f}%n",
                cfg, scenario, payloadBytes, n, mean, p50, p99, rps);
    }
}