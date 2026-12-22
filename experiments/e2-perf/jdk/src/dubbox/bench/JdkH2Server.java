package dubbox.bench;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * 零第三方依赖的 HTTP/2（TLS + ALPN + mTLS）unary 服务端（仅 JDK API）：
 * 手写帧层 + HPACK 解码；每个连接一个虚拟线程；响应回显请求体。
 */
public final class JdkH2Server {
    static final boolean DEBUG = System.getenv("DUBBOX_BENCH_DEBUG") != null;
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String cert = args[1], key = args[2], ca = args[3];
        SSLContext ctx = Pem.context(cert, key, ca);
        SSLServerSocket server = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(port);
        server.setNeedClientAuth(true);
        javax.net.ssl.SSLParameters params = server.getSSLParameters();
        params.setApplicationProtocols(new String[]{"h2"});
        server.setSSLParameters(params);
        System.out.println("READY jdk-h2 port=" + port);
        System.out.flush();

        ExecutorService pool = Executors.newCachedThreadPool(); // Java 17：平台线程（虚拟线程需 21+）
        while (true) {
            Socket s = server.accept();
            if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " ACCEPT");
            pool.execute(() -> {
                try (Socket sock = s) {
                    handle((SSLSocket) sock);
                } catch (Throwable t) {
                    if (!(t instanceof EOFException)) {
                        // 压测期间保持安静；异常时打印到 stderr 便于定位
                        System.err.println("conn error: " + t);
                    }
                }
            });
        }
    }

    private static void handle(SSLSocket sock) throws Exception {
        sock.startHandshake();
        if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " HANDSHAKE_DONE");
        InputStream in = new BufferedInputStream(sock.getInputStream(), 1 << 16);
        OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 1 << 16);

        byte[] preface = in.readNBytes(PREFACE.length);
        if (preface.length != PREFACE.length) return;
        for (int i = 0; i < PREFACE.length; i++) {
            if (preface[i] != PREFACE[i]) throw new IllegalStateException("bad preface");
        }
        if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " PREFACE_READ");
        // 服务端 SETTINGS（空）
        out.write(new byte[]{0, 0, 0, 4, 0, 0, 0, 0, 0});
        out.flush();

        Hpack hpack = new Hpack();
        Map<Integer, ByteArrayOutputStream> bodies = new HashMap<>();
        byte[] fh = new byte[9];
        while (true) {
            if (!readFully(in, fh, fh.length)) return;
            int len = ((fh[0] & 0xFF) << 16) | ((fh[1] & 0xFF) << 8) | (fh[2] & 0xFF);
            int type = fh[3] & 0xFF;
            int flags = fh[4] & 0xFF;
            int streamId = ((fh[5] & 0x7F) << 24) | ((fh[6] & 0xFF) << 16) | ((fh[7] & 0xFF) << 8) | (fh[8] & 0xFF);
            byte[] payload = new byte[len];
            if (len > 0 && !readFully(in, payload, len)) return;

            switch (type) {
                case 4: // SETTINGS
                    if ((flags & 0x1) == 0) {
                        out.write(new byte[]{0, 0, 0, 4, 1, 0, 0, 0, 0});
                    }
                    break;
                case 6: // PING
                    if ((flags & 0x1) == 0 && len == 8) {
                        writeFrame(out, 6, 1, 0, payload);
                    }
                    break;
                case 1: { // HEADERS
                    int off = 0, end = len;
                    if ((flags & 0x8) != 0) { // PADDED
                        int pad = payload[end - 1] & 0xFF;
                        off++;
                        end -= pad;
                    }
                    if ((flags & 0x20) != 0) off += 5; // PRIORITY
                    ByteArrayOutputStream hb = new ByteArrayOutputStream(256);
                    hb.write(payload, off, end - off);
                    while ((flags & 0x4) == 0) { // CONTINUATION
                        if (!readFully(in, fh, 9)) return;
                        int clen = ((fh[0] & 0xFF) << 16) | ((fh[1] & 0xFF) << 8) | (fh[2] & 0xFF);
                        int cflags = fh[4] & 0xFF;
                        byte[] cp = new byte[clen];
                        if (clen > 0 && !readFully(in, cp, clen)) return;
                        hb.write(cp);
                        flags = cflags;
                    }
                    byte[] block = hb.toByteArray();
                    Map<String, String> headers = hpack.decode(block, 0, block.length);
                    // 与 grpc 对等的最小信封检查：只校验必需头存在（不计入失败路径）
                    if (!"1".equals(headers.get("dubbox-version"))
                            || headers.get("dubbox-deadline") == null
                            || headers.get("dubbox-schema-hash") == null) {
                        throw new IllegalStateException("missing envelope header");
                    }
                    if ((flags & 0x1) != 0) { // HEADERS with END_STREAM (无 body)
                        respond(out, streamId, new byte[0]);
                    }
                    break;
                }
                case 0: { // DATA
                    int off = 0, end = len;
                    if ((flags & 0x8) != 0) {
                        int pad = payload[end - 1] & 0xFF;
                        off++;
                        end -= pad;
                    }
                    ByteArrayOutputStream body = bodies.computeIfAbsent(streamId, k -> new ByteArrayOutputStream(256));
                    body.write(payload, off, end - off);
                    // 及时补充流控窗口（连接级 + 流级），避免长连接压测耗尽 64 KiB 窗口
                    if (len > 0) {
                        writeWindowUpdate(out, 0, len);
                        writeWindowUpdate(out, streamId, len);
                    }
                    if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " DATA sid=" + streamId + " len=" + len + " end=" + ((flags & 1) != 0));
                    if ((flags & 0x1) != 0) { // END_STREAM
                        bodies.remove(streamId);
                        respond(out, streamId, body.toByteArray());
                    }
                    break;
                }
                case 7: // GOAWAY
                    return;
                case 3: // RST_STREAM
                    bodies.remove(streamId);
                    break;
                default:
                    break;
            }
        }
    }

    private static void respond(OutputStream out, int streamId, byte[] body) throws Exception {
        // HEADERS: :status 200 + content-type（END_HEADERS, 不带 END_STREAM）
        writeFrame(out, 1, 0x4, streamId, Hpack.RESPONSE_HEADERS);
        // DATA: 回显请求体，END_STREAM
        writeFrame(out, 0, 0x1, streamId, body);
        out.flush();
    }

    private static void writeWindowUpdate(OutputStream out, int streamId, int inc) throws Exception {
        byte[] p = {(byte) (inc >>> 24), (byte) (inc >>> 16), (byte) (inc >>> 8), (byte) inc};
        writeFrame(out, 8, 0, streamId, p);
    }

    private static void writeFrame(OutputStream out, int type, int flags, int streamId, byte[] payload) throws Exception {
        int len = payload.length;
        byte[] h = {
            (byte) (len >>> 16), (byte) (len >>> 8), (byte) len, (byte) type, (byte) flags,
            (byte) ((streamId >>> 24) & 0x7F), (byte) (streamId >>> 16), (byte) (streamId >>> 8), (byte) streamId
        };
        out.write(h);
        if (len > 0) out.write(payload);
    }

    private static boolean readFully(InputStream in, byte[] b, int len) throws Exception {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }
}
