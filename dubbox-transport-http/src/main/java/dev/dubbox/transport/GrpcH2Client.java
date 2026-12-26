package dev.dubbox.transport;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 最小 gRPC 兼容 unary 客户端（HTTP/2 明文 h2c prior-knowledge，单连接多路复用，复用内核 {@link Hpack} 解码）：
 * 面向「Dubbox 作为客户端直连 gRPC 兼容对端（如 Dubbo 3.3 Triple）」的桥接/互操作路径，
 * 相比 JDK HttpClient 每调用省去请求对象/线程调度开销（ROADMAP 主题 7）。
 *
 * <p>用途与限制（原型）：</p>
 * <ul>
 *   <li>支持明文 h2c 与 TLS/ALPN h2（传 {@link javax.net.ssl.SSLContext} 时走 TLSv1.3+ALPN h2）+ mTLS；
 *       单连接；请求与响应消息按 5 字节 gRPC 帧封装；</li>
 *   <li>响应窗口：连接建立时 SETTINGS 宣告 1 GiB 流级初始窗口 + 连接级 WINDOW_UPDATE 扩到 1 GiB，
 *       每消费 4 MiB DATA 再批量补发连接级 WINDOW_UPDATE；发送侧按连接级窗口记账（不足时等待 WINDOW_UPDATE），
 *       流级发送窗口按对端默认 64 KiB（调用方应把单次请求控制在 32 KiB 内）；</li>
 *   <li>不处理 CONTINUATION（响应头块很小，对端不会分片）；不实现流式/服务端推送。</li>
 * </ul>
 */
public final class GrpcH2Client implements AutoCloseable {
    /** unary 调用的响应：合并后的响应头（含 trailers，trailers-only 错误也在其中）+ gRPC 原始响应帧字节。 */
    public record Response(int httpStatus, Map<String, String> headers, byte[] body) { }

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_FRAME = 16384;
    private static final int INITIAL_WINDOW = 1 << 30; // 1 GiB：unary 响应（单消息 ≤ 1 GiB）无需流级 WINDOW_UPDATE
    private static final int CONN_REPLENISH_BATCH = 4 * 1024 * 1024;

    private final String host;
    private final int port;
    private final javax.net.ssl.SSLContext sslContext; // null = 明文 h2c
    private final Object writeLock = new Object();
    private final AtomicInteger nextStream = new AtomicInteger(1);
    private final ConcurrentHashMap<Integer, Pending> pending = new ConcurrentHashMap<>();
    private volatile Conn conn;
    private volatile boolean closed;

    public GrpcH2Client(String host, int port) {
        this(host, port, null);
    }

    /** TLS 模式（ALPN h2；mTLS 时 sslContext 需含客户端证书）。 */
    public GrpcH2Client(String host, int port, javax.net.ssl.SSLContext sslContext) {
        this.host = host;
        this.port = port;
        this.sslContext = sslContext;
    }

