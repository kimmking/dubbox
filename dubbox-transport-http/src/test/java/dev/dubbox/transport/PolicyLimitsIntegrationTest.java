package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.gov.MethodPolicy;
import dev.dubbox.core.gov.PolicyCache;
import dev.dubbox.core.gov.PolicySnapshot;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * P1.3 策略限额数据面执行（spec §4.5）：max_message_bytes → DUBBOX_MESSAGE_TOO_LARGE(413)、
 * max_qps_per_principal → DUBBOX_RATE_LIMITED(429, retryable, retry_after_ms)；并核对 OTel 指标发射。
 * 用裸 HttpClientTransport 绕开客户端预检，直接验证服务端行为。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PolicyLimitsIntegrationTest {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static final String METHOD = "dubbox.limits.v1.Echo/Ping";

    private static H2Server server;
    private static PolicyCache policy;
    private static HttpClientTransport raw;
    private static Thread serverThread;
    private static final List<String> METRICS = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() throws Exception {
        policy = new PolicyCache();
        TelemetrySink telemetry = (name, unit, value, attrs) -> METRICS.add(name);
        javax.net.ssl.SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        server = new H2Server(port, HASH, serverCtx, policy, null, telemetry);
        server.register(METHOD, (ctx, body) -> body);
        serverThread = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) {}
        });
        serverThread.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(50); }
        }
        raw = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
    }

    @AfterAll
    static void stop() {
        if (server != null) server.stop();
        if (serverThread != null) serverThread.interrupt();
    }

    private static CallContext ctx() {
        return CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH).build();
    }

    @Test @Order(1)
    void maxMessageBytesRejectsOversizedBodyAndAllowsBoundary() {
        assertTrue(policy.apply(PolicySnapshot.builder(1).maxMessageBytes(64).build()));
        byte[] ok = raw.call(METHOD, ctx(), new byte[64]);
        assertArrayEquals(new byte[64], ok);

        DubboxException e = assertThrows(DubboxException.class, () -> raw.call(METHOD, ctx(), new byte[65]));
        assertEquals("DUBBOX_MESSAGE_TOO_LARGE", e.code());
        assertEquals(8, e.grpcCode());
        assertEquals(413, e.httpStatus());
        assertFalse(e.retryable());
        assertEquals("64", e.details().get("limit_bytes"));
        assertEquals("65", e.details().get("actual_bytes"));
        assertFalse(e.fixHint().isBlank());
    }

    @Test @Order(2)
    void maxQpsPerPrincipalRejectsThenRecoversAfterRetryAfter() throws Exception {
        assertTrue(policy.apply(PolicySnapshot.builder(2)
                .method(METHOD, new MethodPolicy(false, "", "", 10)).build())); // 10 qps，上限恢复默认 4 MiB

        for (int i = 0; i < 10; i++) {
            raw.call(METHOD, ctx(), new byte[1]); // 令牌桶容量 10：前 10 次放行
        }
        DubboxException e = assertThrows(DubboxException.class, () -> raw.call(METHOD, ctx(), new byte[1]));
        assertEquals("DUBBOX_RATE_LIMITED", e.code());
        assertEquals(8, e.grpcCode());
        assertEquals(429, e.httpStatus());
        assertTrue(e.retryable());
        assertEquals("10", e.details().get("limit_qps"));
        assertEquals("100", e.details().get("retry_after_ms"));
        assertEquals(100, e.retryAfterMs());

        Thread.sleep(150); // 10 qps → 每 100ms 补 1 个令牌
        assertArrayEquals(new byte[1], raw.call(METHOD, ctx(), new byte[1]), "退避后应恢复放行");
    }

    @Test @Order(3)
    void limitRejectionsEmitOtelNamedMetrics() {
        assertTrue(policy.apply(PolicySnapshot.builder(3).maxMessageBytes(8).build()));
        assertThrows(DubboxException.class, () -> raw.call(METHOD, ctx(), new byte[9]));
        assertTrue(METRICS.contains(TelemetrySink.MESSAGE_TOO_LARGE), METRICS.toString());
        assertTrue(METRICS.contains(TelemetrySink.RATE_LIMITED), METRICS.toString());
        assertTrue(METRICS.contains(TelemetrySink.SERVER_DURATION), METRICS.toString());
    }
}