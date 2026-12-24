package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Interceptor;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import java.net.ServerSocket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** ROADMAP 主题 5：H2Server 的 Interceptor 钩子（onRequest 放行/拒绝、onResponse 后处理）。 */
class InterceptorHookTest {
    private static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";
    private static H2Server server;
    private static HttpClientTransport client;
    private static final AtomicInteger ON_REQUEST = new AtomicInteger();
    private static final AtomicInteger ON_RESPONSE = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        javax.net.ssl.SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        server = new H2Server(port, HASH, serverCtx);
        server.interceptor(new Interceptor() {
            @Override
            public Request onRequest(Request request) {
                ON_REQUEST.incrementAndGet();
                if (request.method().endsWith("/Deny")) {
                    throw DubboxException.policyDenied("test-interceptor", "denied by hook test");
                }
                return request;
            }

            @Override
            public Response onResponse(Response response) {
                ON_RESPONSE.incrementAndGet();
                return response;
            }
        });
        server.register("dubbox.hook.v1.Echo/Ok", (ctx, body) -> body);
        server.register("dubbox.hook.v1.Echo/Deny", (ctx, body) -> body);
        Thread t = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) {}
        });
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(20); }
        }
        client = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
    }

    @AfterAll
    static void stop() {
        if (server != null) server.stop();
    }

    private static Request req(String path, byte[] body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("dubbox-version", "1");
        h.put("dubbox-schema-hash", HASH);
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 60_000));
        return new Request(path, h, body);
    }

    @Test
    void hookAllowsAndPostProcessesResponse() {
        int before = ON_RESPONSE.get();
        Response r = client.send(req("/dubbox.hook.v1.Echo/Ok", new byte[]{1, 2, 3}));
        assertArrayEquals(new byte[]{1, 2, 3}, r.body());
        assertTrue(ON_REQUEST.get() >= 1);
        assertEquals(before + 1, ON_RESPONSE.get());
    }

    @Test
    void hookDenyBecomesPolicyDeniedError() {
        DubboxException e = assertThrows(DubboxException.class,
                () -> client.send(req("/dubbox.hook.v1.Echo/Deny", new byte[]{1})));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
        assertEquals("test-interceptor", e.details().get("policy_id"));
    }
}
