package dubbox.e3.greet;

import java.util.concurrent.CompletableFuture;

/**
 * 存量 Dubbo 3.3 Triple 服务实现（按 Dubbo 3.3 stub 模式直接实现 IDL 接口 Greeter）。
 *
 * 实测记录：若按旧文档继承 DubboGreeterTriple.GreeterImplBase，Dubbo 3.3.8 的 Triple REST
 * 默认映射会把父类方法与子类重写方法同时登记（greet~G 与 greet~GS），导致 application/json
 * 请求报 AMBIGUOUS_MAPPING（"Ambiguous mapping for '/dubbox.e3.greet.Greeter/greet'"）。
 * 直接实现 Greeter 接口只登记一份映射，gRPC 与 JSON 两种编码均可用。
 * 实现本身不感知任何 Dubbox 信封头——E3 验证「Dubbo 服务零改码被 Connect 客户端加信封头调用」。
 */
public class GreeterImpl implements Greeter {
    @Override
    public GreeterReply greet(GreeterRequest request) {
        return GreeterReply.newBuilder().setMessage("hello," + request.getName()).build();
    }

    @Override
    public CompletableFuture<GreeterReply> greetAsync(GreeterRequest request) {
        return CompletableFuture.completedFuture(greet(request));
    }

    @Override
    public GreeterReply fail(FailRequest request) {
        String reason = request.getReason() == null || request.getReason().isEmpty() ? "boom" : request.getReason();
        throw new IllegalStateException(reason);
    }

    @Override
    public CompletableFuture<GreeterReply> failAsync(FailRequest request) {
        return CompletableFuture.failedFuture(new IllegalStateException(
                request.getReason() == null || request.getReason().isEmpty() ? "boom" : request.getReason()));
    }
}
