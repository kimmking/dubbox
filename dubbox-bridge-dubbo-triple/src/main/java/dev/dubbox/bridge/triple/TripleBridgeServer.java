package dev.dubbox.bridge.triple;

import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.Pem;
import java.nio.file.Path;
import javax.net.ssl.SSLContext;

/**
 * Dubbo 3.3 Triple 直连桥服务端 CLI：mTLS H2Server 的桥端点 → 真实 Dubbo 3.3 Triple provider。
 *
 * <p>用法：{@code TripleBridgeServer <port> <serverCert> <serverKey> <caPem> <triUrl> <protoset> [serviceFullName]}，
 * 例如 {@code 9448 certs/server.pem certs/server.key certs/ca.pem http://127.0.0.1:50072 echo.protoset
 * dubbox.bridge.triple.v1.BridgeEcho}。{@code triUrl} 为 {@code http://host:port}（h2c）或
 * {@code https://host:port}（此时用 serverCert 同目录的 client.pem/client.key + caPem 作 mTLS 客户端）。
 * 就绪后打印 {@code READY dubbox-bridge-dubbo-triple port=...}。</p>
 */
public final class TripleBridgeServer {
    private TripleBridgeServer() { }

    public static void main(String[] args) throws Exception {
        if (args.length < 6) {
            System.err.println("usage: TripleBridgeServer <port> <serverCert> <serverKey> <caPem> <triUrl> <protoset> [serviceFullName]");
            System.exit(2);
        }
        int port = Integer.parseInt(args[0]);
        String cert = args[1], key = args[2], ca = args[3];
        String triUrl = args[4];
        ProtoSchema schema = ProtoSchema.load(Path.of(args[5]));
        String service = args.length > 6 ? args[6] : schema.defaultService();
        SSLContext serverCtx = Pem.context(cert, key, ca);
        GrpcTripleClient client;
        if (triUrl.startsWith("https://")) {
            Path dir = Path.of(cert).toAbsolutePath().getParent();
            client = new GrpcTripleClient(triUrl, Pem.context(
                    dir.resolve("client.pem").toString(), dir.resolve("client.key").toString(), ca));
        } else {
            client = new GrpcTripleClient(triUrl);
        }
        TripleBridge bridge = new TripleBridge(schema, client, service);
        H2Server server = new H2Server(port, null, serverCtx, null, null, null);
        server.registerBridge(TripleBridge.DEFAULT_PATH, bridge);
        System.out.println("READY dubbox-bridge-dubbo-triple port=" + port + " service="
                + (service == null ? "<required in request>" : service) + " triUrl=" + triUrl);
        System.out.flush();
        server.start();
    }
}