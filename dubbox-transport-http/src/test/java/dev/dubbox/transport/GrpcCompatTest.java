package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * gRPC 兼容形态（spec §2）：请求 content-type 以 application/grpc 开头时，服务端响应头回
 * content-type: application/grpc，unary 成功响应为 HEADERS + DATA(不带 END_STREAM) + trailers(grpc-status: 0)，
 * 错误为带 content-type 的 trailers-only。用于 gRPC-Java / gRPC-Go 客户端对端验证的协议面回归。
 */
class GrpcCompatTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static H2Server server;
    private static int port;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        server = new H2Server(port, HASH);
        server.register("dubbox.test.v1.Grpc/Echo", (c, b) -> b);
        server.registerStream("dubbox.test.v1.Grpc/StreamN", (c, b, sink) -> {
            sink.send(b);
            sink.end();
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
        server.stop();
    }

    private static Map<String, String> grpcHeaders(String path) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put(":path", path);
        h.put("content-type", "application/grpc");
        h.put("dubbox-version", "1");
        h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 60_000));
        h.put("dubbox-schema-hash", HASH);
        h.put("te", "trailers");
        return h;
    }

    private static byte[] frame(byte[] m) {
        byte[] f = new byte[5 + m.length];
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

    @Test
    void grpcUnarySuccessHasContentTypeAndTrailers() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            byte[] m = new byte[68];
            Arrays.fill(m, (byte) 0x5a);
            byte[] f = frame(m);
            c.sendHeaders(1, grpcHeaders("/dubbox.test.v1.Grpc/Echo"), false);
            c.sendData(1, f, 0, f.length, true);
            assertTrue(c.await(() -> c.ended(1), 2000), "gRPC unary 应以 trailers 结束");
            assertEquals("200", c.headerBlocks(1).get(0).get(":status"));
            assertEquals("application/grpc", c.headerBlocks(1).get(0).get("content-type"),
                    "gRPC 兼容形态响应头 content-type 必须为 application/grpc");
            assertEquals("0", c.lastHeaders(1).get("grpc-status"), "DATA 后应跟 trailers(grpc-status: 0)");
            assertEquals(1, c.headerBlocks(1).size() - 1, "除响应头外应恰有 1 个 trailers 块");
            List<byte[]> frames = parseFrames(c.body(1));
            assertEquals(1, frames.size());
            assertArrayEquals(m, frames.get(0));
        }
    }

    @Test
    void grpcUnaryLargeResponseFramesThenTrailers() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20, 1 << 20)) {
            byte[] m = new byte[100_000];
            for (int i = 0; i < m.length; i++) m[i] = (byte) (i * 7 + 3);
            byte[] f = frame(m);
            c.sendHeaders(1, grpcHeaders("/dubbox.test.v1.Grpc/Echo"), false);
            c.sendData(1, f, 0, f.length, true);
            assertTrue(c.await(() -> c.ended(1), 3000));
            assertEquals("application/grpc", c.headerBlocks(1).get(0).get("content-type"));
            assertEquals("0", c.lastHeaders(1).get("grpc-status"));
            List<byte[]> frames = parseFrames(c.body(1));
            assertEquals(1, frames.size());
            assertArrayEquals(m, frames.get(0));
            for (int len : c.frameLengths(1)) {
                assertTrue(len > 0 && len <= 16384, "DATA 帧长应在 (0,16384]：" + len);
            }
        }
    }

    @Test
    void grpcErrorTrailersOnlyCarriesGrpcContentType() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            Map<String, String> h = grpcHeaders("/dubbox.test.v1.Grpc/Nope");
            c.sendHeaders(1, h, true);
            assertTrue(c.await(() -> c.ended(1), 2000));
            Map<String, String> err = c.lastHeaders(1);
            assertEquals("application/grpc", err.get("content-type"));
            assertEquals("5", err.get("grpc-status"));
            assertEquals("DUBBOX_UNKNOWN_METHOD", err.get("dubbox-error-code"));
        }
    }

    @Test
    void grpcServerStreamUsesGrpcContentType() throws Exception {
        try (RawH2Client c = new RawH2Client(port, 1 << 20)) {
            byte[] m = new byte[]{1, 2, 3};
            byte[] f = frame(m);
            c.sendHeaders(1, grpcHeaders("/dubbox.test.v1.Grpc/StreamN"), false);
            c.sendData(1, f, 0, f.length, true);
            assertTrue(c.await(() -> c.ended(1), 2000));
            assertEquals("application/grpc", c.headerBlocks(1).get(0).get("content-type"));
            assertEquals("0", c.lastHeaders(1).get("grpc-status"));
            List<byte[]> frames = parseFrames(c.body(1));
            assertEquals(1, frames.size());
            assertArrayEquals(f, frames.get(0), "StreamN 原样回显请求体（含 gRPC 帧前缀）");
        }
    }
}
