package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * P3-2 HTTP/2 发送流控与多路复用公平性集成测试（真实 H2Server + 原始帧客户端 RawH2Client）：
 * 流级窗口为 0 / 小窗口时服务端不得超发；WINDOW_UPDATE 与 SETTINGS_INITIAL_WINDOW_SIZE 增量生效；
 * 连接级窗口限制跨流总发送量；多路复用按流轮转，大响应不饿死小响应。
 */
class FlowControlTest {
    private static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";
    private static final int BIG256 = 256 * 1024;
    private static final int BIG64 = 64 * 1024;
    private static H2Server server;
    private static int port;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        server = new H2Server(port, HASH);
        server.register("dubbox.test.v1.Flow/Echo", (c, b) -> b);
        byte[] b256 = new byte[BIG256];
        Arrays.fill(b256, (byte) 0x11);
        byte[] b64 = new byte[BIG64];
        Arrays.fill(b64, (byte) 0x22);
        server.register("dubbox.test.v1.Flow/Big256", (c, b) -> b256);
        server.register("dubbox.test.v1.Flow/Big64", (c, b) -> b64);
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

    private static void assertAll(byte[] body, byte value) {
        for (byte b : body) {
            if (b != value) fail("unexpected body byte " + b + " expected " + value);
        }
    }

