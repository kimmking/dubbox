package dev.dubbox.transport;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 测试用最小 HTTP/2 客户端（明文 prior-knowledge）：直接控制 SETTINGS_INITIAL_WINDOW_SIZE、
 * 连接/流级 WINDOW_UPDATE 与 RST_STREAM，并记录服务端发来的每一帧 DATA 长度与流内字节，
 * 用于验证发送流控记账、多路复用公平轮转、取消/截止时间语义。
 *
 * <p>请求头用 HPACK 字面量（不索引、新名字）编码，不维护动态表；服务端响应头只用静态表/字面量，
 * 因此复用 {@link Hpack} 解码器即可。</p>
 */
final class RawH2Client implements AutoCloseable {
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Hpack hpack = new Hpack();
    private final Thread reader;
    private volatile boolean closed;

    // 读线程写入、测试线程读取（全部在 this 监视器下）
    private final Map<Integer, ByteArrayOutputStream> bodies = new LinkedHashMap<>();
    private final Map<Integer, List<Map<String, String>>> headerBlocks = new LinkedHashMap<>();
    private final Map<Integer, List<Integer>> dataFrameLens = new LinkedHashMap<>();
    private final Map<Integer, Boolean> endStream = new LinkedHashMap<>();
    private final Map<Integer, Integer> windowUpdates = new LinkedHashMap<>();
    private final Map<Integer, Integer> resets = new LinkedHashMap<>();
    private final List<Integer> connWindowUpdates = new ArrayList<>();
    private final List<String> dataOrder = new ArrayList<>();
    private final Map<Integer, Integer> serverSettings = new LinkedHashMap<>();
    private int totalDataBytes;
    private boolean goawaySeen;
    private int goawayCode = -1;
    private int goawayLastStream = -1;
    private byte[] goawayDebug = new byte[0];

    RawH2Client(int port, int initialStreamWindow) throws IOException {
        this(port, initialStreamWindow, -1);
    }

    /**
     * @param initialStreamWindow 客户端宣告的 SETTINGS_INITIAL_WINDOW_SIZE
     * @param connWindowIncrement 若 >=0，连接建立后发送连接级 WINDOW_UPDATE（默认不改连接窗口 = 65535）
     */
    RawH2Client(int port, int initialStreamWindow, int connWindowIncrement) throws IOException {
        socket = new Socket("127.0.0.1", port);
        socket.setTcpNoDelay(true);
        in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
        out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
        synchronized (out) {
            out.write(PREFACE);
            if (initialStreamWindow >= 0) {
                byte[] p = new byte[6];
                p[0] = 0x00; p[1] = 0x04; // SETTINGS_INITIAL_WINDOW_SIZE
                p[2] = (byte) (initialStreamWindow >>> 24);
                p[3] = (byte) (initialStreamWindow >>> 16);
                p[4] = (byte) (initialStreamWindow >>> 8);
                p[5] = (byte) initialStreamWindow;
                writeFrame(0x04, 0x00, 0, p, 0, p.length);
            } else {
                writeFrame(0x04, 0x00, 0, new byte[0], 0, 0);
            }
            if (connWindowIncrement >= 0) {
                byte[] p = new byte[4];
                p[0] = (byte) (connWindowIncrement >>> 24);
                p[1] = (byte) (connWindowIncrement >>> 16);
                p[2] = (byte) (connWindowIncrement >>> 8);
                p[3] = (byte) connWindowIncrement;
                writeFrame(0x08, 0x00, 0, p, 0, 4);
            }
            out.flush();
        }
        reader = new Thread(this::readLoop, "raw-h2-client-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void writeFrame(int type, int flags, int streamId, byte[] payload, int off, int len) throws IOException {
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
        out.write(h);
        if (len > 0) out.write(payload, off, len);
    }

    private static void literal(ByteArrayOutputStream o, String name, String value) {
        byte[] n = name.getBytes(StandardCharsets.US_ASCII);
        byte[] v = value.getBytes(StandardCharsets.US_ASCII);
        o.write(0x00); // literal without indexing, new name
        o.write(n.length);
        o.write(n, 0, n.length);
        o.write(v.length);
        o.write(v, 0, v.length);
    }

    byte[] encodeHeaders(Map<String, String> headers) {
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        literal(block, ":method", "POST");
        literal(block, ":scheme", "http");
        literal(block, ":authority", "127.0.0.1");
        literal(block, ":path", headers.getOrDefault(":path", "/"));
        literal(block, "content-type", headers.getOrDefault("content-type", "application/dubbox+proto"));
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (!e.getKey().startsWith(":") && !e.getKey().equals("content-type")) {
                literal(block, e.getKey(), e.getValue());
            }
        }
        return block.toByteArray();
    }

