package dev.dubbox.bridge.triple;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Handler;
import dev.dubbox.transport.H2Server;
import java.util.Map;
import javax.net.ssl.SSLContext;

/**
 * 反向互操作桥（B8 残余）：Dubbo 3.3 Triple / gRPC 兼容消费端 → Dubbox 服务端。
 *
 * <p>Triple 消费端只发标准 gRPC 头（{@code content-type: application/grpc+proto}、
 * {@code grpc-timeout}、5 字节 gRPC 帧），不带 {@code dubbox-*} 信封头；本桥通过
 * {@link H2Server#registerBridge} 注册到指定路径，跳过信封校验但保留默认 4 MiB 上限、
 * 帧率/并发流抗 DoS 限额与服务端错误 trailers 映射，剥离 gRPC 帧前缀后交给 Dubbox
 * {@link Handler}，并把回传的 payload 重新加 5 字节 gRPC 帧（H2Server 对响应体原样写出）。</p>
 *
 * <p>边界：仅 unary；真实 Dubbo 3.3 consumer 进程的全矩阵互操作属 ROADMAP 主题 18。</p>
 */
public final class TripleInboundBridge implements Handler {
    private final Handler delegate;

    public TripleInboundBridge(Handler delegate) {
        if (delegate == null) throw new IllegalArgumentException("delegate required");
        this.delegate = delegate;
    }

    @Override
    public byte[] handle(CallContext ctx, byte[] grpcFramedBody) {
        byte[] payload = unframe(grpcFramedBody);
        byte[] result = delegate.handle(ctx, payload);
        if (result == null) result = new byte[0];
        byte[] framed = new byte[5 + result.length];
        framed[1] = (byte) (result.length >>> 24);
        framed[2] = (byte) (result.length >>> 16);
        framed[3] = (byte) (result.length >>> 8);
        framed[4] = (byte) result.length;
        System.arraycopy(result, 0, framed, 5, result.length);
        return framed;
    }

    /** 剥离 5 字节 gRPC 帧头（1B 压缩标志须为 0 + 4B 大端长度），非法帧 → DUBBOX_BRIDGE_BAD_REQUEST。 */
    public static byte[] unframe(byte[] body) {
        if (body.length < 5) throw badFrame("short gRPC frame");
        if (body[0] != 0) throw badFrame("compressed gRPC frame not supported");
        int len = ((body[1] & 0xFF) << 24) | ((body[2] & 0xFF) << 16)
                | ((body[3] & 0xFF) << 8) | (body[4] & 0xFF);
        if (len < 0 || len > body.length - 5) throw badFrame("invalid gRPC frame length");
        if (len != body.length - 5) throw badFrame("multiple gRPC frames in unary request");
        byte[] out = new byte[len];
        System.arraycopy(body, 5, out, 0, len);
        return out;
    }

    private static DubboxException badFrame(String cause) {
        return DubboxException.of("DUBBOX_BRIDGE_BAD_REQUEST", "invalid_argument", 3, 400, false, 0,
                "Inspect the gRPC frame; a single uncompressed unary message is required.",
                Map.of("backend", "dubbox-inbound", "cause", cause));
    }

    /** 便捷装配：为一组方法注册反向桥端点（路径必须含前导 /）。 */
    public static H2Server install(int port, String expectedSchemaHash, SSLContext sslContext,
                                   Map<String, Handler> methods) {
        H2Server server = new H2Server(port, expectedSchemaHash, sslContext, null, null, null);
        methods.forEach((path, handler) -> server.registerBridge(
                path.startsWith("/") ? path.substring(1) : path, new TripleInboundBridge(handler)));
        return server;
    }
}
