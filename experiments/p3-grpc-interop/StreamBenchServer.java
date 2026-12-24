import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/**
 * 流式吞吐对照基准（grpc-java 侧服务端，mTLS）：Grpc/StreamEcho full-duplex 逐条回显。
 * 与 Dubbox InteropServer（同方法名/同 mTLS 证书/同消息体）用同一个 gRPC-Java 客户端驱动，
 * 同机同轮比较服务端流式吞吐。用法：StreamBenchServer <port> <certsDir>
 */
public final class StreamBenchServer {
    private static final MethodDescriptor.Marshaller<byte[]> RAW = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    };

    private static final MethodDescriptor<byte[], byte[]> STREAM_ECHO =
            MethodDescriptor.<byte[], byte[]>newBuilder()
                    .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                    .setFullMethodName("Grpc/StreamEcho")
                    .setRequestMarshaller(RAW)
                    .setResponseMarshaller(RAW)
                    .build();

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String certs = args[1];
        ServerServiceDefinition svc = ServerServiceDefinition.builder("Grpc")
                .addMethod(STREAM_ECHO, ServerCalls.asyncBidiStreamingCall(
                        new ServerCalls.BidiStreamingMethod<byte[], byte[]>() {
                            @Override
                            public StreamObserver<byte[]> invoke(StreamObserver<byte[]> resp) {
                                return new StreamObserver<>() {
                                    @Override
                                    public void onNext(byte[] value) {
                                        resp.onNext(value);
                                    }

                                    @Override
                                    public void onError(Throwable t) {
                                    }

                                    @Override
                                    public void onCompleted() {
                                        resp.onCompleted();
                                    }
                                };
                            }
                        })).build();
        Server server = NettyServerBuilder.forPort(port)
                .sslContext(GrpcSslContexts.forServer(new File(certs + "/server.pem"), new File(certs + "/server.key"))
                        .trustManager(new File(certs + "/ca.pem"))
                        .clientAuth(io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth.REQUIRE)
                        .build())
                .addService(svc)
                .maxInboundMessageSize(16 * 1024 * 1024)
                .build()
                .start();
        System.out.println("READY grpc-java-bench port=" + port);
        System.out.flush();
        server.awaitTermination();
    }

    private StreamBenchServer() { }
}