    void sendHeaders(int streamId, Map<String, String> headers, boolean endStream) throws IOException {
        byte[] b = encodeHeaders(headers);
        synchronized (out) {
            writeFrame(0x01, 0x04 | (endStream ? 0x01 : 0x00), streamId, b, 0, b.length);
            out.flush();
        }
    }

    /** 发送任意帧（用于构造不合规/攻击序列：分片头、超大头列表、洪泛等）。 */
    void sendRawFrame(int type, int flags, int streamId, byte[] payload, int off, int len) throws IOException {
        synchronized (out) {
            writeFrame(type, flags, streamId, payload, off, len);
            out.flush();
        }
    }

    void sendData(int streamId, byte[] data, int off, int len, boolean endStream) throws IOException {
        synchronized (out) {
            writeFrame(0x00, endStream ? 0x01 : 0x00, streamId, data, off, len);
            out.flush();
        }
    }

    /** 某条流累计收到的流级 WINDOW_UPDATE 增量（未收到返回 0）。 */
    Integer windowUpdateFor(int streamId) {
        synchronized (this) {
            return windowUpdates.getOrDefault(streamId, 0);
        }
    }

    void sendWindowUpdate(int streamId, int inc) throws IOException {
        byte[] p = new byte[4];
        p[0] = (byte) ((inc >>> 24) & 0x7F);
        p[1] = (byte) (inc >>> 16);
        p[2] = (byte) (inc >>> 8);
        p[3] = (byte) inc;
        synchronized (out) {
            writeFrame(0x08, 0x00, streamId, p, 0, 4);
            out.flush();
        }
    }

    /** 动态修改对端 SETTINGS_INITIAL_WINDOW_SIZE（非 ACK），验证已打开流窗口按增量调整。 */
    void sendSettingsInitialWindow(int initialStreamWindow) throws IOException {
        byte[] p = new byte[6];
        p[0] = 0x00; p[1] = 0x04;
        p[2] = (byte) (initialStreamWindow >>> 24);
        p[3] = (byte) (initialStreamWindow >>> 16);
        p[4] = (byte) (initialStreamWindow >>> 8);
        p[5] = (byte) initialStreamWindow;
        synchronized (out) {
            writeFrame(0x04, 0x00, 0, p, 0, p.length);
            out.flush();
        }
    }

    synchronized List<String> dataOrder() {
        return new ArrayList<>(dataOrder);
    }

    void sendRst(int streamId, int errorCode) throws IOException {
        byte[] p = new byte[4];
        p[0] = (byte) (errorCode >>> 24);
        p[1] = (byte) (errorCode >>> 16);
        p[2] = (byte) (errorCode >>> 8);
        p[3] = (byte) errorCode;
        synchronized (out) {
            writeFrame(0x03, 0x00, streamId, p, 0, 4);
            out.flush();
        }
    }

