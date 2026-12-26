package dev.dubbox.discovery;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.EndpointSet;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 主题 18 残余：真实 Nacos OpenAPI 集成验证（需 {@code -Ddubbox.nacos=http://host:8848} 或
 * {@code DUBBOX_NACOS_URL}，否则 skip）。注册两个实例（一健康一不健康 + 区域 metadata），
 * 验证 {@link NacosResolver} 解析、权重、健康过滤与热更新（下线后端点集变化）。
 */
class NacosResolverRealTest {
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    void resolvesRealNacosInstancesAndReflectsRemoval() throws Exception {
        String base = System.getProperty("dubbox.nacos", System.getenv("DUBBOX_NACOS_URL"));
        Assumptions.assumeTrue(base != null && !base.isBlank(),
                "需要真实 Nacos（-Ddubbox.nacos=http://127.0.0.1:8848 或 DUBBOX_NACOS_URL）");
        String svc = "dubbox.p22.real." + Long.toHexString(System.nanoTime());
        // 注册：e1 健康（weight=2, zone=az1）；e2 不健康（weight=1）
        post(base, "/nacos/v1/ns/instance?serviceName=" + svc
                + "&ip=10.0.0.7&port=8443&weight=2&enabled=true&healthy=true&metadata=zone%3Daz1");
        post(base, "/nacos/v1/ns/instance?serviceName=" + svc
                + "&ip=10.0.0.8&port=8444&weight=1&enabled=true&healthy=false");
        Thread.sleep(300);
        try (NacosResolver r = new NacosResolver(base, "https", 200)) {
            EndpointSet s = r.pollOnce(svc);
            assertEquals(2, s.endpoints().size(), "应有 2 个实例");
            assertEquals(1, s.healthy().size(), "仅健康实例进入 healthy() 列表");
            Endpoint healthy = s.healthy().get(0);
            assertEquals("https://10.0.0.7:8443", healthy.address());
            assertEquals(2, healthy.weight());
            assertEquals("az1", healthy.zone());

            // 注销健康实例（Nacos v2 DELETE；v1 delete 在 v2.4 上已移除 → 501）→ 下次 poll 端点集变化（热更新）
            deleteV2(base, svc, "10.0.0.7", 8443);
            long deadline = System.currentTimeMillis() + 8000;
            EndpointSet s2 = null;
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(200);
                s2 = r.pollOnce(svc);
                if (s2.endpoints().stream().noneMatch(e -> e.address().equals("https://10.0.0.7:8443"))) break;
            }
            assertTrue(s2 != null && s2.endpoints().stream().noneMatch(e -> e.address().equals("https://10.0.0.7:8443")),
                    "注销后不应再出现该端点: " + (s2 == null ? "null" : s2.endpoints()));
        } finally {
            try { deleteV2(base, svc, "10.0.0.8", 8444); } catch (Exception ignored) { }
        }
    }

    private static void deleteV2(String base, String svc, String ip, int port) throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(base
                        + "/nacos/v2/ns/instance?serviceName=" + svc + "&groupName=DEFAULT_GROUP&ip=" + ip
                        + "&port=" + port + "&ephemeral=true"))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(r.statusCode() == 200, "nacos delete -> " + r.statusCode() + " " + r.body());
    }

    private static void post(String base, String path) throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(base + path))
                .POST(HttpRequest.BodyPublishers.ofString("", StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(r.statusCode() == 200 || r.statusCode() == 409, "nacos " + path + " -> " + r.statusCode() + " " + r.body());
    }
}
