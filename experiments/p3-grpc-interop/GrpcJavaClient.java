import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * P3 主题 2/3 对端验证：真实 gRPC-Java 客户端（grpc-netty-shaded 1.66.0）对 H2Server。
 * 覆盖 256 KiB / 1 MiB / 4 MiB 的 unary、client-stream、server-stream、full-duplex，
 * 以及 deadline（DEADLINE_EXCEEDED）与自定义 envelope metadata。
 *
 * 用法：GrpcJavaClient <host> <port> <certsDir>
 */
public final class GrpcJavaClient {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static final int[] SIZES = {256 * 1024, 1024 * 1024, 4 * 1024 * 1024};

    private static final Metadata.Key<String> K_VER = Metadata.Key.of("dubbox-version", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> K_DL = Metadata.Key.of("dubbox-deadline", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> K_HASH = Metadata.Key.of("dubbox-schema-hash", Metadata.ASCII_STRING_MARSHALLER);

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

    private static MethodDescriptor<byte[], byte[]> method(String name, MethodDescriptor.MethodType type) {
        return MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(type)
                .setFullMethodName("Grpc/" + name)
                .setRequestMarshaller(RAW)
                .setResponseMarshaller(RAW)
                .build();
    }

    private static final MethodDescriptor<byte[], byte[]> ECHO = method("Echo", MethodDescriptor.MethodType.UNARY);
    private static final MethodDescriptor<byte[], byte[]> COLLECT = method("Collect", MethodDescriptor.MethodType.CLIENT_STREAMING);
    private static final MethodDescriptor<byte[], byte[]> SERVER_STREAM = method("ServerStream", MethodDescriptor.MethodType.SERVER_STREAMING);
    private static final MethodDescriptor<byte[], byte[]> STREAM_ECHO = method("StreamEcho", MethodDescriptor.MethodType.BIDI_STREAMING);
    private static final MethodDescriptor<byte[], byte[]> SLOW = method("Slow", MethodDescriptor.MethodType.UNARY);

    private static byte[] payload(int size, int seed) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) {
            b[i] = (byte) (i * 31 + seed);
        }
        return b;
    }

