package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DuplexStreamHandler;
import dev.dubbox.core.StreamSink;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** B3–B5：入站队列字节上限、进程级连接/流上限、拒绝流不补窗（与 H2HardeningTest 隔离配置）。 */
class H2ResourceLimitsTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static final int RST_REFUSED_STREAM = 0x07;
    private static final int RST_ENHANCE_YOUR_CALM = 0x0b;

    private static H2Server server;
    private static int port;
    private static volatile CountDownLatch release;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        release = new CountDownLatch(1);
        server = new H2Server(port, HASH)
                .headerTableSize(2048)
                .duplexInboundBytes(64 << 10)
                .maxConnections(2)
                .maxGlobalStreams(3)
                .maxWorkerThreads(64);
        server.registerDuplex("dubbox.test.v1.Limit/SlowDuplex", new DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, StreamSink sink) throws Exception {
                release.await(3, TimeUnit.SECONDS);
            }
        });
        server.register("dubbox.test.v1.Limit/Echo", (c, b) -> b);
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
    }

    @AfterAll
    static void stop() {
        release.countDown();
        server.stop();
    }

    private static Map<String, String> headers(String path) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put(":path", path);
        h.put("dubbox-version", "1");
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 60_000));
        h.put("dubbox-schema-hash", HASH);
        return h;
    }

    private static void sendMessages(RawH2Client c, int streamId, int msgBytes, int count) throws Exception {
        byte[] frame = new byte[5 + msgBytes];
        frame[1] = (byte) (msgBytes >>> 24);
        frame[2] = (byte) (msgBytes >>> 16);
        frame[3] = (byte) (msgBytes >>> 8);
        frame[4] = (byte) msgBytes;
        for (int i = 0; i < count; i++) {
            c.sendData(streamId, frame, 0, frame.length, false);
        }
    }

    @Test
    void settingsAdvertiseConfiguredHeaderTableSize() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            assertTrue(c.await(() -> !c.serverSettings().isEmpty(), 2000));
            assertEquals(2048, c.serverSettings().get(0x01));
        }
    }

    @Test
    void duplexInboundBytesOverflowRstAndCancel() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Limit/SlowDuplex"), false);
            assertTrue(c.await(() -> !c.headerBlocks(1).isEmpty(), 2000));
            // 5 × 16 KiB = 80 KiB > 64 KiB 字节上限（条数远未到 256，且单帧 ≤ 16 KiB）→ RST_STREAM(ENHANCE_YOUR_CALM)
            sendMessages(c, 1, (16 << 10) - 5, 5);
            assertTrue(c.await(() -> Integer.valueOf(RST_ENHANCE_YOUR_CALM).equals(c.resetCode(1)), 5000),
                    "入站队列字节超限应 RST_STREAM(ENHANCE_YOUR_CALM)");
            assertTrue(c.await(() -> server.activeGlobalStreams() == 0, 3000));
        }
    }

    @Test
    void globalStreamsLimitRefusesNewStreamAcrossConnections() throws Exception {
        try (RawH2Client c1 = new RawH2Client(port, -1); RawH2Client c2 = new RawH2Client(port, -1)) {
            for (int i = 0; i < 3; i++) {
                c1.sendHeaders(1 + 2 * i, headers("/dubbox.test.v1.Limit/SlowDuplex"), false);
            }
            assertTrue(c1.await(() -> server.activeGlobalStreams() == 3, 3000));
            // 进程级活跃流已达 3（单连接并发上限 100 未触发）→ 新连接上的流应 REFUSED_STREAM
            c2.sendHeaders(1, headers("/dubbox.test.v1.Limit/SlowDuplex"), false);
            assertTrue(c2.await(() -> Integer.valueOf(RST_REFUSED_STREAM).equals(c2.resetCode(1)), 3000),
                    "进程级活跃流超限应 RST_STREAM(REFUSED_STREAM)");
            // 半关闭 3 条流，让 handler 正常结束并释放进程级流槽
            for (int i = 0; i < 3; i++) c1.sendData(1 + 2 * i, new byte[0], 0, 0, true);
            assertTrue(c1.await(() -> server.activeGlobalStreams() == 0, 3000), "释放后活跃流应归零");
        }
    }

    @Test
    void maxConnectionsRejectsExcessConnections() throws Exception {
        long before = server.rejectedConnections();
        try (RawH2Client c1 = new RawH2Client(port, -1);
             RawH2Client c2 = new RawH2Client(port, -1)) {
            assertTrue(c1.await(() -> !c1.serverSettings().isEmpty(), 2000));
            assertTrue(c2.await(() -> !c2.serverSettings().isEmpty(), 2000));
            assertEquals(2, server.activeConnections());
            try (Socket extra = new Socket("127.0.0.1", port)) {
                extra.setSoTimeout(1000);
                assertEquals(-1, extra.getInputStream().read(),
                        "超过 maxConnections 的新连接应被立即关闭");
            }
            assertTrue(server.rejectedConnections() > before, "被拒绝连接应计入 rejectedConnections");
        }
    }
}
