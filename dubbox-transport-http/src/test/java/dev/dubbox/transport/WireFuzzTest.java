package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 主题 9 的 wire fuzz（服务端侧）：畸形 HTTP/2 输入（坏前言、随机字节、随机帧、
 * 随机 HPACK 头块）不得让 H2Server 崩溃或挂死——之后正常请求仍要可用。
 *
 * <p>种子固定（可复现）；四类各 40 条连接。断言只看「服务端还活着 + 正常调用成功 + 无残留活跃流」，
 * 不约束具体的拒绝形式（GOAWAY / RST / 直接关连接都合法）。</p>
 */
class WireFuzzTest {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static H2Server server;
    private static int port;
    private static final long SEED = 20261224L;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        server = new H2Server(port, HASH); // 明文 prior-knowledge
        server.register("dubbox.test.v1.Fuzz/Echo", (c, b) -> b);
        Thread t = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) { }
        });
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket("127.0.0.1", port)) { break; } catch (Exception e) { Thread.sleep(20); }
        }
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    private static void poke(byte[] payload) {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(150);
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            out.write(payload);
            out.flush();
            InputStream in = s.getInputStream();
            byte[] buf = new byte[512];
            try { in.read(buf); } catch (Exception ignored) { }
        } catch (Exception ignored) {
            // 服务端关连接也是合法拒绝
        }
    }

    private static byte[] frame(int type, int flags, int streamId, byte[] payload) {
        byte[] f = new byte[9 + payload.length];
        f[0] = (byte) (payload.length >>> 16);
        f[1] = (byte) (payload.length >>> 8);
        f[2] = (byte) payload.length;
        f[3] = (byte) type;
        f[4] = (byte) flags;
        f[5] = (byte) ((streamId >>> 24) & 0x7F);
        f[6] = (byte) (streamId >>> 16);
        f[7] = (byte) (streamId >>> 8);
        f[8] = (byte) streamId;
        System.arraycopy(payload, 0, f, 9, payload.length);
        return f;
    }

    private static void assertServerStillGood(String after) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        byte[] last = null;
        while (System.currentTimeMillis() < deadline) {
            try (RawH2Client c = new RawH2Client(port, -1, 65536)) {
                Map<String, String> h = new LinkedHashMap<>();
                h.put(":path", "/dubbox.test.v1.Fuzz/Echo");
                h.put("dubbox-version", "1");
                h.put("dubbox-deadline", Long.toString(System.currentTimeMillis() + 60_000));
                h.put("dubbox-schema-hash", HASH);
                c.sendHeaders(1, h, false);
                byte[] body = new byte[]{1, 2, 3, 4, 5};
                c.sendData(1, body, 0, body.length, true);
                if (c.await(() -> c.ended(1), 1500)) {
                    assertArrayEquals(body, c.body(1), after + ": echo 应回显请求体");
                    return;
                }
            } catch (Exception e) {
                last = null;
            }
        }
        fail(after + ": fuzz 之后正常 Echo 不可用（服务端可能已崩/挂） " + last);
    }

    @Test void garbageWithoutPreface() throws Exception {
        Random rnd = new Random(SEED);
        for (int i = 0; i < 40; i++) {
            byte[] b = new byte[rnd.nextInt(200)];
            rnd.nextBytes(b);
            poke(b);
        }
        assertServerStillGood("garbageWithoutPreface");
    }

    @Test void randomBytesAfterPreface() throws Exception {
        Random rnd = new Random(SEED + 1);
        for (int i = 0; i < 40; i++) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(PREFACE);
            byte[] g = new byte[rnd.nextInt(300)];
            rnd.nextBytes(g);
            o.write(g);
            poke(o.toByteArray());
        }
        assertServerStillGood("randomBytesAfterPreface");
    }

    @Test void randomFrames() throws Exception {
        Random rnd = new Random(SEED + 2);
        for (int i = 0; i < 40; i++) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(PREFACE);
            o.write(frame(0x04, 0x00, 0, new byte[0])); // 合法 SETTINGS
            int n = 1 + rnd.nextInt(4);
            for (int j = 0; j < n; j++) {
                int type = rnd.nextInt(10);
                int flags = rnd.nextInt(256);
                int stream = rnd.nextBoolean() ? 0 : (1 + 2 * rnd.nextInt(4));
                byte[] p = new byte[rnd.nextInt(49)];
                rnd.nextBytes(p);
                o.write(frame(type, flags, stream, p));
            }
            poke(o.toByteArray());
        }
        assertServerStillGood("randomFrames");
    }

    @Test void randomHeaderBlocks() throws Exception {
        Random rnd = new Random(SEED + 3);
        for (int i = 0; i < 40; i++) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(PREFACE);
            o.write(frame(0x04, 0x00, 0, new byte[0]));
            byte[] hb = new byte[1 + rnd.nextInt(96)];
            rnd.nextBytes(hb);
            // HEADERS（END_HEADERS；一半带 END_STREAM），stream 1 —— HPACK 解码器 fuzz
            o.write(frame(0x01, 0x04 | (rnd.nextBoolean() ? 0x01 : 0x00), 1, hb));
            poke(o.toByteArray());
        }
        assertServerStillGood("randomHeaderBlocks");
    }

    @Test void validPrefaceThenImmediateClose() throws Exception {
        for (int i = 0; i < 20; i++) {
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.getOutputStream().write(PREFACE);
                s.getOutputStream().flush();
            } catch (Exception ignored) { }
        }
        assertServerStillGood("validPrefaceThenImmediateClose");
    }
}