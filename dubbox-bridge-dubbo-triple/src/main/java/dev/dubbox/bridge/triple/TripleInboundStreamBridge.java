package dev.dubbox.bridge.triple;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.StreamHandler;
import dev.dubbox.core.StreamSink;

/**
 * 主题 18 残余：反向互操作的<b>服务端流</b>桥（Dubbo 3.3 Triple server-stream consumer → Dubbox）。
 *
 * <p>Triple/gRPC 消费端不携带 {@code dubbox-*} 信封头，请求体是 5 字节 gRPC 帧前缀 + 单条消息；
 * 本桥剥离帧前缀后交给 Dubbox {@link StreamHandler}，handler 通过 {@link StreamSink#send} 逐条写出的
 * 消息由 {@code H2Server} 自动加 5 字节帧前缀并分片为 DATA 帧，最后以 trailers 结束。
 * 端点通过 {@code H2Server.registerStreamBridge(...)} 注册（跳过信封校验，保留 4 MiB 上限与抗 DoS 限额）。</p>
 *
 * <p>边界：仅服务端流（请求一条 / 响应多条）；客户端流与双向流仍走 unary 桥或 Dubbox 原生端点。</p>
 */
public final class TripleInboundStreamBridge implements StreamHandler {
    private final StreamHandler delegate;

    public TripleInboundStreamBridge(StreamHandler delegate) {
        if (delegate == null) throw new IllegalArgumentException("delegate required");
        this.delegate = delegate;
    }

    @Override
    public void handle(CallContext ctx, byte[] grpcFramedBody, StreamSink sink) throws Exception {
        byte[] request = TripleInboundBridge.unframe(grpcFramedBody == null ? new byte[0] : grpcFramedBody);
        delegate.handle(ctx, request, sink);
    }
}
