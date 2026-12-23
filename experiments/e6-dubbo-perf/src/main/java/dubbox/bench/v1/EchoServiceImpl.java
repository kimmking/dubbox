package dubbox.bench.v1;

import java.util.concurrent.CompletableFuture;

/** Dubbo 3.3 Triple 服务实现：原样回显 payload（与 Dubbox KernelBench 的 Echo 同口径）。 */
public class EchoServiceImpl implements EchoService {
    @Override
    public EchoReply echo(EchoRequest request) {
        return EchoReply.newBuilder().setPayload(request.getPayload()).build();
    }

    @Override
    public CompletableFuture<EchoReply> echoAsync(EchoRequest request) {
        return CompletableFuture.completedFuture(echo(request));
    }
}
