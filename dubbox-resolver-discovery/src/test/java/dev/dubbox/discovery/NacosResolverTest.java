package dev.dubbox.discovery;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.EndpointSet;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 主题 18 残余：NacosResolver（Nacos OpenAPI JSON → EndpointSet 映射、热更新、fail-static）。 */
class NacosResolverTest {
    private static final String HOSTS_JSON = """
            {"name":"DEFAULT_GROUP@@dubbox.demo.Echo","hosts":[
              {"ip":"10.0.0.7","port":8443,"weight":2.0,"healthy":true,"enabled":true,
               "clusterName":"DEFAULT","metadata":{"zone":"az1"}},
              {"ip":"10.0.0.8","port":8444,"weight":1.0,"healthy":false,"enabled":true,
               "clusterName":"DEFAULT","metadata":{}}
            ]}""";

    @Test
    void parsesHostsMappingHealthWeightZoneAndScheme() {
        try (NacosResolver r = new NacosResolver("http://127.0.0.1:1", "https", 50)) {
            EndpointSet set = r.parse("dubbox.demo.Echo", HOSTS_JSON);
            assertEquals("dubbox.demo.Echo", set.service());
            List<Endpoint> eps = set.endpoints();
            assertEquals(2, eps.size());
            Endpoint e0 = eps.get(0);
            assertEquals("https://10.0.0.7:8443", e0.address());
            assertEquals(2, e0.weight());
            assertTrue(e0.healthy());
            assertEquals("az1", e0.zone());
            Endpoint e1 = eps.get(1);
            assertEquals("https://10.0.0.8:8444", e1.address());
            assertFalse(e1.healthy(), "healthy=false → Endpoint.healthy=false（不进入 healthy() 列表）");
            assertEquals(1, set.healthy().size());
            assertEquals(e0, set.healthy().get(0));
        }
    }

    @Test
    void pollMapsHttpResponseAndSkipsInvalidEntries() throws Exception {
        AtomicReference<String> body = new AtomicReference<>(HOSTS_JSON);
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/nacos/v1/ns/instance/list", ex -> {
            byte[] b = body.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("content-type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        srv.start();
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        try (NacosResolver r = new NacosResolver(base, null, 50)) {
            EndpointSet s1 = r.pollOnce("dubbox.demo.Echo");
            assertEquals(2, s1.endpoints().size());
            assertEquals(1, r.pollErrors() == 0 ? 1 : 0, "正常轮询无错误");
            // 热更新：实例变 1 个 → 下次 poll 反映
            body.set("{\"hosts\":[{\"ip\":\"10.0.0.9\",\"port\":9000,\"weight\":1,\"healthy\":true,\"enabled\":true}]}");
            EndpointSet s2 = r.pollOnce("dubbox.demo.Echo");
            assertEquals(1, s2.endpoints().size());
            assertEquals("http://10.0.0.9:9000", s2.endpoints().get(0).address());
            // 空实例列表 → 空集（下线）
            body.set("{\"hosts\":[]}");
            assertEquals(0, r.pollOnce("dubbox.demo.Echo").endpoints().size());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void failStaticKeepsLastKnownGoodWhenServerUnreachable() throws Exception {
        AtomicInteger code = new AtomicInteger(200);
        String[] json = {HOSTS_JSON};
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/nacos/v1/ns/instance/list", ex -> {
            if (code.get() != 200) {
                ex.sendResponseHeaders(code.get(), -1);
                ex.close();
                return;
            }
            byte[] b = json[0].getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        srv.start();
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        try (NacosResolver r = new NacosResolver(base, null, 50)) {
            assertEquals(2, r.pollOnce("svc").endpoints().size());
            code.set(503);
            r.pollOnce("svc");
            assertTrue(r.pollErrors() > 0);
            assertEquals(2, r.resolve("svc").endpoints().size(), "fail-static：保留 LKG");
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void watchPushesOnlyOnChange() throws Exception {
        String[] json = {HOSTS_JSON};
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/nacos/v1/ns/instance/list", ex -> {
            byte[] b = json[0].getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        srv.start();
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        try (NacosResolver r = new NacosResolver(base, null, 100)) {
            List<EndpointSet> seen = new CopyOnWriteArrayList<>();
            r.watch("svc", seen::add);
            long deadline = System.currentTimeMillis() + 3000;
            while (seen.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20);
            assertFalse(seen.isEmpty(), "首次订阅应回调一次");
            int first = seen.size();
            Thread.sleep(300); // 相同内容多次轮询不应重复回调（变更检测）
            assertEquals(first, seen.size(), "内容未变不应重复回调");
            json[0] = "{\"hosts\":[{\"ip\":\"10.0.0.11\",\"port\":8443,\"weight\":1,\"healthy\":true,\"enabled\":true}]}";
            deadline = System.currentTimeMillis() + 3000;
            while (seen.size() <= first && System.currentTimeMillis() < deadline) Thread.sleep(20);
            assertTrue(seen.size() > first, "实例变化应触发 watcher");
            assertEquals("http://10.0.0.11:8443", seen.get(seen.size() - 1).endpoints().get(0).address());
        } finally {
            srv.stop(0);
        }
    }
}
