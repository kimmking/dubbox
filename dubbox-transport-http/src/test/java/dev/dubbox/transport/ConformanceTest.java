package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;
import dev.dubbox.codec.Proto;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import java.net.ServerSocket;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * conformance 集成测试：真实 H2Server + HttpClientTransport 跑 spec 0.1 的关键用例。
 * 服务端期望 schema-hash 与客户端一致（f689…）；echo handler 逐字节回显请求体。
 */
class ConformanceTest {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static H2Server server;
    private static HttpClientTransport client;
    private static Thread serverThread;

    private static byte[] echoBody() {
        return new Proto.Writer().varint(1, 1).bytes(2, new byte[64]).toBytes();
    }

    @BeforeAll
    static void start() throws Exception {
        // TLS + mTLS（证书由 gen_certs.sh 生成到 certs/，与 E2 同一套）
        javax.net.ssl.SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        server = new H2Server(port, HASH, serverCtx);
        server.register("dubbox.conformance.v1.Echo/Echo", (ctx, body) -> body);
        server.registerWrite("dubbox.conformance.v1.Echo/Create", (ctx, body) -> body);
        server.register("dubbox.conformance.v1.Echo/Budget", (ctx, body) -> {
            throw DubboxException.budgetExhausted("calls", 3, 1000);
        });
        serverThread = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) {}
        });
        serverThread.start();
        // 等监听就绪（能 TCP 连上即就绪）
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(50); }
        }
        client = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
    }

    @AfterAll
    static void stop() {
        server.stop();
        serverThread.interrupt();
    }

    private CallContext ctx(long deadlineMs) {
        return CallContext.builder(deadlineMs).schemaHash(HASH).build();
    }

    private static long future() { return System.currentTimeMillis() + 60_000; }

    @Test void unaryEchoRoundTrip() {
        byte[] body = echoBody();
        byte[] resp = client.call("dubbox.conformance.v1.Echo/Echo", ctx(future()), body);
        assertArrayEquals(body, resp);
    }

    @Test void missingDeadlineRejected() {
        // 客户端构造时 deadline 必填；模拟缺失：直接发裸请求（无 dubbox-deadline）
        var e = assertThrows(DubboxException.class, () -> client.send(
                new dev.dubbox.core.Request("/dubbox.conformance.v1.Echo/Echo",
                        Map.of("dubbox-version", "1", "dubbox-schema-hash", HASH), echoBody())));
        assertEquals("DUBBOX_DEADLINE_REQUIRED", e.code());
    }

    @Test void expiredDeadlineRejected() {
        var e = assertThrows(DubboxException.class,
                () -> client.call("dubbox.conformance.v1.Echo/Echo", ctx(System.currentTimeMillis() - 1000), echoBody()));
        assertEquals("DUBBOX_DEADLINE_EXPIRED", e.code());
    }

    @Test void unknownHeaderRejected() {
        var e = assertThrows(DubboxException.class, () -> client.send(
                new dev.dubbox.core.Request("/dubbox.conformance.v1.Echo/Echo",
                        Map.of("dubbox-version", "1", "dubbox-deadline", Long.toString(future()),
                                "dubbox-schema-hash", HASH, "dubbox-tyop", "x"), echoBody())));
        assertEquals("DUBBOX_UNKNOWN_HEADER", e.code());
    }

    @Test void clientSuppliedPrincipalRejected() {
        var e = assertThrows(DubboxException.class, () -> client.send(
                new dev.dubbox.core.Request("/dubbox.conformance.v1.Echo/Echo",
                        Map.of("dubbox-version", "1", "dubbox-deadline", Long.toString(future()),
                                "dubbox-schema-hash", HASH, "dubbox-principal", "spiffe://evil"), echoBody())));
        assertEquals("DUBBOX_PRINCIPAL_CLIENT_SUPPLIED", e.code());
    }

    @Test void schemaMismatchRejected() {
        var e = assertThrows(DubboxException.class, () -> client.send(
                new dev.dubbox.core.Request("/dubbox.conformance.v1.Echo/Echo",
                        Map.of("dubbox-version", "1", "dubbox-deadline", Long.toString(future()),
                                "dubbox-schema-hash", "0".repeat(64)), echoBody())));
        assertEquals("DUBBOX_SCHEMA_MISMATCH", e.code());
        assertEquals(HASH, e.details().get("expected_hash"));
    }

    @Test void writeMissingIdempotencyKeyRejected() {
        var e = assertThrows(DubboxException.class,
                () -> client.call("dubbox.conformance.v1.Echo/Create", ctx(future()), echoBody()));
        assertEquals("DUBBOX_IDEMPOTENCY_KEY_REQUIRED", e.code());
    }

    @Test void writeWithIdempotencyKeyOk() {
        byte[] resp = client.call("dubbox.conformance.v1.Echo/Create",
                CallContext.builder(future()).schemaHash(HASH).idempotencyKey("ord-1").build(), echoBody());
        assertArrayEquals(echoBody(), resp);
    }

    @Test void budgetExhaustedTrailersOnly() {
        var e = assertThrows(DubboxException.class,
                () -> client.call("dubbox.conformance.v1.Echo/Budget", ctx(future()), echoBody()));
        assertEquals("DUBBOX_BUDGET_EXHAUSTED", e.code());
        assertEquals("resource_exhausted", e.grpc());
        assertEquals(8, e.grpcCode());
        assertEquals(429, e.httpStatus());
        assertEquals("calls", e.details().get("scope"));
    }

    @Test void unknownMethod() {
        var e = assertThrows(DubboxException.class,
                () -> client.call("dubbox.conformance.v1.Echo/Nope", ctx(future()), echoBody()));
        assertEquals("DUBBOX_UNKNOWN_METHOD", e.code());
        assertEquals(5, e.grpcCode());
    }

    @Test void wireCtrlCharRejected() {
        // cases.json wire_ctrl_char_rejected（fuzz 高价值种子 fz-0867）
        Map<String, String> h = new java.util.LinkedHashMap<>();
        h.put("dubbox-version", "1");
        h.put("dubbox-deadline", "1799999999000");
        h.put("dubbox-schema-hash", HASH);
        h.put("x-fz-ctrl", "a\nb");
        assertThrows(IllegalArgumentException.class,
                () -> client.send(new dev.dubbox.core.Request("/dubbox.conformance.v1.Echo/Echo", h, echoBody())));
    }

    @Test void duplicateRegistrationRejected() {
        // spec §7.2（compliance C33）：同一方法重复登记 MUST 被拒绝（descriptor 为唯一真源，一个方法一条映射）
        H2Server dup = new H2Server(0, HASH);
        dup.register("dubbox.conformance.v1.Echo/Echo", (c, b) -> b);
        assertThrows(IllegalStateException.class, () -> dup.register("dubbox.conformance.v1.Echo/Echo", (c, b) -> b));
        assertThrows(IllegalStateException.class, () -> dup.registerWrite("dubbox.conformance.v1.Echo/Echo", (c, b) -> b));
        assertThrows(IllegalStateException.class,
                () -> dup.registerStream("dubbox.conformance.v1.Echo/Echo", (c, b, sink) -> sink.end()));
        assertThrows(IllegalStateException.class,
                () -> dup.registerDuplex("dubbox.conformance.v1.Echo/Echo", new dev.dubbox.core.DuplexStreamHandler() { }));
        assertThrows(IllegalStateException.class, () -> dup.registerBridge("dubbox.conformance.v1.Echo/Echo", (c, b) -> b));
    }
}
