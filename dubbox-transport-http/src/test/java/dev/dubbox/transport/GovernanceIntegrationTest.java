package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Hashes;
import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.gov.CallLedger;
import dev.dubbox.core.gov.CallRecord;
import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.GovernedClient;
import dev.dubbox.core.gov.JsonlCallLedger;
import dev.dubbox.core.gov.PickFirstBalancer;
import dev.dubbox.core.gov.PolicyCache;
import dev.dubbox.core.gov.PolicySnapshot;
import dev.dubbox.core.gov.RetryBudget;
import dev.dubbox.core.gov.StaticResolver;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

/**
 * P1 治理执行点端到端：mTLS SPIFFE principal 注入、PolicyCache deny + 热更新 + stale 拒绝、
 * RetryBudget 真实重试、Call Ledger 双端记录、TelemetrySink 指标发射。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GovernanceIntegrationTest {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static final String CLIENT_SPIFFE = "spiffe://dubbox.local/ns/default/sa/conformance-client";
    private static final AtomicInteger FLAKY_CALLS = new AtomicInteger();

    @TempDir
    static Path tmp;

    private static H2Server server;
    private static Thread serverThread;
    private static PolicyCache policy;
    private static JsonlCallLedger ledger;
    private static GovernedClient client;
    private static Path ledgerPath;
    private static final List<String> METRICS = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() throws Exception {
        ledgerPath = tmp.resolve("ledger.jsonl");
        ledger = new JsonlCallLedger(ledgerPath);
        policy = new PolicyCache();
        TelemetrySink telemetry = (name, unit, value, attrs) -> METRICS.add(name);

        javax.net.ssl.SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        server = new H2Server(port, HASH, serverCtx, policy, ledger, telemetry);
        server.register("dubbox.gov.v1.Echo/Whoami", (ctx, body) -> {
            String p = ctx.principal();
            return p == null ? new byte[0] : p.getBytes(StandardCharsets.UTF_8);
        });
        server.register("dubbox.gov.v1.Echo/Flaky", (ctx, body) -> {
            if (FLAKY_CALLS.incrementAndGet() <= 2) {
                throw DubboxException.unavailable("dubbox.gov.v1.Echo/Flaky");
            }
            return "ok".getBytes(StandardCharsets.UTF_8);
        });
        server.registerWrite("dubbox.gov.v1.Echo/Create", (ctx, body) -> body);
        serverThread = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) {}
        });
        serverThread.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(50); }
        }

        StaticResolver resolver = new StaticResolver()
                .put("dubbox.gov.v1.Echo", Endpoint.of("https://127.0.0.1:" + port));
        client = GovernedClient.builder(resolver,
                        ep -> new HttpClientTransport(ep.address(), clientCtx))
                .balancer(new PickFirstBalancer())
                .policySource(policy)
                .retryBudget(new RetryBudget(1.0))
                .backoff(0, 0)
                .ledger(ledger)
                .telemetry(telemetry)
                .build();
    }

    @AfterAll
    static void stop() {
        if (server != null) server.stop();
        if (ledger != null) ledger.close();
    }

    private static CallContext ctx() {
        return CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH).build();
    }

    @Test @Order(1)
    void mtlsInjectsSpiffePrincipalFromPeerCert() {
        byte[] resp = client.call("dubbox.gov.v1.Echo/Whoami", ctx(), new byte[]{1});
        assertEquals(CLIENT_SPIFFE, new String(resp, StandardCharsets.UTF_8));
    }

    @Test @Order(2)
    void policyDenyHotReloadAndStaleRejected() {
        assertTrue(policy.apply(PolicySnapshot.builder(1)
                .deny("dubbox.gov.v1.Echo/Create", "pol-deny-create-1", "needs approval").build()));
        var e = assertThrows(DubboxException.class, () -> client.call("dubbox.gov.v1.Echo/Create",
                CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH)
                        .write(true).idempotencyKey("idem-1").build(), new byte[]{1}));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
        assertEquals(403, e.httpStatus());
        assertEquals("pol-deny-create-1", e.details().get("policy_id"));
        assertEquals("needs approval", e.fixHint());

        // v2 解除 deny，热更新立即生效
        assertTrue(policy.apply(PolicySnapshot.builder(2).retryBudgetRatio(1.0).build()));
        byte[] ok = client.call("dubbox.gov.v1.Echo/Create",
                CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH)
                        .write(true).idempotencyKey("idem-1").build(), new byte[]{2});
        assertArrayEquals(new byte[]{2}, ok);

        // 回退到 v1 被拒绝（LKG 保持 v2，调用继续可用）
        assertFalse(policy.apply(PolicySnapshot.builder(1)
                .deny("dubbox.gov.v1.Echo/Create", "pol-deny-create-1", "needs approval").build()));
        assertEquals(2, policy.version());
        assertEquals(1, policy.staleRejectedCount());
        byte[] stillOk = client.call("dubbox.gov.v1.Echo/Create",
                CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH)
                        .write(true).idempotencyKey("idem-2").build(), new byte[]{3});
        assertArrayEquals(new byte[]{3}, stillOk);
    }

    @Test @Order(3)
    void retryBudgetRetriesUnavailableAndLedgerShowsAttempts() throws Exception {
        byte[] resp = client.call("dubbox.gov.v1.Echo/Flaky", ctx(), new byte[]{5, 6, 7});
        assertEquals("ok", new String(resp, StandardCharsets.UTF_8));
        assertEquals(3, FLAKY_CALLS.get());

        List<String> lines = Files.readAllLines(ledgerPath);
        String clientFlaky = lines.stream().filter(l -> l.contains("\"side\":\"client\"")
                && l.contains("dubbox.gov.v1.Echo/Flaky")).findFirst().orElseThrow();
        assertTrue(clientFlaky.contains("\"attempts\":3"), clientFlaky);
        assertTrue(clientFlaky.contains("\"status\":\"OK\""), clientFlaky);
        assertTrue(clientFlaky.contains("\"request_sha256\":\"" + Hashes.sha256Hex(new byte[]{5, 6, 7}) + "\""));
        assertFalse(clientFlaky.contains("\"payload\""));

        long serverFlaky = lines.stream().filter(l -> l.contains("\"side\":\"server\"")
                && l.contains("dubbox.gov.v1.Echo/Flaky")).count();
        assertEquals(3, serverFlaky);
        long unavailable = lines.stream().filter(l -> l.contains("\"side\":\"server\"")
                && l.contains("\"status\":\"DUBBOX_UNAVAILABLE\"")).count();
        assertEquals(2, unavailable);
    }

    @Test @Order(4)
    void serverLedgerRecordsPrincipalTenantIntentAndTelemetryEmits() throws Exception {
        CallContext c = CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH)
                .tenant("tenant-a").intent("intent-9").delegation("chain-x").build();
        client.call("dubbox.gov.v1.Echo/Whoami", c, new byte[]{1});
        List<String> lines = Files.readAllLines(ledgerPath);
        String serverLine = lines.stream().filter(l -> l.contains("\"side\":\"server\"")
                && l.contains("dubbox.gov.v1.Echo/Whoami")).reduce((a, b) -> b).orElseThrow();
        assertTrue(serverLine.contains("\"principal\":\"" + CLIENT_SPIFFE + "\""), serverLine);
        assertTrue(serverLine.contains("\"tenant\":\"tenant-a\""), serverLine);
        assertTrue(serverLine.contains("\"intent\":\"intent-9\""), serverLine);
        assertTrue(serverLine.contains("\"delegation_sha256\":\"" + Hashes.sha256Hex("chain-x") + "\""), serverLine);
        assertTrue(serverLine.contains("\"schema_hash\":\"" + HASH + "\""), serverLine);

        assertTrue(METRICS.contains(TelemetrySink.SERVER_DURATION));
        assertTrue(METRICS.contains(TelemetrySink.CLIENT_DURATION));
        assertTrue(METRICS.contains(TelemetrySink.RETRY_BUDGET_REMAINING));
        assertTrue(METRICS.contains(TelemetrySink.POLICY_DENIED));
    }

    @Test @Order(5)
    void serverPolicyDenyReachesClientWithFixHint() {
        assertTrue(policy.apply(PolicySnapshot.builder(3)
                .deny("dubbox.gov.v1.Echo/Whoami", "pol-deny-whoami", "use service account B").build()));
        var e = assertThrows(DubboxException.class, () -> client.call("dubbox.gov.v1.Echo/Whoami", ctx(), new byte[]{1}));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
        assertEquals("pol-deny-whoami", e.details().get("policy_id"));
        assertEquals("use service account B", e.fixHint());
    }
}
