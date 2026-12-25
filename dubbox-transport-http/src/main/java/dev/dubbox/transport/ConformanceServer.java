package dev.dubbox.transport;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.gov.MethodPolicy;
import dev.dubbox.core.gov.PolicyCache;
import dev.dubbox.core.gov.PolicySnapshot;
import java.util.Map;

/**
 * 跨语言一致性服务端（P2「三语言 conformance 全绿」）：
 * mTLS + 静态策略，路由与错误口径对齐 spec/conformance/cases.json（Dubbox/1 0.3）。
 * Java 侧由 ConformanceTest 驱动进程内实例；TypeScript/Go 侧以本 main 启动独立进程。
 *
 * <p>用法：{@code ConformanceServer <port> <serverCert> <serverKey> <caPem>}，
 * 就绪后打印 {@code READY conformance port=<port>}。</p>
 *
 * <p>路由（服务端模拟类错误用专用方法，避免与 echo 互相干扰）：
 * Echo（读，回显）/ Create（写，回显）/ Deny（策略拒绝）/ RateLimit（50 qps 令牌桶）/
 * TooLarge（默认 4 MiB 上限校验）/ Budget（预算耗尽）/ Passthrough（透传后端 grpc 码）。</p>
 */
public final class ConformanceServer {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        // plaintext-dev：仅 loopback 实验用的明文模式（spec §2 规则 6：明文仅限 loopback + 显式 plaintext-dev）
        javax.net.ssl.SSLContext ctx = "plaintext-dev".equals(args[1])
                ? null : Pem.context(args[1], args[2], args[3]);

        // 静态策略：默认快照（4 MiB 上限）+ Deny + RateLimit 两个方法级策略
        PolicyCache policy = new PolicyCache();
        policy.apply(PolicySnapshot.builder(1)
                .deny("dubbox.conformance.v1.Echo/Deny", "pol-deny-pii-region", null)
                .method("dubbox.conformance.v1.Echo/RateLimit", new MethodPolicy(false, "", "", 50))
                .build());

