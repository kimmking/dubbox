package dev.dubbox.bridge.triple;

import dubbox.bridge.triple.v1.BridgeEcho;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

/**
 * 真实 Dubbo 3.3.8 Triple provider（gRPC 兼容形态）：
 * 单测里进程内启动；基准脚本里作独立进程（{@code TripleEchoProvider <port>}）。
 * 契约见 {@code src/test/proto/bridge_echo.proto}（Dubbo 3.3 stub 模式：实现生成的接口，不继承 ImplBase，避开 E3 的 REST 映射歧义）。
 */
public final class TripleEchoProvider {
    private TripleEchoProvider() { }

    public static DubboBootstrap start(int port, BridgeEcho impl) {
        ServiceConfig<BridgeEcho> service = new ServiceConfig<>();
        service.setInterface(BridgeEcho.class);
        service.setRef(impl);

        ProtocolConfig protocol = new ProtocolConfig(CommonConstants.TRIPLE, port);
        ApplicationConfig app = new ApplicationConfig("dubbox-bridge-triple-test");
        app.setQosEnable(false);
        DubboBootstrap bootstrap = DubboBootstrap.getInstance();
        bootstrap.application(app);
        bootstrap.protocol(protocol).service(service).start();
        return bootstrap;
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(args[0]);
        start(port, new BridgeEchoImpl());
        System.out.println("READY dubbo-triple provider port=" + port + " service=" + BridgeEcho.SERVICE_NAME);
        System.out.flush();
        DubboBootstrap.getInstance().await();
    }
}