    @Test
    void streamWindowZeroHoldsDataThenResumesOnWindowUpdateAndSettings() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 0, 65536)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Flow/Big64"), true);
            assertTrue(c.await(() -> !c.headerBlocks(1).isEmpty(), 2000), "响应 HEADERS 应立即到达（不受流控）");
            Thread.sleep(150);
            assertEquals(0, c.receivedBytes(1), "流窗口为 0 时不得发送任何 DATA");
            assertFalse(c.ended(1));

            // SETTINGS_INITIAL_WINDOW_SIZE 0 -> 4096：对已打开的流按增量生效
            c.sendSettingsInitialWindow(4096);
            assertTrue(c.await(() -> c.receivedBytes(1) >= 4096, 2000), "SETTINGS 增量后应发满 4096");
            Thread.sleep(100);
            assertEquals(4096, c.receivedBytes(1), "流窗口 4096 用尽后必须停下");
            assertFalse(c.ended(1));

            // 逐次补流窗口，每次 16 KiB，直到 64 KiB 完成
            long granted = 4096;
            while (!c.ended(1)) {
                c.sendWindowUpdate(1, 16384);
                granted += 16384;
                final long g = granted;
                assertTrue(c.await(() -> c.ended(1) || c.receivedBytes(1) >= Math.min(g, BIG64), 2000),
                        "WINDOW_UPDATE 后应继续发送");
                assertTrue(c.receivedBytes(1) <= g, "发送字节不得超过已授予的流窗口");
            }
            assertEquals(BIG64, c.receivedBytes(1));
            assertAll(c.body(1), (byte) 0x22);
            for (int len : c.frameLengths(1)) {
                assertTrue(len > 0 && len <= 16384, "DATA 帧长度应在 (0,16384]：" + len);
            }
            Map<String, String> respHeaders = c.headerBlocks(1).get(0);
            assertEquals("200", respHeaders.get(":status"));
        }
    }

    @Test
    void connectionWindowCapsTotalAcrossStreamsAndRecovers() throws Exception {
        // 初始流窗口 0：两条流都先排入服务端发送队列（确定性避免“先到的流吃满连接窗口”的时序竞争）
        try (RawH2Client c = new RawH2Client(port, 0)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Flow/Big64"), true);
            c.sendHeaders(3, headers("/dubbox.test.v1.Flow/Big64"), true);
            Thread.sleep(150);
            assertEquals(0, c.totalDataBytes(), "流窗口为 0 时两条流都不应发送 DATA");
            // 单帧 SETTINGS 同时放开两条已打开流的流窗口（避免逐个 WINDOW_UPDATE 造成的先到先发时序）
            c.sendSettingsInitialWindow(1 << 20);
            assertTrue(c.await(() -> c.totalDataBytes() >= 65535, 3000), "应发满连接窗口 65535");
            Thread.sleep(150);
            assertEquals(65535, c.totalDataBytes(), "连接级窗口耗尽后不得继续发送（即使流窗口充足）");
            assertTrue(c.receivedBytes(1) > 0 && c.receivedBytes(3) > 0, "两条流都应获得发送机会（公平轮转）");
            assertFalse(c.ended(1));
            assertFalse(c.ended(3));

            c.sendWindowUpdate(0, 131072); // 补连接窗口（流窗口 1 MiB 仍充足）
            assertTrue(c.await(() -> c.ended(1) && c.ended(3), 3000), "补连接窗口后两条流都应完成");
            assertEquals(BIG64, c.receivedBytes(1));
            assertEquals(BIG64, c.receivedBytes(3));
            assertAll(c.body(1), (byte) 0x22);
            assertAll(c.body(3), (byte) 0x22);
        }
    }

    @Test
    void roundRobinInterleavesLargeStreamsAndSmallStreamFinishesFirst() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 16384, 1 << 20)) {
            // 两条流都在排队：Big256（需 16 个窗口）与 Big64（需 4 个窗口）
            c.sendHeaders(1, headers("/dubbox.test.v1.Flow/Big256"), true);
            c.sendHeaders(3, headers("/dubbox.test.v1.Flow/Big64"), true);
            // 首轮各发 16 KiB（流窗口 16384）
            assertTrue(c.await(() -> c.receivedBytes(1) > 0 && c.receivedBytes(3) > 0, 3000),
                    "两条流首轮都应发出 16 KiB");
            for (int i = 0; i < 40 && !(c.ended(1) && c.ended(3)); i++) {
                if (!c.ended(1)) c.sendWindowUpdate(1, 16384);
                if (!c.ended(3)) c.sendWindowUpdate(3, 16384);
                Thread.sleep(15);
            }
            assertTrue(c.await(() -> c.ended(1) && c.ended(3), 3000));
            assertEquals(BIG256, c.receivedBytes(1));
            assertEquals(BIG64, c.receivedBytes(3));
            assertAll(c.body(1), (byte) 0x11);
            assertAll(c.body(3), (byte) 0x22);

            // 公平性：Big64 的 4 帧之间必须穿插 Big256 的帧（轮转而非单流连续发完），
            // 且 Big64 结束时 Big256 尚未发完。
            List<String> order = c.dataOrder();
            int s3Frames = 0;
            int s1Between = 0;
            int s1Total = 0;
            for (String f : order) {
                int sid = Integer.parseInt(f.substring(0, f.indexOf(':')));
                if (sid == 3) {
                    s3Frames++;
                    if (s3Frames > 1 && s1Between > 0) s1Between++;
                } else if (sid == 1) {
                    s1Total++;
                    if (s3Frames >= 1 && s3Frames < 4) s1Between++;
                }
            }
            assertTrue(s3Frames == 4, "Big64 应为 4 帧（64 KiB / 16 KiB），实际 " + s3Frames);
            assertTrue(s1Between >= 3, "Big64 发送期间应穿插 Big256 帧，实际穿插 " + s1Between + " order=" + order);
            // Big64 最后一帧应早于 Big256 最后一帧
            int last3 = order.lastIndexOf("3:16384");
            int last1 = order.size() - 1;
            assertTrue(last3 >= 0 && last3 < last1, "Big64 应先于 Big256 完成，order=" + order);
        }
    }

    @Test
    void smallResponseCompletesWhileLargeResponseQueued() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 16384, 1 << 20)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Flow/Big256"), true);
            assertTrue(c.await(() -> c.receivedBytes(1) >= 16384, 3000));
            // 大响应流窗口用尽挂起后，同连接上的小请求（64 B）应内联完成
            c.sendHeaders(3, headers("/dubbox.test.v1.Flow/Echo"), false);
            c.sendData(3, new byte[]{1, 2, 3, 4}, 0, 4, true);
            assertTrue(c.await(() -> c.ended(3), 2000), "小响应不应被大响应的窗口等待阻塞");
            assertArrayEquals(new byte[]{1, 2, 3, 4}, c.body(3));
            assertEquals(16384, c.receivedBytes(1), "大响应仍停在流窗口边界");
            assertFalse(c.ended(1));
        }
    }
}
