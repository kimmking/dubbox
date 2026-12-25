package dubbox.bench.v1;

import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.SslConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

/** E6/P4：Dubbo 3.3 branch（3.3.8-SNAPSHOT）Triple 服务端，同口径 Echo；-Dssl=true 启用 mTLS。 */
public final class DubboTripleBenchServer {
    public static void main(String[] args) {
        long t0 = System.currentTimeMillis();
        int port = Integer.parseInt(System.getProperty("port", "50072"));
        boolean ssl = Boolean.getBoolean("ssl");
        String certDir = System.getProperty("certDir", "/root/dubbox-p3/certs");
        ServiceConfig<EchoService> service = new ServiceConfig<>();
        service.setInterface(EchoService.class);
        service.setRef(new EchoServiceImpl());

        ProtocolConfig protocol = new ProtocolConfig(CommonConstants.TRIPLE, port);
        DubboBootstrap bootstrap = DubboBootstrap.getInstance();
        bootstrap.application(appConfig("e6-dubbo-triple-bench-server"));
        if (ssl) {
            protocol.setSslEnabled(true);
            bootstrap.ssl(sslConfig(certDir));
        }
        bootstrap.protocol(protocol).service(service).start();
        System.out.println("READY dubbo-triple port=" + port + " ssl=" + ssl
                + " in_ms=" + (System.currentTimeMillis() - t0));
        System.out.flush();
        bootstrap.await();
    }

    static SslConfig sslConfig(String dir) {
        SslConfig sc = new SslConfig();
        sc.setServerKeyCertChainPath(dir + "/server.pem");
        sc.setServerPrivateKeyPath(dir + "/server.key");
        sc.setServerTrustCertCollectionPath(dir + "/ca.pem");
        sc.setClientKeyCertChainPath(dir + "/client.pem");
        sc.setClientPrivateKeyPath(dir + "/client.key");
        sc.setClientTrustCertCollectionPath(dir + "/ca.pem");
        return sc;
    }

    private static ApplicationConfig appConfig(String name) {
        ApplicationConfig app = new ApplicationConfig(name);
        app.setQosEnable(false);
        return app;
    }
}
