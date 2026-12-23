package dev.dubbox.bridge.dubbo;

import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.Pem;
import javax.net.ssl.SSLContext;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.rpc.service.GenericService;

/**
 * Dubbo 迁移桥服务端（原型 CLI）：mTLS H2Server 的桥端点 → Dubbo 2.7 泛化调用。
 *
 * <p>用法：{@code DubboBridgeServer <port> <serverCert> <serverKey> <caPem> <dubboUrl> <interfaceName>}，
 * 例如 {@code 9447 certs/server.pem certs/server.key certs/ca.pem dubbo://127.0.0.1:20880 com.example.DemoService}。
 * 就绪后打印 {@code READY dubbox-bridge-dubbo port=...}。</p>
 *
 * <p>桥端点挂在 {@link H2Server#registerBridge}（跳过信封校验，spec §7.3）：存量调用方无信封可通，
 * 带 Dubbox/1 信封也照常可用（信封头被忽略）。请求/响应体格式见 {@link DubboBridge}。</p>
 */
public final class DubboBridgeServer {
    private DubboBridgeServer() { }

    public static void main(String[] args) throws Exception {
        if (args.length < 6) {
            System.err.println("usage: DubboBridgeServer <port> <serverCert> <serverKey> <caPem> <dubboUrl> <interfaceName>");
            System.exit(2);
        }
        int port = Integer.parseInt(args[0]);
        SSLContext ctx = Pem.context(args[1], args[2], args[3]);
        GenericService svc = genericReference(args[5], args[4]);
        H2Server server = new H2Server(port, null, ctx, null, null, null);
        server.registerBridge(DubboBridge.DEFAULT_PATH, new DubboBridge(svc));
        System.out.println("READY dubbox-bridge-dubbo port=" + port + " iface=" + args[5] + " url=" + args[4]);
        server.start();
    }

    /** 直连（无注册中心）的泛化引用：url 为空时走注册中心发现。 */
    public static GenericService genericReference(String interfaceName, String url) {
        ApplicationConfig app = new ApplicationConfig("dubbox-bridge");
        app.setQosEnable(false);
        ReferenceConfig<GenericService> ref = new ReferenceConfig<>();
        ref.setApplication(app);
        ref.setInterface(interfaceName);
        ref.setGeneric("true");
        ref.setCheck(false);
        ref.setTimeout(3000);
        if (url != null && !url.isEmpty()) ref.setUrl(url);
        return ref.get();
    }
}
