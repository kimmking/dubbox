package dev.dubbox.bridge.triple;

import static org.junit.jupiter.api.Assertions.*;

import dubbox.bridge.triple.v1.BridgeEcho;
import dubbox.bridge.triple.v1.EchoReply;
import dubbox.bridge.triple.v1.EchoRequest;
import dev.dubbox.transport.H2Server;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.retry.ExponentialBackoffRetry;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 主题 18 残余：<b>经真实注册中心（ZooKeeper）发现的 Dubbo 3.3 consumer</b> 调用 Dubbox。
 *
 * <p>与 {@link TripleInboundRealConsumerTest}（{@code tri://} 直连）的区别：本测试不设 {@code url}，
 * consumer 通过 ZooKeeper 注册表的 {@code /dubbo/<interface>/providers/} 发现 Dubbox 反向桥端点。
 * 需要真实 ZooKeeper（{@code -Ddubbox.zk=host:port} 或 {@code DUBBOX_ZK_CONNECT} 环境变量），否则 skip。</p>
 */
class RegistryDiscoveredConsumerTest {
    private static final String SERVICE = "dubbox.bridge.triple.v1.BridgeEcho";

    private static int freePort() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) { return probe.getLocalPort(); }
    }

    private static void awaitPort(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket("127.0.0.1", port)) { return; }
            catch (Exception e) { Thread.sleep(30); }
        }
        throw new AssertionError("port not ready: " + port);
    }

    @Test
    void consumerDiscoversDubboxEndpointViaZooKeeperRegistry() throws Exception {
        String connect = System.getProperty("dubbox.zk", System.getenv("DUBBOX_ZK_CONNECT"));
        Assumptions.assumeTrue(connect != null && !connect.isBlank(),
                "需要真实 ZooKeeper（-Ddubbox.zk=127.0.0.1:2181 或 DUBBOX_ZK_CONNECT）");

        int port = freePort();
        H2Server srv = new H2Server(port, null);
        srv.registerBridge(SERVICE + "/echo",
                new TripleInboundBridge((c, payload) -> payload));
        Thread t = new Thread(() -> { try { srv.start(); } catch (Exception ignored) { } });
        t.setDaemon(true);
        t.start();
        awaitPort(port);

        // 把 Dubbox 端点写进 ZooKeeper 的 Dubbo providers 路径（与 Dubbo Registry 相同布局）：
        // /dubbo/<interface>/providers/<url-encoded provider URL>
        String providerUrl = "tri://127.0.0.1:" + port + "/" + SERVICE
                + "?interface=" + SERVICE + "&protocol=tri&application=dubbox-inbound&methods=echo";
        CuratorFramework zk = CuratorFrameworkFactory.newClient(connect,
                new ExponentialBackoffRetry(200, 5));
        zk.start();
        DubboBootstrap consumer = null;
        try {
            String path = "/dubbo/" + SERVICE + "/providers/"
                    + URLEncoder.encode(providerUrl, StandardCharsets.UTF_8);
            zk.create().creatingParentsIfNeeded().forPath(path, new byte[0]);
            Thread.sleep(300);

            ReferenceConfig<BridgeEcho> ref = new ReferenceConfig<>();
            ref.setInterface(BridgeEcho.class);
            ref.setTimeout(4000);
            ref.setRetries(0);
            ref.setCheck(false);
            ApplicationConfig app = new ApplicationConfig("dubbox-zk-discovery-consumer");
            RegistryConfig reg = new RegistryConfig();
            reg.setAddress("zookeeper://" + connect);
            reg.setTimeout(5000);
            consumer = DubboBootstrap.newInstance();
            consumer.application(app).registry(reg).reference(ref).start();
            BridgeEcho echo = ref.get();
            assertNotNull(echo, "consumer 应通过注册中心发现 provider");
            EchoReply r = echo.echo(EchoRequest.newBuilder().setPayload("via-zk").build());
            assertEquals("via-zk", r.getPayload(), "经 ZooKeeper 发现的 Dubbo 3.3 consumer 应能调用 Dubbox 反向桥");
        } finally {
            try { zk.delete().deletingChildrenIfNeeded().forPath("/dubbo/" + SERVICE); } catch (Exception ignored) { }
            zk.close();
            if (consumer != null) {
                try { consumer.destroy(); } catch (Throwable ignored) { }
            }
            try { org.apache.dubbo.config.bootstrap.DubboBootstrap.reset(false); } catch (Throwable ignored) { }
            srv.stop();
        }
    }
}
