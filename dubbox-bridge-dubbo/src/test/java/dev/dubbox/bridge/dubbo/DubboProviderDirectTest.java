package dev.dubbox.bridge.dubbo;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.CallContext;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.service.GenericService;
import org.junit.jupiter.api.Test;

/**
 * 真实 Dubbo 2.7 provider（内嵌 export，直连 URL，无注册中心）经迁移桥调用：
 * 验证 {@link DubboBridge} 的泛化调用（GenericService）在真实 Dubbo 协议栈上可用。
 */
class DubboProviderDirectTest {
    @Test
    void bridgeCallsRealDubbo27ProviderOverDirectUrl() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        ApplicationConfig app = new ApplicationConfig("dubbox-bridge-provider");
        app.setQosEnable(false);
        ServiceConfig<GenericService> sc = new ServiceConfig<>();
        sc.setApplication(app);
        sc.setInterface("dev.dubbox.bridge.dubbo.DemoService");
        sc.setRef((GenericService) (method, types, args) -> "hello " + args[0]);
        sc.setProtocol(new ProtocolConfig("dubbo", port));
        sc.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        sc.export();
        try {
            GenericService svc = DubboBridgeServer.genericReference(
                    "dev.dubbox.bridge.dubbo.DemoService", "dubbo://127.0.0.1:" + port);
            DubboBridge bridge = new DubboBridge(svc);
            byte[] out = bridge.handle(
                    CallContext.builder(System.currentTimeMillis() + 60_000).build(),
                    "{\"method\":\"sayHello\",\"args\":[\"dubbo\"]}".getBytes(StandardCharsets.UTF_8));
            assertEquals("{\"result\":\"hello dubbo\"}", new String(out, StandardCharsets.UTF_8));
        } finally {
            sc.unexport();
        }
    }
}
