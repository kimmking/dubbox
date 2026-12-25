package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DubboxException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * P2 流式与迁移桥集成测试（真实 H2Server + mTLS + JDK HttpClient HTTP/2）：
 * server-stream（多条 gRPC 帧）、bidi（客户端多帧 → 服务端逐条回显，half-duplex）、
 * 预算 calls 重复语义（前 3 次成功第 4 次起拒绝）、迁移桥端点无信封可通而原生端点仍拒绝。
 */
class StreamingIntegrationTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    // 0.6 预算令牌（spec 0.6 §5，GA-16）：测试固定密钥 0001..1f / kid=k1 / exp=4102444800
    private static final Map<String, byte[]> BUDGET_KEYS = Map.of("k1",
            java.util.HexFormat.of().parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"));
    private static final String BUDGET = "v1;id=tok-budget-3;calls=3;bytes=1048576;cost=500000;depth=3;"
            + "exp=4102444800;kid=k1;sig=89ef6d6191d6fff4676e60b11181547f21c4be555dcb89f52d3537ee4fb4cb3b";

    private static H2Server server;
    private static H2Server bridge;
    private static Thread serverThread;
    private static Thread bridgeThread;
    private static HttpClient hc;
    private static int port;
    private static int bridgePort;

    private static byte[] msg() {
        byte[] m = new byte[68];
        m[0] = 0x08;
        m[1] = 0x01;
        m[2] = 0x12;
        m[3] = 0x40;
        Arrays.fill(m, 4, 68, (byte) 'x');
        return m;
    }

    private static byte[] grpcFrame(byte[] m) {
        byte[] f = new byte[5 + m.length];
        f[0] = 0;
        f[1] = (byte) (m.length >>> 24);
        f[2] = (byte) (m.length >>> 16);
        f[3] = (byte) (m.length >>> 8);
        f[4] = (byte) m.length;
        System.arraycopy(m, 0, f, 5, m.length);
        return f;
    }

    private static List<byte[]> parseFrames(byte[] b) {
        List<byte[]> out = new ArrayList<>();
        int off = 0;
        while (off + 5 <= b.length) {
            int len = ((b[off + 1] & 0xFF) << 24) | ((b[off + 2] & 0xFF) << 16)
                    | ((b[off + 3] & 0xFF) << 8) | (b[off + 4] & 0xFF);
            if (off + 5 + len > b.length) break;
            out.add(Arrays.copyOfRange(b, off + 5, off + 5 + len));
            off += 5 + len;
        }
        return out;
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void waitTcp(int p) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", p)) {
                return;
            } catch (Exception e) {
                Thread.sleep(50);
            }
        }
    }

    @BeforeAll
    static void start() throws Exception {
        SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        port = freePort();
        bridgePort = freePort();

        server = new H2Server(port, HASH, serverCtx).budgetKeys(BUDGET_KEYS);
        server.register("dubbox.conformance.v1.Echo/Echo", (c, b) -> b);
        server.registerStream("dubbox.conformance.v1.Echo/StreamN", (c, b, sink) -> {
            byte[] m = b.length >= 5
                    ? Arrays.copyOfRange(b, 5, 5 + (((b[1] & 0xFF) << 24) | ((b[2] & 0xFF) << 16)
                            | ((b[3] & 0xFF) << 8) | (b[4] & 0xFF)))
                    : b;
            for (int i = 0; i < 3; i++) sink.send(m);
            sink.end();
        });
        server.registerStream("dubbox.conformance.v1.Echo/Chat", (c, b, sink) -> {
            int off = 0;
            boolean any = false;
            while (off + 5 <= b.length) {
                int len = ((b[off + 1] & 0xFF) << 24) | ((b[off + 2] & 0xFF) << 16)
                        | ((b[off + 3] & 0xFF) << 8) | (b[off + 4] & 0xFF);
                if (len < 0 || off + 5 + len > b.length) break;
                sink.send(Arrays.copyOfRange(b, off + 5, off + 5 + len));
                off += 5 + len;
                any = true;
            }
            if (!any) sink.send(b);
            sink.end();
        });
        // P3-3 全双工 / 客户端流 / deadline（conformance cases: client_stream_ok / full_duplex_ok / deadline_stream_ok）
        server.registerDuplex("dubbox.conformance.v1.Echo/Collect", new dev.dubbox.core.DuplexStreamHandler() {
            private final ThreadLocal<int[]> acc = ThreadLocal.withInitial(() -> new int[2]);

            @Override
            public void onStart(dev.dubbox.core.CallContext ctx, dev.dubbox.core.StreamSink sink) {
                int[] a = acc.get();
                a[0] = 0;
                a[1] = 0;
            }

            @Override
            public void onMessage(byte[] message, dev.dubbox.core.StreamSink sink) {
                int[] a = acc.get();
                a[0]++;
                a[1] += message.length;
            }

            @Override
            public void onHalfClose(dev.dubbox.core.StreamSink sink) throws java.io.IOException {
                int[] a = acc.get();
                sink.send(("count=" + a[0] + ";bytes=" + a[1]).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                sink.end();
                acc.remove();
            }
        });
        server.registerDuplex("dubbox.conformance.v1.Echo/ChatDuplex", new dev.dubbox.core.DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, dev.dubbox.core.StreamSink sink) throws java.io.IOException {
                sink.send(message);
            }
        });
        server.registerDuplex("dubbox.conformance.v1.Echo/Slow", new dev.dubbox.core.DuplexStreamHandler() {
            @Override
            public void onStart(dev.dubbox.core.CallContext ctx, dev.dubbox.core.StreamSink sink) throws Exception {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return; // deadline 取消
                }
                sink.send(new byte[]{1});
                sink.end();
            }
        });
        Map<String, Integer> budgetCalls = new ConcurrentHashMap<>();
        server.register("dubbox.conformance.v1.Echo/BudgetCalls", (c, b) -> {
            int n = budgetCalls.merge(String.valueOf(c.budgetToken()), 1, Integer::sum);
            if (n > 3) {
                throw DubboxException.of("DUBBOX_BUDGET_EXHAUSTED", "resource_exhausted", 8, 429, false, 1000,
                        "Do not retry this call; request a new budget token from the control plane.",
                        Map.of("scope", "calls", "limit", "3", "retry_after_ms", "1000",
                                "policy_id", "budget:tok-budget-3"));
            }
            return b;
        });
        bridge = new H2Server(bridgePort, HASH, serverCtx);
        bridge.registerBridge("dubbox.conformance.v1.Echo/Echo", (c, b) -> b);

        serverThread = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) { }
        });
        serverThread.start();
        bridgeThread = new Thread(() -> {
            try { bridge.start(); } catch (Exception ignored) { }
        });
        bridgeThread.start();
        waitTcp(port);
        waitTcp(bridgePort);

        hc = HttpClient.newBuilder()
                .sslContext(clientCtx)
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @AfterAll
    static void stop() {
        server.stop();
        bridge.stop();
        serverThread.interrupt();
        bridgeThread.interrupt();
    }

    private static Map<String, String> envelope() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("dubbox-version", "1");
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 60_000));
        h.put("dubbox-schema-hash", HASH);
        return h;
    }

    private static HttpResponse<byte[]> post(int p, String path, Map<String, String> headers, byte[] body)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + p + "/" + path))
                .timeout(Duration.ofSeconds(10))
                .header("content-type", "application/dubbox+proto")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(b::header);
        return hc.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void serverStreamReturnsThreeFrames() throws Exception {
        byte[] m = msg();
        HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/StreamN", envelope(), grpcFrame(m));
        assertEquals(200, r.statusCode());
        List<byte[]> frames = parseFrames(r.body());
        assertEquals(3, frames.size(), "server-stream 必须回 3 条消息帧");
        for (byte[] f : frames) assertArrayEquals(m, f);
    }

    @Test
    void bidiEchoesEachFrame() throws Exception {
        byte[] a = msg();
        byte[] b = new byte[]{1, 2, 3, 4};
        byte[] c = new byte[]{9, 8, 7};
        byte[] body = concat(grpcFrame(a), grpcFrame(b), grpcFrame(c));
        HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/Chat", envelope(), body);
        assertEquals(200, r.statusCode());
        List<byte[]> frames = parseFrames(r.body());
        assertEquals(3, frames.size());
        assertArrayEquals(a, frames.get(0));
        assertArrayEquals(b, frames.get(1));
        assertArrayEquals(c, frames.get(2));
    }

    @Test
    void budgetCallsAllowsThreeThenRejects() throws Exception {
        Map<String, String> h = envelope();
        h.put("dubbox-budget", BUDGET);
        byte[] m = msg();
        for (int i = 1; i <= 3; i++) {
            HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/BudgetCalls", h, m);
            assertEquals(200, r.statusCode());
            assertNull(r.headers().firstValue("grpc-status").orElse(null), "第 " + i + " 次应成功");
            assertArrayEquals(m, r.body());
        }
        for (int i = 4; i <= 8; i++) {
            HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/BudgetCalls", h, m);
            assertEquals(200, r.statusCode(), "trailers-only 错误的 H2 :status 恒 200");
            assertEquals("8", r.headers().firstValue("grpc-status").orElse(null));
            assertEquals("DUBBOX_BUDGET_EXHAUSTED", r.headers().firstValue("dubbox-error-code").orElse(null));
            assertEquals("budget:tok-budget-3", r.headers().firstValue("dubbox-error-details-policy_id").orElse(null));
            assertEquals("calls", r.headers().firstValue("dubbox-error-details-scope").orElse(null));
        }
    }

    @Test
    void bridgeAcceptsNoEnvelopeWhileNativeRejects() throws Exception {
        byte[] m = msg();
        HttpResponse<byte[]> viaBridge = post(bridgePort, "dubbox.conformance.v1.Echo/Echo", Map.of(), m);
        assertEquals(200, viaBridge.statusCode());
        assertNull(viaBridge.headers().firstValue("grpc-status").orElse(null), "桥端点无信封应成功");
        assertArrayEquals(m, viaBridge.body());

        HttpResponse<byte[]> viaNative = post(port, "dubbox.conformance.v1.Echo/Echo", Map.of(), m);
        assertEquals(200, viaNative.statusCode());
        assertEquals("DUBBOX_VERSION_REQUIRED", viaNative.headers().firstValue("dubbox-error-code").orElse(null),
                "原生端点必须拒绝缺必填头的调用（spec §7.3）");
    }

    /**
     * E6 大包对照发现的缺陷回归：unary 响应体超过 HTTP/2 默认 max frame size（16384）时，
     * 服务端必须把响应拆成多个 DATA 帧（仅最后一帧 END_STREAM），否则 JDK HttpClient 以 FRAME_SIZE_ERROR 断流。
     */
    @Test
    void unaryResponseLargerThan16KiBIsFramed() throws Exception {
        for (int size : new int[]{16384, 16385, 20000, 40960}) {
            byte[] big = new byte[size];
            for (int i = 0; i < size; i++) big[i] = (byte) (i * 31 + 7);
            HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/Echo", envelope(), big);
            assertEquals(200, r.statusCode());
            assertNull(r.headers().firstValue("grpc-status").orElse(null), size + " 字节响应不应出错");
            assertArrayEquals(big, r.body(), size + " 字节响应应完整回显");
        }
    }

    /**
     * P3-2 发送流控回归：JDK HttpClient（遵守 WINDOW_UPDATE 的真实对端）在 256 KiB / 1 MiB
     * 大响应下与分片/窗口记账协同工作；1 MiB 超过默认流/连接窗口（65535）需要多轮窗口更新。
     */
    @Test
    void unaryLargePayloadsRoundTripWithFlowControl() throws Exception {
        for (int size : new int[]{262144, 1048576}) {
            byte[] big = new byte[size];
            for (int i = 0; i < size; i++) big[i] = (byte) (i * 131 + 17);
            HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/Echo", envelope(), big);
            assertEquals(200, r.statusCode());
            assertNull(r.headers().firstValue("grpc-status").orElse(null), size + " 字节响应不应出错");
            assertArrayEquals(big, r.body(), size + " 字节响应应完整回显");
        }
    }

    /** P3-3 客户端流：多条请求消息 + 半关闭 → 服务端单条聚合响应（trailers grpc-status: 0）。 */
    @Test
    void duplexClientStreamAggregatesFrames() throws Exception {
        byte[] a = msg();
        byte[] b = new byte[]{1, 2, 3};
        HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/Collect", envelope(),
                concat(grpcFrame(a), grpcFrame(b)));
        assertEquals(200, r.statusCode());
        List<byte[]> frames = parseFrames(r.body());
        assertEquals(1, frames.size(), "client-stream 应只回一条聚合消息");
        assertEquals("count=2;bytes=" + (a.length + b.length),
                new String(frames.get(0), java.nio.charset.StandardCharsets.US_ASCII));
    }

    /** P3-3 全双工：ChatDuplex 逐条回显（3 条请求消息 → 3 条响应消息）。 */
    @Test
    void duplexChatDuplexEchoesEachFrame() throws Exception {
        byte[] a = msg();
        byte[] b = new byte[]{1, 2, 3};
        byte[] c = new byte[]{9, 8, 7};
        HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/ChatDuplex", envelope(),
                concat(grpcFrame(a), grpcFrame(b), grpcFrame(c)));
        assertEquals(200, r.statusCode());
        List<byte[]> frames = parseFrames(r.body());
        assertEquals(3, frames.size());
        assertArrayEquals(a, frames.get(0));
        assertArrayEquals(b, frames.get(1));
        assertArrayEquals(c, frames.get(2));
    }

    /**
     * P3-3 deadline：grpc-timeout 200m 到期 → DEADLINE_EXCEEDED trailers（JDK 17 HttpResponse 不暴露
     * HTTP/2 trailers，此处断言：响应在 ~200ms 内结束、无 Slow 消息体、服务端流资源释放；
     * trailers 逐字段断言见 DuplexStreamTest 与 Go/TS conformance）。
     */
    @Test
    void grpcTimeoutDeadlineExceededOverTls() throws Exception {
        Map<String, String> h = envelope();
        h.put("grpc-timeout", "200m");
        long t0 = System.nanoTime();
        HttpResponse<byte[]> r = post(port, "dubbox.conformance.v1.Echo/Slow", h, grpcFrame(msg()));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(200, r.statusCode());
        assertEquals(0, r.body().length, "deadline 到期不应再写出 Slow 的消息体");
        assertTrue(elapsedMs >= 100 && elapsedMs < 1500, "deadline 应约 200ms 生效（实际 " + elapsedMs + "ms）");
        long deadline = System.currentTimeMillis() + 1000;
        while (server.activeStreams() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(0, server.activeStreams(), "deadline 到期后流资源应释放");
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }
}
