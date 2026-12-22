package dev.dubbox.transport;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import dev.dubbox.core.Handler;
import dev.dubbox.core.Response;
import dev.dubbox.core.Server;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 零第三方依赖的 HTTP/2 unary 服务端（仅 JDK）：手写帧层 + HPACK 解码，
 * 每连接一个线程（Java 21 虚拟线程优先，17 平台线程回退）。
 * 内核默认值：{@code TCP_NODELAY=true}（E2 冷启动根因：Nagle × 延迟 ACK）。
 * 错误以 trailers-only 承载：响应头带 {@code grpc-status}/{@code grpc-message} 与
 * {@code dubbox-error-*} 摘要（spec §4.4）。
 */
public final class H2Server implements Server {
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SETTINGS = buildSettings();

    private final int port;
    private final String expectedSchemaHash;
    private final javax.net.ssl.SSLContext sslContext; // null = 明文 prior-knowledge
    private final Map<String, Handler> handlers = new ConcurrentHashMap<>();
    private final java.util.Set<String> writeMethods = ConcurrentHashMap.newKeySet();
    private volatile boolean running;
    private ServerSocket listener;

    public H2Server(int port, String expectedSchemaHash) {
        this(port, expectedSchemaHash, null);
    }

    public H2Server(int port, String expectedSchemaHash, javax.net.ssl.SSLContext sslContext) {
        this.port = port;
        this.expectedSchemaHash = expectedSchemaHash;
        this.sslContext = sslContext;
    }

    @Override
    public Server register(String method, Handler handler) {
        handlers.put(method, handler);
        return this;
    }

    /** 注册写方法：信封校验要求 dubbox-idempotency-key 必填。 */
    public Server registerWrite(String method, Handler handler) {
        handlers.put(method, handler);
        writeMethods.add(method);
        return this;
    }

