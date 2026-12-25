package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DuplexStreamHandler;
import dev.dubbox.core.StreamSink;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * ROADMAP 主题 11（2026-12-25）：HTTP/2 抗 DoS 默认限额与健壮性集成测试（真实 H2Server + RawH2Client）：
 * ① SETTINGS 宣告 MAX_CONCURRENT_STREAMS=100 / MAX_HEADER_LIST_SIZE=16384；
 * ② 并发流超限 → RST_STREAM(REFUSED_STREAM)，正常流不受影响；
 * ③ HEADERS + CONTINUATION 分片头块重组（RFC 9113 §6.10）；
 * ④ 头列表超限（头数量 / 压缩头块大小）→ GOAWAY(ENHANCE_YOUR_CALM)；
 * ⑤ 请求体超默认 4 MiB 上限 → DUBBOX_MESSAGE_TOO_LARGE（不依赖 PolicySource）；
 * ⑥ RST_STREAM / PING 洪泛 → GOAWAY(ENHANCE_YOUR_CALM)；
 * ⑦ 全双工入站队列超限 → RST_STREAM(ENHANCE_YOUR_CALM) + 取消流；
 * ⑧ 非法头块 → GOAWAY(COMPRESSION_ERROR)；重复流 ID → GOAWAY(PROTOCOL_ERROR)。
 */