    private void readLoop() {
        try {
            byte[] fh = new byte[9];
            while (true) {
                if (!readFully(fh, 9)) return;
                int len = ((fh[0] & 0xFF) << 16) | ((fh[1] & 0xFF) << 8) | (fh[2] & 0xFF);
                int type = fh[3] & 0xFF;
                int flags = fh[4] & 0xFF;
                int streamId = ((fh[5] & 0x7F) << 24) | ((fh[6] & 0xFF) << 16)
                        | ((fh[7] & 0xFF) << 8) | (fh[8] & 0xFF);
                byte[] payload = new byte[len];
                if (len > 0 && !readFully(payload, len)) return;
                switch (type) {
                    case 0x01 -> { // HEADERS
                        int off = (flags & 0x20) != 0 ? 5 : 0;
                        int end = len;
                        if ((flags & 0x08) != 0) {
                            int pad = payload[end - 1] & 0xFF;
                            off++;
                            end -= pad;
                        }
                        Map<String, String> h = hpack.decode(payload, off, end - off);
                        synchronized (this) {
                            headerBlocks.computeIfAbsent(streamId, k -> new ArrayList<>()).add(h);
                            if ((flags & 0x01) != 0) endStream.put(streamId, true);
                            notifyAll();
                        }
                    }
                    case 0x00 -> { // DATA
                        synchronized (this) {
                            bodies.computeIfAbsent(streamId, k -> new ByteArrayOutputStream()).write(payload, 0, len);
                            dataFrameLens.computeIfAbsent(streamId, k -> new ArrayList<>()).add(len);
                            dataOrder.add(streamId + ":" + len);
                            totalDataBytes += len;
                            if ((flags & 0x01) != 0) endStream.put(streamId, true);
                            notifyAll();
                        }
                    }
                    case 0x04 -> { // SETTINGS
                        if ((flags & 0x01) == 0) {
                            synchronized (this) {
                                for (int off = 0; off + 6 <= len; off += 6) {
                                    int id = ((payload[off] & 0xFF) << 8) | (payload[off + 1] & 0xFF);
                                    int val = ((payload[off + 2] & 0xFF) << 24) | ((payload[off + 3] & 0xFF) << 16)
                                            | ((payload[off + 4] & 0xFF) << 8) | (payload[off + 5] & 0xFF);
                                    serverSettings.put(id, val);
                                }
                                notifyAll();
                            }
                            synchronized (out) {
                                writeFrame(0x04, 0x01, 0, new byte[0], 0, 0);
                                out.flush();
                            }
                        }
                    }
                    case 0x06 -> { // PING
                        if ((flags & 0x01) == 0) {
                            synchronized (out) {
                                writeFrame(0x06, 0x01, 0, payload, 0, len);
                                out.flush();
                            }
                        }
                    }
                    case 0x08 -> { // WINDOW_UPDATE
                        int inc = ((payload[0] & 0x7F) << 24) | ((payload[1] & 0xFF) << 16)
                                | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
                        synchronized (this) {
                            if (streamId == 0) connWindowUpdates.add(inc);
                            else windowUpdates.merge(streamId, inc, Integer::sum);
                            notifyAll();
                        }
                    }
                    case 0x03 -> { // RST_STREAM
                        synchronized (this) {
                            resets.put(streamId, ((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16)
                                    | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF));
                            notifyAll();
                        }
                    }
                    case 0x07 -> { // GOAWAY
                        synchronized (this) {
                            goawaySeen = true;
                            goawayLastStream = ((payload[0] & 0x7F) << 24) | ((payload[1] & 0xFF) << 16)
                                    | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
                            goawayCode = ((payload[4] & 0xFF) << 24) | ((payload[5] & 0xFF) << 16)
                                    | ((payload[6] & 0xFF) << 8) | (payload[7] & 0xFF);
                            goawayDebug = len > 8 ? java.util.Arrays.copyOfRange(payload, 8, len) : new byte[0];
                            notifyAll();
                        }
                    }
                    default -> { }
                }
            }
        } catch (Exception e) {
            // 连接关闭/测试结束
        } finally {
            synchronized (this) {
                closed = true;
                notifyAll();
            }
        }
    }

    private boolean readFully(byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    synchronized boolean await(BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean()) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) return false;
            wait(remain);
        }
        return true;
    }

    synchronized int receivedBytes(int streamId) {
        ByteArrayOutputStream b = bodies.get(streamId);
        return b == null ? 0 : b.size();
    }

    synchronized byte[] body(int streamId) {
        ByteArrayOutputStream b = bodies.get(streamId);
        return b == null ? new byte[0] : b.toByteArray();
    }

    synchronized List<Integer> frameLengths(int streamId) {
        List<Integer> l = dataFrameLens.get(streamId);
        return l == null ? List.of() : new ArrayList<>(l);
    }

    synchronized boolean ended(int streamId) {
        return Boolean.TRUE.equals(endStream.get(streamId));
    }

    synchronized List<Map<String, String>> headerBlocks(int streamId) {
        List<Map<String, String>> l = headerBlocks.get(streamId);
        return l == null ? List.of() : new ArrayList<>(l);
    }

    synchronized Map<String, String> lastHeaders(int streamId) {
        List<Map<String, String>> l = headerBlocks.get(streamId);
        return l == null || l.isEmpty() ? Map.of() : l.get(l.size() - 1);
    }

    synchronized Integer resetCode(int streamId) {
        return resets.get(streamId);
    }

    synchronized int totalDataBytes() {
        return totalDataBytes;
    }

    synchronized boolean isClosed() {
        return closed;
    }

    synchronized Map<Integer, Integer> serverSettings() {
        return new LinkedHashMap<>(serverSettings);
    }

    synchronized boolean goawaySeen() {
        return goawaySeen;
    }

    synchronized int goawayCode() {
        return goawayCode;
    }

    synchronized int goawayLastStream() {
        return goawayLastStream;
    }

    synchronized String goawayDebug() {
        return new String(goawayDebug, StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
        socket.close();
        try {
            reader.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