    /** 启动并阻塞等待连接（在调用线程 accept，每连接派发线程）。TLS 时用 SSLServerSocket + ALPN h2。 */
    public void start() throws IOException {
        if (sslContext != null) {
            javax.net.ssl.SSLServerSocketFactory factory = sslContext.getServerSocketFactory();
            javax.net.ssl.SSLServerSocket sslListener = (javax.net.ssl.SSLServerSocket) factory.createServerSocket(port);
            javax.net.ssl.SSLParameters params = sslListener.getSSLParameters();
            params.setProtocols(new String[]{"TLSv1.3"});
            params.setApplicationProtocols(new String[]{"h2"}); // ALPN：协商 HTTP/2
            sslListener.setSSLParameters(params);
            listener = sslListener;
        } else {
            listener = new ServerSocket(port);
        }
        running = true;
        System.out.println("READY dubbox-h2 port=" + port);
        while (running) {
            try {
                Socket s = listener.accept();
                s.setTcpNoDelay(true);
                dispatch(s);
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    public void stop() {
        running = false;
        try { listener.close(); } catch (IOException ignored) {}
    }

    private void dispatch(Socket s) {
        Runnable task = () -> {
            try (s) {
                serve(s);
            } catch (Exception ignored) {
                // 连接关闭即结束
            }
        };
        if (isVirtualThreadSupported()) {
            try {
                Method m = Thread.class.getMethod("startVirtualThread", Runnable.class);
                m.invoke(null, task);
                return;
            } catch (Exception ignored) {
                // Java 17：回退平台线程
            }
        }
        Executors.newSingleThreadExecutor().submit(task);
    }

    private static boolean isVirtualThreadSupported() {
        try {
            Thread.class.getMethod("startVirtualThread", Runnable.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    // ---- 单连接处理 ----

    private void serve(Socket s) throws Exception {
        if (s instanceof javax.net.ssl.SSLSocket ssl) {
            ssl.startHandshake(); // TLS 握手 + ALPN h2 协商，之后才是 h2 帧
        }
        InputStream in = new BufferedInputStream(s.getInputStream(), 1 << 16);
        OutputStream out = new BufferedOutputStream(s.getOutputStream(), 1 << 16);
        if (!java.util.Arrays.equals(readNBytes(in, PREFACE.length), PREFACE)) return;
        writeFrame(out, 0x04, 0x00, 0, SETTINGS); // 服务端 SETTINGS
        out.flush();

        Hpack hpack = new Hpack(); // 每连接一个：动态表跨 stream 复用（E2 实证：per-stream 新建是 p99 尾延迟主因）
        Map<Integer, ByteArrayOutputStream> bodies = new HashMap<>();
        byte[] fh = new byte[9]; // 复用帧头缓冲，避免每帧分配
        while (true) {
            if (!readFully(in, fh, fh.length)) return;
            int len = ((fh[0] & 0xFF) << 16) | ((fh[1] & 0xFF) << 8) | (fh[2] & 0xFF);
            int type = fh[3] & 0xFF;
            int flags = fh[4] & 0xFF;
            int streamId = ((fh[5] & 0xFF) << 24) | ((fh[6] & 0xFF) << 16)
                    | ((fh[7] & 0xFF) << 8) | (fh[8] & 0xFF);
            byte[] payload = new byte[len];
            if (len > 0 && !readFully(in, payload, len)) return;

            switch (type) {
                case 0x01 -> { // HEADERS：先存头，END_STREAM 时（空 body）立即处理
                    int off = (flags & 0x20) != 0 ? 5 : 0; // PRIORITY 字段
                    Map<String, String> headers = hpack.decode(payload, off, payload.length - off);
                    pendingHeaders.put(streamId, headers);
                    if ((flags & 0x01) != 0) { // END_STREAM
                        handleRequest(out, streamId, headers, new byte[0]);
                    }
                }
                case 0x09 -> { // CONTINUATION：P0 unary 不处理（客户端应发 END_HEADERS）
                    return;
                }
                case 0x00 -> { // DATA：攒 body，END_STREAM 时用已存的头处理
                    ByteArrayOutputStream body = bodies.computeIfAbsent(streamId, k -> new ByteArrayOutputStream());
                    body.write(payload, 0, payload.length);
                    if ((flags & 0x01) != 0) {
                        Map<String, String> headers = pendingHeaders.remove(streamId);
                        handleRequest(out, streamId, headers == null ? Map.of() : headers, body.toByteArray());
                    }
                }
                case 0x04 -> { // SETTINGS：忽略
                }
                case 0x08 -> { // WINDOW_UPDATE：忽略（P0 不做流控）
                }
                default -> { }
            }
            connPending += len + 9; // 帧头 9 + payload：攒批补连接级窗口
            if (connPending >= 65535) {
                writeFrame(out, 0x08, 0x00, 0, new byte[] {0, 0, (byte) 0xFF, (byte) 0xFF});
                connPending = 0;
            }
            if (in.available() == 0) out.flush(); // 仅当输入缓冲已空（即将阻塞读）时 flush，避免每帧多余 flush
        }
    }

    private final Map<Integer, Map<String, String>> pendingHeaders = new ConcurrentHashMap<>();
    private int connPending; // 连接级窗口攒批计数（每连接一个）

    private void handleRequest(OutputStream out, int streamId, Map<String, String> h, byte[] body) throws IOException {
        pendingHeaders.remove(streamId);
        String path = h.getOrDefault(":path", "");
        String method = path.startsWith("/") ? path.substring(1) : path;
        Handler handler = handlers.get(method);
        if (handler == null) {
            writeError(out, streamId, DubboxException.unknownMethod(method));
            return;
        }
        try {
            dev.dubbox.core.EnvelopeValidator.validate(h, method, writeMethods.contains(method), expectedSchemaHash, System.currentTimeMillis());
            byte[] respBody = handler.handle(CallContext.fromHeadersFast(h), body);
            writeFrame(out, 0x01, 0x04, streamId, Hpack.RESPONSE_HEADERS); // HEADERS END_HEADERS
            writeFrame(out, 0x00, 0x01, streamId, respBody); // DATA END_STREAM
        } catch (DubboxException e) {
            writeError(out, streamId, e);
        }
        // 连接级 WINDOW_UPDATE 由帧循环攒批统一补（见 handleConnection）
    }

    private static void writeError(OutputStream out, int streamId, DubboxException e) throws IOException {
        // trailers-only：HEADERS 携带 grpc-status/grpc-message + dubbox-error-* 摘要，END_STREAM
        byte[] block = buildErrorHeaders(e);
        writeFrame(out, 0x01, 0x04 | 0x01, streamId, block); // HEADERS END_HEADERS + END_STREAM
    }

    private static byte[] buildErrorHeaders(DubboxException e) {
        // 静态索引：:status 200（0x88）+ 字面量头（无索引）：grpc-status、grpc-message、dubbox-error-* 摘要
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x88);
        writeLiteral(out, "grpc-status", Integer.toString(e.grpcCode()));
        writeLiteral(out, "grpc-message", e.fixHint());
        writeLiteral(out, "dubbox-error-code", e.code());
        writeLiteral(out, "dubbox-error-retryable", Boolean.toString(e.retryable()));
        writeLiteral(out, "dubbox-error-retry-after-ms", Long.toString(e.retryAfterMs()));
        e.details().forEach((k, v) -> writeLiteral(out, "dubbox-error-details-" + k, v));
        return out.toByteArray();
    }

    private static void writeLiteral(ByteArrayOutputStream out, String name, String value) {
        byte[] n = name.getBytes(StandardCharsets.US_ASCII);
        byte[] v = value.getBytes(StandardCharsets.US_ASCII);
        out.write(0x00); // literal, no indexing, new name
        out.write(n.length);
        out.write(n, 0, n.length);
        out.write(v.length);
        out.write(v, 0, v.length);
    }

    // ---- 帧工具 ----

    private static byte[] buildSettings() {
        // INITIAL_WINDOW_SIZE = 1 MiB（窗口足够大，避免每请求 WINDOW_UPDATE 帧）；
        // SETTINGS 条目 = 2 字节 ID + 4 字节值 = 6 字节
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x00);
        out.write(0x04); // SETTINGS_INITIAL_WINDOW_SIZE
        writeInt(out, 0x00100000);
        return out.toByteArray();
    }

    private static void writeFrame(OutputStream out, int type, int flags, int streamId, byte[] payload) throws IOException {
        byte[] hdr = {
                (byte) ((payload.length >>> 16) & 0xFF), (byte) ((payload.length >>> 8) & 0xFF),
                (byte) (payload.length & 0xFF), (byte) type, (byte) flags,
                (byte) ((streamId >>> 24) & 0xFF), (byte) ((streamId >>> 16) & 0xFF),
                (byte) ((streamId >>> 8) & 0xFF), (byte) (streamId & 0xFF)};
        out.write(hdr);
        out.write(payload, 0, payload.length);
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

    private static byte[] readNBytes(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        if (!readFully(in, buf, n)) throw new EOFException();
        return buf;
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    @Override
    public Response handle(Request request) {
        throw new UnsupportedOperationException("H2Server.handle 由帧循环驱动");
    }
}
