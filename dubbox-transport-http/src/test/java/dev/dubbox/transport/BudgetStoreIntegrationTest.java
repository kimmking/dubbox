package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.gov.BudgetStore;
import dev.dubbox.core.gov.InMemoryBudgetStore;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 主题 16 残余：{@link H2Server#budgetStore} 接入后，携带 {@code dubbox-budget} 的调用按令牌
 * 维度跨副本原子扣减（两个 H2Server 实例共享一个 store 模拟两副本），超限返回
 * {@code DUBBOX_BUDGET_EXHAUSTED}；存储异常 fail-closed。
 */
class BudgetStoreIntegrationTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static final Map<String, byte[]> BUDGET_KEYS = Map.of("k1",
            java.util.HexFormat.of().parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"));
    // calls=3 令牌（spec golden 向量）
    private static final String BUDGET = "v1;id=tok-budget-3;calls=3;bytes=1048576;cost=500000;depth=3;"
            + "exp=4102444800;kid=k1;sig=89ef6d6191d6fff4676e60b11181547f21c4be555dcb89f52d3537ee4fb4cb3b";

    private static H2Server replicaA, replicaB;
    private static int portA, portB;
    private static HttpClient hc;
    private static SSLContext clientCtx;
    private static InMemoryBudgetStore shared;

    private static byte[] body() {
        return new byte[]{(byte) 0x08, 0x01};
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    private static void waitTcp(int p) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", p)) { return; }
            catch (Exception e) { Thread.sleep(30); }
        }
        throw new AssertionError("port not ready: " + p);
    }

    @BeforeAll
    static void start() throws Exception {
        SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        clientCtx = Pem.context("certs/client.pem", "certs/client.key", "certs/ca.pem");
        portA = freePort();
        portB = freePort();
        shared = new InMemoryBudgetStore();
        replicaA = new H2Server(portA, HASH, serverCtx).budgetKeys(BUDGET_KEYS).budgetStore(shared);
        replicaA.register("dubbox.conformance.v1.Echo/BudgetCalls", (c, b) -> b);
        replicaB = new H2Server(portB, HASH, serverCtx).budgetKeys(BUDGET_KEYS).budgetStore(shared);
        replicaB.register("dubbox.conformance.v1.Echo/BudgetCalls", (c, b) -> b);
        for (H2Server s : new H2Server[]{replicaA, replicaB}) {
            Thread t = new Thread(() -> { try { s.start(); } catch (Exception ignored) { } });
            t.setDaemon(true);
            t.start();
        }
        waitTcp(portA);
        waitTcp(portB);
        hc = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(clientCtx).build();
    }

    @AfterAll
    static void stop() {
        if (replicaA != null) replicaA.stop();
        if (replicaB != null) replicaB.stop();
    }

    private HttpResponse<String> call(int port, String budget) throws Exception {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("dubbox-version", "1");
        h.put("dubbox-schema-hash", HASH);
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 3600_000L));
        if (budget != null) h.put("dubbox-budget", budget);
        HttpRequest.Builder b = HttpRequest.newBuilder(java.net.URI.create("https://127.0.0.1:" + port + "/dubbox.conformance.v1.Echo/BudgetCalls"))
                .header("content-type", "application/dubbox+proto")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body()));
        h.forEach(b::header);
        return hc.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String budgetExhaustedHeader(HttpResponse<String> r) {
        return r.headers().firstValue("grpc-status").orElse("");
    }

    @Test
    void sharedStoreEnforcesCallsAcrossTwoReplicas() throws Exception {
        // 3 次额度分布在两个副本上：A、B、A 成功，第 4 次（无论哪个副本）拒绝
        HttpResponse<String> r1 = call(portA, BUDGET);
        assertEquals(200, r1.statusCode());
        assertNull(r1.headers().firstValue("grpc-status").orElse(null), "第 1 次应成功");
        HttpResponse<String> r2 = call(portB, BUDGET);
        assertNull(r2.headers().firstValue("grpc-status").orElse(null), "副本 B 共享同一计数，第 2 次应成功");
        HttpResponse<String> r3 = call(portA, BUDGET);
        assertNull(r3.headers().firstValue("grpc-status").orElse(null), "第 3 次应成功");
        HttpResponse<String> r4 = call(portB, BUDGET);
        assertEquals("8", budgetExhaustedHeader(r4), "第 4 次跨副本应为 RESOURCE_EXHAUSTED(8)");
        assertEquals("DUBBOX_BUDGET_EXHAUSTED", r4.headers().firstValue("dubbox-error-code").orElse(""));
        assertEquals("calls", r4.headers().firstValue("dubbox-error-details-scope").orElse(""));
        assertEquals(3, shared.used("tok-budget-3", BudgetStore.SCOPE_CALLS));
    }

    @Test
    void storeFailureFailsClosed() throws Exception {
        SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        int p = freePort();
        BudgetStore broken = new BudgetStore() {
            @Override public boolean consume(String tokenId, String scope, long limit, long delta, long ttl) {
                throw new BudgetStoreException("redis down");
            }
            @Override public long used(String tokenId, String scope) { return 0; }
        };
        H2Server srv = new H2Server(p, HASH, serverCtx).budgetKeys(BUDGET_KEYS).budgetStore(broken);
        srv.register("dubbox.conformance.v1.Echo/BudgetCalls", (c, b) -> b);
        Thread t = new Thread(() -> { try { srv.start(); } catch (Exception ignored) { } });
        t.setDaemon(true);
        t.start();
        waitTcp(p);
        try {
            HttpResponse<String> r = call(p, BUDGET);
            assertEquals("3", r.headers().firstValue("grpc-status").orElse(""), "存储不可用 → fail-closed（3 INVALID_ARGUMENT）");
            assertEquals("DUBBOX_BUDGET_INVALID", r.headers().firstValue("dubbox-error-code").orElse(""));
            assertEquals("store_unavailable", r.headers().firstValue("dubbox-error-details-cause").orElse(""));
            assertEquals(200, r.statusCode(), "trailers-only 错误的 H2 :status 恒 200");
        } finally {
            srv.stop();
        }
    }

    @Test
    void bytesScopeConsumedWhenEnabled() throws Exception {
        SSLContext serverCtx = Pem.context("certs/server.pem", "certs/server.key", "certs/ca.pem");
        int p = freePort();
        InMemoryBudgetStore store = new InMemoryBudgetStore();
        H2Server srv = new H2Server(p, HASH, serverCtx).budgetKeys(BUDGET_KEYS).budgetStore(store)
                .budgetConsumeBilling(true, false);
        srv.register("dubbox.conformance.v1.Echo/BudgetCalls", (c, b) -> b);
        Thread t = new Thread(() -> { try { srv.start(); } catch (Exception ignored) { } });
        t.setDaemon(true);
        t.start();
        waitTcp(p);
        try {
            HttpResponse<String> r = call(p, BUDGET);
            assertEquals(200, r.statusCode());
            assertNull(r.headers().firstValue("grpc-status").orElse(null), "开启 bytes 扣减后首次应成功");
            assertTrue(store.used("tok-budget-3", BudgetStore.SCOPE_BYTES) > 0, "开启 bytes 扣减后应记账");
        } finally {
            srv.stop();
        }
    }

    private record ResponseEntityLike(String grpcStatus) { }

    private ResponseEntityLike rawCall(int port, String budget) throws Exception {
        HttpResponse<String> r = call(port, budget);
        return new ResponseEntityLike(r.headers().firstValue("grpc-status").orElse(""));
    }
}
