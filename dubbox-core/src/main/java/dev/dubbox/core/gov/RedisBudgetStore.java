package dev.dubbox.core.gov;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * 跨副本预算扣减存储的 Redis 参考实现（主题 16 残余，零第三方依赖：仅 JDK Socket + 手写 RESP）。
 *
 * <p>每次扣减用一条 Lua 脚本原子执行「读当前值 → 判断 {@code cur + delta <= limit} → 超限返回 -1
 * （不累加）；否则 {@code INCRBY} 并设置过期」。脚本在 Redis 单线程内原子执行，因此 N 个数据面
 * 副本共享同一令牌的计数，不会各自花满一次配额。</p>
 *
 * <p>协议要点：RESP 数组编码、支持 {@code AUTH} / {@code SELECT}；连接懒建、失败重连一次；
 * 读写超时（默认 500ms）超时即抛 {@link BudgetStoreException}（调用方 fail-closed）。
 * 键前缀默认 {@code dubbox:budget:}（可用 {@code -Ddubbox.budget.redis.prefix} 覆盖），
 * 键形如 {@code dubbox:budget:<tokenId>:<scope>}。</p>
 */
public final class RedisBudgetStore implements BudgetStore, AutoCloseable {
    private static final String EVAL_LUA =
            "local cur = tonumber(redis.call('GET', KEYS[1]) or '0') "
            + "local d = tonumber(ARGV[1]) local lim = tonumber(ARGV[2]) "
            + "if lim > 0 and cur + d > lim then return -1 end "
            + "local new = redis.call('INCRBY', KEYS[1], d) "
            + "local ttl = tonumber(ARGV[3]) if ttl > 0 then redis.call('EXPIRE', KEYS[1], ttl) end "
            + "return new";

    private final String host;
    private final int port;
    private final String password;
    private final int db;
    private final String prefix;
    private final int timeoutMs;
    private Socket socket;
    private InputStream in;
    private OutputStream out;

    public RedisBudgetStore(String host, int port) {
        this(host, port, null, 0, 500);
    }

    public RedisBudgetStore(String host, int port, String password, int db, int timeoutMs) {
        this.host = host;
        this.port = port;
        this.password = password == null || password.isEmpty() ? null : password;
        this.db = db;
        this.prefix = System.getProperty("dubbox.budget.redis.prefix", "dubbox:budget:");
        this.timeoutMs = Math.max(50, timeoutMs);
    }

    private String key(String tokenId, String scope) {
        return prefix + tokenId + ':' + scope;
    }

    @Override
    public synchronized boolean consume(String tokenId, String scope, long limit, long delta, long ttlSeconds) {
        long d = Math.max(0, delta);
        String reply = command("EVAL", EVAL_LUA, "1", key(tokenId, scope),
                Long.toString(d), Long.toString(limit), Long.toString(Math.max(0, ttlSeconds)));
        try {
            long v = Long.parseLong(reply);
            return v >= 0;
        } catch (NumberFormatException e) {
            throw new BudgetStoreException("unexpected redis reply: " + reply, e);
        }
    }

    @Override
    public synchronized long used(String tokenId, String scope) {
        String reply = command("GET", key(tokenId, scope));
        if (reply == null) return 0;
        try {
            return Long.parseLong(reply);
        } catch (NumberFormatException e) {
            throw new BudgetStoreException("unexpected redis reply: " + reply, e);
        }
    }

    @Override
    public synchronized void reset(String tokenId) {
        for (String scope : new String[]{SCOPE_CALLS, SCOPE_BYTES, SCOPE_COST, SCOPE_DEPTH}) {
            command("DEL", key(tokenId, scope));
        }
    }

    @Override
    public synchronized void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) { }
        }
        socket = null; in = null; out = null;
    }

    private void ensureConnected() throws IOException {
        if (socket != null && socket.isConnected() && !socket.isClosed()) return;
        Socket s = new Socket();
        s.connect(new java.net.InetSocketAddress(host, port), timeoutMs);
        s.setSoTimeout(timeoutMs);
        s.setTcpNoDelay(true);
        this.socket = s;
        this.in = new BufferedInputStream(s.getInputStream());
        this.out = new BufferedOutputStream(s.getOutputStream());
        if (password != null) {
            String r = rawCommand("AUTH", password);
            if (r == null || r.startsWith("-")) throw new IOException("redis AUTH failed: " + r);
        }
        if (db > 0) {
            String r = rawCommand("SELECT", Integer.toString(db));
            if (r == null || r.startsWith("-")) throw new IOException("redis SELECT failed: " + r);
        }
    }

    /** 单次命令（失败重连一次）；返回文本/整数回复，null 表示 nil，错误回复以 '-' 开头。 */
    private String command(String... args) {
        try {
            return rawCommand(args);
        } catch (IOException first) {
            closeQuietly();
            try {
                return rawCommand(args);
            } catch (IOException second) {
                throw new BudgetStoreException("redis unavailable: " + second.getMessage(), second);
            }
        }
    }

    private String rawCommand(String... args) throws IOException {
        ensureConnected();
        writeCommand(args);
        out.flush();
        Object reply = readReply();
        if (reply instanceof RedisError err) throw new IOException("redis error: " + err.message);
        if (reply == null) return null;
        if (reply instanceof String s) return s;
        if (reply instanceof Integer i) return Integer.toString(i);
        throw new IOException("unsupported redis reply: " + reply.getClass().getSimpleName());
    }

    private static final class RedisError {
        final String message;
        RedisError(String message) { this.message = message; }
    }

    private void writeCommand(String... args) throws IOException {
        StringBuilder head = new StringBuilder().append('*').append(args.length).append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        for (String a : args) {
            byte[] b = a.getBytes(StandardCharsets.UTF_8);
            out.write(("$" + b.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(b);
            out.write('\r'); out.write('\n');
        }
    }

    private Object readReply() throws IOException {
        int t = in.read();
        if (t < 0) throw new EOFException("redis EOF");
        switch (t) {
            case '+' -> { return readLine(); }
            case '-' -> { return new RedisError(readLine()); }
            case ':' -> { return Integer.valueOf(Integer.parseInt(readLine())); }
            case '$' -> {
                int len = Integer.parseInt(readLine());
                if (len < 0) return null;
                byte[] buf = new byte[len];
                int off = 0;
                while (off < len) {
                    int n = in.read(buf, off, len - off);
                    if (n < 0) throw new EOFException("redis EOF");
                    off += n;
                }
                // 跳过结尾 CRLF
                readLine();
                return new String(buf, StandardCharsets.UTF_8);
            }
            case '*' -> {
                int n = Integer.parseInt(readLine());
                if (n < 0) return null;
                Object last = null;
                for (int i = 0; i < n; i++) last = readReply();
                return last; // 简化：只取最后一个元素（EVAL 返回标量）
            }
            default -> throw new IOException("unexpected RESP byte: " + (char) t);
        }
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(32);
        while (true) {
            int c = in.read();
            if (c < 0) throw new EOFException("redis EOF");
            if (c == '\r') {
                int lf = in.read();
                if (lf == '\n') break;
                b.write(c);
                b.write(lf);
                continue;
            }
            b.write(c);
        }
        return b.toString(StandardCharsets.US_ASCII);
    }

    /** 供测试：把本地端口拼成构造器。 */
    public static RedisBudgetStore ofPort(int port) {
        return new RedisBudgetStore("127.0.0.1", port);
    }
}
