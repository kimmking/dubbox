import dev.dubbox.core.CallContext;
import dev.dubbox.core.DuplexStreamHandler;
import dev.dubbox.core.StreamSink;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.Pem;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLContext;

/**
 * P3 主题 2/3 对端验证服务端：真实 H2Server（mTLS，gRPC 兼容 content-type application/grpc）。
 * 方法：
 *   Grpc/Echo         unary 原样回显（请求体 = gRPC 帧，响应体原样回显 → 客户端解析为同一消息）
 *   Grpc/Collect      client-stream：聚合消息数与字节数，半关闭后回一条 ASCII 汇总
 *   Grpc/StreamEcho   full-duplex / bidi：逐条回显
 *   Grpc/ServerStream server-stream：回 3 条相同消息（请求体首帧）
 *   Grpc/Slow         deadline：阻塞 2s 后才尝试写响应（deadline 到期应返回 DEADLINE_EXCEEDED）
 *
 * 用法：InteropServer <port> <certsDir>
 */
public final class InteropServer {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String certs = args[1];
        SSLContext ctx = Pem.context(certs + "/server.pem", certs + "/server.key", certs + "/ca.pem");
        H2Server server = new H2Server(port, HASH, ctx);
        server.register("Grpc/Echo", (c, b) -> b);
        server.registerDuplex("Grpc/Collect", new DuplexStreamHandler() {
            private final ThreadLocal<int[]> acc = ThreadLocal.withInitial(() -> new int[2]);

            @Override
            public void onStart(CallContext c, StreamSink sink) {
                int[] a = acc.get();
                a[0] = 0;
                a[1] = 0;
            }

            @Override
            public void onMessage(byte[] message, StreamSink sink) {
                int[] a = acc.get();
                a[0]++;
                a[1] += message.length;
            }

            @Override
            public void onHalfClose(StreamSink sink) throws IOException {
                int[] a = acc.get();
                sink.send(("count=" + a[0] + ";bytes=" + a[1]).getBytes(StandardCharsets.US_ASCII));
                sink.end();
                acc.remove();
            }
        });
        server.registerDuplex("Grpc/StreamEcho", new DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, StreamSink sink) throws IOException {
                sink.send(message);
            }
        });
        server.registerStream("Grpc/ServerStream", (c, b, sink) -> {
            byte[] m = firstFrameOrRaw(b);
            for (int i = 0; i < 3; i++) sink.send(m);
            sink.end();
        });
        server.registerDuplex("Grpc/Slow", new DuplexStreamHandler() {
            @Override
            public void onStart(CallContext c, StreamSink sink) throws Exception {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                sink.send(new byte[]{1});
                sink.end();
            }
        });
        System.out.println("READY interop port=" + port);
        System.out.flush();
        server.start();
    }

    private static byte[] firstFrameOrRaw(byte[] b) {
        if (b.length >= 5) {
            int len = ((b[1] & 0xFF) << 24) | ((b[2] & 0xFF) << 16) | ((b[3] & 0xFF) << 8) | (b[4] & 0xFF);
            if (len >= 0 && 5 + len <= b.length) {
                return java.util.Arrays.copyOfRange(b, 5, 5 + len);
            }
        }
        return b;
    }

    private InteropServer() { }
}
