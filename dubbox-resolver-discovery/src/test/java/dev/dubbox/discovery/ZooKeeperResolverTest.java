package dev.dubbox.discovery;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.EndpointSet;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;

/**
 * 主题 18 残余：ZooKeeperResolver 单测（解析逻辑）+ 真实 ZooKeeper 集成（需 {@code -Ddubbox.zk=host:port}，
 * 否则 skip）。真实实例验证见 P22-RESULTS.md（bench-host 上 ZooKeeper 3.9 容器）。
 */
class ZooKeeperResolverTest {
    @Test
    void parseSimpleHostPortAndJsonNodeData() {
        Endpoint simple = ZooKeeperResolver.parseEndpoint("/dubbox/svc/e1",
                "10.0.0.7:8443".getBytes(StandardCharsets.UTF_8));
        assertNotNull(simple);
        assertEquals("https://10.0.0.7:8443", simple.address());
        assertTrue(simple.healthy());
        assertEquals(1, simple.weight());

        Endpoint json = ZooKeeperResolver.parseEndpoint("/dubbox/svc/e2",
                ("{\"host\":\"10.0.0.8\",\"port\":8444,\"weight\":3,\"healthy\":false,"
                        + "\"zone\":\"az2\",\"scheme\":\"http\",\"schemaHash\":\"abc\"}"
                        ).getBytes(StandardCharsets.UTF_8));
        assertNotNull(json);
        assertEquals("http://10.0.0.8:8444", json.address());
        assertEquals(3, json.weight());
        assertFalse(json.healthy());
        assertEquals("az2", json.zone());
        assertEquals("abc", json.schemaHash());

        Endpoint prefixed = ZooKeeperResolver.parseEndpoint("/dubbox/svc/e3",
                "{\"host\":\"https://10.0.0.9:9443\"}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(prefixed);
        assertEquals("https://10.0.0.9:9443", prefixed.address());

        assertNull(ZooKeeperResolver.parseEndpoint("/dubbox/svc/e4", new byte[0]));
        assertNull(ZooKeeperResolver.parseEndpoint("/dubbox/svc/e5", "{\"port\":1}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void subscribesAndReflectsAddsUpdatesAndRemovalsAgainstRealZooKeeper() throws Exception {
        String connect = System.getProperty("dubbox.zk", System.getenv("DUBBOX_ZK_CONNECT"));
        Assumptions.assumeTrue(connect != null && !connect.isBlank(),
                "需要真实 ZooKeeper（-Ddubbox.zk=127.0.0.1:12181 或 DUBBOX_ZK_CONNECT）");
        String service = "dubbox.zk.test." + Long.toHexString(System.nanoTime());
        try (ZooKeeperResolver r = new ZooKeeperResolver(connect)) {
            List<EndpointSet> events = new CopyOnWriteArrayList<>();
            r.watch(service, events::add);
            r.subscribe(service);
            org.apache.curator.framework.CuratorFramework client =
                    org.apache.curator.framework.CuratorFrameworkFactory.newClient(connect,
                            new org.apache.curator.retry.ExponentialBackoffRetry(100, 3));
            client.start();
            try {
                client.create().creatingParentsIfNeeded().forPath("/dubbox/" + service + "/e1",
                        "10.0.0.7:8443".getBytes(StandardCharsets.UTF_8));
                EndpointSet s1 = awaitEndpoints(r, service, 1);
                assertEquals("https://10.0.0.7:8443", s1.endpoints().get(0).address());

                client.create().forPath("/dubbox/" + service + "/e2",
                        ("{\"host\":\"10.0.0.8\",\"port\":8444,\"weight\":2,\"healthy\":false}")
                                .getBytes(StandardCharsets.UTF_8));
                EndpointSet s2 = awaitEndpoints(r, service, 2);
                assertEquals(1, s2.healthy().size());
                assertEquals("https://10.0.0.7:8443", s2.healthy().get(0).address());

                // 更新节点数据（权重/健康）→ 热更新
                client.setData().forPath("/dubbox/" + service + "/e2",
                        ("{\"host\":\"10.0.0.8\",\"port\":8444,\"weight\":2,\"healthy\":true}")
                                .getBytes(StandardCharsets.UTF_8));
                long dl = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < dl && r.resolve(service).healthy().size() < 2) Thread.sleep(30);
                assertEquals(2, r.resolve(service).healthy().size());

                // 删除一个节点 → 端点下线
                client.delete().forPath("/dubbox/" + service + "/e1");
                dl = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < dl && r.resolve(service).endpoints().size() != 1) Thread.sleep(30);
                assertEquals(1, r.resolve(service).endpoints().size());
                assertEquals("https://10.0.0.8:8444", r.resolve(service).endpoints().get(0).address());
                assertFalse(events.isEmpty(), "watcher 应收到变更");
            } finally {
                client.close();
            }
        }
    }

    private static EndpointSet awaitEndpoints(ZooKeeperResolver r, String service, int n) throws Exception {
        long dl = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < dl) {
            EndpointSet s = r.resolve(service);
            if (s != null && s.endpoints().size() == n) return s;
            Thread.sleep(30);
        }
        EndpointSet s = r.resolve(service);
        fail("期望 " + n + " 个端点，实际 " + (s == null ? "null" : s.endpoints().size()));
        return null;
    }
}
