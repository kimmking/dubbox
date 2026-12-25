package dev.dubbox.transport;

import dev.dubbox.core.ClientStream;
import dev.dubbox.core.DubboxException;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Java 客户端流式传输（HTTP/2 + HPACK 字面量编码 + gRPC 消息帧，h2c 与 TLS/h2 均支持）：
 * 与 Go/TS 的 {@code ClientStream} 语义对等，支持 client-stream、server-stream 与 full-duplex，
 * 单连接独立一条流，send 受连接/流级发送窗口约束，recv 逐条返回响应消息。
 *
 * <p>设计口径：复用 {@link Hpack} 解码器与 {@link HttpClientTransport#wireError} 错误模型；
 * 请求头只用 HPACK 字面量（不索引、新名字），不维护动态表，因此不需要编码器状态。</p>
 */
final class H2ClientStream implements ClientStream {
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_FRAME = 16384;
    private static final int INITIAL_WINDOW = 1 << 20;
    private static final int STREAM_ID = 1;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    private final Hpack hpack = new Hpack(4096);
    private final Map<String, String> headers = new LinkedHashMap<>();
    private final ArrayDeque<byte[]> messages = new ArrayDeque<>();
    private final long deadlineMs;
    private final Thread reader;

    private volatile boolean headerReady;
    private volatile boolean finished;
    private volatile boolean cancelled;
    private volatile IOException failure;
    private volatile int connSendWindow = 65535;
    private volatile int streamSendWindow = 65535;
    private int peerInitialWindow = 65535;
    private int recvSinceUpdate;
    private byte[] parseBuf = new byte[5];
    private int parseLen;
    private byte[] curMsg;
    private int curLen;

    H2ClientStream(String baseUri, javax.net.ssl.SSLContext sslContext, String method,
                   Map<String, String> callHeaders) throws DubboxException {
        try {
            HttpClientTransport.validateHeaderValues(callHeaders);
        } catch (IllegalArgumentException e) {
            throw DubboxException.of("DUBBOX_INTERNAL", "invalid_argument", 3, 400, false, 0,
                    e.getMessage(), Map.of());
        }
        String path = method.startsWith("/") ? method : "/" + method;
        String dl = callHeaders.get("dubbox-deadline");
        long dlMs = 0;
        if (dl != null) {
            try { dlMs = Long.parseLong(dl); } catch (NumberFormatException ignored) { }
        }
        this.deadlineMs = dlMs;
        try {
            String url = baseUri.startsWith("https://") ? baseUri.substring(8)
                    : baseUri.startsWith("http://") ? baseUri.substring(7) : baseUri;
            int colon = url.lastIndexOf(':');
            String host = colon > 0 ? url.substring(0, colon) : url;
            int port = colon > 0 ? Integer.parseInt(url.substring(colon + 1)) : (sslContext != null ? 443 : 80);
            if (sslContext != null) {
                SSLSocketFactory f = sslContext.getSocketFactory();
                SSLSocket ssl = (SSLSocket) f.createSocket(host, port);
                ssl.setTcpNoDelay(true);
                SSLParameters p = ssl.getSSLParameters();
                p.setProtocols(new String[]{"TLSv1.3"});
                p.setApplicationProtocols(new String[]{"h2"});
                ssl.setSSLParameters(p);
                ssl.startHandshake();
                socket = ssl;
            } else {
                socket = new Socket(host, port);
                socket.setTcpNoDelay(true);
            }
            in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
            out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
            synchronized (writeLock) {
                out.write(PREFACE);
                writeFrameLocked(0x04, 0x00, 0, settings(), 0, 12);
                byte[] w = new byte[4];
                int inc = INITIAL_WINDOW - 65535;
                w[0] = (byte) (inc >>> 24); w[1] = (byte) (inc >>> 16);
                w[2] = (byte) (inc >>> 8); w[3] = (byte) inc;
                writeFrameLocked(0x08, 0x00, 0, w, 0, 4);
                out.write(requestHeaders(path, callHeaders));
                out.flush();
            }
            reader = new Thread(this::readLoop, "dubbox-client-stream-reader");
            reader.setDaemon(true);
            reader.start();
        } catch (IOException e) {
            throw DubboxException.unavailable(method);
        }
    }

    private static byte[] settings() {
        return new byte[]{
                0x00, 0x01, 0x00, 0x00, 0x10, 0x00, // SETTINGS_HEADER_TABLE_SIZE = 4096
                0x00, 0x04, 0x00, 0x10, 0x00, 0x00  // SETTINGS_INITIAL_WINDOW_SIZE = 1 MiB
        };
    }

    private static byte[] requestHeaders(String path, Map<String, String> callHeaders) {
        ByteArrayOutputStream block = new ByteArrayOutputStream(256);
        literal(block, ":method", "POST");
        literal(block, ":scheme", "http");
        literal(block, ":authority", "localhost");
        literal(block, ":path", path);
        literal(block, "content-type", callHeaders.getOrDefault("content-type", "application/dubbox+proto"));
        literal(block, "te", "trailers");
        for (Map.Entry<String, String> e : callHeaders.entrySet()) {
            String k = e.getKey();
            if (!k.startsWith(":") && !k.equals("content-type") && !k.equals("te")) {
                literal(block, k, e.getValue());
            }
        }
        byte[] hb = block.toByteArray();
        byte[] frame = new byte[9 + hb.length];
        int len = hb.length;
        frame[0] = (byte) (len >>> 16); frame[1] = (byte) (len >>> 8); frame[2] = (byte) len;
        frame[3] = 0x01; frame[4] = 0x04; // HEADERS + END_HEADERS（非 END_STREAM）
        frame[5] = 0; frame[6] = 0; frame[7] = 0; frame[8] = STREAM_ID;
        System.arraycopy(hb, 0, frame, 9, hb.length);
        return frame;
    }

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

    private void writeFrameLocked(int type, int flags, int streamId, byte[] p, int off, int len)
            throws IOException {
        byte[] h = new byte[9];
        h[0] = (byte) (len >>> 16); h[1] = (byte) (len >>> 8); h[2] = (byte) len;
        h[3] = (byte) type; h[4] = (byte) flags;
        h[5] = (byte) ((streamId >>> 24) & 0x7F); h[6] = (byte) (streamId >>> 16);
        h[7] = (byte) (streamId >>> 8); h[8] = (byte) streamId;
        out.write(h);
        if (len > 0) out.write(p, off, len);
    }

    @Override
    public void send(byte[] message) throws DubboxException {
        int total = 5 + message.length;
        byte[] framed = new byte[total];
        framed[1] = (byte) (message.length >>> 24);
        framed[2] = (byte) (message.length >>> 16);
        framed[3] = (byte) (message.length >>> 8);
        framed[4] = (byte) message.length;
        System.arraycopy(message, 0, framed, 5, message.length);
        writeData(framed, false);
    }

    @Override
    public void closeSend() throws DubboxException {
        writeData(new byte[0], true);
    }

    private void writeData(byte[] data, boolean endStream) throws DubboxException {
        if (cancelled) throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                "Stream cancelled.", Map.of());
        int total = data.length;
        int off = 0;
        synchronized (writeLock) {
            do {
                int n = Math.min(MAX_FRAME, total - off);
                boolean last = endStream && off + n == total;
                while (connSendWindow < n || streamSendWindow < n) {
                    if (cancelled || failure != null || finished) {
                        throw DubboxException.unavailable("stream");
                    }
                    try { writeLock.wait(50); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                                "Call interrupted.", Map.of());
                    }
                }
                try {
                    writeFrameLocked(0x00, last ? 0x01 : 0x00, STREAM_ID, data, off, n);
                    out.flush();
                } catch (IOException e) {
                    throw DubboxException.unavailable("stream");
                }
                connSendWindow -= n;
                streamSendWindow -= n;
                off += n;
            } while (off < total);
        }
    }

    @Override
    public byte[] recv() throws DubboxException {
        long waitEnd = deadlineMs > 0 ? Math.min(deadlineMs, System.currentTimeMillis() + 600_000)
                : Long.MAX_VALUE;
        synchronized (this) {
            while (true) {
                if (!messages.isEmpty()) return messages.poll();
                if (failure != null) throw DubboxException.unavailable("stream");
                if (cancelled) throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                        "Stream cancelled.", Map.of());
                if (finished) {
                    int grpcCode = HttpClientTransport.parseGrpcStatus(headers.get("grpc-status"));
                    if (grpcCode != 0) throw HttpClientTransport.wireError(grpcCode, headers);
                    return null;
                }
                long remain = waitEnd - System.currentTimeMillis();
                if (remain <= 0) throw DubboxException.deadlineExpired(deadlineMs);
                try { wait(Math.min(remain, 100)); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                            "Call interrupted.", Map.of());
                }
            }
        }
    }

    @Override
    public Map<String, String> responseHeaders() throws DubboxException {
        synchronized (this) {
            while (!headerReady && !finished && failure == null && !cancelled) {
                try { wait(100); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                            "Call interrupted.", Map.of());
                }
            }
            return Map.copyOf(headers);
        }
    }

    @Override
    public void cancel() {
        if (cancelled) return;
        cancelled = true;
        synchronized (writeLock) {
                try {
                    byte[] rst = new byte[]{0, 0, 0, 8}; // CANCEL
                    writeFrameLocked(0x03, 0x00, STREAM_ID, rst, 0, 4);
                    out.flush();
                    Thread.sleep(30); // 给读线程发出 RST 的时间，避免 socket.close() 产生的 TCP RST 丢帧
                } catch (IOException | InterruptedException ignored) {
                }
                try { socket.close(); } catch (IOException ignored) { }
            writeLock.notifyAll();
        }
        synchronized (this) { notifyAll(); }
    }

    @Override
    public void close() {
        cancel();
        reader.interrupt();
    }

    private void readLoop() {
        IOException err = null;
        try {
            byte[] fh = new byte[9];
            while (readFully(in, fh, 9)) {
                int len = ((fh[0] & 0xFF) << 16) | ((fh[1] & 0xFF) << 8) | (fh[2] & 0xFF);
                int type = fh[3] & 0xFF;
                int flags = fh[4] & 0xFF;
                int sid = ((fh[5] & 0x7F) << 24) | ((fh[6] & 0xFF) << 16)
                        | ((fh[7] & 0xFF) << 8) | (fh[8] & 0xFF);
                byte[] payload = len == 0 ? new byte[0] : new byte[len];
                if (len > 0 && !readFully(in, payload, len)) break;
                switch (type) {
                    case 0x01 -> onHeaders(flags, payload);
                    case 0x00 -> onData(flags, payload);
                    case 0x04 -> {
                        if ((flags & 0x01) == 0) {
                            synchronized (writeLock) {
                                for (int off = 0; off + 6 <= len; off += 6) {
                                    int id = ((payload[off] & 0xFF) << 8) | (payload[off + 1] & 0xFF);
                                    int val = ((payload[off + 2] & 0xFF) << 24) | ((payload[off + 3] & 0xFF) << 16)
                                            | ((payload[off + 4] & 0xFF) << 8) | (payload[off + 5] & 0xFF);
                                    if (id == 0x04 && sid == 0) {
                                        int delta = val - peerInitialWindow;
                                        peerInitialWindow = val;
                                        streamSendWindow += delta;
                                    }
                                }
                                try {
                                    writeFrameLocked(0x04, 0x01, 0, new byte[0], 0, 0);
                                    out.flush();
                                } catch (IOException ignored) { }
                                writeLock.notifyAll();
                            }
                        }
                    }
                    case 0x08 -> {
                        if (len >= 4) {
                            int inc = ((payload[0] & 0x7F) << 24) | ((payload[1] & 0xFF) << 16)
                                    | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
                            synchronized (writeLock) {
                                if (sid == 0) connSendWindow += inc;
                                else if (sid == STREAM_ID) streamSendWindow += inc;
                                writeLock.notifyAll();
                            }
                        }
                    }
                    case 0x06 -> {
                        if ((flags & 0x01) == 0) {
                            synchronized (writeLock) {
                                try {
                                    writeFrameLocked(0x06, 0x01, 0, payload, 0, len);
                                    out.flush();
                                } catch (IOException ignored) { }
                            }
                        }
                    }
                    case 0x03 -> { err = new IOException("stream reset: " + sid); return; }
                    case 0x07 -> { err = new IOException("GOAWAY from peer"); return; }
                    default -> { }
                }
            }
            err = new IOException("connection closed by peer");
        } catch (IOException e) {
            err = e;
        } finally {
            failure = err;
            synchronized (writeLock) { writeLock.notifyAll(); }
            synchronized (this) { notifyAll(); }
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private void onHeaders(int flags, byte[] payload) {
        int off = 0, end = payload.length;
        if ((flags & 0x08) != 0) { int pad = payload[end - 1] & 0xFF; off = 1; end -= pad; }
        if ((flags & 0x20) != 0) off += 5;
        Map<String, String> h = hpack.decode(payload, off, Math.max(0, end - off));
        synchronized (this) {
            h.forEach((k, v) -> headers.put(k.toLowerCase(java.util.Locale.ROOT), v));
            headerReady = true;
            if ((flags & 0x01) != 0) finish();
            notifyAll();
        }
    }

    private void onData(int flags, byte[] payload) throws IOException {
        int off = 0, end = payload.length;
        if ((flags & 0x08) != 0) { int pad = payload[end - 1] & 0xFF; off = 1; end -= 1 + pad; }
        synchronized (this) {
            int p = off;
            while (p < end) {
                if (curMsg == null) {
                    int need = Math.min(5 - parseLen, end - p);
                    System.arraycopy(payload, p, parseBuf, parseLen, need);
                    parseLen += need;
                    p += need;
                    if (parseLen == 5) {
                        int mlen = ((parseBuf[1] & 0xFF) << 24) | ((parseBuf[2] & 0xFF) << 16)
                                | ((parseBuf[3] & 0xFF) << 8) | (parseBuf[4] & 0xFF);
                        parseLen = 0;
                        if (mlen < 0 || mlen > (4 << 20)) { finish(); return; }
                        if (mlen == 0) messages.add(new byte[0]);
                        else { curMsg = new byte[mlen]; curLen = 0; }
                    }
                } else {
                    int take = Math.min(curMsg.length - curLen, end - p);
                    System.arraycopy(payload, p, curMsg, curLen, take);
                    curLen += take;
                    p += take;
                    if (curLen == curMsg.length) {
                        messages.add(curMsg);
                        curMsg = null;
                    }
                }
            }
            recvSinceUpdate += payload.length;
            if (recvSinceUpdate >= 65535) {
                int inc = recvSinceUpdate;
                recvSinceUpdate = 0;
                byte[] w = new byte[]{(byte) ((inc >>> 24) & 0x7F), (byte) (inc >>> 16),
                        (byte) (inc >>> 8), (byte) inc};
                synchronized (writeLock) {
                    writeFrameLocked(0x08, 0, 0, w, 0, 4);
                    out.flush();
                }
            }
            if ((flags & 0x01) != 0) finish();
            notifyAll();
        }
    }

    private void finish() {
        finished = true;
        headerReady = true;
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
}