    private static Metadata envelope() {
        Metadata md = new Metadata();
        md.put(K_VER, "1");
        md.put(K_DL, Long.toString(System.currentTimeMillis() + 120_000));
        md.put(K_HASH, HASH);
        return md;
    }

    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String certs = args[2];
        ManagedChannel raw = NettyChannelBuilder.forAddress(host, port)
                .sslContext(GrpcSslContexts.forClient()
                        .trustManager(new File(certs + "/ca.pem"))
                        .keyManager(new File(certs + "/client.pem"), new File(certs + "/client.key"))
                        .build())
                .maxInboundMessageSize(16 * 1024 * 1024)
                .build();
        Channel ch = ClientInterceptors.intercept(raw,
                new ClientInterceptor[]{MetadataUtils.newAttachHeadersInterceptor(envelope())});
        CallOptions opts = CallOptions.DEFAULT.withDeadlineAfter(60, TimeUnit.SECONDS);
        try {
            for (int size : SIZES) {
                unaryEcho(ch, opts, size);
                clientStreamCollect(ch, opts, size);
                serverStream(ch, opts, size);
                bidiEcho(ch, opts, size);
            }
            deadline(ch);
            System.out.println("ALL PASS grpc-java");
        } finally {
            raw.shutdownNow();
            raw.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    private static void unaryEcho(Channel ch, CallOptions opts, int size) {
        byte[] req = payload(size, 1);
        long t0 = System.nanoTime();
        byte[] resp = ClientCalls.blockingUnaryCall(ch, ECHO, opts, req);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (!Arrays.equals(req, resp)) {
            throw new AssertionError("unary echo mismatch size=" + size + " got=" + resp.length);
        }
        System.out.println("PASS grpc-java unary " + size + " bytes (" + ms + " ms)");
    }

    private static void clientStreamCollect(Channel ch, CallOptions opts, int size) {
        int parts = 4;
        int partSize = size / parts;
        CountDownLatch done = new CountDownLatch(1);
        final byte[][] result = new byte[1][];
        final Throwable[] error = new Throwable[1];
        StreamObserver<byte[]> resp = new StreamObserver<>() {
            @Override
            public void onNext(byte[] value) {
                result[0] = value;
            }

            @Override
            public void onError(Throwable t) {
                error[0] = t;
                done.countDown();
            }

            @Override
            public void onCompleted() {
                done.countDown();
            }
        };
        ClientCall<byte[], byte[]> call = ch.newCall(COLLECT, opts);
        StreamObserver<byte[]> req = ClientCalls.asyncClientStreamingCall(call, resp);
        for (int i = 0; i < parts; i++) {
            req.onNext(payload(partSize, i));
        }
        req.onCompleted();
        try {
            if (!done.await(60, TimeUnit.SECONDS)) {
                throw new AssertionError("client-stream timeout size=" + size);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        if (error[0] != null) {
            throw new AssertionError("client-stream failed size=" + size, error[0]);
        }
        String want = "count=" + parts + ";bytes=" + (partSize * parts);
        String got = result[0] == null ? "<null>" : new String(result[0], StandardCharsets.US_ASCII);
        if (!want.equals(got)) {
            throw new AssertionError("client-stream aggregate = " + got + " want " + want);
        }
        System.out.println("PASS grpc-java client-stream " + size + " bytes (" + parts + " messages)");
    }

    private static void serverStream(Channel ch, CallOptions opts, int size) {
        byte[] req = payload(size, 2);
        Iterator<byte[]> it = ClientCalls.blockingServerStreamingCall(ch, SERVER_STREAM, opts, req);
        int n = 0;
        while (it.hasNext()) {
            byte[] m = it.next();
            if (!Arrays.equals(req, m)) {
                throw new AssertionError("server-stream mismatch at " + n + " len=" + m.length);
            }
            n++;
        }
        if (n != 3) {
            throw new AssertionError("server-stream messages=" + n + " want 3");
        }
        System.out.println("PASS grpc-java server-stream " + size + " bytes x3");
    }

    private static void bidiEcho(Channel ch, CallOptions opts, int size) {
        LinkedBlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        StreamObserver<byte[]> resp = new StreamObserver<>() {
            @Override
            public void onNext(byte[] value) {
                inbox.add(value);
            }

            @Override
            public void onError(Throwable t) {
                inbox.add(t);
            }

            @Override
            public void onCompleted() {
                inbox.add("EOF");
            }
        };
        ClientCall<byte[], byte[]> call = ch.newCall(STREAM_ECHO, opts);
        StreamObserver<byte[]> req = ClientCalls.asyncBidiStreamingCall(call, resp);
        byte[] a = payload(size, 3);
        byte[] b = payload(Math.max(1, size / 4), 4);
        try {
            req.onNext(a);
            Object r1 = inbox.poll(60, TimeUnit.SECONDS);
            if (!(r1 instanceof byte[]) || !Arrays.equals(a, (byte[]) r1)) {
                throw new AssertionError("bidi echo 1 mismatch: " + r1);
            }
            // 客户端尚未半关闭：服务端已回显第一条（全双工增量交错）
            req.onNext(b);
            Object r2 = inbox.poll(60, TimeUnit.SECONDS);
            if (!(r2 instanceof byte[]) || !Arrays.equals(b, (byte[]) r2)) {
                throw new AssertionError("bidi echo 2 mismatch: " + r2);
            }
            req.onCompleted();
            Object eof = inbox.poll(60, TimeUnit.SECONDS);
            if (!"EOF".equals(eof)) {
                throw new AssertionError("bidi expected EOF got " + eof);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        System.out.println("PASS grpc-java full-duplex " + size + " + " + b.length + " bytes");
    }

    private static void deadline(Channel ch) {
        CallOptions opts = CallOptions.DEFAULT.withDeadlineAfter(250, TimeUnit.MILLISECONDS);
        long t0 = System.nanoTime();
        try {
            ClientCalls.blockingUnaryCall(ch, SLOW, opts, new byte[]{1, 2, 3});
            throw new AssertionError("deadline call unexpectedly succeeded");
        } catch (StatusRuntimeException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            if (e.getStatus().getCode() != Status.Code.DEADLINE_EXCEEDED) {
                throw new AssertionError("deadline status = " + e.getStatus(), e);
            }
            if (ms > 2000) {
                throw new AssertionError("deadline took too long: " + ms + " ms");
            }
            System.out.println("PASS grpc-java deadline -> DEADLINE_EXCEEDED (" + ms + " ms)");
        }
    }

    private GrpcJavaClient() { }
}
