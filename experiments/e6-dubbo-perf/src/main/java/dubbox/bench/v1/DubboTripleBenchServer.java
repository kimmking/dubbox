package dubbox.bench.v1;

import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.SslConfig;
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

        boolean ssl = Boolean.getBoolean("e6.ssl");
        ProtocolConfig protocol = new ProtocolConfig(CommonConstants.TRIPLE, port);
        if (ssl) {
            protocol.setSslEnabled(true); // ROADMAP 主题 4：Dubbo 3.3 Triple TLS（与 Dubbox mTLS 同口径对照）
        }
        DubboBootstrap bootstrap = DubboBootstrap.getInstance();
        if (ssl) {
            bootstrap.ssl(sslConfig());
        }
        bootstrap.application(appConfig("e6-dubbo-triple-bench-server"))
                .protocol(protocol)
                .service(service)
                .start();
        System.out.println("READY dubbo-triple port=" + port + " ssl=" + ssl
                + " in_ms=" + (System.currentTimeMillis() - t0));
        System.out.flush();
        bootstrap.await();
    }

    /** 与 Dubbox KernelBench 共用同一套 PEM 证书目录（-De6.certDir=...；默认仓库 dubbox-transport-http/certs）。 */
    static SslConfig sslConfig() {
        String dir = System.getProperty("e6.certDir", "../../dubbox-transport-http/certs");
        SslConfig c = new SslConfig();
        c.setServerKeyCertChainPath(dir + "/server.pem");
        c.setServerPrivateKeyPath(dir + "/server.key");
        c.setServerTrustCertCollectionPath(dir + "/ca.pem");
        c.setClientKeyCertChainPath(dir + "/client.pem");
        c.setClientPrivateKeyPath(dir + "/client.key");
        c.setClientTrustCertCollectionPath(dir + "/ca.pem");
        return c;
    }

    private static ApplicationConfig appConfig(String name) {
        ApplicationConfig app = new ApplicationConfig(name);
        app.setQosEnable(false);
        return app;
    }
}
