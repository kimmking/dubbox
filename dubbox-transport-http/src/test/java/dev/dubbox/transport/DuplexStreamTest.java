package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.DuplexStreamHandler;
import dev.dubbox.core.StreamSink;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P3-3 全双工流式与取消/超时语义集成测试（真实 H2Server + RawH2Client 原始帧客户端）：
 * ① 客户端流（多条消息 → 半关闭 → 单条聚合响应）；
 * ② 全双工增量交错（客户端未半关闭时服务端即按消息回显）；
 * ③ RST_STREAM(CANCEL) 取消传播：onCancel 回调、100 ms 内释放流资源（activeStreams 回落）、取消后 send 抛 IOException；
 * ④ grpc-timeout 与 dubbox-deadline 统一取更严格者，到期发 DEADLINE_EXCEEDED trailers 并取消 handler；
 * ⑤ 服务端提前结束响应时向未半关闭的客户端发 RST_STREAM(NO_ERROR)。
 */
class DuplexStreamTest {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static H2Server server;
    private static int port;

    private static volatile CountDownLatch hangCancelled;
    private static volatile AtomicBoolean sendAfterCancelFailed;
    private static volatile CountDownLatch slowCancelled;
    private static volatile AtomicInteger slowInterrupted;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        server = new H2Server(port, HASH);
        // 全双工回显：每条消息立即回显；onHalfClose 时自动 end（传输层兜底）
        server.registerDuplex("dubbox.test.v1.Duplex/Echo", new DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, StreamSink sink) throws Exception {
                sink.send(message);
            }
        });
        // 客户端流聚合：收齐全部消息后半关闭时回一条汇总消息
        server.registerDuplex("dubbox.test.v1.Duplex/Sum", new DuplexStreamHandler() {
            private int count;
            private int bytes;

            @Override
            public void onStart(CallContext ctx, StreamSink sink) {
                count = 0;
                bytes = 0;
            }

            @Override
            public void onMessage(byte[] message, StreamSink sink) {
                count++;
                bytes += message.length;
            }

            @Override
            public void onHalfClose(StreamSink sink) throws Exception {
                sink.send(("count=" + count + ";bytes=" + bytes).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                sink.end();
            }
        });
        // 取消测试：onStart 阻塞（验证 RST_STREAM 中断 handler 线程），取消后 send 必须抛 IOException
        server.registerDuplex("dubbox.test.v1.Duplex/Hang", new DuplexStreamHandler() {
            @Override
            public void onStart(CallContext ctx, StreamSink sink) throws Exception {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException ignored) {
                    // 取消时被中断
                }
                try {
                    sink.send(new byte[]{1, 2, 3});
                } catch (IOException e) {
                    sendAfterCancelFailed.set(true);
                }
            }

            @Override
            public void onCancel() {
                hangCancelled.countDown();
            }
        });
        // deadline 测试：handler 长时间阻塞，等待超时取消
        server.registerDuplex("dubbox.test.v1.Duplex/Slow", new DuplexStreamHandler() {
            @Override
            public void onStart(CallContext ctx, StreamSink sink) throws Exception {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    slowInterrupted.incrementAndGet();
                }
            }

            @Override
            public void onCancel() {
                slowCancelled.countDown();
            }
        });
        // 服务端单消息即结束响应（客户端尚未半关闭）：验证 RST_STREAM(NO_ERROR)
        server.registerDuplex("dubbox.test.v1.Duplex/Once", new DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, StreamSink sink) throws Exception {
                sink.send(message);
                sink.end();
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

    @BeforeEach
    void reset() {
        hangCancelled = new CountDownLatch(1);
        sendAfterCancelFailed = new AtomicBoolean();
        slowCancelled = new CountDownLatch(1);
        slowInterrupted = new AtomicInteger();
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

    private static byte[] grpcFrame(byte[] m) {
        byte[] f = new byte[5 + m.length];
        f[0] = 0;
        f[1] = (byte) (m.length >>> 24);
        f[2] = (byte) (m.length >>> 16);
        f[3] = (byte) (m.length >>> 8);
        f[4] = (byte) m.length;
        System.arraycopy(m, 0, f, 5, m.length);
        return f;
    }

    private static List<byte[]> parseFrames(byte[] raw) {
        List<byte[]> out = new ArrayList<>();
        int off = 0;
        while (off + 5 <= raw.length) {
            int len = ((raw[off + 1] & 0xFF) << 24) | ((raw[off + 2] & 0xFF) << 16)
                    | ((raw[off + 3] & 0xFF) << 8) | (raw[off + 4] & 0xFF);
            if (len < 0 || off + 5 + len > raw.length) break;
            out.add(Arrays.copyOfRange(raw, off + 5, off + 5 + len));
            off += 5 + len;
        }
        return out;
    }

    /** 轮询 activeStreams 归零，返回耗时毫秒（超时返回 -1）。 */
    private static long awaitActiveZero(long timeoutMs) throws InterruptedException {
        long t0 = System.nanoTime();
        while (System.nanoTime() - t0 < timeoutMs * 1_000_000L) {
            if (server.activeStreams() == 0) return (System.nanoTime() - t0) / 1_000_000L;
            Thread.sleep(2);
        }
        return server.activeStreams() == 0 ? (System.nanoTime() - t0) / 1_000_000L : -1;
    }

    @Test
    void clientStreamAggregatesUntilHalfClose() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Duplex/Sum"), false);
            assertTrue(c.await(() -> !c.headerBlocks(1).isEmpty(), 2000), "响应头应立即到达");
            byte[] m1 = new byte[]{1};
            byte[] m2 = new byte[]{2, 2};
            byte[] m3 = new byte[]{3, 3, 3};
            c.sendData(1, grpcFrame(m1), 0, 6, false);
            c.sendData(1, grpcFrame(m2), 0, 7, false);
            Thread.sleep(120);
            assertEquals(0, c.receivedBytes(1), "客户端未半关闭时聚合处理器不应提前响应");
            c.sendData(1, grpcFrame(m3), 0, 8, true); // END_STREAM（半关闭）
            assertTrue(c.await(() -> c.ended(1), 3000), "半关闭后应收到聚合响应与 trailers");
            List<byte[]> frames = parseFrames(c.body(1));
            assertEquals(1, frames.size(), "客户端流应只回一条汇总消息");
            assertEquals("count=3;bytes=6", new String(frames.get(0), java.nio.charset.StandardCharsets.US_ASCII));
            assertEquals("0", c.lastHeaders(1).get("grpc-status"));
            assertTrue(awaitActiveZero(1000) >= 0, "流结束后 activeStreams 应回落为 0");
        }
    }

    @Test
    void fullDuplexEchoesEachMessageBeforeHalfClose() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Duplex/Echo"), false);
            assertTrue(c.await(() -> !c.headerBlocks(1).isEmpty(), 2000), "响应头应立即到达");
            byte[] m1 = new byte[]{10, 11, 12};
            c.sendData(1, grpcFrame(m1), 0, 8, false);
            assertTrue(c.await(() -> c.receivedBytes(1) >= 8, 2000),
                    "全双工：客户端未半关闭时服务端就应回显第一条消息");
            assertFalse(c.ended(1));
            byte[] m2 = new byte[]{20, 21, 22, 23};
            c.sendData(1, grpcFrame(m2), 0, 9, false);
            assertTrue(c.await(() -> c.receivedBytes(1) >= 17, 2000), "第二条消息应增量回显");
            byte[] m3 = new byte[]{30};
            c.sendData(1, grpcFrame(m3), 0, 6, true); // 半关闭
            assertTrue(c.await(() -> c.ended(1), 2000), "半关闭后应收到 trailers 结束流");
            List<byte[]> frames = parseFrames(c.body(1));
            assertEquals(3, frames.size());
            assertArrayEquals(m1, frames.get(0));
            assertArrayEquals(m2, frames.get(1));
            assertArrayEquals(m3, frames.get(2));
            assertEquals("0", c.lastHeaders(1).get("grpc-status"));
        }
    }

    @Test
    void cancelPropagatesOnCancelAndReleasesWithin100ms() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Duplex/Hang"), false);
            assertTrue(c.await(() -> server.activeStreams() == 1, 2000), "流建立后应计入 activeStreams");
            long t0 = System.nanoTime();
            c.sendRst(1, 8); // RST_STREAM(CANCEL)
            assertTrue(hangCancelled.await(100, TimeUnit.MILLISECONDS),
                    "取消后 100 ms 内应触发 onCancel 释放资源");
            long zero = awaitActiveZero(100);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(zero >= 0 && elapsedMs <= 100,
                    "取消后 100 ms 内服务端应释放流资源（实际 " + elapsedMs + " ms，activeStreams="
                            + server.activeStreams() + "）");
            assertTrue(server.cancelledStreams() >= 1, "取消计数应递增");
            assertTrue(sendAfterCancelFailed.get(), "取消后 sink.send 必须抛 IOException");
            Thread.sleep(80);
            assertTrue(c.headerBlocks(1).size() == 1, "取消后服务端不得再写 trailers");
            assertNull(c.resetCode(1), "服务端不应再发 RST_STREAM");
        }
    }

    @Test
    void grpcTimeoutAloneFillsDeadlineAndExpires() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            Map<String, String> h = headers("/dubbox.test.v1.Duplex/Slow");
            h.remove("dubbox-deadline"); // 仅 grpc-timeout：服务端补齐 deadline 并通过信封校验
            h.put("grpc-timeout", "150m");
            long t0 = System.nanoTime();
            c.sendHeaders(1, h, false);
            assertTrue(c.await(() -> c.ended(1), 3000), "deadline 到期应收到 trailers 结束流");
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(elapsedMs >= 100 && elapsedMs < 2500, "应在约 150ms 到期（实际 " + elapsedMs + " ms）");
            Map<String, String> trailers = c.lastHeaders(1);
            assertEquals("4", trailers.get("grpc-status"), "DEADLINE_EXCEEDED = grpc-status 4");
            assertEquals("DUBBOX_DEADLINE_EXPIRED", trailers.get("dubbox-error-code"));
            assertTrue(slowCancelled.await(500, TimeUnit.MILLISECONDS), "deadline 到期应触发 onCancel");
            assertTrue(slowInterrupted.get() >= 1, "deadline 到期应中断阻塞的 handler 线程");
            assertTrue(awaitActiveZero(500) >= 0, "deadline 后 activeStreams 应回落为 0");
        }
    }

    @Test
    void grpcTimeoutTakesStricterOfDeadlineHeaders() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            Map<String, String> h = headers("/dubbox.test.v1.Duplex/Slow");
            h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 60_000));
            h.put("grpc-timeout", "150m"); // 比 dubbox-deadline 更严格 → 以它为准
            long t0 = System.nanoTime();
            c.sendHeaders(1, h, false);
            assertTrue(c.await(() -> c.ended(1), 3000), "两者并存时取更严格者，应在 150ms 左右到期");
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(elapsedMs < 2500, "不应等到 60s 的 dubbox-deadline（实际 " + elapsedMs + " ms）");
            assertEquals("4", c.lastHeaders(1).get("grpc-status"));
            assertEquals("DUBBOX_DEADLINE_EXPIRED", c.lastHeaders(1).get("dubbox-error-code"));
            assertTrue(awaitActiveZero(1000) >= 0);
        }
    }

    @Test
    void serverEarlyEndSendsRstNoErrorToOpenRequestStream() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            c.sendHeaders(1, headers("/dubbox.test.v1.Duplex/Once"), false);
            byte[] m = new byte[]{7, 7, 7};
            c.sendData(1, grpcFrame(m), 0, 8, false); // 客户端未半关闭
            assertTrue(c.await(() -> c.ended(1), 2000), "服务端结束响应后流应结束");
            assertArrayEquals(m, parseFrames(c.body(1)).get(0));
            assertEquals("0", c.lastHeaders(1).get("grpc-status"));
            assertTrue(c.await(() -> c.resetCode(1) != null, 2000),
                    "服务端提前结束响应应发 RST_STREAM 停止客户端继续上传");
            assertEquals(0, c.resetCode(1), "RST_STREAM 错误码应为 NO_ERROR(0)");
            assertTrue(awaitActiveZero(1000) >= 0);
        }
    }

    @Test
    void parseGrpcTimeoutUnits() {
        assertEquals(100, H2Server.parseGrpcTimeoutMs("100m"));
        assertEquals(2000, H2Server.parseGrpcTimeoutMs("2S"));
        assertEquals(3_600_000, H2Server.parseGrpcTimeoutMs("1H"));
        assertEquals(60_000, H2Server.parseGrpcTimeoutMs("1M"));
        assertEquals(1, H2Server.parseGrpcTimeoutMs("500u"));
        assertEquals(1, H2Server.parseGrpcTimeoutMs("1000n"));
        assertEquals(0, H2Server.parseGrpcTimeoutMs(null));
        assertEquals(0, H2Server.parseGrpcTimeoutMs("m"));
        assertEquals(0, H2Server.parseGrpcTimeoutMs("12x"));
        assertEquals(0, H2Server.parseGrpcTimeoutMs("123456789m"));
    }

    @Test
    void applyGrpcTimeoutKeepsStricterDeadline() {
        Map<String, String> only = Map.of("grpc-timeout", "250m");
        Map<String, String> filled = H2Server.applyGrpcTimeout(only, 1000);
        assertEquals("1250", filled.get("dubbox-deadline"));

        Map<String, String> both = Map.of("grpc-timeout", "250m", "dubbox-deadline", "1100");
        assertSame(both, H2Server.applyGrpcTimeout(both, 1000), "已有更早的 dubbox-deadline 时不应被放宽");

        Map<String, String> later = Map.of("grpc-timeout", "250m", "dubbox-deadline", "999999");
        assertEquals("1250", H2Server.applyGrpcTimeout(later, 1000).get("dubbox-deadline"),
                "grpc-timeout 更严格时应覆盖 dubbox-deadline");

        Map<String, String> invalid = Map.of("grpc-timeout", "250m", "dubbox-deadline", "not-a-number");
        assertSame(invalid, H2Server.applyGrpcTimeout(invalid, 1000), "非法 dubbox-deadline 交由信封校验报错");
    }
}
