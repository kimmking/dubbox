package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** P5 本地 YAML / OPA / Cedar 三种评估点单测（RequestContext 形态 + fail-closed / fail-open）。 */
class LocalPolicyEngineTest {
    @TempDir Path tmp;

    private static PolicyEngine.RequestContext ctx(String principal, String tenant) {
        return new PolicyEngine.RequestContext("shop.v1.OrderService/Create", principal, tenant,
                "checkout", 128, Map.of("dubbox-version", "1"));
    }

    @Test
    void localYamlMatchesAllFieldsAndDefaultsAllow() throws Exception {
        Path yaml = tmp.resolve("policy.yaml");
        Files.writeString(yaml, """
                # 本地策略
                rules:
                  - method: shop.v1.OrderService/Create
                    principal: spiffe://dubbox.local/ns/default/sa/ro
                    tenant: tenant-a
                    policy_id: pol-local-1
                    fix_hint: needs approval
                """);
        PolicyEngine engine = new LocalYamlPolicyEngine(yaml);
        PolicyEngine.Decision deny = engine.evaluate(ctx("spiffe://dubbox.local/ns/default/sa/ro", "tenant-a"));
        assertFalse(deny.allow());
        assertEquals("pol-local-1", deny.policyId());
        assertEquals("needs approval", deny.fixHint());
        assertTrue(engine.evaluate(ctx("spiffe://dubbox.local/ns/default/sa/ro", "tenant-b")).allow());
        assertTrue(engine.evaluate(ctx("spiffe://dubbox.local/ns/default/sa/rw", "tenant-a")).allow());
    }

    @Test
    void opaAndCedarEvaluateOverHttpAndFailClosed() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/data/dubbox/authz", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes());
            String resp = req.contains("tenant-b")
                    ? "{\"result\":{\"allow\":true}}"
                    : "{\"result\":{\"allow\":false,\"policy_id\":\"opa-1\",\"fix_hint\":\"denied by opa\"}}";
            byte[] b = resp.getBytes();
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/authorize", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes());
            String resp = req.contains("tenant-b") ? "{\"decision\":\"Allow\"}" : "{\"decision\":\"Deny\"}";
            byte[] b = resp.getBytes();
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            PolicyEngine opa = new OpaPolicyEngine(base.resolve("/v1/data/dubbox/authz"), Duration.ofSeconds(2));
            assertFalse(opa.evaluate(ctx("spiffe://a", "tenant-a")).allow());
            assertEquals("opa-1", opa.evaluate(ctx("spiffe://a", "tenant-a")).policyId());
            assertTrue(opa.evaluate(ctx("spiffe://a", "tenant-b")).allow());

            PolicyEngine cedar = new CedarPolicyEngine(base.resolve("/authorize"), Duration.ofSeconds(2));
            assertFalse(cedar.evaluate(ctx("spiffe://a", "tenant-a")).allow());
            assertTrue(cedar.evaluate(ctx("spiffe://a", "tenant-b")).allow());
        } finally {
            server.stop(0);
        }
        PolicyEngine unreachable = new OpaPolicyEngine(URI.create("http://127.0.0.1:1/v1/data/dubbox/authz"),
                Duration.ofMillis(200));
        assertFalse(unreachable.evaluate(ctx("spiffe://a", "tenant-a")).allow(), "fail-closed by default");
        PolicyEngine failOpen = new CedarPolicyEngine(URI.create("http://127.0.0.1:1/authorize"),
                Duration.ofMillis(200), true);
        assertTrue(failOpen.evaluate(ctx("spiffe://a", "tenant-a")).allow());
    }
}
