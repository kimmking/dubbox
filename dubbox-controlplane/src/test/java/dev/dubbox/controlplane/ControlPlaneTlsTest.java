package dev.dubbox.controlplane;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;

/** 主题 16 残余：控制面端点可选 TLS（HttpsServer；证书复用 dubbox-transport-http/certs）。 */
class ControlPlaneTlsTest {
    private static Path certs() {
        Path p = Path.of("dubbox-transport-http/certs");
        if (java.nio.file.Files.exists(p.resolve("server.pem"))) return p;
        Path rel = Path.of("../dubbox-transport-http/certs");
        if (java.nio.file.Files.exists(rel.resolve("server.pem"))) return rel;
        throw new IllegalStateException("certs not found; run dubbox-transport-http/gen_certs.sh first");
    }

    @Test
    void controlPlaneServesHttpsWhenSslContextProvided() throws Exception {
        Path c = certs();
        SSLContext serverCtx = dev.dubbox.transport.Pem.context(
                c.resolve("server.pem").toString(), c.resolve("server.key").toString(), c.resolve("ca.pem").toString());
        SSLContext clientCtx = dev.dubbox.transport.Pem.context(
                c.resolve("client.pem").toString(), c.resolve("client.key").toString(), c.resolve("ca.pem").toString());
        KeyRing ring = new KeyRing();
        ring.add("k1", ControlPlaneMain.TEST_KEY);
        ring.activate("k1");
        BudgetIssuer issuer = new BudgetIssuer(ring, new IssuePolicy().allowPrefix("spiffe://dubbox.local/"));
        try (ControlPlaneServer server = new ControlPlaneServer(0, issuer, "secret-admin", null, serverCtx)) {
            assertTrue(server.tlsEnabled());
            server.start();
            HttpClient https = HttpClient.newBuilder().sslContext(clientCtx).build();
            HttpResponse<String> health = https.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + server.port() + "/v1/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), health.body());
            assertTrue(health.body().contains("\"ok\":true"), health.body());
            HttpResponse<String> iss = https.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + server.port() + "/v1/budget/issue"))
                            .header("content-type", "application/json")
                            .header("authorization", "Bearer secret-admin")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"principal\":\"spiffe://dubbox.local/ns/default/sa/web\",\"id\":\"tok-tls\","
                                            + "\"calls\":1,\"bytes\":16,\"cost\":1,\"depth\":1,\"ttl_seconds\":60}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, iss.statusCode(), iss.body());
            assertTrue(iss.body().contains("\"kid\":\"k1\""), iss.body());
        }
    }
}
