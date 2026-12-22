package dubbox.bench;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;

/**
 * NIO 事件循环版零依赖 HTTP/2 服务端（SocketChannel + SSLEngine，仅 JDK API）：
 * 单 Selector 线程管所有连接；读事件批量 unwrap → 逐帧处理 → 统一 wrap + write（内建批量 flush），
 * 与 Netty event loop 同构。信封校验、HPACK、1MiB 初始流窗口、连接级窗口攒批与阻塞版一致。
 *
 * 目的：验证 E2 观察项「8 路并发 p50/吞吐差距是阻塞 I/O 结构性」是否成立，
 * 并实测 NIO transport 的行数成本，为白皮书「是否追加 NIO 事件循环预算」提供数据。
 */
public final class NioH2Server {
    static final boolean DEBUG = System.getenv("DUBBOX_BENCH_DEBUG") != null;
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int CONN_WINDOW_STEP = 32 * 1024;
    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);
    private static final int MAX_RECORD = 17 * 1024; // 单 TLS 记录上限 16KiB + 余量

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        SSLContext ctx = Pem.context(args[1], args[2], args[3]);
        Selector sel = Selector.open();
        ServerSocketChannel ssc = ServerSocketChannel.open();
        ssc.configureBlocking(false);
        ssc.bind(new InetSocketAddress(port));
        ssc.register(sel, SelectionKey.OP_ACCEPT);
        System.out.println("READY nio-h2 port=" + port);
        System.out.flush();

        while (true) {
            sel.select();
            Iterator<SelectionKey> it = sel.selectedKeys().iterator();
            while (it.hasNext()) {
                SelectionKey k = it.next();
                it.remove();
                if (!k.isValid()) continue;
                try {
                    if (k.isAcceptable()) accept(sel, ssc, ctx);
                    if (k.isReadable()) doRead(k);
                    else if (k.isWritable()) flush(k, (Conn) k.attachment());
                } catch (Throwable t) {
                    if (DEBUG) System.err.println("key error: " + t);
                    close(k);
                }
            }
        }
    }

    // ---------- 连接状态 ----------

    static final class Conn {
        final SocketChannel ch;
        final SSLEngine engine;
        final ByteBuffer netIn = ByteBuffer.allocateDirect(1 << 16);
        final ByteBuffer netOut = ByteBuffer.allocateDirect(1 << 17);
        ByteBuffer appIn = ByteBuffer.allocate(1 << 17);
        final ArrayDeque<ByteBuffer> outApp = new ArrayDeque<>();
        final Hpack hpack = new Hpack();
        final Map<Integer, ByteArrayOutputStream> bodies = new HashMap<>();
        byte[] acc = new byte[1 << 16];
        int accLen = 0;
        boolean prefaceChecked = false;
        ByteArrayOutputStream hb;   // CONTINUATION 聚合中的 HEADERS 块
        int contSid = -1;
        long connPending = 0;
        boolean settingsSent = false;

        Conn(SocketChannel ch, SSLEngine engine) {
            this.ch = ch;
            this.engine = engine;
        }
    }

    // ---------- 事件循环 ----------

    private static void accept(Selector sel, ServerSocketChannel ssc, SSLContext ctx) throws IOException {
        SocketChannel ch = ssc.accept();
        if (ch == null) return;
        ch.configureBlocking(false);
        // 内核默认值（白皮书 6.x）：零依赖 transport 固定 TCP_NODELAY=true（E2 根因之一）
        ch.setOption(java.net.StandardSocketOptions.TCP_NODELAY, true);
        SSLEngine e = ctx.createSSLEngine();
        e.setUseClientMode(false);
        e.setNeedClientAuth(true);
        e.setHandshakeApplicationProtocolSelector((eng, protos) -> protos.contains("h2") ? "h2" : null);
        Conn c = new Conn(ch, e);
        ch.register(sel, SelectionKey.OP_READ, c);
        if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " ACCEPT");
    }

    private static void doRead(SelectionKey k) throws IOException {
        Conn c = (Conn) k.attachment();
        int n = c.ch.read(c.netIn);
        if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " READ n=" + n + " netInAfter=" + c.netIn.position() + " hs=" + c.engine.getHandshakeStatus() + " outApp=" + c.outApp.size() + " netOutPos=" + c.netOut.position());
        if (n < 0) { eof(k, c); return; }
        if (n == 0) return;
        c.netIn.flip();
        while (c.netIn.hasRemaining()) {
            c.appIn.clear();
            SSLEngineResult r;
            try {
                r = c.engine.unwrap(c.netIn, c.appIn);
            } catch (SSLException e) {
                if (DEBUG) System.err.println("unwrap: " + e);
                close(k);
                return;
            }
            runTasks(c);
            if (c.appIn.position() > 0) {
                c.appIn.flip();
                if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " UNWRAP produced=" + c.appIn.remaining() + "B consumed=" + r.bytesConsumed() + " st=" + r.getStatus() + " netInLeft=" + c.netIn.remaining());
                feed(k, c, c.appIn);
            } else if (DEBUG) {
                System.err.println("t=" + System.nanoTime() / 1000000 + " UNWRAP produced=0 consumed=" + r.bytesConsumed() + " st=" + r.getStatus() + " netInLeft=" + c.netIn.remaining() + " hs=" + c.engine.getHandshakeStatus());
            }
            if (handshakeDone(c) && !c.settingsSent) {
                c.settingsSent = true;
                c.outApp.add(settingsFrame());
            }
            if (c.engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                flush(k, c);
                if (!k.isValid()) return;
                continue;
            }
            if (r.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                growAppIn(c);   // 必须在零进展退出之前处理，否则同一密文反复 unwrap 会自旋
                continue;
            }
            if (r.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW
                    && c.engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_UNWRAP) {
                break; // 密文不足一个记录，等下一次读
            }
            if (r.bytesConsumed() == 0 && r.bytesProduced() == 0) break; // 防死循环
        }
        c.netIn.compact();
        if (k.isValid()) flush(k, c);
    }

    private static boolean handshakeDone(Conn c) {
        return c.engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
    }

    private static void runTasks(Conn c) {
        Runnable t;
        while ((t = c.engine.getDelegatedTask()) != null) t.run();
    }

    private static void growAppIn(Conn c) {
        ByteBuffer bigger = ByteBuffer.allocate(c.appIn.capacity() * 2);
        bigger.put(c.appIn.flip());
        c.appIn = bigger;
    }

    // ---------- 明文帧流解析 ----------

    private static void feed(SelectionKey k, Conn c, ByteBuffer in) throws IOException {
        if (!c.prefaceChecked) {
            if (c.accLen + in.remaining() < PREFACE.length) {
                in.get(c.acc, c.accLen, in.remaining());
                c.accLen += in.remaining();
                return;
            }
            int take = PREFACE.length - c.accLen;
            in.get(c.acc, c.accLen, take);
            for (int i = 0; i < PREFACE.length; i++) {
                if (c.acc[i] != PREFACE[i]) throw new IOException("bad preface");
            }
            c.prefaceChecked = true;
            c.accLen = 0; // preface 已校验，不留在帧累积缓冲里（否则帧提取会从 preface 字节错位解析）
        }
        while (in.hasRemaining()) {
            int n = Math.min(in.remaining(), c.acc.length - c.accLen);
            if (n == 0) { growAcc(c); continue; }
            in.get(c.acc, c.accLen, n);
            c.accLen += n;
            int off = 0;
            while (true) {
                if (c.accLen - off < 9) break;
                int len = ((c.acc[off] & 0xFF) << 16) | ((c.acc[off + 1] & 0xFF) << 8) | (c.acc[off + 2] & 0xFF);
                if (c.accLen - off - 9 < len) {
                    if (len + 9 > c.acc.length && off == 0) growAcc(c); // 大帧扩容
                    break;
                }
                int type = c.acc[off + 3] & 0xFF;
                int flags = c.acc[off + 4] & 0xFF;
                int sid = ((c.acc[off + 5] & 0x7F) << 24) | ((c.acc[off + 6] & 0xFF) << 16)
                        | ((c.acc[off + 7] & 0xFF) << 8) | (c.acc[off + 8] & 0xFF);
                if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " FRAME type=" + type + " flags=" + flags + " sid=" + sid + " len=" + len);
                handleFrame(k, c, type, flags, sid, c.acc, off + 9, len);
                off += 9 + len;
            }
            if (off > 0) {
                System.arraycopy(c.acc, off, c.acc, 0, c.accLen - off);
                c.accLen -= off;
            }
        }
    }

    private static void growAcc(Conn c) {
        byte[] bigger = new byte[c.acc.length * 2];
        System.arraycopy(c.acc, 0, bigger, 0, c.accLen);
        c.acc = bigger;
    }

    // ---------- HTTP/2 帧处理（响应一律 append 到 outApp，由 flush 统一批量写出） ----------

    private static void handleFrame(SelectionKey k, Conn c, int type, int flags, int sid,
                                    byte[] p, int off, int len) throws IOException {
        switch (type) {
            case 4: // SETTINGS
                if ((flags & 0x1) == 0) c.outApp.add(frame(4, 0x1, 0, EMPTY_ARRAY));
                break;
            case 6: // PING
                if ((flags & 0x1) == 0 && len == 8) {
                    byte[] pong = new byte[8];
                    System.arraycopy(p, off, pong, 0, 8);
                    c.outApp.add(frame(6, 0x1, 0, pong));
                }
                break;
            case 1: { // HEADERS
                int o = off, end = off + len;
                if ((flags & 0x8) != 0) { // PADDED
                    int pad = p[end - 1] & 0xFF;
                    o++;
                    end -= pad;
                }
                if ((flags & 0x20) != 0) o += 5; // PRIORITY
                if ((flags & 0x4) == 0) { // 需要 CONTINUATION
                    c.hb = new ByteArrayOutputStream(256);
                    c.hb.write(p, o, end - o);
                    c.contSid = sid;
                    return;
                }
                byte[] block = new byte[end - o];
                System.arraycopy(p, o, block, 0, end - o);
                onHeaders(k, c, sid, block, (flags & 0x1) != 0);
                break;
            }
            case 9: { // CONTINUATION
                if (c.hb == null || c.contSid != sid) throw new IOException("unexpected CONTINUATION");
                c.hb.write(p, off, len);
                if ((flags & 0x4) != 0) {
                    byte[] block = c.hb.toByteArray();
                    c.hb = null;
                    c.contSid = -1;
                    onHeaders(k, c, sid, block, false);
                }
                break;
            }
            case 0: { // DATA
                int o = off, end = off + len;
                if ((flags & 0x8) != 0) {
                    int pad = p[end - 1] & 0xFF;
                    o++;
                    end -= pad;
                }
                ByteArrayOutputStream body = c.bodies.computeIfAbsent(sid, x -> new ByteArrayOutputStream(256));
                body.write(p, o, end - o);
                c.connPending += len;
                if (c.connPending >= CONN_WINDOW_STEP) { // 连接级窗口攒批
                    c.outApp.add(frame(8, 0, 0, i32((int) c.connPending)));
                    c.connPending = 0;
                }
                if ((flags & 0x1) != 0) {
                    c.bodies.remove(sid);
                    respond(c, sid, body.toByteArray());
                }
                break;
            }
            case 3: // RST_STREAM
                c.bodies.remove(sid);
                break;
            case 7: // GOAWAY
                close(k);
                break;
            default:
                break;
        }
    }

    private static void onHeaders(SelectionKey k, Conn c, int sid, byte[] block, boolean endStream) throws IOException {
        Map<String, String> headers = c.hpack.decode(block, 0, block.length);
        if (!"1".equals(headers.get("dubbox-version"))
                || headers.get("dubbox-deadline") == null
                || headers.get("dubbox-schema-hash") == null) {
            throw new IOException("missing envelope header");
        }
        if (endStream) respond(c, sid, EMPTY_ARRAY);
    }

    private static void respond(Conn c, int sid, byte[] body) {
        // HEADERS(:status 200 + content-type，END_HEADERS) + DATA(回显，END_STREAM)，单缓冲合并
        ByteBuffer b = ByteBuffer.allocate(9 + Hpack.RESPONSE_HEADERS.length + 9 + body.length);
        putFrame(b, 1, 0x4, sid, Hpack.RESPONSE_HEADERS);
        putFrame(b, 0, 0x1, sid, body);
        b.flip();
        c.outApp.add(b);
    }

    private static final byte[] EMPTY_ARRAY = new byte[0];

    private static ByteBuffer settingsFrame() {
        // INITIAL_WINDOW_SIZE = 1MiB：流级 WINDOW_UPDATE 消失
        byte[] payload = {0x00, 0x04, 0x00, 0x10, 0x00, 0x00};
        return frame(4, 0, 0, payload);
    }

    private static byte[] i32(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static ByteBuffer frame(int type, int flags, int sid, byte[] payload) {
        ByteBuffer b = ByteBuffer.allocate(9 + payload.length);
        putFrame(b, type, flags, sid, payload);
        b.flip();
        return b;
    }

    private static void putFrame(ByteBuffer b, int type, int flags, int sid, byte[] payload) {
        int len = payload.length;
        b.put((byte) (len >>> 16)).put((byte) (len >>> 8)).put((byte) len)
                .put((byte) type).put((byte) flags)
                .put((byte) ((sid >>> 24) & 0x7F)).put((byte) (sid >>> 16)).put((byte) (sid >>> 8)).put((byte) sid);
        b.put(payload);
    }

    // ---------- TLS wrap / socket 写出（批量 flush） ----------

    private static void flush(SelectionKey k, Conn c) throws IOException {
        if (DEBUG) System.err.println("t=" + System.nanoTime() / 1000000 + " FLUSH outApp=" + c.outApp.size() + " netOutPos=" + c.netOut.position() + " hs=" + c.engine.getHandshakeStatus());
        if (!drainNet(k, c)) return; // 上次写入尚有剩余，等 OP_WRITE
        while (true) {
            boolean needWrap = c.engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP;
            if (c.outApp.isEmpty() && !needWrap) break;
            if (c.netOut.remaining() < MAX_RECORD) {
                if (!drainNet(k, c)) return;
                continue;
            }
            ByteBuffer src = c.outApp.isEmpty() ? EMPTY : c.outApp.peek();
            SSLEngineResult r;
            try {
                r = c.engine.wrap(src, c.netOut);
            } catch (SSLException e) {
                if (DEBUG) System.err.println("wrap: " + e);
                close(k);
                return;
            }
            if (r.bytesConsumed() > 0 && !src.hasRemaining()) c.outApp.poll();
            if (r.bytesProduced() == 0 && r.bytesConsumed() == 0) break; // 无进展
        }
        drainNet(k, c);
    }

    /** 把 netOut 尽量写出；返回 false 表示仍有剩余（注册 OP_WRITE 等下次写事件）。 */
    private static boolean drainNet(SelectionKey k, Conn c) throws IOException {
        c.netOut.flip();
        while (c.netOut.hasRemaining()) {
            if (c.ch.write(c.netOut) == 0) break;
        }
        boolean leftover = c.netOut.hasRemaining();
        int pending = c.netOut.position();
        c.netOut.compact();
        int ops = k.interestOps();
        if (leftover) k.interestOps(ops | SelectionKey.OP_WRITE);
        else k.interestOps(ops & ~SelectionKey.OP_WRITE);
        return pending == 0;
    }

    // ---------- 关闭 ----------

    private static void eof(SelectionKey k, Conn c) throws IOException {
        try {
            c.engine.closeInbound();
        } catch (SSLException ignored) {
            // 对端未发 close_notify，实验语义下视为正常断开
        }
        c.engine.closeOutbound();
        try {
            flush(k, c); // 尝试发出 close_notify
        } catch (IOException ignored) {
            // channel 已不可写
        }
        close(k);
    }

    private static void close(SelectionKey k) {
        if (k != null) {
            k.cancel();
            try {
                k.channel().close();
            } catch (IOException ignored) {
            }
        }
    }
}
