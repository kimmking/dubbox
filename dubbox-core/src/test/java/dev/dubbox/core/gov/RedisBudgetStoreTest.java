package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * 主题 16 残余：{@link RedisBudgetStore} 的协议与语义单测。
 * 用进程内的极简假 Redis（仅解析 RESP 并执行本类用到的 GET/INCRBY/EXPIRE/DEL/EVAL 语义）验证，
 * 不依赖外部 Redis；真实 Redis 的验证见 bench-host 结果与 {@code P23-RESULTS.md}。
 */
class RedisBudgetStoreTest {
    /** 极简假 Redis：EVAL 按本类的 Lua 脚本语义直接执行「读→判上限→累加/拒绝」。 */
    private static final class FakeRedis implements AutoCloseable {
        private final ServerSocket server;
        private final Map<String, Long> store = new HashMap<>();

        FakeRedis() throws IOException {
            server = new ServerSocket(0);
            Thread t = new Thread(() -> {
                try {
                    while (!server.isClosed()) {
                        Socket s = server.accept();
                        Thread c = new Thread(() -> serve(s));
                        c.setDaemon(true);
                        c.start();
                    }
                } catch (IOException ignored) { }
            });
            t.setDaemon(true);
            t.start();
        }

        int port() { return server.getLocalPort(); }

        private void serve(Socket s) {
            try (s) {
                InputStream in = new BufferedInputStream(s.getInputStream());
                OutputStream out = s.getOutputStream();
                while (true) {
                    String[] cmd = readCmd(in);
                    if (cmd == null) return;
                    String reply;
                    switch (cmd[0].toUpperCase()) {
                        case "EVAL" -> {
                            // EVAL script numkeys key delta limit ttl
                            String key = cmd[3];
                            long d = Long.parseLong(cmd[4]);
                            long lim = Long.parseLong(cmd[5]);
                            synchronized (store) {
                                long cur = store.getOrDefault(key, 0L);
                                if (lim > 0 && cur + d > lim) reply = ":-1\r\n";
                                else {
                                    long nv = cur + d;
                                    store.put(key, nv);
                                    reply = ":" + nv + "\r\n";
                                }
                            }
                        }
                        case "GET" -> {
                            synchronized (store) {
                                Long v = store.get(cmd[1]);
                                reply = v == null ? "$-1\r\n" : "$" + v.toString().length() + "\r\n" + v + "\r\n";
                            }
                        }
                        case "DEL" -> {
                            synchronized (store) { store.remove(cmd[1]); }
                            reply = ":1\r\n";
                        }
                        default -> reply = "-ERR unknown\r\n";
                    }
                    out.write(reply.getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
            } catch (IOException ignored) { }
        }

        private static String[] readCmd(InputStream in) throws IOException {
            int t = in.read();
            if (t < 0) return null;
            if (t != '*') throw new IOException("expected array, got " + (char) t);
            int n = Integer.parseInt(readLine(in));
            String[] a = new String[n];
            for (int i = 0; i < n; i++) {
                int d = in.read();
                if (d != '$') throw new IOException("expected bulk, got " + (char) d);
                int len = Integer.parseInt(readLine(in));
                byte[] b = in.readNBytes(len);
                in.read(); in.read(); // CRLF
                a[i] = new String(b, StandardCharsets.UTF_8);
            }
            return a;
        }

        private static String readLine(InputStream in) throws IOException {
            StringBuilder b = new StringBuilder();
            while (true) {
                int c = in.read();
                if (c < 0) throw new IOException("EOF");
                if (c == '\r') { in.read(); break; }
                b.append((char) c);
            }
            return b.toString();
        }

        @Override public void close() throws IOException { server.close(); }
    }

    @Test
    void redisStoreEnforcesLimitAcrossInstances() throws Exception {
        try (FakeRedis redis = new FakeRedis();
             RedisBudgetStore a = RedisBudgetStore.ofPort(redis.port());
             RedisBudgetStore b = RedisBudgetStore.ofPort(redis.port())) {
            String tok = "tok-shared";
            assertTrue(a.consume(tok, BudgetStore.SCOPE_CALLS, 3, 1, 60));
            assertTrue(b.consume(tok, BudgetStore.SCOPE_CALLS, 3, 1, 60));
            assertTrue(a.consume(tok, BudgetStore.SCOPE_CALLS, 3, 1, 60));
            // 第 4 次由另一实例（第二副本）发起：共享计数已达 3 → 拒绝且不累加
            assertFalse(b.consume(tok, BudgetStore.SCOPE_CALLS, 3, 1, 60));
            assertEquals(3, a.used(tok, BudgetStore.SCOPE_CALLS));
            assertEquals(3, b.used(tok, BudgetStore.SCOPE_CALLS));
        }
    }

    @Test
    void redisStoreSupportsBytesScopeAndReset() throws Exception {
        try (FakeRedis redis = new FakeRedis();
             RedisBudgetStore s = RedisBudgetStore.ofPort(redis.port())) {
            assertTrue(s.consume("tok-b", BudgetStore.SCOPE_BYTES, 100, 60, 60));
            assertFalse(s.consume("tok-b", BudgetStore.SCOPE_BYTES, 100, 60, 60));
            assertEquals(60, s.used("tok-b", BudgetStore.SCOPE_BYTES));
            s.reset("tok-b");
            assertEquals(0, s.used("tok-b", BudgetStore.SCOPE_BYTES));
        }
    }

    @Test
    void redisStoreFailsClosedWhenUnreachable() throws Exception {
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) { deadPort = probe.getLocalPort(); }
        try (RedisBudgetStore s = new RedisBudgetStore("127.0.0.1", deadPort, null, 0, 100)) {
            assertThrows(BudgetStore.BudgetStoreException.class,
                    () -> s.consume("tok-x", BudgetStore.SCOPE_CALLS, 1, 1, 60));
        }
    }

    @Test
    void redisStoreConcurrentConsumeNeverExceedsLimit() throws Exception {
        try (FakeRedis redis = new FakeRedis();
             RedisBudgetStore s = RedisBudgetStore.ofPort(redis.port())) {
            int threads = 8, per = 50, limit = 40;
            java.util.concurrent.atomic.AtomicInteger granted = new java.util.concurrent.atomic.AtomicInteger();
            List<Thread> ts = new ArrayList<>();
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                Thread th = new Thread(() -> {
                    try {
                        for (int i = 0; i < per; i++) {
                            if (s.consume("tok-conc", BudgetStore.SCOPE_CALLS, limit, 1, 60)) granted.incrementAndGet();
                        }
                    } finally { done.countDown(); }
                });
                th.start();
                ts.add(th);
            }
            done.await();
            assertEquals(limit, granted.get(), "共享计数恰好放行 limit 次");
            assertEquals(limit, s.used("tok-conc", BudgetStore.SCOPE_CALLS));
        }
    }
}
