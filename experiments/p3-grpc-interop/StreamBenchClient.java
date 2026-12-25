import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 流式吞吐对照基准（客户端，gRPC-Java）：对 Dubbox H2Server 或 grpc-java StreamBenchServer
 * 发 full-duplex 逐条回显，窗口 16 条在途，统计 MB/s 与 msg/s。
 * 用法：StreamBenchClient <host> <port> <certsDir> <label> <payloadBytes> <messages> [warmup]
 * 输出：RESULT label=<label> payload=<n> messages=<n> mbps=<x> msgps=<y> elapsedMs=<z>
 */
public final class StreamBenchClient {
    private static final Metadata.Key<String> K_VER = Metadata.Key.of("dubbox-version", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> K_DL = Metadata.Key.of("dubbox-deadline", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> K_HASH = Metadata.Key.of("dubbox-schema-hash", Metadata.ASCII_STRING_MARSHALLER);
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";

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
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String certs = args[2];
        String label = args[3];
        int size = Integer.parseInt(args[4]);
        int count = Integer.parseInt(args[5]);
        int warmup = args.length > 6 ? Integer.parseInt(args[6]) : Math.max(100, Math.min(2000, count / 10));
        ManagedChannel raw = NettyChannelBuilder.forAddress(host, port)
                .sslContext(GrpcSslContexts.forClient()
                        .trustManager(new File(certs + "/ca.pem"))
                        .keyManager(new File(certs + "/client.pem"), new File(certs + "/client.key"))
                        .build())
                .maxInboundMessageSize(16 * 1024 * 1024)
                .build();
        Metadata md = new Metadata();
        md.put(K_VER, "1");
        md.put(K_DL, Long.toString(System.currentTimeMillis() + 600_000));
        md.put(K_HASH, HASH);
        Channel ch = ClientInterceptors.intercept(raw, MetadataUtils.newAttachHeadersInterceptor(md));
        try {
            byte[] payload = new byte[size];
            for (int i = 0; i < size; i++) payload[i] = (byte) (i * 31 + 7);
            runOnce(ch, payload, warmup, true);
            double[] r = runOnce(ch, payload, count, false);
            double mbps = (double) size * count / (r[0] / 1e9) / (1024.0 * 1024.0);
            double msgps = count / (r[0] / 1e9);
            System.out.printf(java.util.Locale.ROOT,
                    "RESULT label=%s payload=%d messages=%d mbps=%.1f msgps=%.0f elapsedMs=%.1f%n",
                    label, size, count, mbps, msgps, r[0] / 1e6);
        } finally {
            raw.shutdownNow();
            raw.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    /** 返回 [elapsedNanos]。 */
    private static double[] runOnce(Channel ch, byte[] payload, int count, boolean warmup) throws Exception {
        if (count <= 0) return new double[]{1};
        final int size = payload.length;
        final int window = 16;
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicInteger sent = new AtomicInteger();
        final AtomicInteger received = new AtomicInteger();
        final AtomicReference<Throwable> err = new AtomicReference<>();
        final Object lock = new Object();
        final StreamObserver<byte[]>[] reqRef = new StreamObserver[1];
        CallOptions opts = CallOptions.DEFAULT.withDeadlineAfter(180, TimeUnit.SECONDS);
        io.grpc.ClientCall<byte[], byte[]> call = ch.newCall(STREAM_ECHO, opts);
        StreamObserver<byte[]> req = ClientCalls.asyncBidiStreamingCall(call, new StreamObserver<>() {
            @Override
            public void onNext(byte[] v) {
                if (v.length != size) {
                    err.compareAndSet(null, new AssertionError("echo len=" + v.length + " want " + size));
                    done.countDown();
                    return;
                }
                int r = received.incrementAndGet();
                if (r >= count) {
                    done.countDown();
                    return;
                }
                synchronized (lock) {
                    int s = sent.get();
                    if (s < count) {
                        sent.set(s + 1);
                        try {
                            reqRef[0].onNext(payload);
                        } catch (Throwable t) {
                            err.compareAndSet(null, t);
                            done.countDown();
                        }
                    }
                }
            }

            @Override
            public void onError(Throwable t) {
                err.compareAndSet(null, t);
                done.countDown();
            }

            @Override
            public void onCompleted() {
            }
        });
        reqRef[0] = req;
        long t0 = System.nanoTime();
        synchronized (lock) {
            int prime = Math.min(window, count);
            for (int i = 0; i < prime; i++) {
                sent.set(sent.get() + 1);
                req.onNext(payload);
            }
        }
        if (!done.await(180, TimeUnit.SECONDS)) {
            throw new AssertionError("stream bench timeout: received=" + received.get() + " count=" + count);
        }
        long elapsed = System.nanoTime() - t0;
        if (err.get() != null) {
            throw new AssertionError("stream bench failed: " + err.get(), err.get());
        }
        req.onCompleted();
        if (!warmup) {
            return new double[]{elapsed};
        }
        return new double[]{elapsed};
    }

    private StreamBenchClient() { }
}
