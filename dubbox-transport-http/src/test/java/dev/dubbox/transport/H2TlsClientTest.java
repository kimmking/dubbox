package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.codec.Proto;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import java.net.ServerSocket;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 主题 14：{@link H2TlsTransport}（直连 {@link H2TlsClient}）与 {@code H2Server} 的 mTLS 端到端回归，
 * 覆盖与 {@code ConformanceTest} 同口径的核心路径（unary 回显 / 信封错误 / 预算错误 / 写方法幂等键 /
 * 大响应分片 / gRPC 兼容形态 / deadline 超时 / 并发 8 路同连接多路复用 / 断线重连）。
 */
class H2TlsClientTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static H2Server server;
    private static H2TlsTransport client;
    private static H2TlsTransport grpcClient;
    private static int port;

    private static byte[] echoBody() {
        return new Proto.Writer().varint(1, 1).bytes(2, new byte[64]).toBytes();
    }

    private static byte[] bigBody(int payloadBytes) {
        return new Proto.Writer().varint(1, 1).bytes(2, new byte[payloadBytes]).toBytes();
    }

    @BeforeAll
    static void start() throws Exception {
        javax.net.ssl.SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        server = new H2Server(port, HASH, serverCtx);
        server.register("dubbox.conformance.v1.Echo/Echo", (ctx, body) -> body);
        server.registerWrite("dubbox.conformance.v1.Echo/Create", (ctx, body) -> body);
        server.register("dubbox.conformance.v1.Echo/Budget", (ctx, body) -> {
            throw DubboxException.budgetExhausted("calls", 3, 1000);
        });
        server.register("dubbox.conformance.v1.Echo/Big", (ctx, body) -> {
            byte[] out = new byte[body.length + 4096];
            System.arraycopy(body, 0, out, 0, body.length);
            return out;
        });
        Thread t = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) { }
        });
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + 8000;
        boolean ready = false;
        while (System.currentTimeMillis() < deadline && !ready) {
            try (java.net.Socket raw = new java.net.Socket("127.0.0.1", port)) {
                javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) clientCtx.getSocketFactory()
                        .createSocket(raw, "127.0.0.1", port, true);
                javax.net.ssl.SSLParameters p = ssl.getSSLParameters();
                p.setApplicationProtocols(new String[]{"h2"});
                ssl.setSSLParameters(p);
                ssl.startHandshake();
                ready = true;
            } catch (Exception e) {
                Thread.sleep(30);
            }
        }
        assertTrue(ready, "mTLS server not ready");
        client = new H2TlsTransport("https://127.0.0.1:" + port, clientCtx);
        grpcClient = new H2TlsTransport("https://127.0.0.1:" + port, clientCtx);
    }

    @AfterAll
    static void stop() {
        if (client != null) client.close();
        if (grpcClient != null) grpcClient.close();
        if (server != null) server.stop();
    }

    private static CallContext ctx(long deadlineMs) {
        return CallContext.builder(deadlineMs).schemaHash(HASH).build();
    }

    private static long future() { return System.currentTimeMillis() + 60_000; }

    @Test
    void unaryEchoOverMtls() {
        byte[] body = echoBody();
        assertArrayEquals(body, client.call("dubbox.conformance.v1.Echo/Echo", ctx(future()), body));
    }

    @Test
    void envelopeErrorsMapIdenticallyToJdkClient() {
        var e = assertThrows(DubboxException.class, () -> client.send(
                new dev.dubbox.core.Request("/dubbox.conformance.v1.Echo/Echo",
                        Map.of("dubbox-version", "1", "dubbox-schema-hash", HASH), echoBody())));
        assertEquals("DUBBOX_DEADLINE_REQUIRED", e.code());

        var e2 = assertThrows(DubboxException.class, () -> client.send(
                new dev.dubbox.core.Request("/dubbox.conformance.v1.Echo/Echo",
                        Map.of("dubbox-version", "1", "dubbox-deadline", Long.toString(future()),
                                "dubbox-schema-hash", HASH, "dubbox-tyop", "x"), echoBody())));
        assertEquals("DUBBOX_UNKNOWN_HEADER", e2.code());

        var e3 = assertThrows(DubboxException.class, () -> client.send(
                new dev.dubbox.core.Request("/dubbox.conformance.v1.Echo/Echo",
                        Map.of("dubbox-version", "1", "dubbox-deadline", Long.toString(future()),
                                "dubbox-schema-hash", "0".repeat(64)), echoBody())));
        assertEquals("DUBBOX_SCHEMA_MISMATCH", e3.code());
        assertEquals(HASH, e3.details().get("expected_hash"));
    }

    @Test
    void budgetErrorCarriesGrpcStatusAndDetails() {
        var e = assertThrows(DubboxException.class,
                () -> client.call("dubbox.conformance.v1.Echo/Budget", ctx(future()), echoBody()));
        assertEquals("DUBBOX_BUDGET_EXHAUSTED", e.code());
        assertEquals("resource_exhausted", e.grpc());
        assertEquals(8, e.grpcCode());
        assertEquals(429, e.httpStatus());
        assertEquals("calls", e.details().get("scope"));
    }

    @Test
    void writeMethodRequiresIdempotencyKey() {
        var e = assertThrows(DubboxException.class,
                () -> client.call("dubbox.conformance.v1.Echo/Create", ctx(future()), echoBody()));
        assertEquals("DUBBOX_IDEMPOTENCY_KEY_REQUIRED", e.code());
        byte[] resp = client.call("dubbox.conformance.v1.Echo/Create",
                CallContext.builder(future()).schemaHash(HASH).idempotencyKey("ord-1").build(), echoBody());
        assertArrayEquals(echoBody(), resp);
    }

    @Test
    void unknownMethodMapsToNotFound() {
        var e = assertThrows(DubboxException.class,
                () -> client.call("dubbox.conformance.v1.Echo/Nope", ctx(future()), echoBody()));
        assertEquals("DUBBOX_UNKNOWN_METHOD", e.code());
        assertEquals(5, e.grpcCode());
    }

    @Test
    void largeResponseMultiFrameAndLargeRequest() {
        // 响应 > 16 KiB（跨多 DATA 帧）+ 请求 30 KiB（跨多 DATA 帧）
        byte[] body = bigBody(30_000);
        byte[] out = client.call("dubbox.conformance.v1.Echo/Big", ctx(future()), body);
        assertEquals(body.length + 4096, out.length);
        assertArrayEquals(body, java.util.Arrays.copyOf(out, body.length));
    }

    @Test
    void deadlineExpiredBeforeSend() {
        var e = assertThrows(DubboxException.class,
                () -> client.call("dubbox.conformance.v1.Echo/Echo",
                        ctx(System.currentTimeMillis() - 1000), echoBody()));
        assertEquals("DUBBOX_DEADLINE_EXPIRED", e.code());
    }

    @Test
    void concurrent8UsesThreadBoundPool() {
        // bench-host 发现单连接写锁在 256 KiB 并发下完全串行化（吞吐 ~3.4k rps 封顶），
        // 故默认连接池 = 4（与 HttpClientTransport -Ddubbox.http.pool 同口径），按线程绑定、连接内多路复用。
        int before = client.connectCount();
        int threads = 8, per = 200;
        java.util.List<Throwable> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        assertArrayEquals(echoBody(),
                                client.call("dubbox.conformance.v1.Echo/Echo", ctx(future()), echoBody()));
                    }
                } catch (Throwable e) {
                    errors.add(e);
                } finally {
                    done.countDown();
                }
            }).start();
        }
        try {
            assertTrue(done.await(60, java.util.concurrent.TimeUnit.SECONDS), "concurrent calls timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertTrue(errors.isEmpty(), "errors: " + errors);
        int added = client.connectCount() - before;
        assertTrue(added >= 1 && added <= 4, "8 路并发应按线程绑定到池中连接（新增 " + added + "，池大小 4）");
    }

    @Test
    void explicitSingleConnectionPoolSharesOneConnection() throws Exception {
        // 显式 poolSize=1：8 路并发复用同一条连接（单连接多路复用），connectCount 不变。
        javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        try (H2TlsTransport single = new H2TlsTransport("https://127.0.0.1:" + port, clientCtx, 1)) {
            int before = single.connectCount();
            int threads = 8, per = 100;
            java.util.List<Throwable> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                new Thread(() -> {
                    try {
                        for (int i = 0; i < per; i++) {
                            assertArrayEquals(echoBody(),
                                    single.call("dubbox.conformance.v1.Echo/Echo", ctx(future()), echoBody()));
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            try {
                assertTrue(done.await(60, java.util.concurrent.TimeUnit.SECONDS), "concurrent calls timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertTrue(errors.isEmpty(), "errors: " + errors);
            assertEquals(1, single.connectCount(), "poolSize=1 时 8 路并发应复用同一条连接（仅建连一次）");
        }
    }

    @Test
    void reconnectsAfterConnectionIsDropped() throws Exception {
        // 用一个「会主动断连」的字节代理模拟对端连接中断：客户端首调用成功后代理关闭连接，
        // 下一次调用要么立即失败（UNAVAILABLE）要么重连成功；再下一次必定重连成功且 connectCount=2。
        try (ServerSocket proxy = new ServerSocket(0)) {
            int proxyPort = proxy.getLocalPort();
            javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
            java.util.concurrent.atomic.AtomicReference<java.net.Socket> live = new java.util.concurrent.atomic.AtomicReference<>();
            Thread relay = new Thread(() -> {
                try {
                    while (!proxy.isClosed()) {
                        java.net.Socket in = proxy.accept();
                        live.set(in);
                        java.net.Socket out = new java.net.Socket("127.0.0.1", port);
                        in.setTcpNoDelay(true);
                        out.setTcpNoDelay(true);
                        Thread t1 = new Thread(() -> pump(in, out));
                        Thread t2 = new Thread(() -> pump(out, in));
                        t1.setDaemon(true); t2.setDaemon(true);
                        t1.start(); t2.start();
                    }
                } catch (Exception ignored) { }
            });
            relay.setDaemon(true);
            relay.start();

            try (H2TlsTransport c = new H2TlsTransport("https://127.0.0.1:" + proxyPort, clientCtx)) {
                assertArrayEquals(echoBody(), c.call("dubbox.conformance.v1.Echo/Echo", ctx(future()), echoBody()));
                assertEquals(1, c.connectCount(), "首调用建连一次");
                // 代理侧强制断开当前连接
                java.net.Socket s = live.get();
                assertNotNull(s);
                try { s.close(); } catch (Exception ignored) { }
                Thread.sleep(120);
                // 断连后：第一次可能 UNAVAILABLE（连接已死），随后必然重连成功
                boolean recovered = false;
                for (int i = 0; i < 3 && !recovered; i++) {
                    try {
                        assertArrayEquals(echoBody(), c.call("dubbox.conformance.v1.Echo/Echo", ctx(future()), echoBody()));
                        recovered = true;
                    } catch (DubboxException e) {
                        assertEquals("DUBBOX_UNAVAILABLE", e.code());
                        Thread.sleep(80);
                    }
                }
                assertTrue(recovered, "断连后应重连成功");
                assertEquals(2, c.connectCount(), "断连后应恰好重连一次");
            }
        }
    }

    @Test
    void preConnectEstablishesAllPoolConnectionsUpFront() throws Exception {
        // 主题 15 残余修复：10 ms netem concurrent8 首次用池内其他槽位时才 TLS 握手（手握手 60–76 ms 落进测量）
        // → preConnect() 在测量前把池内连接全部建好，且首波并发不再新建连接。
        javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        try (H2TlsTransport pooled = new H2TlsTransport("https://127.0.0.1:" + port, clientCtx, 4)) {
            assertEquals(0, pooled.connectCount(), "未调用前不建连（懒建连语义保持）");
            int ok = pooled.preConnect();
            assertEquals(4, ok, "应建立池内全部 4 条连接");
            assertEquals(4, pooled.connectCount(), "connectCount 反映 4 次握手");
            int again = pooled.preConnect();
            assertEquals(4, again, "重复调用幂等（复用已建连接）");
            assertEquals(4, pooled.connectCount(), "重复调用不应新建连接");
            int threads = 8, per = 50;
            java.util.List<Throwable> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                new Thread(() -> {
                    try {
                        for (int i = 0; i < per; i++) {
                            assertArrayEquals(echoBody(),
                                    pooled.call("dubbox.conformance.v1.Echo/Echo", ctx(future()), echoBody()));
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            try {
                assertTrue(done.await(60, java.util.concurrent.TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertTrue(errors.isEmpty(), "errors: " + errors);
            assertEquals(4, pooled.connectCount(), "预连接后并发不再新建连接（无握手落入测量窗口）");
        }
    }

    @Test
    void preConnectIsBestEffortWhenServerUnreachable() throws Exception {
        // 预连接失败不抛（保留懒建连语义）：指向一个未监听端口时返回 0，后续调用按原语义失败。
        javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) { deadPort = probe.getLocalPort(); }
        try (H2TlsTransport c = new H2TlsTransport("https://127.0.0.1:" + deadPort, clientCtx, 2)) {
            assertEquals(0, c.preConnect(), "服务端不可达时 preConnect 应返回 0 而非抛异常");
            DubboxException e = assertThrows(DubboxException.class,
                    () -> c.call("dubbox.conformance.v1.Echo/Echo", ctx(future()), echoBody()));
            assertEquals("DUBBOX_UNAVAILABLE", e.code());
        }
    }

    private static void pump(java.net.Socket from, java.net.Socket to) {
        try {
            byte[] b = new byte[16384];
            java.io.InputStream in = from.getInputStream();
            java.io.OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(b)) > 0) {
                out.write(b, 0, n);
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            try { from.close(); } catch (Exception ignored) { }
            try { to.close(); } catch (Exception ignored) { }
        }
    }

    private static void awaitTls(int port, javax.net.ssl.SSLContext clientCtx) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket raw = new java.net.Socket("127.0.0.1", port)) {
                javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) clientCtx.getSocketFactory()
                        .createSocket(raw, "127.0.0.1", port, true);
                javax.net.ssl.SSLParameters p = ssl.getSSLParameters();
                p.setApplicationProtocols(new String[]{"h2"});
                ssl.setSSLParameters(p);
                ssl.startHandshake();
                return;
            } catch (Exception e) {
                Thread.sleep(30);
            }
        }
        throw new AssertionError("tls server not ready on " + port);
    }
}
