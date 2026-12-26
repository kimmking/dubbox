package dev.dubbox.controlplane;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.Budget;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 主题 16 端到端轮换演练（spec 0.8 §5.1/§5.2）：
 * 控制面签发 → 数据面 H2Server 验签 → 轮换（旧 kid 重叠可验）→ 吊销（旧 kid 回落 unknown_kid）。
 * 说明：数据面只拿 {@code kid → 密钥} 验签表，不依赖控制面在线；密钥轮换由控制面下发/重启装配。
 */
class RotationDrillTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private KeyRing ring;
    private BudgetIssuer issuer;
    private ControlPlaneServer cp;
    private H2Server data;
    private HttpClientTransport client;
    private String cpBase;
    private int dataPort;

    private static Path certs() {
        Path p = Path.of("dubbox-transport-http/certs");
        if (java.nio.file.Files.exists(p.resolve("server.pem"))) return p;
        Path rel = Path.of("../dubbox-transport-http/certs");
        if (java.nio.file.Files.exists(rel.resolve("server.pem"))) return rel;
        throw new IllegalStateException("certs not found; run dubbox-transport-http/gen_certs.sh first");
    }

    @BeforeEach
    void setUp() throws Exception {
        ring = new KeyRing();
        ring.rotate("k1");
        issuer = new BudgetIssuer(ring, new IssuePolicy().allowPrefix("spiffe://dubbox.local/"));
        cp = new ControlPlaneServer(0, issuer, null, null);
        cp.start();
        cpBase = "http://127.0.0.1:" + cp.port();

        Path c = certs();
        SSLContext serverCtx = Pem.context(c.resolve("server.pem").toString(),
                c.resolve("server.key").toString(), c.resolve("ca.pem").toString());
        SSLContext clientCtx = Pem.context(c.resolve("client.pem").toString(),
                c.resolve("client.key").toString(), c.resolve("ca.pem").toString());
        try (ServerSocket probe = new ServerSocket(0)) { dataPort = probe.getLocalPort(); }
        data = new H2Server(dataPort, HASH, serverCtx);
        data.register("dubbox.conformance.v1.Echo/Echo", (ctx, body) -> body);
        Thread t = new Thread(() -> {
            try { data.start(); } catch (Exception ignored) { }
        });
        t.setDaemon(true);
        t.start();
        // 就绪探测：做一次真正的 TLS+ALPN 握手（明文 TCP 探测无法证明 SSLServerSocket 已进入 accept 循环，
        // 在高负载/CI 偶发会让首个真实调用收到 DUBBOX_UNAVAILABLE）
        long deadline = System.currentTimeMillis() + 8000;
        boolean ready = false;
        while (System.currentTimeMillis() < deadline && !ready) {
            try (java.net.Socket raw = new java.net.Socket("127.0.0.1", dataPort)) {
                javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) clientCtx.getSocketFactory()
                        .createSocket(raw, "127.0.0.1", dataPort, true);
                javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
                params.setApplicationProtocols(new String[]{"h2"});
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                ready = true;
            } catch (Exception e) {
                Thread.sleep(30);
            }
        }
        assertTrue(ready, "H2Server mTLS port not ready: " + dataPort);
        // 数据面只装配当前验签集合（含全部在场 kid）
        data.budgetKeys(issuer.keyRing().verificationKeys());
        client = new HttpClientTransport("https://127.0.0.1:" + dataPort, clientCtx);
    }

    @AfterEach
    void tearDown() {
        if (cp != null) cp.close();
        if (data != null) data.stop();
    }

    private String issue(String tokenId) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(cpBase + "/v1/budget/issue"))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"principal\":\"spiffe://dubbox.local/ns/default/sa/web\",\"id\":\"" + tokenId
                                + "\",\"calls\":3,\"bytes\":1048576,\"cost\":500000,\"depth\":3,"
                                + "\"ttl_seconds\":600}", StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> r = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        String token = r.body().replaceAll(".*\"token\":\"([^\"]+)\".*", "$1").trim();
        long now = System.currentTimeMillis() / 1000L;
        Budget.parse(token, ring.verificationKeys(), now); // 签发即可验
        return token;
    }

    private void call(String token) {
        CallContext ctx = CallContext.builder(System.currentTimeMillis() + 5000)
                .schemaHash(HASH).budgetToken(token).build();
        client.call("dubbox.conformance.v1.Echo/Echo", ctx, new byte[8]);
    }

    private void post(String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(cpBase + path))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        HttpResponse<String> r = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
    }

    @Test
    void issuedTokenAcceptedRotatedKidCoexistsThenRetireFailsClosed() throws Exception {
        // 1) k1 签发 → 数据面通过
        String tokK1 = issue("drill-1");
        call(tokK1);

        // 2) 轮换到 k2：签发新令牌，数据面重装配验签集合（模拟控制面下发新 kid 表）
        post("/v1/keys/rotate", "{\"kid\":\"k2\"}");
        String tokK2 = issue("drill-2");
        data.budgetKeys(issuer.keyRing().verificationKeys());
        call(tokK1); // 旧 kid 仍可验（重叠窗口）
        call(tokK2); // 新 kid 可验

        // 3) 吊销 k1：数据面重装配后旧令牌 fail-closed unknown_kid，新令牌仍通过
        post("/v1/keys/retire", "{\"kid\":\"k1\"}");
        data.budgetKeys(issuer.keyRing().verificationKeys());
        DubboxException e = assertThrows(DubboxException.class, () -> call(tokK1));
        assertEquals("DUBBOX_BUDGET_INVALID", e.code());
        assertEquals("unknown_kid", e.details().get("cause"));
        call(tokK2);
    }

    @Test
    void expiredIssuedTokenRejectedWithCauseExpired() {
        // 以过去时间点签发：exp 已过 30s 偏差窗口 → 数据面 MUST 拒绝（cause=expired）
        long past = System.currentTimeMillis() / 1000L - 3600L;
        BudgetIssuer.IssueResult r = issuer.issueAt(new BudgetIssuer.IssueRequest(
                "spiffe://dubbox.local/ns/default/sa/web", "drill-expired",
                3, 1048576, 500000, 3, 60), past);
        assertTrue(r.ok(), r.error() + "/" + r.reason());
        DubboxException e = assertThrows(DubboxException.class, () -> call(r.token()));
        assertEquals("DUBBOX_BUDGET_INVALID", e.code());
        assertEquals("expired", e.details().get("cause"));
    }
}
