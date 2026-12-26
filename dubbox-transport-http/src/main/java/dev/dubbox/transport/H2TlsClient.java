package dev.dubbox.transport;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 零依赖 HTTP/2 客户端（ROADMAP 主题 14「H2TlsClient」）：
 * <ul>
 *   <li><b>TLS 直连</b>：{@link SSLSocket}（TLSv1.3 + ALPN h2 + mTLS 客户端证书）直连对端，
 *       绕开 JDK {@code HttpClient} 的调度器 / 可重启任务 / Flow 订阅包装（P3 JFR：客户端线程 37.8% 耗在这层）；</li>
 *   <li><b>按线程绑定的小连接池</b>（默认 4 条连接，与 {@link HttpClientTransport} 的
 *       {@code -Ddubbox.http.pool=N} 同口径；{@code -Ddubbox.h2.pool=N} 优先）：bench-host 实测单连接在
 *       256 KiB 并发下写锁完全串行化（8/16 线程吞吐封顶 ~3.4k rps，而 JDK 4 连接池可到 ~6.1k），
 *       故并发大包需要多条连接；每连接内仍是多路复用（奇数流号递增、单写锁串行化写帧）；</li>
 *   <li><b>零拷贝读取路径</b>：响应按 {@code content-length} 预分配目标数组（可选中途倍增），
 *       DATA 帧直接拷入目标数组（仅 1 次拷贝，API 要求返回 {@code byte[]}）；</li>
 *   <li><b>写合并</b>：小请求（HEADERS + DATA ≤ 16 KiB）合并为一次 socket 写（一次 TLS record）；
 *       大请求按连接/流发送窗口分片，窗口耗尽时先 flush 再等待 WINDOW_UPDATE；</li>
 *   <li><b>h2c 支持</b>：{@code sslContext == null} 时走明文 prior-knowledge（与 {@code H2Server} 明文模式同口径）。</li>
 * </ul>
 *
 * <p>错误语义：{@link #send(Request, long)} 抛出 {@link DubboxException} 由调用方映射；
 * 这里只抛 {@link IOException}（传输失败）、{@link SocketTimeoutException}（等待响应/窗口超时）与
 * {@link InterruptedException}。请求头合法性校验与错误体解析统一在 {@link HttpClientTransport}。</p>
 */
public final class H2TlsClient implements AutoCloseable {
    /** 响应原始形态：http 状态 + 合并后的头（含 trailers）+ 响应体。 */
    public record RawResponse(int httpStatus, Map<String, String> headers, byte[] body) { }

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_FRAME = 16384;
    private static final int INITIAL_WINDOW = 65535;
    /** 连接级接收窗口扩到 1 GiB（同 {@code GrpcH2Client}）：unary 单消息 ≤4 MiB 时无需流级补窗。 */
    private static final int RECV_CONN_WINDOW = 1 << 30;
    private static final int CONN_REPLENISH_BATCH = 4 * 1024 * 1024;
    private static final long DEFAULT_TIMEOUT_MS = 10_000;
    private static final byte[] EMPTY = new byte[0];

    private final String host;
    private final int port;
    private final boolean tls;
    private final String authority;
    private final SSLContext sslContext;
    private final AtomicReferenceArray<Conn> slots;
    private final Object[] slotLocks;
    private final ThreadLocal<Integer> bound;
    private final Set<Conn> allConns = ConcurrentHashMap.newKeySet();
    private final AtomicInteger connectCount = new AtomicInteger();
    private volatile boolean closed;

    /** TLS 模式（ALPN h2）；{@code sslContext == null} → 明文 h2c prior-knowledge。 */
    public H2TlsClient(String host, int port, SSLContext sslContext) {
        this(host, port, sslContext, poolSize());
    }

    /** 指定连接池大小的构造（测试/基准用）。 */
    public H2TlsClient(String host, int port, SSLContext sslContext, int poolSize) {
        this.host = host;
        this.port = port;
        this.sslContext = sslContext;
        this.tls = sslContext != null;
        this.authority = host + ":" + port;
        int n = Math.max(1, poolSize);
        this.slots = new AtomicReferenceArray<>(n);
        this.slotLocks = new Object[n];
        for (int i = 0; i < n; i++) this.slotLocks[i] = new Object();
        final AtomicInteger next = new AtomicInteger();
        this.bound = ThreadLocal.withInitial(() -> Math.floorMod(next.getAndIncrement(), n));
    }

    /** 从 baseUri（{@code http://host:port} / {@code https://host:port}）构造。 */
    public H2TlsClient(String baseUri, SSLContext sslContext) {
        this(baseUri, sslContext, poolSize());
    }

    public H2TlsClient(String baseUri, SSLContext sslContext, int poolSize) {
        String u = baseUri;
        boolean t;
        if (u.startsWith("https://")) { t = true; u = u.substring(8); }
        else if (u.startsWith("http://")) { t = false; u = u.substring(7); }
        else { t = sslContext != null; }
        int slash = u.indexOf('/');
        if (slash >= 0) u = u.substring(0, slash);
        int colon = u.lastIndexOf(':');
        this.host = colon > 0 ? u.substring(0, colon) : u;
        this.port = colon > 0 ? Integer.parseInt(u.substring(colon + 1)) : (t ? 443 : 80);
        this.sslContext = sslContext;
        this.tls = t;
        this.authority = host + ":" + port;
        int n = Math.max(1, poolSize);
        this.slots = new AtomicReferenceArray<>(n);
        this.slotLocks = new Object[n];
        for (int i = 0; i < n; i++) this.slotLocks[i] = new Object();
        final AtomicInteger next = new AtomicInteger();
        this.bound = ThreadLocal.withInitial(() -> Math.floorMod(next.getAndIncrement(), n));
    }

    /** 连接池大小：{@code -Ddubbox.h2.pool} 优先，其次 {@code -Ddubbox.http.pool}，默认 4（与 JDK 客户端同口径）。 */
    public static int poolSize() {
        int n = Integer.getInteger("dubbox.h2.pool", Integer.getInteger("dubbox.http.pool", 4));
        return Math.max(1, n);
    }

    public int connectCount() { return connectCount.get(); }

    /** 当前存活的连接数（诊断/测试用）。 */
    public int liveConnections() {
        int n = 0;
        for (int i = 0; i < slots.length(); i++) {
            Conn c = slots.get(i);
            if (c != null && c.alive) n++;
        }
        return n;
    }

    /** 发送一次 unary 请求并等待响应；{@code deadlineMs <= 0} 时用默认 10s 超时。 */
    public RawResponse send(dev.dubbox.core.Request request, long deadlineMs)
            throws IOException, InterruptedException {
        if (closed) throw new IOException("client closed");
        Conn c = ensureConn();
        int sid = c.nextStream.getAndAdd(2);
        Pending p = new Pending();
        synchronized (c.lock) {
            p.sendWindow = c.peerInitialWindow;
        }
        c.pending.put(sid, p);
        try {
            sendRequest(c, sid, request, p.sendWindow, deadlineMs);
        } catch (IOException e) {
            c.pending.remove(sid);
            throw e;
        }
        long waitMs = deadlineMs > 0 ? Math.max(1, deadlineMs - System.currentTimeMillis()) : DEFAULT_TIMEOUT_MS;
        try {
            return p.future.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (c.pending.remove(sid, p)) {
                resetStream(c, sid);
                throw new SocketTimeoutException("timed out waiting for response on stream " + sid);
            }
            // 已被读线程完成（超时与完成竞态）
            try {
                return p.future.get(1, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                throw new SocketTimeoutException("timed out waiting for response on stream " + sid);
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException("h2 call failed: " + cause, cause);
        } catch (InterruptedException e) {
            if (c.pending.remove(sid, p)) resetStream(c, sid);
            throw e;
        }
    }

    // ================= 连接池 =================

    /**
     * 预建连接池中的全部连接（主题 15 残余：bench-host 10 ms netem 下 concurrent8 首次用到池中
     * 其他槽位时才建连，TLS 握手落在测量窗口内造成 60–76 ms p99 尖刺）。best-effort：
     * 任一槽位建连失败不抛出（保留懒建连语义），返回成功建立的连接数。
     */
    public int preConnect() {
        int ok = 0;
        for (int i = 0; i < slots.length(); i++) {
            Conn c = slots.get(i);
            if (c != null && c.alive) { ok++; continue; }
            synchronized (slotLocks[i]) {
                c = slots.get(i);
                if (c == null || !c.alive) {
                    if (closed) return ok;
                    try {
                        c = connect();
                        slots.set(i, c);
                    } catch (IOException e) {
                        continue;
                    }
                }
                if (c.alive) ok++;
            }
        }
        return ok;
    }

    private Conn ensureConn() throws IOException {
        if (closed) throw new IOException("client closed");
        int i = bound.get();
        Conn c = slots.get(i);
        if (c != null && c.alive) return c;
        synchronized (slotLocks[i]) {
            c = slots.get(i);
            if (c != null && c.alive) return c;
            if (closed) throw new IOException("client closed");
            c = connect();
            slots.set(i, c);
            return c;
        }
    }

    private Conn connect() throws IOException {
        Socket s;
        if (tls) {
            SSLSocketFactory f = sslContext.getSocketFactory();
            SSLSocket ssl = (SSLSocket) f.createSocket();
            ssl.connect(new InetSocketAddress(host, port), 5000);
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
        writePreface(nc);
        allConns.add(nc);
        connectCount.incrementAndGet();
        Thread t = new Thread(() -> readLoop(nc), "dubbox-h2-client-reader");
        t.setDaemon(true);
        t.start();
        return nc;
    }

    private void writePreface(Conn c) throws IOException {
        synchronized (c.lock) {
            c.out.write(PREFACE);
            // SETTINGS: HEADER_TABLE_SIZE=4096, INITIAL_WINDOW_SIZE=1 GiB（与 GrpcH2Client 同口径）
            byte[] settings = {
                    0x00, 0x01, 0x00, 0x00, 0x10, 0x00,
                    0x00, 0x04,
                    (byte) (RECV_CONN_WINDOW >>> 24), (byte) (RECV_CONN_WINDOW >>> 16),
                    (byte) (RECV_CONN_WINDOW >>> 8), (byte) RECV_CONN_WINDOW};
            writeFrameLocked(c, 0x04, 0x00, 0, settings, 0, settings.length);
            // 连接级接收窗口扩到 1 GiB（默认 65535）
            int inc = RECV_CONN_WINDOW - INITIAL_WINDOW;
            byte[] w = {(byte) (inc >>> 24), (byte) (inc >>> 16), (byte) (inc >>> 8), (byte) inc};
            writeFrameLocked(c, 0x08, 0x00, 0, w, 0, 4);
            c.out.flush();
        }
    }

    // ================= 发送 =================

    private void sendRequest(Conn c, int sid, dev.dubbox.core.Request req, int initialStreamWindow,
                             long deadlineMs) throws IOException, InterruptedException {
        byte[] headers = encodeHeaders(req);
        byte[] body = req.body() == null ? EMPTY : req.body();
        int total = body.length;
        synchronized (c.lock) {
            if (!c.alive) throw new IOException("connection closed");
            if (total == 0) {
                // 小请求合并：HEADERS + 空 DATA(END_STREAM) 一次写（一次 TLS record）
                int cap = 9 + headers.length + 9;
                byte[] buf = new byte[cap];
                int p = frameHeader(buf, 0, 0x01, 0x04, sid, headers.length);
                System.arraycopy(headers, 0, buf, p, headers.length);
                p += headers.length;
                p = frameHeader(buf, p, 0x00, 0x01, sid, 0);
                c.out.write(buf, 0, p);
                c.out.flush();
                return;
            }
            if (total <= MAX_FRAME) {
                // 单帧请求：整包一次写
                int cap = 9 + headers.length + 9 + total;
                byte[] buf = new byte[cap];
                int p = frameHeader(buf, 0, 0x01, 0x04, sid, headers.length);
                System.arraycopy(headers, 0, buf, p, headers.length);
                p += headers.length;
                p = frameHeader(buf, p, 0x00, 0x01, sid, total);
                System.arraycopy(body, 0, buf, p, total);
                p += total;
                c.out.write(buf, 0, p);
                c.out.flush();
                return;
            }
            // 大请求：HEADERS 先发，DATA 按连接/流窗口分片
            writeFrameLocked(c, 0x01, 0x04, sid, headers, 0, headers.length);
            int off = 0;
            while (off < total) {
                int avail = Math.min(c.connSendWindow, streamWindow(c, sid, initialStreamWindow));
                if (avail <= 0) {
                    c.out.flush(); // 先把已写数据推给对端，否则对端无数据可消费→永不补窗
                    waitWindow(c, deadlineMs);
                    continue;
                }
                int n = Math.min(MAX_FRAME, Math.min(total - off, avail));
                boolean last = off + n == total;
                writeFrameLocked(c, 0x00, last ? 0x01 : 0x00, sid, body, off, n);
                c.connSendWindow -= n;
                Pending p = c.pending.get(sid);
                if (p != null) p.sendWindow -= n;
                off += n;
            }
            c.out.flush();
        }
    }

    /** 取该流当前发送窗口（记录在 Pending 上，SETTINGS 变更时由读线程调整）。 */
    private int streamWindow(Conn c, int sid, int fallback) {
        Pending p = c.pending.get(sid);
        return p == null ? fallback : p.sendWindow;
    }

    private void waitWindow(Conn c, long deadlineMs) throws IOException, InterruptedException {
        long remain = deadlineMs <= 0 ? DEFAULT_TIMEOUT_MS : deadlineMs - System.currentTimeMillis();
        if (remain <= 0) throw new SocketTimeoutException("deadline exceeded waiting for send window");
        try {
            c.lock.wait(Math.min(remain, 20));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        if (!c.alive) throw new IOException("connection closed");
    }

    private void resetStream(Conn c, int sid) {
        synchronized (c.lock) {
            if (!c.alive) return;
            try {
                byte[] rst = new byte[]{0, 0, 0, 8}; // CANCEL
                writeFrameLocked(c, 0x03, 0x00, sid, rst, 0, 4);
                c.out.flush();
            } catch (IOException ignored) {
            }
        }
    }

    private byte[] encodeHeaders(dev.dubbox.core.Request req) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(256);
        literal(o, ":method", "POST");
        literal(o, ":scheme", tls ? "https" : "http");
        literal(o, ":authority", authority);
        literal(o, ":path", req.method() == null ? "/" : (req.method().startsWith("/") ? req.method() : "/" + req.method()));
        literal(o, "content-type", "application/dubbox+proto");
        if (req.headers() != null) {
            for (Map.Entry<String, String> e : req.headers().entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || v == null) continue;
                if (k.startsWith(":")) continue; // 伪头由上面统一生成
                literal(o, k, v);
            }
        }
        return o.toByteArray();
    }

    private static void literal(ByteArrayOutputStream o, String name, String value) {
        byte[] n = name.getBytes(StandardCharsets.US_ASCII);
        byte[] v = value.getBytes(StandardCharsets.US_ASCII);
        o.write(0x00); // literal without indexing, new name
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

    private static int frameHeader(byte[] b, int p, int type, int flags, int sid, int len) {
        b[p] = (byte) (len >>> 16);
        b[p + 1] = (byte) (len >>> 8);
        b[p + 2] = (byte) len;
        b[p + 3] = (byte) type;
        b[p + 4] = (byte) flags;
        b[p + 5] = (byte) ((sid >>> 24) & 0x7F);
        b[p + 6] = (byte) (sid >>> 16);
        b[p + 7] = (byte) (sid >>> 8);
        b[p + 8] = (byte) sid;
        return p + 9;
    }

    private static void writeFrameLocked(Conn c, int type, int flags, int sid, byte[] payload, int off, int len)
            throws IOException {
        byte[] h = new byte[9];
        frameHeader(h, 0, type, flags, sid, len);
        c.out.write(h);
        if (len > 0) c.out.write(payload, off, len);
    }

    // ================= 接收 =================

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
                byte[] payload = len == 0 ? EMPTY : new byte[len];
                if (len > 0 && !readFully(c.in, payload, len)) break;
                switch (type) {
                    case 0x01 -> onHeaders(c, sid, flags, payload);
                    case 0x00 -> onData(c, sid, flags, payload);
                    case 0x03 -> onReset(c, sid, payload);
                    case 0x04 -> onSettings(c, flags, payload);
                    case 0x06 -> onPing(c, flags, payload);
                    case 0x07 -> { onGoaway(c); return; }
                    case 0x08 -> onWindowUpdate(c, sid, payload);
                    default -> { }
                }
            }
            failure = new IOException("connection closed by peer");
        } catch (IOException e) {
            failure = e;
        } catch (RuntimeException e) {
            // 解析/协议异常（HPACK 解码失败、帧长度异常等）：转为受控 IOException 并失败关闭，
            // 不得让读线程带着未捕获异常静默退出（否则在途流 future 永不完成→调用方只能等超时）
            failure = new IOException("h2 protocol error: " + e.getMessage(), e);
        } finally {
            c.alive = false;
            try { c.socket.close(); } catch (IOException ignored) { }
            IOException f = failure == null ? new IOException("connection closed") : failure;
            for (Integer id : c.pending.keySet()) {
                Pending p = c.pending.remove(id);
                if (p != null) p.future.completeExceptionally(f);
            }
            synchronized (c.lock) {
                c.lock.notifyAll();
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
        Map<String, String> h;
        try {
            h = c.hpack.decode(payload, off, Math.max(0, end - off));
        } catch (RuntimeException e) {
            throw new RuntimeException("header decode failed: " + e.getMessage(), e);
        }
        Pending p = c.pending.get(sid);
        if (p == null) return;
        p.headers.putAll(h);
        String st = h.get(":status");
        if (st != null) {
            try { p.httpStatus = Integer.parseInt(st); } catch (NumberFormatException ignored) { }
        }
        if ((flags & 0x01) != 0) complete(c, sid, p);
    }

    private void onData(Conn c, int sid, int flags, byte[] payload) {
        int off = 0;
        int len = payload.length;
        if ((flags & 0x08) != 0) { // PADDED
            int pad = payload[len - 1] & 0xFF;
            off = 1;
            len -= 1 + pad;
        }
        Pending p = c.pending.get(sid);
        if (p != null && len > 0) p.append(payload, off, len);
        // 连接级接收窗口补充（流级已宣告 1 GiB）
        c.recvSinceUpdate += payload.length;
        if (c.recvSinceUpdate >= CONN_REPLENISH_BATCH) {
            int inc = (int) c.recvSinceUpdate;
            c.recvSinceUpdate = 0;
            byte[] w = new byte[]{(byte) ((inc >>> 24) & 0x7F), (byte) (inc >>> 16), (byte) (inc >>> 8), (byte) inc};
            synchronized (c.lock) {
                if (c.alive) {
                    try {
                        writeFrameLocked(c, 0x08, 0x00, 0, w, 0, 4);
                        c.out.flush();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        if ((flags & 0x01) != 0 && p != null) complete(c, sid, p);
    }

    private void onReset(Conn c, int sid, byte[] payload) {
        Pending p = c.pending.remove(sid);
        if (p != null) {
            String reason = payload.length >= 4
                    ? "error_code=" + (((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16)
                    | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF))
                    : "";
            p.future.completeExceptionally(new IOException("stream reset by peer " + reason));
        }
    }

    private void onSettings(Conn c, int flags, byte[] payload) {
        if ((flags & 0x01) != 0) return; // ACK
        synchronized (c.lock) {
            for (int off = 0; off + 6 <= payload.length; off += 6) {
                int id = ((payload[off] & 0xFF) << 8) | (payload[off + 1] & 0xFF);
                int val = ((payload[off + 2] & 0xFF) << 24) | ((payload[off + 3] & 0xFF) << 16)
                        | ((payload[off + 4] & 0xFF) << 8) | (payload[off + 5] & 0xFF);
                if (id == 0x04) { // SETTINGS_INITIAL_WINDOW_SIZE：增量作用于所有在途流
                    int delta = val - c.peerInitialWindow;
                    c.peerInitialWindow = val;
                    for (Pending p : c.pending.values()) p.sendWindow += delta;
                }
            }
            try {
                writeFrameLocked(c, 0x04, 0x01, 0, EMPTY, 0, 0); // ACK
                c.out.flush();
            } catch (IOException ignored) {
            }
            c.lock.notifyAll();
        }
    }

    private void onPing(Conn c, int flags, byte[] payload) {
        if ((flags & 0x01) != 0) return;
        synchronized (c.lock) {
            try {
                writeFrameLocked(c, 0x06, 0x01, 0, payload, 0, payload.length);
                c.out.flush();
            } catch (IOException ignored) {
            }
        }
    }

    private void onGoaway(Conn c) {
        c.alive = false;
        IOException e = new IOException("GOAWAY from peer");
        for (Integer id : c.pending.keySet()) {
            Pending p = c.pending.remove(id);
            if (p != null) p.future.completeExceptionally(e);
        }
    }

    private void onWindowUpdate(Conn c, int sid, byte[] payload) {
        if (payload.length < 4) return;
        int inc = ((payload[0] & 0x7F) << 24) | ((payload[1] & 0xFF) << 16)
                | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
        if (inc <= 0) return;
        synchronized (c.lock) {
            if (sid == 0) {
                c.connSendWindow += inc;
            } else {
                Pending p = c.pending.get(sid);
                if (p != null) p.sendWindow += inc;
            }
            c.lock.notifyAll();
        }
    }

    private void complete(Conn c, int sid, Pending p) {
        c.pending.remove(sid, p);
        p.future.complete(new RawResponse(p.httpStatus, p.headers, p.bodyBytes()));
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
        for (Conn c : allConns) {
            c.alive = false;
            try { c.socket.close(); } catch (IOException ignored) { }
        }
        allConns.clear();
    }

    private final class Conn {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        final Hpack hpack = new Hpack();
        final Object lock = new Object();
        final ConcurrentHashMap<Integer, Pending> pending = new ConcurrentHashMap<>();
        final AtomicInteger nextStream = new AtomicInteger(1);
        volatile boolean alive = true;
        int connSendWindow = INITIAL_WINDOW;
        int peerInitialWindow = INITIAL_WINDOW;
        long recvSinceUpdate;

        Conn(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
            this.out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
        }
    }

    private static final class Pending {
        final CompletableFuture<RawResponse> future = new CompletableFuture<>();
        final Map<String, String> headers = new LinkedHashMap<>();
        byte[] body;      // 首帧 DATA 按 content-length 预分配
        int bodyLen;
        int bodyDeclared = -1;
        int httpStatus = 200;
        int sendWindow = INITIAL_WINDOW;

        void append(byte[] src, int off, int len) {
            if (body == null) {
                int declared = -1;
                String cl = headers.get("content-length");
                if (cl != null) {
                    try { declared = Integer.parseInt(cl.trim()); } catch (NumberFormatException ignored) { }
                }
                bodyDeclared = declared;
                body = new byte[declared > 0 ? declared : 256];
            }
            if (bodyLen + len > body.length) {
                int cap = Math.max(bodyLen + len, body.length * 2);
                body = java.util.Arrays.copyOf(body, cap);
            }
            System.arraycopy(src, off, body, bodyLen, len);
            bodyLen += len;
        }

        byte[] bodyBytes() {
            if (body == null) return EMPTY;
            return bodyLen == body.length ? body : java.util.Arrays.copyOf(body, bodyLen);
        }
    }
}
