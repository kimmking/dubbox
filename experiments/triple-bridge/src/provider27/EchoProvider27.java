package dev.dubbox.bridge.bench;

import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;

/** 真实 Dubbo 2.7.18 provider（dubbo 协议，直连端口，无注册中心）：2.7 泛化桥基准的后端。 */
public final class EchoProvider27 {
    private EchoProvider27() { }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        ApplicationConfig app = new ApplicationConfig("dubbox-bridge-bench-27");
        app.setQosEnable(false);
        RegistryConfig registry = new RegistryConfig(RegistryConfig.NO_AVAILABLE);
        ProtocolConfig protocol = new ProtocolConfig("dubbo", port);
        ServiceConfig<EchoService27> service = new ServiceConfig<>();
        service.setApplication(app);
        service.setRegistry(registry);
        service.setProtocol(protocol);
        service.setInterface(EchoService27.class);
        service.setRef(new EchoServiceImpl27());
        service.export();
        System.out.println("READY dubbo-2.7 provider port=" + port + " iface=" + EchoService27.class.getName());
        System.out.flush();
        Thread.currentThread().join();
    }
}