        H2Server server = new H2Server(port, HASH, ctx, policy, null, null);
        // 0.6 §5（GA-16）：一致性夹具固定测试密钥（与 spec/conformance/golden/budget-vectors.json 同值；仅测试用）
        byte[] testBudgetKey = java.util.HexFormat.of().parseHex(
                "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        server.budgetKeys(Map.of("k1", testBudgetKey));
        server.register("dubbox.conformance.v1.Echo/Echo", (c, b) -> b);
        server.registerWrite("dubbox.conformance.v1.Echo/Create", (c, b) -> b);
        // 0.6 §6.1（GA-23）：幂等重放演示端点（单实例进程内存储，TTL 24h）
        dev.dubbox.core.IdempotencyStore idempotency = new dev.dubbox.core.IdempotencyStore();
        server.registerWrite("dubbox.conformance.v1.Echo/IdempotentWrite", (c, b) -> {
            String m = "dubbox.conformance.v1.Echo/IdempotentWrite";
            String key = c == null ? null : c.idempotencyKey();
            if (key == null || key.isBlank()) throw DubboxException.idempotencyKeyRequired(m);
            String p = c.principal() == null ? "" : c.principal();
            String t = c.tenant() == null ? "" : c.tenant();
            dev.dubbox.core.IdempotencyStore.Result r = idempotency.execute(
                    p + "|" + t + "|" + m + "|" + key, m, key, b, () -> b);
            if (r.replayed() && c != null) c.markIdempotentReplay();
            return r.body();
        });
        server.register("dubbox.conformance.v1.Echo/Deny", (c, b) -> b); // 策略在 handler 前拒绝，路由仍需存在
        server.register("dubbox.conformance.v1.Echo/RateLimit", (c, b) -> b);
        server.register("dubbox.conformance.v1.Echo/TooLarge", (c, b) -> b);
        server.register("dubbox.conformance.v1.Echo/Budget", (c, b) -> {
            // 与 cases.json error_budget_exhausted 逐字段对齐（scope/limit/retry_after_ms/policy_id）
            throw DubboxException.of("DUBBOX_BUDGET_EXHAUSTED", "resource_exhausted", 8, 429, false, 1000,
                    "Do not retry this call; request a new budget token from the control plane.",
                    Map.of("scope", "calls", "limit", "3", "retry_after_ms", "1000",
                            "policy_id", "budget:tok-budget-3"));
        });
        server.register("dubbox.conformance.v1.Echo/Passthrough", (c, b) -> {
            // 与 cases.json error_grpc_code_passthrough 对齐：透传后端 grpc 码（unknown=2）
            throw DubboxException.of("DUBBOX_SIMULATED", "unknown", 2, 500, false, 0,
                    "Inspect the backend service logs; the original grpc code is preserved.", Map.of());
        });

        // P2 流式（cases.json server_stream_ok / bidi_chat_ok）：server-stream 回 3 条消息；bidi 按帧逐条回显
        server.registerStream("dubbox.conformance.v1.Echo/StreamN", (c, b, sink) -> {
            byte[] m = firstFrameOrRaw(b);
            for (int i = 0; i < 3; i++) sink.send(m);
            sink.end();
        });
        server.registerStream("dubbox.conformance.v1.Echo/Chat", (c, b, sink) -> {
            int off = 0;
            boolean any = false;
            while (off + 5 <= b.length) {
                int len = ((b[off + 1] & 0xFF) << 24) | ((b[off + 2] & 0xFF) << 16)
                        | ((b[off + 3] & 0xFF) << 8) | (b[off + 4] & 0xFF);
                if (len < 0 || off + 5 + len > b.length) break;
                sink.send(java.util.Arrays.copyOfRange(b, off + 5, off + 5 + len));
                off += 5 + len;
                any = true;
            }
            if (!any) sink.send(b);
            sink.end();
        });

        // P3-3 全双工 / 客户端流 / 取消 / deadline（cases.json client_stream_ok / full_duplex_ok /
        // cancel_stream_ok / deadline_stream_ok）
        server.registerDuplex("dubbox.conformance.v1.Echo/Collect", new dev.dubbox.core.DuplexStreamHandler() {
            // 每条流独立 handler 线程：按线程保存聚合状态，避免共享实例在并发流下串扰
            private final ThreadLocal<int[]> acc = ThreadLocal.withInitial(() -> new int[2]);

            @Override
            public void onStart(dev.dubbox.core.CallContext ctx, dev.dubbox.core.StreamSink sink) {
                int[] a = acc.get();
                a[0] = 0;
                a[1] = 0;
            }

            @Override
            public void onMessage(byte[] message, dev.dubbox.core.StreamSink sink) {
                int[] a = acc.get();
                a[0]++;
                a[1] += message.length;
            }

            @Override
            public void onHalfClose(dev.dubbox.core.StreamSink sink) throws java.io.IOException {
                int[] a = acc.get();
                sink.send(("count=" + a[0] + ";bytes=" + a[1]).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                sink.end();
                acc.remove();
            }
        });
        server.registerDuplex("dubbox.conformance.v1.Echo/ChatDuplex", new dev.dubbox.core.DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, dev.dubbox.core.StreamSink sink) throws java.io.IOException {
                sink.send(message); // 立即回显（客户端未半关闭即可收到，验证全双工增量交错）
            }
        });
        server.registerDuplex("dubbox.conformance.v1.Echo/Hang", new dev.dubbox.core.DuplexStreamHandler() {
            @Override
            public void onStart(dev.dubbox.core.CallContext ctx, dev.dubbox.core.StreamSink sink) throws Exception {
                // 不发任何消息、不结束：阻塞直到 RST_STREAM 取消（中断 handler 线程）或 deadline 到期
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException ignored) {
                    // 取消路径
                }
            }
        });
        server.registerDuplex("dubbox.conformance.v1.Echo/Slow", new dev.dubbox.core.DuplexStreamHandler() {
            @Override
            public void onStart(dev.dubbox.core.CallContext ctx, dev.dubbox.core.StreamSink sink) throws Exception {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return; // deadline 到期被中断：不再写响应，错误 trailers 已由传输层发出
                }
                sink.send(new byte[]{1});
                sink.end();
            }
        });
        // 流资源可观测：返回当前活跃流数与累计取消数（取消后 100 ms 内 active 应回落，conformance 轮询用）
        server.register("dubbox.conformance.v1.Echo/StreamStats", (c, b) ->
                ("active=" + server.activeStreams() + ";cancelled=" + server.cancelledStreams())
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));

        // 预算重复语义（cases.json budget_calls_exhausted）：calls=3 令牌前 3 次成功，第 4 次起稳定拒绝
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> budgetCalls =
                new java.util.concurrent.ConcurrentHashMap<>();
        server.register("dubbox.conformance.v1.Echo/BudgetCalls", (c, b) -> {
            String token = c == null ? null : c.budgetToken();
            String id = "none";
            int limit = 3;
            if (token != null) {
                for (String part : token.split(";")) {
                    if (part.startsWith("id=")) id = part.substring(3);
                    if (part.startsWith("calls=")) {
                        try {
                            limit = Integer.parseInt(part.substring(6));
                        } catch (NumberFormatException ignored) {
                            // 令牌非法由预算校验层处理，这里按默认 3
                        }
                    }
                }
            }
            int n = budgetCalls.computeIfAbsent(id, k -> new java.util.concurrent.atomic.AtomicInteger())
                    .incrementAndGet();
            if (n > limit) {
                throw DubboxException.of("DUBBOX_BUDGET_EXHAUSTED", "resource_exhausted", 8, 429, false, 1000,
                        "Do not retry this call; request a new budget token from the control plane.",
                        Map.of("scope", "calls", "limit", Integer.toString(limit), "retry_after_ms", "1000",
                                "policy_id", "budget:" + id));
            }
            return b;
        });
        new Thread(() -> {
            try {
                server.start();
            } catch (Exception e) {
                // bind/启动失败必须可见：退出进程让测试端的 exit 回调拒绝，而不是静默吞掉
                e.printStackTrace();
                Runtime.getRuntime().exit(1);
            }
        }).start();
        // 迁移桥端点（spec §7.3）：独立端口，无信封头也可通；原生端点仍拒绝缺必填头
        if (args.length > 4) {
            int bridgePort = Integer.parseInt(args[4]);
            H2Server bridge = new H2Server(bridgePort, HASH, ctx, null, null, null);
            bridge.registerBridge("dubbox.conformance.v1.Echo/Echo", (c, b) -> b);
            new Thread(() -> {
                try {
                    bridge.start();
                } catch (Exception e) {
                    e.printStackTrace();
                    Runtime.getRuntime().exit(1);
                }
            }).start();
        }
        Thread.currentThread().join(); // 常驻直到进程被杀
    }

    /** 流式请求体是 gRPC 帧串联：取第一条消息；不是合法帧则按裸消息处理。 */
    private static byte[] firstFrameOrRaw(byte[] b) {
        if (b.length >= 5) {
            int len = ((b[1] & 0xFF) << 24) | ((b[2] & 0xFF) << 16) | ((b[3] & 0xFF) << 8) | (b[4] & 0xFF);
            if (len >= 0 && 5 + len <= b.length) return java.util.Arrays.copyOfRange(b, 5, 5 + len);
        }
        return b;
    }

    private ConformanceServer() { }
}
