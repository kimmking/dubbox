package dubbox.bench.grpc;

import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;

/** grpc-java(Netty, TLS1.3 + mTLS) 对等 unary 服务端：同一个 method、同一份原始字节。 */
public final class GrpcBenchServer {
    public static final MethodDescriptor.Marshaller<byte[]> BYTES = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    };

    public static final MethodDescriptor<byte[], byte[]> ECHO = MethodDescriptor.<byte[], byte[]>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("bench.v1.Bench/Echo")
            .setRequestMarshaller(BYTES)
            .setResponseMarshaller(BYTES)
            .build();

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String cert = args[1], key = args[2], ca = args[3];
        SslContext ssl = GrpcSslContexts.forServer(new File(cert), new File(key))
                .trustManager(new File(ca))
                .clientAuth(ClientAuth.REQUIRE)
                .build();
        ServerServiceDefinition svc = ServerServiceDefinition.builder("bench.v1.Bench")
                .addMethod(ECHO, ServerCalls.asyncUnaryCall((byte[] req, StreamObserver<byte[]> obs) -> {
                    obs.onNext(req);
                    obs.onCompleted();
                }))
                .build();
        Server server = NettyServerBuilder.forPort(port).sslContext(ssl).addService(svc).build().start();
        System.out.println("READY grpc-java port=" + port);
        System.out.flush();
        server.awaitTermination();
    }
}
