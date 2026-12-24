package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Response;
import dev.dubbox.core.Transport;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * ROADMAP 主题 5：PolicyEngine SPI 单测 —— 本地快照（SnapshotPolicyEngine）、OPA / Cedar 适配
 * （真实本地 HttpServer stub）、fail-closed 与 GovernedClient 接入。
 */
class PolicyEngineTest {
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) { server.stop(0); server = null; }
    }

    private String startStub(int status, String bodyFn, AtomicReference<String> lastBody) throws IOException {
        return startStub(status, bodyFn, lastBody, 0);
    }

    private String startStub(int status, String bodyFn, AtomicReference<String> lastBody, long sleepMs) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (lastBody != null) lastBody.set(req);
            if (sleepMs > 0) {
                try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) { }
            }
            byte[] b = bodyFn.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static PolicyEngine.Input in(String method, String principal, int bytes) {
        return PolicyEngine.Input.of(method, principal, false, bytes, 1_700_000_000_000L);
    }

    // ---- SnapshotPolicyEngine ----

    @Test void snapshotEngineDeniesMethodFromPolicySource() {
        PolicyCache cache = new PolicyCache();
        assertTrue(cache.apply(PolicySnapshot.builder(1)
                .method("svc/M", MethodPolicy.deny("pol-1", "use svc/N")).build()));
        PolicyEngine engine = new SnapshotPolicyEngine(cache);
        PolicyEngine.Decision d = engine.evaluate(in("svc/M", "alice", 10));
        assertFalse(d.allow());
        assertEquals("pol-1", d.policyId());
        assertTrue(new SnapshotPolicyEngine(cache).evaluate(in("svc/Other", "alice", 10)).allow());
    }

    // ---- OPA ----

    @Test void opaAllowAndDenyParsedFromResult() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        String base = startStub(200, "{\"result\":true}", seen);
        HttpPolicyEngine engine = HttpPolicyEngine.opa(base, "dubbox/allow", Duration.ofMillis(500));
        assertTrue(engine.evaluate(in("svc/M", "alice", 12)).allow());
        assertTrue(seen.get().contains("\"method\":\"svc/M\""), seen.get());
        assertTrue(seen.get().contains("\"principal\":\"alice\""), seen.get());
        assertTrue(seen.get().contains("\"body_bytes\":12"), seen.get());

        HttpPolicyEngine deny = HttpPolicyEngine.opa(startStub(200, "{\"result\":false}", null), "dubbox/allow", Duration.ofMillis(500));
        PolicyEngine.Decision d = deny.evaluate(in("svc/M", "bob", 1));
        assertFalse(d.allow());
        assertEquals("opa_denied", d.policyId());
    }

    @Test void opaObjectResultAllowIsAccepted() throws Exception {
        String base = startStub(200, "{\"result\":{\"allow\":true}}", null);
        assertTrue(HttpPolicyEngine.opa(base, "p", Duration.ofMillis(500)).evaluate(in("svc/M", "a", 0)).allow());
    }

    @Test void opaNon200AndGarbageFailClosed() throws Exception {
        String base = startStub(503, "{}", null);
        PolicyEngine.Decision d = HttpPolicyEngine.opa(base, "p", Duration.ofMillis(500)).evaluate(in("svc/M", "a", 0));
        assertFalse(d.allow());
        assertEquals("opa_unavailable", d.policyId());

        String bad = startStub(200, "{\"oops\":1}", null);
        assertFalse(HttpPolicyEngine.opa(bad, "p", Duration.ofMillis(500)).evaluate(in("svc/M", "a", 0)).allow());
    }

    @Test void opaTimeoutFailsClosed() throws Exception {
        String base = startStub(200, "{\"result\":true}", null, 400);
        PolicyEngine.Decision d = HttpPolicyEngine.opa(base, "p", Duration.ofMillis(60)).evaluate(in("svc/M", "a", 0));
        assertFalse(d.allow());
        assertEquals("opa_unavailable", d.policyId());
    }

    // ---- Cedar ----

    @Test void cedarAllowAndDeny() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        String base = startStub(200, "{\"decision\":\"Allow\",\"diagnostics\":{}}", seen);
        HttpPolicyEngine engine = HttpPolicyEngine.cedar(base, Duration.ofMillis(500));
        assertTrue(engine.evaluate(in("svc/M", "alice", 7)).allow());
        assertTrue(seen.get().contains("Dubbox::Principal::\\\"alice\\\""), seen.get());
        assertTrue(seen.get().contains("Action::\\\"svc/M\\\""), seen.get());

        String denyBase = startStub(200, "{\"decision\":\"Deny\"}", null);
        PolicyEngine.Decision d = HttpPolicyEngine.cedar(denyBase, Duration.ofMillis(500)).evaluate(in("svc/M", "a", 0));
        assertFalse(d.allow());
        assertEquals("cedar_denied", d.policyId());
    }

    @Test void cedarGarbageFailsClosed() throws Exception {
        String base = startStub(200, "not json", null);
        PolicyEngine.Decision d = HttpPolicyEngine.cedar(base, Duration.ofMillis(500)).evaluate(in("svc/M", "a", 0));
        assertFalse(d.allow());
        assertEquals("cedar_unavailable", d.policyId());
    }

    // ---- GovernedClient 接入 ----

    @Test void governedClientAppliesPolicyEngineBeforeTransport() {
        AtomicReference<Boolean> called = new AtomicReference<>(false);
        Transport t = req -> { called.set(true); return new Response(200, "ok", 0, Map.of(), new byte[]{1}); };
        StaticResolver resolver = new StaticResolver().put("svc", Endpoint.of("https://e1:1"));
        GovernedClient denying = GovernedClient.builder(resolver, ep -> t)
                .balancer(new PickFirstBalancer())
                .policyEngine(input -> PolicyEngine.Decision.deny("opa_denied", "denied by test"))
                .build();
        DubboxException e = assertThrows(DubboxException.class, () -> denying.call("svc/M",
                CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash("h").build(), new byte[]{1}));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
        assertEquals("opa_denied", e.details().get("policy_id"));
        assertFalse(called.get(), "deny 时不应触达传输层");

        GovernedClient allowing = GovernedClient.builder(resolver, ep -> t)
                .balancer(new PickFirstBalancer())
                .policyEngine(input -> PolicyEngine.Decision.allowed())
                .build();
        assertArrayEquals(new byte[]{1}, allowing.call("svc/M",
                CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash("h").build(), new byte[]{1}));
        assertTrue(called.get());
    }
}