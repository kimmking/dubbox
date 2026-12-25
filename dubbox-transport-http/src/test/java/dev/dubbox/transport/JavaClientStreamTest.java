package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.ClientStream;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.StreamSink;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** B6：Java 客户端公开 streaming API（HttpClientTransport.newStream），与 Go/TS ClientStream 对等。 */
class JavaClientStreamTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static H2Server server;
    private static HttpClientTransport client;
    private static int port;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        server = new H2Server(port, HASH);
        server.registerDuplex("dubbox.test.v1.Stream/StreamN", new dev.dubbox.core.DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, StreamSink sink) throws java.io.IOException {
                for (int i = 0; i < 3; i++) sink.send(message);
                sink.end();
            }
        });
        server.registerDuplex("dubbox.test.v1.Stream/Collect", new dev.dubbox.core.DuplexStreamHandler() {
            private final ThreadLocal<int[]> acc = ThreadLocal.withInitial(() -> new int[2]);
            @Override
            public void onStart(dev.dubbox.core.CallContext ctx, StreamSink sink) {
                acc.get()[0] = 0; acc.get()[1] = 0;
            }
            @Override
            public void onMessage(byte[] message, StreamSink sink) {
                acc.get()[0]++; acc.get()[1] += message.length;
            }
            @Override
            public void onHalfClose(StreamSink sink) throws java.io.IOException {
                int[] a = acc.get();
                sink.send(("count=" + a[0] + ";bytes=" + a[1]).getBytes(StandardCharsets.US_ASCII));
                sink.end();
                acc.remove();
            }
        });
        server.registerDuplex("dubbox.test.v1.Stream/ChatDuplex", new dev.dubbox.core.DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, StreamSink sink) throws java.io.IOException {
                sink.send(message);
            }
        });
        server.registerDuplex("dubbox.test.v1.Stream/Hang", new dev.dubbox.core.DuplexStreamHandler() {
            @Override
            public void onStart(dev.dubbox.core.CallContext ctx, StreamSink sink) throws Exception {
                Thread.sleep(60_000);
            }
        });
        Thread t = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) { }
        });
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(20); }
        }
        client = new HttpClientTransport("http://127.0.0.1:" + port);
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    private static Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("dubbox-version", "1");
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 30_000));
        h.put("dubbox-schema-hash", HASH);
        return h;
    }

    @Test
    void clientStreamCollect() throws Exception {
        try (ClientStream s = client.newStream("dubbox.test.v1.Stream/Collect", headers())) {
            s.send("hello".getBytes(StandardCharsets.US_ASCII));
            s.send("dubbox".getBytes(StandardCharsets.US_ASCII));
            s.closeSend();
            assertEquals("count=2;bytes=11", new String(s.recv(), StandardCharsets.US_ASCII));
            assertNull(s.recv());
        }
    }

    @Test
    void serverStreamThreeMessages() throws Exception {
        try (ClientStream s = client.newStream("dubbox.test.v1.Stream/StreamN", headers())) {
            s.send(new byte[]{1, 2, 3});
            s.closeSend();
            for (int i = 0; i < 3; i++) assertArrayEquals(new byte[]{1, 2, 3}, s.recv());
            assertNull(s.recv());
        }
    }

    @Test
    void fullDuplexIncrementalEchoBeforeCloseSend() throws Exception {
        try (ClientStream s = client.newStream("dubbox.test.v1.Stream/ChatDuplex", headers())) {
            assertFalse(s.responseHeaders().isEmpty(), "应收到服务端初始响应头");
            s.send("first".getBytes(StandardCharsets.US_ASCII));
            assertEquals("first", new String(s.recv(), StandardCharsets.US_ASCII)); // 未 closeSend 即可收到
            s.send("second".getBytes(StandardCharsets.US_ASCII));
            assertEquals("second", new String(s.recv(), StandardCharsets.US_ASCII));
            s.closeSend();
            assertNull(s.recv());
        }
    }

    @Test
    void cancelSendsRstAndReleasesServerStream() throws Exception {
        ClientStream s = client.newStream("dubbox.test.v1.Stream/Hang", headers());
        s.send(new byte[]{1});
        Thread.sleep(100);
        s.cancel();
        long end = System.currentTimeMillis() + 3000;
        while (server.activeStreams() != 0 && System.currentTimeMillis() < end) Thread.sleep(20);
        assertEquals(0, server.activeStreams(), "取消后服务端活跃流应回落");
        s.close();
    }

    @Test
    void invalidHeaderRejectedBeforeNetwork() {
        Map<String, String> h = headers();
        h.put("x-bad", "a\nb");
        assertThrows(DubboxException.class, () -> client.newStream("dubbox.test.v1.Stream/StreamN", h));
    }
}
