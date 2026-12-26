package dev.dubbox.discovery;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.GovernedClient;
import dev.dubbox.core.gov.PickFirstBalancer;
import dev.dubbox.core.gov.RoundRobinBalancer;
import dev.dubbox.core.gov.StaticResolver;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;

/**
 * 主题 18 残余：经服务发现的 consumer 端到端（发现解析 → GovernedClient → 真实 H2Server 调用）。
 * 用 Nacos OpenAPI 的本地 stub 提供「发现」返回本机 mTLS H2Server 的地址，
 * 验证 {@link NacosResolver} 与内核治理链的组合可用。
 */
class DiscoveryGovernedClientTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    private static void awaitTls(int port, SSLContext clientCtx) throws Exception {
        long dl = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < dl) {
            try (java.net.Socket raw = new java.net.Socket("127.0.0.1", port)) {
                javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) clientCtx.getSocketFactory()
                        .createSocket(raw, "127.0.0.1", port, true);
                javax.net.ssl.SSLParameters p = ssl.getSSLParameters();
                p.setApplicationProtocols(new String[]{"h2"});
                ssl.setSSLParameters(p);
                ssl.startHandshake();
                return;
            } catch (Exception e) { Thread.sleep(30); }
        }
        throw new AssertionError("server not ready");
    }

    private static java.nio.file.Path certs() {
        for (String p : new String[]{"dubbox-transport-http/certs", "../dubbox-transport-http/certs"}) {
            if (java.nio.file.Files.exists(java.nio.file.Path.of(p).resolve("server.pem"))) {
                return java.nio.file.Path.of(p);
            }
        }
        throw new IllegalStateException("certs not found");
    }

    @Test
    void nacosDiscoveryDrivesGovernedClientToRealMtlsServer() throws Exception {
        java.nio.file.Path c = certs();
        SSLContext serverCtx = Pem.context(c.resolve("server.pem").toString(), c.resolve("server.key").toString(),
                c.resolve("ca.pem").toString());
        SSLContext clientCtx = Pem.context(c.resolve("client.pem").toString(), c.resolve("client.key").toString(),
                c.resolve("ca.pem").toString());
        int port = freePort();
        H2Server server = new H2Server(port, HASH, serverCtx);
        server.register("dubbox.discovery.v1.Demo/Echo", (ctx, body) -> body);
        Thread t = new Thread(() -> { try { server.start(); } catch (Exception ignored) { } });
        t.setDaemon(true);
        t.start();
        awaitTls(port, clientCtx);

        String discoveryJson = "{\"hosts\":[{\"ip\":\"127.0.0.1\",\"port\":" + port
                + ",\"weight\":1,\"healthy\":true,\"enabled\":true,\"metadata\":{\"zone\":\"local\"}}]}";
        HttpServer nacos = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nacos.createContext("/nacos/v1/ns/instance/list", ex -> {
            byte[] b = discoveryJson.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        nacos.start();
        try (NacosResolver resolver = new NacosResolver("http://127.0.0.1:" + nacos.getAddress().getPort(),
                "https", 200)) {
            EndpointSetHolder holder = new EndpointSetHolder(resolver, "dubbox.discovery.v1.Demo");
            GovernedClient gov = GovernedClient.builder(holder, ep -> new HttpClientTransport(ep.address(), clientCtx))
                    .balancer(new PickFirstBalancer()).backoff(0, 0).build();
            byte[] body = new byte[]{1, 2, 3};
            byte[] out = gov.call("dubbox.discovery.v1.Demo/Echo",
                    CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH).build(), body);
            assertArrayEquals(body, out, "经 Nacos 发现解析的端点应能完成 mTLS 调用");
        } finally {
            nacos.stop(0);
            server.stop();
        }
    }

    /** 轻量适配：把 NacosResolver 的发现结果包装为内核 Resolver（首调触发一次 poll）。 */
    private static final class EndpointSetHolder implements dev.dubbox.core.gov.Resolver {
        private final NacosResolver nacos;
        private final String service;
        EndpointSetHolder(NacosResolver nacos, String service) {
            this.nacos = nacos;
            this.service = service;
        }
        @Override public dev.dubbox.core.gov.EndpointSet resolve(String s) {
            dev.dubbox.core.gov.EndpointSet cur = nacos.resolve(service);
            return cur != null ? cur : nacos.pollOnce(service);
        }
    }

    @Test
    void roundRobinAcrossTwoDiscoveredEndpoints() throws Exception {
        // 两个端点同一服务：两者都应被调用到（RoundRobin）。
        java.nio.file.Path c = certs();
        SSLContext serverCtx = Pem.context(c.resolve("server.pem").toString(), c.resolve("server.key").toString(),
                c.resolve("ca.pem").toString());
        SSLContext clientCtx = Pem.context(c.resolve("client.pem").toString(), c.resolve("client.key").toString(),
                c.resolve("ca.pem").toString());
        int p1 = freePort(), p2 = freePort();
        java.util.concurrent.atomic.AtomicInteger n1 = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger n2 = new java.util.concurrent.atomic.AtomicInteger();
        H2Server s1 = new H2Server(p1, HASH, serverCtx);
        s1.register("dubbox.discovery.v1.Demo/Echo", (ctx, body) -> { n1.incrementAndGet(); return body; });
        H2Server s2 = new H2Server(p2, HASH, serverCtx);
        s2.register("dubbox.discovery.v1.Demo/Echo", (ctx, body) -> { n2.incrementAndGet(); return body; });
        for (H2Server s : new H2Server[]{s1, s2}) {
            Thread t = new Thread(() -> { try { s.start(); } catch (Exception ignored) { } });
            t.setDaemon(true);
            t.start();
        }
        awaitTls(p1, clientCtx);
        awaitTls(p2, clientCtx);
        StaticResolver staticResolver = new StaticResolver().put("dubbox.discovery.v1.Demo",
                Endpoint.of("https://127.0.0.1:" + p1), Endpoint.of("https://127.0.0.1:" + p2));
        GovernedClient gov = GovernedClient.builder(staticResolver,
                        ep -> new HttpClientTransport(ep.address(), clientCtx))
                .balancer(new RoundRobinBalancer()).backoff(0, 0).build();
        try {
            for (int i = 0; i < 6; i++) {
                gov.call("dubbox.discovery.v1.Demo/Echo",
                        CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH).build(),
                        new byte[]{9});
            }
            assertEquals(3, n1.get(), "RoundRobin 应各打 3 次");
            assertEquals(3, n2.get(), "RoundRobin 应各打 3 次");
        } finally {
            s1.stop();
            s2.stop();
        }
    }
}