class H2HardeningTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static final int GOAWAY_PROTOCOL_ERROR = 0x01;
    private static final int GOAWAY_COMPRESSION_ERROR = 0x09;
    private static final int GOAWAY_ENHANCE_YOUR_CALM = 0x0b;
    private static final int RST_REFUSED_STREAM = 0x07;
    private static final int RST_ENHANCE_YOUR_CALM = 0x0b;

    private static H2Server server;
    private static int port;
    private static volatile CountDownLatch slowRelease;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        slowRelease = new CountDownLatch(1);
        server = new H2Server(port, HASH);
        server.register("dubbox.test.v1.Hard/Echo", (c, b) -> b);
        // 慢消费者全双工：每条消息慢速处理，用于触发入站队列上限
        server.registerDuplex("dubbox.test.v1.Hard/SlowDuplex", new DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, StreamSink sink) throws Exception {
                slowRelease.await(2, TimeUnit.SECONDS);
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
    }

    @AfterAll
    static void stop() {
        slowRelease.countDown();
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

    @Test
    void settingsAdvertiseHardeningDefaults() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            assertTrue(c.await(() -> !c.serverSettings().isEmpty(), 2000), "应收到服务端 SETTINGS");
            Map<Integer, Integer> s = c.serverSettings();
            assertEquals(4096, s.get(0x01), "SETTINGS_HEADER_TABLE_SIZE=4096（F6 动态表上限协商）");
            assertEquals(H2Server.MAX_CONCURRENT_STREAMS, s.get(0x03), "SETTINGS_MAX_CONCURRENT_STREAMS=100");
            assertEquals(H2Server.MAX_HEADER_LIST_SIZE, s.get(0x06), "SETTINGS_MAX_HEADER_LIST_SIZE=16384");
            assertEquals(1 << 20, s.get(0x04), "SETTINGS_INITIAL_WINDOW_SIZE=1 MiB");
            assertEquals(100, s.get(0x03));
        }
    }

    @Test
    void concurrentStreamsOverLimitRefusedAndNormalStreamStillWorks() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            // 100 条未完成流（只发 HEADERS、不带 END_STREAM）占满并发额度
            for (int i = 0; i < H2Server.MAX_CONCURRENT_STREAMS; i++) {
                int id = 2 * i + 1;
                c.sendHeaders(id, headers("/dubbox.test.v1.Hard/Echo"), false);
            }
            // 第 101 条流被拒绝（REFUSED_STREAM）
            int refused = 2 * H2Server.MAX_CONCURRENT_STREAMS + 1;
            c.sendHeaders(refused, headers("/dubbox.test.v1.Hard/Echo"), false);
            assertTrue(c.await(() -> Integer.valueOf(RST_REFUSED_STREAM).equals(c.resetCode(refused)), 3000),
                    "超过并发流上限的新流应收到 RST_STREAM(REFUSED_STREAM)");
            // 已接受的流仍可正常完成
            c.sendData(1, new byte[4], 0, 4, true);
            assertTrue(c.await(() -> c.ended(1), 3000), "已接受的流应正常返回响应");
            assertEquals(1, c.headerBlocks(1).size());
        }
    }

    @Test
    void continuationHeaderBlockIsReassembled() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            Map<String, String> h = headers("/dubbox.test.v1.Hard/Echo");
            h.put("x-extra", "value-extra");
            byte[] block = c.encodeHeaders(h);
            int split = block.length / 2;
            // HEADERS 不带 END_HEADERS（0x04），END_STREAM=1（0x01）
            c.sendRawFrame(0x01, 0x01, 1, block, 0, split);
            // CONTINUATION 携带 END_HEADERS
            c.sendRawFrame(0x09, 0x04, 1, block, split, block.length - split);
            assertTrue(c.await(() -> c.ended(1), 3000), "CONTINUATION 重组后应正常处理请求并返回响应");
            assertFalse(c.headerBlocks(1).isEmpty());
            assertFalse(c.goawaySeen(), "合法 CONTINUATION 不应触发 GOAWAY");
        }
    }

    @Test
    void tooManyHeadersRejectedWithEnhanceYourCalm() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            Map<String, String> h = headers("/dubbox.test.v1.Hard/Echo");
            for (int i = 0; i < H2Server.MAX_HEADER_COUNT; i++) {
                h.put("x-h-" + i, "v");
            }
            c.sendHeaders(1, h, true);
            assertTrue(c.await(c::goawaySeen, 3000), "头数量超限应收到 GOAWAY");
            assertEquals(GOAWAY_ENHANCE_YOUR_CALM, c.goawayCode());
            assertFalse(c.headerBlocks(1).stream().anyMatch(m -> "200".equals(m.get(":status"))),
                    "超限请求不得被正常处理");
        }
    }

    @Test
    void oversizedHeaderBlockAcrossContinuationRejected() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            byte[] big = new byte[H2Server.MAX_HEADER_LIST_SIZE];
            // 第一帧（HEADERS 无 END_HEADERS）刚好 16384 字节；CONTINUATION 再追加 1 字节 → 超限
            c.sendRawFrame(0x01, 0x01, 1, big, 0, big.length);
            c.sendRawFrame(0x09, 0x04, 1, new byte[]{0x00}, 0, 1);
            assertTrue(c.await(c::goawaySeen, 3000), "头块大小超限应收到 GOAWAY");
            assertEquals(GOAWAY_ENHANCE_YOUR_CALM, c.goawayCode());
        }
    }

    @Test
    void bodyOverDefault4MiBRejectedWithMessageTooLarge() throws Exception {
        int total = H2Server.DEFAULT_MAX_MESSAGE_BYTES + 16384;
        try (RawH2Client c = new RawH2Client(port, -1)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Hard/Echo"), false);
            byte[] chunk = new byte[16384];
            int sent = 0;
            while (sent + chunk.length < total) {
                c.sendData(1, chunk, 0, chunk.length, false);
                sent += chunk.length;
            }
            c.sendData(1, chunk, 0, total - sent, true);
            assertTrue(c.await(() -> !c.headerBlocks(1).isEmpty(), 10_000), "超限请求应返回错误响应");
            Map<String, String> resp = c.headerBlocks(1).get(c.headerBlocks(1).size() - 1);
            assertEquals("DUBBOX_MESSAGE_TOO_LARGE", resp.get("dubbox-error-code"),
                    "默认 4 MiB 上限不依赖 PolicySource，应返回 DUBBOX_MESSAGE_TOO_LARGE");
        }
    }

    @Test
    void rapidResetFloodRejectedWithGoaway() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            for (int i = 0; i < H2Server.MAX_CONCURRENT_STREAMS * 2; i++) {
                int id = 2 * i + 1;
                c.sendHeaders(id, headers("/dubbox.test.v1.Hard/Echo"), true);
                c.sendRst(id, 0x08); // CANCEL
            }
            assertTrue(c.await(c::goawaySeen, 3000), "RST_STREAM 洪泛应收到 GOAWAY");
            assertEquals(GOAWAY_ENHANCE_YOUR_CALM, c.goawayCode());
        }
    }

    @Test
    void pingFloodRejectedWithGoaway() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            byte[] payload = new byte[8];
            for (int i = 0; i < 150; i++) {
                c.sendRawFrame(0x06, 0x00, 0, payload, 0, 8);
            }
            assertTrue(c.await(c::goawaySeen, 3000), "PING 洪泛应收到 GOAWAY");
            assertEquals(GOAWAY_ENHANCE_YOUR_CALM, c.goawayCode());
            assertTrue(c.goawayDebug().contains("PING"));
        }
    }

    @Test
    void duplexInboundQueueOverflowRstAndCancel() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Hard/SlowDuplex"), false);
            assertTrue(c.await(() -> !c.headerBlocks(1).isEmpty(), 2000), "全双工应立即可发响应头");
            // 每条消息：5 字节 gRPC 帧头（长度 4）+ 4 字节消息体；发送 > 队列上限（256）条
            byte[] frame = new byte[]{0, 0, 0, 0, 4, 1, 2, 3, 4};
            for (int i = 0; i < 400; i++) {
                c.sendData(1, frame, 0, frame.length, false);
            }
            assertTrue(c.await(() -> Integer.valueOf(RST_ENHANCE_YOUR_CALM).equals(c.resetCode(1)), 5000),
                    "全双工入站队列超限应 RST_STREAM(ENHANCE_YOUR_CALM)");
            c.sendData(1, frame, 0, frame.length, true); // 客户端半关闭（已被取消，服务端应忽略）
            assertTrue(c.await(() -> server.activeStreams() == 0, 3000), "超限流应被取消并释放");
        }
    }

    @Test
    void malformedHeaderBlockYieldsCompressionErrorGoaway() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            // 截断的字面量（声称名字长度 5 但只给 2 字节）→ HPACK 解码越界
            byte[] bad = new byte[]{0x00, 0x05, 'a', 'b'};
            c.sendRawFrame(0x01, 0x05, 1, bad, 0, bad.length);
            assertTrue(c.await(c::goawaySeen, 3000), "非法头块应收到 GOAWAY");
            assertEquals(GOAWAY_COMPRESSION_ERROR, c.goawayCode(),
                    "解码异常应回 COMPRESSION_ERROR 而不是泄漏未受检异常/静默断连");
        }
    }

    @Test
    void oversizedDynamicTableUpdateYieldsCompressionErrorGoaway() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            // 0x3F 0xE1 0x3F = 动态表大小更新 8192 > 宣告的 4096（RFC 7541 §4.2 / RFC 9113 §6.5.2）
            byte[] base = c.encodeHeaders(headers("/dubbox.test.v1.Hard/Echo"));
            byte[] bad = java.util.Arrays.copyOf(base, base.length + 3);
            System.arraycopy(base, 0, bad, 3, base.length);
            bad[0] = (byte) 0x3F;
            bad[1] = (byte) 0xE1;
            bad[2] = 0x3F;
            c.sendRawFrame(0x01, 0x05, 1, bad, 0, bad.length);
            assertTrue(c.await(c::goawaySeen, 3000), "超宣告上限的动态表更新应收到 GOAWAY");
            assertEquals(GOAWAY_COMPRESSION_ERROR, c.goawayCode());
        }
    }

    @Test
    void uppercaseHeaderNameYieldsProtocolErrorGoaway() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            byte[] base = c.encodeHeaders(headers("/dubbox.test.v1.Hard/Echo"));
            byte[] name = "BAD-NAME".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] bad = java.util.Arrays.copyOf(base, base.length + 2 + name.length + 2);
            int p = base.length;
            bad[p++] = 0x00;
            bad[p++] = (byte) name.length;
            System.arraycopy(name, 0, bad, p, name.length);
            p += name.length;
            bad[p++] = 1;
            bad[p] = '1';
            c.sendRawFrame(0x01, 0x05, 1, bad, 0, bad.length);
            assertTrue(c.await(c::goawaySeen, 3000), "非法头名应收到 GOAWAY");
            assertEquals(GOAWAY_PROTOCOL_ERROR, c.goawayCode());
        }
    }

    @Test
    void refusedStreamDoesNotReceiveWindowUpdate() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            // 占满单连接 100 条并发流，第 101 条被 RST_STREAM(REFUSED_STREAM)
            for (int i = 0; i < H2Server.MAX_CONCURRENT_STREAMS; i++) {
                c.sendHeaders(2 * i + 1, headers("/dubbox.test.v1.Hard/Echo"), false);
            }
            int refused = 2 * H2Server.MAX_CONCURRENT_STREAMS + 1;
            c.sendHeaders(refused, headers("/dubbox.test.v1.Hard/Echo"), false);
            assertTrue(c.await(() -> Integer.valueOf(RST_REFUSED_STREAM).equals(c.resetCode(refused)), 3000));
            // 向已拒绝流发 1 MiB DATA（超过流窗口攒批阈值 1 MiB）：只读掉丢弃，不补流级 WINDOW_UPDATE（B4）
            byte[] chunk = new byte[16384];
            for (int i = 0; i < 64; i++) c.sendData(refused, chunk, 0, chunk.length, false);
            Thread.sleep(200); // 等待读线程消费 1 MiB 被拒绝流的 DATA
            assertEquals(0, c.windowUpdateFor(refused), "拒绝流不得收到流级 WINDOW_UPDATE");
            try (RawH2Client fresh = new RawH2Client(port, -1)) {
                fresh.sendHeaders(1, headers("/dubbox.test.v1.Hard/Echo"), true);
                assertTrue(fresh.await(() -> !fresh.body(1).equals(new byte[0]) || fresh.ended(1), 3000),
                        "拒绝流 DATA 不应影响其它连接上的正常请求");
            }
        }
    }

    @Test
    void duplicateStreamIdYieldsProtocolErrorGoaway() throws Exception {
        try (RawH2Client c = new RawH2Client(port, -1)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Hard/Echo"), false);
            c.sendHeaders(1, headers("/dubbox.test.v1.Hard/Echo"), false);
            assertTrue(c.await(c::goawaySeen, 3000), "重复流 ID 应收到 GOAWAY");
            assertEquals(GOAWAY_PROTOCOL_ERROR, c.goawayCode());
        }
    }
}