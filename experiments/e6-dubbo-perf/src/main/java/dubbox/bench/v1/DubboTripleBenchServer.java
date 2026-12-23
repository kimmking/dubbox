package dubbox.bench.v1;

import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

/** E6：Dubbo 3.3 branch（3.3.8-SNAPSHOT）Triple 服务端，同口径 Echo。 */
public final class DubboTripleBenchServer {
    public static void main(String[] args) {
        long t0 = System.currentTimeMillis();
        int port = Integer.parseInt(System.getProperty("port", "50072"));
        ServiceConfig<EchoService> service = new ServiceConfig<>();
        service.setInterface(EchoService.class);
        service.setRef(new EchoServiceImpl());

        DubboBootstrap bootstrap = DubboBootstrap.getInstance();
        bootstrap.application(appConfig("e6-dubbo-triple-bench-server"))
                .protocol(new ProtocolConfig(CommonConstants.TRIPLE, port))
                .service(service)
                .start();
        System.out.println("READY dubbo-triple port=" + port + " in_ms=" + (System.currentTimeMillis() - t0));
        System.out.flush();
        bootstrap.await();
    }

    private static ApplicationConfig appConfig(String name) {
        ApplicationConfig app = new ApplicationConfig(name);
        app.setQosEnable(false);
        return app;
    }
}
