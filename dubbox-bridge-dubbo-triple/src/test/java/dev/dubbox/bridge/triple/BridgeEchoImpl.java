package dev.dubbox.bridge.triple;

import dubbox.bridge.triple.v1.BridgeEcho;
import dubbox.bridge.triple.v1.EchoReply;
import dubbox.bridge.triple.v1.EchoRequest;
import dubbox.bridge.triple.v1.FailReply;
import dubbox.bridge.triple.v1.FailRequest;
import java.util.concurrent.CompletableFuture;
import org.apache.dubbo.common.stream.StreamObserver;

/** 真实 Dubbo 3.3 Triple 测试 provider：echo 原样回显；fail 抛 IllegalStateException（业务异常）。 */
public class BridgeEchoImpl implements BridgeEcho {
    @Override
    public EchoReply echo(EchoRequest request) {
        return EchoReply.newBuilder().setPayload(request.getPayload()).build();
    }

    @Override
    public CompletableFuture<EchoReply> echoAsync(EchoRequest request) {
        return CompletableFuture.completedFuture(echo(request));
    }

    @Override
    public FailReply fail(FailRequest request) {
        throw new IllegalStateException(request.getMessage().isEmpty() ? "boom" : request.getMessage());
    }

    @Override
    public CompletableFuture<FailReply> failAsync(FailRequest request) {
        throw new IllegalStateException(request.getMessage().isEmpty() ? "boom" : request.getMessage());
    }

    /** 主题 18 残余：服务端流（回 3 条，带序号后缀以便断言流式语义）。 */
    @Override
    public void streamEcho(EchoRequest request, StreamObserver<EchoReply> responseObserver) {
        try {
            for (int i = 1; i <= 3; i++) {
                responseObserver.onNext(EchoReply.newBuilder()
                        .setPayload(request.getPayload() + "#" + i).build());
            }
            responseObserver.onCompleted();
        } catch (Throwable t) {
            responseObserver.onError(t);
        }
    }
}