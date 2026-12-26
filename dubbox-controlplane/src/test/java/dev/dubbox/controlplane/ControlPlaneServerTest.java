package dev.dubbox.controlplane;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 控制面 HTTP 端点（签发/轮换/吊销/审计/鉴权）。每个测试独立起停，避免状态串扰。 */
class ControlPlaneServerTest {
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private ControlPlaneServer server;
    private KeyRing ring;
    private BudgetIssuer issuer;
    private Path keyStore;
    private String base;

    @org.junit.jupiter.api.BeforeEach
    void start() throws Exception {
        keyStore = java.nio.file.Files.createTempDirectory("dubbox-cp-http").resolve("keys.properties");
        ring = new KeyRing();
        ring.add("k1", ControlPlaneMain.TEST_KEY);
        ring.activate("k1");
        issuer = new BudgetIssuer(ring, new IssuePolicy().allowPrefix("spiffe://dubbox.local/"));
        server = new ControlPlaneServer(0, issuer, "secret-admin", keyStore);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @org.junit.jupiter.api.AfterEach
    void stop() {
        if (server != null) server.close();
    }

    private HttpResponse<String> post(String path, String body, boolean auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (auth) b.header("authorization", "Bearer secret-admin");
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("authorization", "Bearer secret-admin").GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void healthNeedsNoAuth() throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/v1/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"ok\":true"), r.body());
        assertTrue(r.body().contains("\"active\":\"k1\""));
    }

    @Test
    void issueRequiresAdminToken() throws Exception {
        HttpResponse<String> r = post("/v1/budget/issue",
                "{\"principal\":\"spiffe://dubbox.local/ns/default/sa/web\",\"id\":\"tok-1\",\"calls\":5,"
                        + "\"bytes\":1024,\"cost\":10,\"depth\":2,\"ttl_seconds\":60}", false);
        assertEquals(401, r.statusCode());
        assertTrue(r.body().contains("CP_UNAUTHORIZED"));
    }

    @Test
    void issueReturnsVerifiableToken() throws Exception {
        HttpResponse<String> r = post("/v1/budget/issue",
                "{\"principal\":\"spiffe://dubbox.local/ns/default/sa/web\",\"id\":\"tok-http-1\",\"calls\":5,"
                        + "\"bytes\":1024,\"cost\":10,\"depth\":2,\"ttl_seconds\":60}", true);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("\"kid\":\"k1\""), r.body());
        // 令牌可被数据面验签
        String token = r.body().replaceAll(".*\"token\":\"([^\"]+)\".*", "$1").trim();
        long now = System.currentTimeMillis() / 1000L;
        var parsed = dev.dubbox.core.Budget.parse(token, ring.verificationKeys(), now);
        assertEquals("tok-http-1", parsed.id());
    }

    @Test
    void issueDeniedForUnknownPrincipal() throws Exception {
        HttpResponse<String> r = post("/v1/budget/issue",
                "{\"principal\":\"spiffe://evil/ns/x/sa/y\",\"id\":\"tok-2\",\"calls\":5,"
                        + "\"bytes\":1024,\"cost\":10,\"depth\":2,\"ttl_seconds\":60}", true);
        assertEquals(403, r.statusCode());
        assertTrue(r.body().contains("CP_ISSUE_DENIED"), r.body());
    }

    @Test
    void rotateThenRetireViaHttp() throws Exception {
        HttpResponse<String> rot = post("/v1/keys/rotate", "{\"kid\":\"k2\"}", true);
        assertEquals(200, rot.statusCode(), rot.body());
        assertTrue(rot.body().contains("\"active\":true"));
        HttpResponse<String> keys = get("/v1/keys");
        assertTrue(keys.body().contains("k1") && keys.body().contains("k2"), keys.body());
        // 密钥材料绝不通过 API 返回
        assertFalse(keys.body().contains("key"), keys.body());
        // 新签发用 k2
        HttpResponse<String> iss = post("/v1/budget/issue",
                "{\"principal\":\"spiffe://dubbox.local/ns/default/sa/web\",\"id\":\"tok-k2\",\"calls\":1,"
                        + "\"bytes\":16,\"cost\":1,\"depth\":1,\"ttl_seconds\":60}", true);
        assertTrue(iss.body().contains("\"kid\":\"k2\""), iss.body());
        // 吊销 k1 → 审计可读
        HttpResponse<String> ret = post("/v1/keys/retire", "{\"kid\":\"k1\"}", true);
        assertEquals(200, ret.statusCode());
        assertTrue(ret.body().contains("\"retired\":true"), ret.body());
        HttpResponse<String> audit = get("/v1/audit");
        assertEquals(200, audit.statusCode());
        assertTrue(audit.body().contains("\"action\":\"issue\""), audit.body());
        assertFalse(audit.body().contains("sig="), "审计不得落令牌原文");
    }

    @Test
    void invalidJsonRejected() throws Exception {
        HttpResponse<String> r = post("/v1/budget/issue", "{not-json}", true);
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("CP_ISSUE_INVALID"), r.body());
    }

    /** 主题 16 残余：审计 JSONL 落盘（集中采集接入点），不落令牌原文与密钥。 */
    @Test
    void auditIsPersistedToConfiguredFile() throws Exception {
        Path auditFile = keyStore.getParent().resolve("audit.jsonl");
        ControlPlaneServer s = new ControlPlaneServer(0, issuer, "secret-admin", keyStore).auditFile(auditFile);
        try {
            s.start();
            String b = "http://127.0.0.1:" + s.port();
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(b + "/v1/budget/issue"))
                    .header("content-type", "application/json").header("authorization", "Bearer secret-admin")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"principal\":\"spiffe://dubbox.local/ns/default/sa/web\","
                            + "\"id\":\"tok-audit\",\"calls\":1,\"bytes\":16,\"cost\":1,\"depth\":1,\"ttl_seconds\":60}".replace("\\\"", "\"")))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(r.statusCode() == 200 || r.statusCode() == 400, r.body());
            assertTrue(Files.exists(auditFile), "审计文件应已落盘");
            String text = Files.readString(auditFile);
            assertTrue(text.contains("\"action\":\"issue\""), text);
            assertFalse(text.contains("sig="), "审计文件不得落令牌原文");
            assertFalse(text.contains("key="), "审计文件不得落密钥");
        } finally {
            s.close();
        }
    }

    /** 主题 16 残余：控制面端点限流（每路由 rps 令牌桶，超限 429 CP_RATE_LIMITED + retry-after）。 */
    @Test
    void rateLimitRejectsBurstBeyondConfiguredRps() throws Exception {
        ControlPlaneServer s = new ControlPlaneServer(0, issuer, "secret-admin", keyStore).rateLimitPerSecond(2);
        try {
            s.start();
            String b = "http://127.0.0.1:" + s.port();
            int ok = 0, limited = 0;
            for (int i = 0; i < 6; i++) {
                HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(b + "/v1/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 429) {
                    limited++;
                    assertTrue(r.body().contains("CP_RATE_LIMITED"), r.body());
                    assertEquals("1", r.headers().firstValue("retry-after").orElse(""));
                } else if (r.statusCode() == 200) ok++;
                else if (r.statusCode() != 404) fail("unexpected status " + r.statusCode());
            }
            assertTrue(limited > 0, "超过 2 rps 突发应被限流（ok=" + ok + ", limited=" + limited + "）");
            assertTrue(ok >= 1, "首波请求应放行");
        } finally {
            s.close();
        }
    }
}
