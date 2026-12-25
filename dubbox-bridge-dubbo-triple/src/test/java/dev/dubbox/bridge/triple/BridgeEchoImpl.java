package dev.dubbox.bridge.triple;

import dubbox.bridge.triple.v1.BridgeEcho;
import dubbox.bridge.triple.v1.EchoReply;
import dubbox.bridge.triple.v1.EchoRequest;
import dubbox.bridge.triple.v1.FailReply;
import dubbox.bridge.triple.v1.FailRequest;
import java.util.concurrent.CompletableFuture;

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
}