    /**
     * 发起一次 gRPC-compatible unary 调用。
     *
     * @param path       {@code /<service>/<method>}
     * @param message    已编码的 protobuf 请求消息（不含 gRPC 帧头）
     * @param timeoutMs  超时（写 grpc-timeout: {@code <ms>m}，并作为本地等待上限）
     * @return 响应（headers 已合并 initial + trailers）
     */
    public Response call(String path, byte[] message, long timeoutMs)
            throws IOException, TimeoutException, InterruptedException {
        if (closed) throw new IOException("client closed");
        Conn c = ensureConn();
        int streamId = nextStream.getAndAdd(2);
        Pending p = new Pending();
        pending.put(streamId, p);
        try {
            sendRequest(c, streamId, path, timeoutMs, message);
        } catch (IOException e) {
            pending.remove(streamId);
            throw e;
        }
        try {
            return p.future.get(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (pending.remove(streamId) != null) {
                try {
                    byte[] rst = new byte[]{0, 0, 0, 8}; // CANCEL
                    writeFrameLocked(c, 0x03, 0, streamId, rst, 0, 4);
                    c.out.flush();
                } catch (IOException ignored) {
                }
            }
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException("grpc-h2 call failed: " + cause, cause);
        } catch (InterruptedException e) {
            pending.remove(streamId);
            throw e;
        }
    }

    private Conn ensureConn() throws IOException {
        Conn c = conn;
        if (c != null && c.alive) return c;
        synchronized (this) {
            c = conn;
            if (c != null && c.alive) return c;
            Socket s;
            if (sslContext != null) {
                SSLSocketFactory f = sslContext.getSocketFactory();
                SSLSocket ssl = (SSLSocket) f.createSocket(host, port);
                ssl.setTcpNoDelay(true);
                SSLParameters params = ssl.getSSLParameters();
                params.setProtocols(new String[]{"TLSv1.3"});
                params.setApplicationProtocols(new String[]{"h2"});
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                s = ssl;
            } else {
                s = new Socket(host, port);
                s.setTcpNoDelay(true);
            }
            s.setSoTimeout(0);
            Conn nc = new Conn(s);
            nc.out.write(PREFACE); // preface 必须在所有帧之前
            byte[] settings = settingsInitialWindow(INITIAL_WINDOW);
            writeFrameLocked(nc, 0x04, 0, 0, settings, 0, settings.length);
            byte[] inc = new byte[4];
            int delta = INITIAL_WINDOW - 65535;
            inc[0] = (byte) ((delta >>> 24) & 0x7F);
            inc[1] = (byte) (delta >>> 16);
            inc[2] = (byte) (delta >>> 8);
            inc[3] = (byte) delta;
            writeFrameLocked(nc, 0x08, 0, 0, inc, 0, 4);
            nc.out.flush();
            conn = nc;
            Thread t = new Thread(() -> readLoop(nc), "grpc-h2-client-reader");
            t.setDaemon(true);
            t.start();
            return nc;
        }
    }

    private static byte[] settingsInitialWindow(int window) {
        return new byte[]{
                0x00, 0x01, 0x00, 0x00, 0x10, 0x00, // SETTINGS_HEADER_TABLE_SIZE = 4096
                0x00, 0x04,
                (byte) (window >>> 24), (byte) (window >>> 16), (byte) (window >>> 8), (byte) window};
    }

    private void sendRequest(Conn c, int streamId, String path, long timeoutMs, byte[] message) throws IOException {
        ByteArrayOutputStream block = new ByteArrayOutputStream(256);
        literal(block, ":method", "POST");
        literal(block, ":scheme", "http");
        literal(block, ":authority", host + ":" + port);
        literal(block, ":path", path);
        literal(block, "content-type", "application/grpc+proto");
        literal(block, "te", "trailers");
        literal(block, "grpc-timeout", Math.max(1, timeoutMs) + "m");
        byte[] hb = block.toByteArray();

        int total = 5 + message.length;
        byte[] framed = new byte[total];
        framed[1] = (byte) (message.length >>> 24);
        framed[2] = (byte) (message.length >>> 16);
        framed[3] = (byte) (message.length >>> 8);
        framed[4] = (byte) message.length;
        System.arraycopy(message, 0, framed, 5, message.length);

        synchronized (writeLock) {
            if (!c.alive) throw new IOException("connection closed");
            writeFrameLocked(c, 0x01, 0x04, streamId, hb, 0, hb.length); // END_HEADERS
            int off = 0;
            while (off < total) {
                int n = Math.min(MAX_FRAME, total - off);
                boolean last = off + n == total;
                int flags = last ? 0x01 : 0x00; // END_STREAM
                // 连接级发送窗口记账（默认 65535；不足时等对端 WINDOW_UPDATE）
                while (c.connWindow < n && c.alive) {
                    try {
                        writeLock.wait(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted waiting send window");
                    }
                }
                if (!c.alive) throw new IOException("connection closed");
                writeFrameLocked(c, 0x00, flags, streamId, framed, off, n);
                c.connWindow -= n;
                off += n;
            }
            c.out.flush();
        }
    }

    /** HPACK 字面量（无索引、新名字）；支持 >127 字节的长度前缀。 */
    private static void literal(ByteArrayOutputStream o, String name, String value) {
        byte[] n = name.getBytes(StandardCharsets.US_ASCII);
        byte[] v = value.getBytes(StandardCharsets.US_ASCII);
        o.write(0x00);
        hpackInt(o, n.length);
        o.write(n, 0, n.length);
        hpackInt(o, v.length);
        o.write(v, 0, v.length);
    }

    private static void hpackInt(ByteArrayOutputStream o, int len) {
        if (len < 127) {
            o.write(len);
        } else {
            o.write(127);
            int v = len - 127;
            while (v >= 128) {
                o.write((v & 0x7F) | 0x80);
                v >>>= 7;
            }
            o.write(v);
        }
    }

    private static byte[] frameHeader(int type, int flags, int streamId, int len) {
        byte[] h = new byte[9];
        h[0] = (byte) (len >>> 16);
        h[1] = (byte) (len >>> 8);
        h[2] = (byte) len;
        h[3] = (byte) type;
        h[4] = (byte) flags;
        h[5] = (byte) ((streamId >>> 24) & 0x7F);
        h[6] = (byte) (streamId >>> 16);
        h[7] = (byte) (streamId >>> 8);
        h[8] = (byte) streamId;
        return h;
    }

    private static void writeFrameLocked(Conn c, int type, int flags, int streamId, byte[] p, int off, int len)
            throws IOException {
        byte[] h = frameHeader(type, flags, streamId, len);
        c.out.write(h);
        if (len > 0) c.out.write(p, off, len);
    }

    private void readLoop(Conn c) {
        IOException failure = null;
        try {
            byte[] fh = new byte[9];
            while (c.alive && readFully(c.in, fh, 9)) {
                int len = ((fh[0] & 0xFF) << 16) | ((fh[1] & 0xFF) << 8) | (fh[2] & 0xFF);
                int type = fh[3] & 0xFF;
                int flags = fh[4] & 0xFF;
                int sid = ((fh[5] & 0x7F) << 24) | ((fh[6] & 0xFF) << 16)
                        | ((fh[7] & 0xFF) << 8) | (fh[8] & 0xFF);
                byte[] payload = new byte[len];
                if (len > 0 && !readFully(c.in, payload, len)) break;
                switch (type) {
                    case 0x01 -> onHeaders(c, sid, flags, payload);
                    case 0x00 -> onData(c, sid, flags, payload);
                    case 0x03 -> { // RST_STREAM
                        Pending p = pending.remove(sid);
                        if (p != null) p.future.completeExceptionally(new IOException("stream reset by peer"));
                    }
                    case 0x04 -> { // SETTINGS
                        if ((flags & 0x01) == 0) {
                            synchronized (writeLock) {
                                writeFrameLocked(c, 0x04, 0x01, 0, new byte[0], 0, 0); // ACK
                                c.out.flush();
                            }
                        }
                    }
                    case 0x06 -> { // PING
                        if ((flags & 0x01) == 0) {
                            synchronized (writeLock) {
                                writeFrameLocked(c, 0x06, 0x01, 0, payload, 0, len);
                                c.out.flush();
                            }
                        }
                    }
                    case 0x08 -> { // WINDOW_UPDATE
                        if (sid == 0) {
                            int inc = ((payload[0] & 0x7F) << 24) | ((payload[1] & 0xFF) << 16)
                                    | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
                            synchronized (writeLock) {
                                c.connWindow += inc;
                                writeLock.notifyAll();
                            }
                        }
                    }
                    case 0x07 -> throw new IOException("GOAWAY from peer");
                    default -> { }
                }
            }
            failure = new IOException("connection closed by peer");
        } catch (IOException e) {
            failure = e;
        } finally {
            c.alive = false;
            try {
                c.socket.close();
            } catch (IOException ignored) {
            }
            for (Integer id : pending.keySet()) {
                Pending p = pending.remove(id);
                if (p != null) p.future.completeExceptionally(failure == null ? new IOException("connection closed") : failure);
            }
            synchronized (writeLock) {
                writeLock.notifyAll();
            }
        }
    }

    private void onHeaders(Conn c, int sid, int flags, byte[] payload) {
        int off = 0;
        int end = payload.length;
        if ((flags & 0x08) != 0) { // PADDED
            int pad = payload[end - 1] & 0xFF;
            off = 1;
            end -= pad;
        }
        if ((flags & 0x20) != 0) off += 5; // PRIORITY
        // HPACK 动态表是连接级状态：无论该流是否还在等待，都必须按到达顺序解码
        Map<String, String> h = c.hpack.decode(payload, off, Math.max(0, end - off));
        Pending p = pending.get(sid);
        if (p == null) return;
        p.headers.putAll(h);
        String st = h.get(":status");
        if (st != null) {
            try {
                p.httpStatus = Integer.parseInt(st);
            } catch (NumberFormatException ignored) {
            }
        }
        if ((flags & 0x01) != 0) complete(sid, p);
    }

    private void onData(Conn c, int sid, int flags, byte[] payload) {
        Pending p = pending.get(sid);
        if (p == null) return;
        int off = 0;
        int len = payload.length;
        if ((flags & 0x08) != 0) {
            int pad = payload[len - 1] & 0xFF;
            off = 1;
            len -= 1 + pad;
        }
        if (len > 0) p.body.write(payload, off, len);
        // 连接级接收窗口批量补充（流级窗口已宣告 1 GiB，unary 场景无需逐流更新）
        c.recvSinceUpdate += payload.length;
        if (c.recvSinceUpdate >= CONN_REPLENISH_BATCH) {
            int inc = (int) c.recvSinceUpdate;
            c.recvSinceUpdate = 0;
            byte[] w = new byte[]{(byte) ((inc >>> 24) & 0x7F), (byte) (inc >>> 16), (byte) (inc >>> 8), (byte) inc};
            synchronized (writeLock) {
                try {
                    writeFrameLocked(c, 0x08, 0, 0, w, 0, 4);
                    c.out.flush();
                } catch (IOException ignored) {
                }
            }
        }
        if ((flags & 0x01) != 0) complete(sid, p);
    }

    private void complete(int sid, Pending p) {
        pending.remove(sid, p);
        p.future.complete(new Response(p.httpStatus, p.headers, p.body.toByteArray()));
    }

    private static boolean readFully(InputStream in, byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    @Override
    public void close() {
        closed = true;
        Conn c = conn;
        if (c != null) {
            c.alive = false;
            try {
                c.socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class Conn {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        final Hpack hpack = new Hpack();
        volatile boolean alive = true;
        int connWindow = 65535;
        long recvSinceUpdate;

        Conn(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
            this.out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
        }
    }

    private static final class Pending {
        final CompletableFuture<Response> future = new CompletableFuture<>();
        final Map<String, String> headers = new LinkedHashMap<>();
        final ByteArrayOutputStream body = new ByteArrayOutputStream(256);
        int httpStatus = 200;
    }
}