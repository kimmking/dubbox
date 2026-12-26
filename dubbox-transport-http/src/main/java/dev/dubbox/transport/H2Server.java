package dev.dubbox.transport;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.DuplexStreamHandler;
import dev.dubbox.core.Handler;
import dev.dubbox.core.Hashes;
import dev.dubbox.core.Interceptor;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.core.Server;
import dev.dubbox.core.StreamHandler;
import dev.dubbox.core.StreamSink;
import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.gov.CallLedger;
import dev.dubbox.core.gov.CallRecord;
import dev.dubbox.core.gov.MethodPolicy;
import dev.dubbox.core.gov.PolicySnapshot;
import dev.dubbox.core.gov.PolicySource;
import dev.dubbox.core.gov.QpsLimiter;
import dev.dubbox.core.gov.SpiffePrincipals;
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
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 零第三方依赖的 HTTP/2 服务端（仅 JDK）：手写帧层 + HPACK 解码，
 * 每连接一个读线程（Java 21 虚拟线程优先，17 平台线程回退）+ 按需惰性启动的写调度线程。
 * 内核默认值：{@code TCP_NODELAY=true}（E2 冷启动根因：Nagle × 延迟 ACK）。
 * 错误以 trailers-only 承载：响应头带 {@code grpc-status}/{@code grpc-message} 与
 * {@code dubbox-error-*} 摘要（spec §4.4）。
 *
 * <p>P0.2（2026-12-22）：连接状态全部改为 {@link Conn} 局部对象（原跨连接共享字段互相污染）；
 * 响应 HEADERS+DATA 合并为一次 write；请求体流表在 END_STREAM 时移除；补 SETTINGS ACK / PING ACK /
 * RST_STREAM / GOAWAY 处理。
 *
 * <p>P3-1（2026-12-24）：大响应直写路径（>16 KiB 跳过整包缓冲，按 16 KiB DATA 分片直接写原始 body 区间）；
 * 请求体按 content-length 预分配、DATA 帧直接读入目标数组；unary 响应头带 content-length。
 *
 * <p>P3-2（2026-12-24）：HTTP/2 发送流控（连接级 + 流级窗口，遵守对端 SETTINGS_INITIAL_WINDOW_SIZE 与
 * WINDOW_UPDATE）与多路复用公平调度（按流轮转，每轮每流至多一帧 16 KiB；窗口耗尽时挂起队列，不阻塞读线程）。
 * 小响应热路径保持读线程内联单次写，不经过写调度线程。
 */
public final class H2Server implements Server {
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int DEFAULT_HEADER_TABLE_SIZE = 4096; // RFC 9113 §6.5.2 默认值
    private static final byte[] EMPTY = new byte[0];
    private static final int MAX_FRAME = 16384;
    private static final int INITIAL_WINDOW = 65535;
    private static final int CONN_RECV_WINDOW = 1 << 20;
    private static final int STREAM_HIGH_WATER = 1 << 20;
    // 主题 11（2026-12-25）：抗 DoS 默认限额（spec §2 规则 4 落地；受 SETTINGS 宣告 + 服务端强制）
    static final int MAX_CONCURRENT_STREAMS = 100;
    static final int MAX_HEADER_LIST_SIZE = 16384;
    static final int MAX_HEADER_COUNT = 128;
    static final int DEFAULT_MAX_MESSAGE_BYTES = 4 << 20;
    private static final int MAX_CONN_BODY_BYTES = 8 << 20;
    private static final int MAX_DUPLEX_INBOUND_QUEUE = 256;
    private static final int MAX_DUPLEX_INBOUND_BYTES = 8 << 20; // 256 条 × 4 MiB 最坏 1 GiB → 8 MiB 双上限（B3）
    private static final int DEFAULT_MAX_CONNECTIONS = 1000;     // 进程级并发连接上限（B5）
    private static final int DEFAULT_MAX_GLOBAL_STREAMS = 4096;  // 进程级活跃流上限（B5）
    private static final int DEFAULT_MAX_WORKER_THREADS = 512;   // Java 17 平台线程上限（B5）
    private static final int RST_RATE_LIMIT = 100; // 每连接每秒最多 RST_STREAM 帧数（Rapid Reset 类）
    private static final int PING_RATE_LIMIT = 100; // 每连接每秒最多非 ACK PING 帧数

    /** 帧级协议/限额违例：连接循环捕获后发 GOAWAY 并关连接（不泄漏为未受检异常）。 */
    private static final class H2Violation extends RuntimeException {
        final int code;

        H2Violation(int code, String debug) {
            super(debug);
            this.code = code;
        }
    }

    private final int port;
    private volatile byte[] settingsPayload = buildSettings(DEFAULT_HEADER_TABLE_SIZE);
    private volatile int headerTableSize = DEFAULT_HEADER_TABLE_SIZE;
    private final String expectedSchemaHash;
    private final javax.net.ssl.SSLContext sslContext; // null = 明文 prior-knowledge
    private final Map<String, Handler> handlers = new ConcurrentHashMap<>();
    private final Map<String, StreamHandler> streamHandlers = new ConcurrentHashMap<>();
    private final Map<String, DuplexStreamHandler> duplexHandlers = new ConcurrentHashMap<>();
    private final Set<String> writeMethods = ConcurrentHashMap.newKeySet();
    private final Set<String> bridgeMethods = ConcurrentHashMap.newKeySet();
    private final PolicySource policySource;
    // spec 0.6 §5（GA-16）：k1→密钥 集合；仅对携带 dubbox-budget 的请求按 kid 验签（fail-closed：未配置密钥=unknown_kid）。
    private volatile Map<String, byte[]> budgetKeys;
    // 主题 16 残余：跨副本预算扣减存储（默认 NONE=仅进程内验签不跨副本扣减；装配后按令牌维度原子扣减）。
    private volatile dev.dubbox.core.gov.BudgetStore budgetStore = dev.dubbox.core.gov.BudgetStore.NONE;
    private volatile boolean budgetConsumeCalls = true; // 默认只扣减 calls（与一致性演示端点口径一致）；可开 bytes/cost
    private final QpsLimiter qpsLimiter = new QpsLimiter(); // spec §4.5：max_qps_per_principal 令牌桶
    private final CallLedger ledger;
    private final TelemetrySink telemetry;
    // ROADMAP 主题 5：拦截器钩子（请求前/响应后）；null = 未装配（零开销）
    private volatile Interceptor interceptor;
    private final AtomicInteger activeStreams = new AtomicInteger();
    private final AtomicLong cancelledStreams = new AtomicLong();
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final AtomicLong rejectedConnections = new AtomicLong();
    private final AtomicInteger globalStreams = new AtomicInteger();
    private final AtomicInteger platformThreads = new AtomicInteger();
    private volatile int maxDuplexInboundBytes = MAX_DUPLEX_INBOUND_BYTES;
    private volatile int maxConnections = DEFAULT_MAX_CONNECTIONS;
    private volatile int maxGlobalStreams = DEFAULT_MAX_GLOBAL_STREAMS;
    private volatile int maxWorkerThreads = DEFAULT_MAX_WORKER_THREADS;
    private static final java.util.concurrent.ScheduledExecutorService TIMER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "dubbox-h2-timer");
                t.setDaemon(true);
                return t;
            });
    private volatile boolean running;
    private ServerSocket listener;

    public H2Server(int port, String expectedSchemaHash) {
        this(port, expectedSchemaHash, null);
    }

    public H2Server(int port, String expectedSchemaHash, javax.net.ssl.SSLContext sslContext) {
        this(port, expectedSchemaHash, sslContext, null, null, null);
    }

    /**
     * P1 生产装配：mTLS（SPIFFE principal 注入）+ PolicySource（方法级 deny，fail-static）
     * + CallLedger（元数据/哈希，不落 payload）+ TelemetrySink（OTel 语义命名）。
     */
    public H2Server(int port, String expectedSchemaHash, javax.net.ssl.SSLContext sslContext,
                    PolicySource policySource, CallLedger ledger, TelemetrySink telemetry) {
        this.port = port;
        this.expectedSchemaHash = expectedSchemaHash;
        this.sslContext = sslContext;
        this.policySource = policySource;
        this.ledger = ledger;
        this.telemetry = telemetry;
    }

    /** 装配预算令牌验签密钥（spec 0.6 §5：{kid → 密钥字节}；未装配时携带 dubbox-budget 的请求一律 DUBBOX_BUDGET_INVALID/unknown_kid）。 */
    public H2Server budgetKeys(Map<String, byte[]> keys) {
        this.budgetKeys = keys == null ? null : Map.copyOf(keys);
        return this;
    }

    /**
     * 装配跨副本预算扣减存储（主题 16 残余）：携带 {@code dubbox-budget} 的请求在验签通过后
     * 按令牌维度原子扣减（calls + bytes，可另开 cost）；超限 → {@code DUBBOX_BUDGET_EXHAUSTED}；
     * 存储不可用 → fail-closed（{@code DUBBOX_BUDGET_INVALID}，避免配额漂移）。
     * 未装配时保持原语义（仅验签，不跨副本计数）。
     */
    public H2Server budgetStore(dev.dubbox.core.gov.BudgetStore store) {
        this.budgetStore = store == null ? dev.dubbox.core.gov.BudgetStore.NONE : store;
        return this;
    }

    /** 是否同时按令牌的 {@code bytes} / {@code cost} 扣减（默认只扣 {@code calls}）。 */
    public H2Server budgetConsumeBilling(boolean bytes, boolean cost) {
        this.budgetConsumeBytes = bytes;
        this.budgetConsumeCost = cost;
        return this;
    }
    private volatile boolean budgetConsumeBytes;
    private volatile boolean budgetConsumeCost;

    /** 验签并检查 exp（不通过抛 DUBBOX_BUDGET_INVALID；无 dubbox-budget 头或桥端点跳过）。 */
    private void verifyBudget(Map<String, String> h, long nowMs, boolean bridge) {
        if (bridge) return;
        String token = h.get("dubbox-budget");
        if (token == null) return;
        Map<String, byte[]> keys = budgetKeys;
        dev.dubbox.core.Budget b = dev.dubbox.core.Budget.parse(token, keys == null ? Map.of() : keys, nowMs / 1000L);
        consumeBudget(b, h.get("content-length") == null ? 0 : parseLongSafe(h.get("content-length")), nowMs);
    }

    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s.trim()); } catch (RuntimeException e) { return 0; }
    }

    /** 主题 16：跨副本原子扣减（calls/bytes/cost）；存储异常 → fail-closed。 */
    private void consumeBudget(dev.dubbox.core.Budget b, long bodyBytes, long nowMs) {
        dev.dubbox.core.gov.BudgetStore store = budgetStore;
        if (store == null || store == dev.dubbox.core.gov.BudgetStore.NONE) return;
        long ttl = b.remainingSeconds(nowMs / 1000L) + 60;
        try {
            if (!store.consume(b.id(), dev.dubbox.core.gov.BudgetStore.SCOPE_CALLS, b.callsLimit(), 1, ttl)) {
                throw DubboxException.budgetExhausted("calls", b.callsLimit(), 1000);
            }
            if (budgetConsumeBytes && !store.consume(b.id(), dev.dubbox.core.gov.BudgetStore.SCOPE_BYTES,
                    b.bytesLimit(), Math.max(0, bodyBytes), ttl)) {
                throw DubboxException.budgetExhausted("bytes", b.bytesLimit(), 1000);
            }
            if (budgetConsumeCost && !store.consume(b.id(), dev.dubbox.core.gov.BudgetStore.SCOPE_COST,
                    b.costLimit(), 1, ttl)) {
                throw DubboxException.budgetExhausted("cost", b.costLimit(), 1000);
            }
        } catch (dev.dubbox.core.gov.BudgetStore.BudgetStoreException e) {
            // 存储不可用：fail-closed（拒绝而不是放行，避免配额漂移变相放宽）
            throw DubboxException.budgetInvalid("store_unavailable", b.id());
        }
    }

    /** 装配拦截器（主题 5 热路径成本基线 / 主题 8 WASM 策略沙箱的接入点）。 */
    public H2Server interceptor(Interceptor interceptor) {
        this.interceptor = interceptor;
        return this;
    }

    /** 重复登记检查（spec §7.2： descriptor 为唯一真源，一个方法一条映射）：同路径重复注册 → IllegalStateException（保留首注册）。 */
    private void requireNotRegistered(String method) {
        if (handlers.containsKey(method) || streamHandlers.containsKey(method) || duplexHandlers.containsKey(method)) {
            throw new IllegalStateException("method already registered: " + method
                    + " (spec §7.2: one method, one mapping; descriptor is the single source of truth)");
        }
    }

    @Override
    public Server register(String method, Handler handler) {
        requireNotRegistered(method);
        handlers.put(method, handler);
        return this;
    }

    /** 注册写方法：信封校验要求 dubbox-idempotency-key 必填。 */
    public Server registerWrite(String method, Handler handler) {
        requireNotRegistered(method);
        handlers.put(method, handler);
        writeMethods.add(method);
        return this;
    }

    /** 注册流式方法（server-stream / half-duplex bidi）：收齐请求体后回调，handler 可写多条消息帧。 */
    public Server registerStream(String method, StreamHandler handler) {
        requireNotRegistered(method);
        streamHandlers.put(method, handler);
        return this;
    }

    /** 注册全双工 / 客户端流式方法（P3-3）：onStart/onMessage/onHalfClose/onCancel 生命周期。 */
    public Server registerDuplex(String method, DuplexStreamHandler handler) {
        requireNotRegistered(method);
        duplexHandlers.put(method, handler);
        return this;
    }

    /** 当前活跃的流式调用数（handler 线程尚未结束；取消后 100ms 内应回落，可观测）。 */
    public int activeStreams() {
        return activeStreams.get();
    }

    /** 累计被取消（RST_STREAM 或 deadline 到期）的流数。 */
    public long cancelledStreams() {
        return cancelledStreams.get();
    }

    /**
     * 注册迁移桥端点（spec §7）：存量调用方不带信封头也可通，跳过信封校验；
     * 原生端点仍 MUST 拒绝缺必填头——两种行为按端点能力声明（独立端口/前缀），不混淆。
     */
    public Server registerBridge(String method, Handler handler) {
        requireNotRegistered(method);
        handlers.put(method, handler);
        bridgeMethods.add(method);
        return this;
    }

    /**
     * 主题 18 残余：注册<b>流式</b>迁移桥端点（Dubbo 3.3 Triple server-stream consumer → Dubbox）。
     * 与 {@link #registerBridge} 同语义：跳过信封校验（Triple/gRPC 消费端不带 dubbox-* 头），保留
     * 4 MiB 消息上限与抗 DoS 限额；{@code handler} 收到的是剥离 5 字节帧前缀后的单条 gRPC 消息，
     * 通过 {@link dev.dubbox.core.StreamSink#send} 逐条写出响应消息（传输层自动加 gRPC 帧前缀）。
     */
    public Server registerStreamBridge(String method, StreamHandler handler) {
        requireNotRegistered(method);
        streamHandlers.put(method, handler);
        bridgeMethods.add(method);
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
            sslListener.setNeedClientAuth(true); // mTLS 默认开：principal 只从对端证书 SAN URI 提取
            listener = sslListener;
        } else {
            listener = new ServerSocket(port);
        }
        running = true;
        System.out.println("READY dubbox-h2 port=" + port);
        while (running) {
            try {
                Socket s = listener.accept();
                if (activeConnections.get() >= maxConnections) {
                    rejectedConnections.incrementAndGet();
                    s.close(); // 进程级连接上限：直接拒绝，避免无界连接/线程
                    continue;
                }
                activeConnections.incrementAndGet();
                s.setTcpNoDelay(true);
                dispatch(s);
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    /** 全双工入站队列字节上限（默认 8 MiB）；与 256 条上限构成双上限（B3）。 */
    public H2Server duplexInboundBytes(int maxBytes) {
        if (maxBytes < 1) throw new IllegalArgumentException("duplexInboundBytes must be >= 1");
        this.maxDuplexInboundBytes = maxBytes;
        return this;
    }

    /** 进程级并发连接上限（默认 1,000）；超出后新连接立即关闭并计入 rejectedConnections。 */
    public H2Server maxConnections(int max) {
        if (max < 1) throw new IllegalArgumentException("maxConnections must be >= 1");
        this.maxConnections = max;
        return this;
    }

    /** 进程级活跃流上限（默认 4,096）；超出后新流 RST_STREAM(REFUSED_STREAM)。 */
    public H2Server maxGlobalStreams(int max) {
        if (max < 1) throw new IllegalArgumentException("maxGlobalStreams must be >= 1");
        this.maxGlobalStreams = max;
        return this;
    }

    /** Java 17 平台线程上限（默认 512；Java 21+ 虚拟线程不受此限）。 */
    public H2Server maxWorkerThreads(int max) {
        if (max < 1) throw new IllegalArgumentException("maxWorkerThreads must be >= 1");
        this.maxWorkerThreads = max;
        return this;
    }

    public int activeConnections() { return activeConnections.get(); }
    public long rejectedConnections() { return rejectedConnections.get(); }
    public int activeGlobalStreams() { return globalStreams.get(); }
    public int maxConnections() { return maxConnections; }
    public int maxGlobalStreams() { return maxGlobalStreams; }
    public int maxWorkerThreads() { return maxWorkerThreads; }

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
            } finally {
                activeConnections.decrementAndGet();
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
        try {
            startThread("dubbox-h2-conn", task);
        } catch (RuntimeException e) {
            activeConnections.decrementAndGet();
            try { s.close(); } catch (IOException ignored) {}
        }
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
        String peerPrincipal = null;
        if (s instanceof javax.net.ssl.SSLSocket ssl) {
            ssl.startHandshake(); // TLS 握手 + ALPN h2 协商，之后才是 h2 帧
            peerPrincipal = SpiffePrincipals.peerPrincipal(ssl.getSession());
        }
        InputStream in = new BufferedInputStream(s.getInputStream(), 1 << 16);
        BufferedOutputStream out = new BufferedOutputStream(s.getOutputStream(), 1 << 16);
        if (!java.util.Arrays.equals(readNBytes(in, PREFACE.length), PREFACE)) return;
        // 每连接的路由表：路径字符串（HPACK 解码产物）直接查，免去 substring("/") 与 CHM 查找
        Map<String, Route> routes = new HashMap<>(handlers.size() * 2 + streamHandlers.size() + duplexHandlers.size());
        for (Map.Entry<String, Handler> e : handlers.entrySet()) {
            routes.put("/" + e.getKey(), new Route(e.getValue(), null, null, writeMethods.contains(e.getKey()),
                    bridgeMethods.contains(e.getKey())));
        }
        for (Map.Entry<String, StreamHandler> e : streamHandlers.entrySet()) {
            routes.put("/" + e.getKey(), new Route(null, e.getValue(), null, false,
                    bridgeMethods.contains(e.getKey())));
        }
        for (Map.Entry<String, DuplexStreamHandler> e : duplexHandlers.entrySet()) {
            routes.put("/" + e.getKey(), new Route(null, null, e.getValue(), false,
                    bridgeMethods.contains(e.getKey())));
        }
        new Conn(s, in, out, peerPrincipal, routes).run();
    }

    private record Route(Handler handler, StreamHandler stream, DuplexStreamHandler duplex, boolean write, boolean bridge) {}

    /** 一条流的发送侧状态（DATA 队列 + 流级发送窗口 + 可选 trailers）。 */
    private static final class OutStream {
        final int id;
        int sendWindow;
        final ArrayDeque<Chunk> data = new ArrayDeque<>();
        long queuedBytes;
        byte[] trailers;      // 流式结束 trailers（HEADERS END_STREAM），数据清空后发送
        boolean endOnData;    // unary：末个 DATA 帧带 END_STREAM
        boolean responseDone;
        boolean cancelled;
        boolean queued;       // 是否在 ready 轮转队列中

        OutStream(int id, int window) {
            this.id = id;
            this.sendWindow = window;
        }
    }

    private static final class Chunk {
        final byte[] buf;
        int off;
        int len;

        Chunk(byte[] buf, int off, int len) {
            this.buf = buf;
            this.off = off;
            this.len = len;
        }
    }

    /**
     * 单连接：读线程执行 {@link #run}，写调度线程只在存在受流控限制/排队的数据时惰性启动。
     * 所有对 {@code out} 的写入与发送窗口/队列状态的修改都持有 {@link #lock}。
     */
    private final class Conn {
        final Socket socket;
        final InputStream in;
        final BufferedOutputStream out;
        final String principal;
        final Map<String, Route> routes;
        final Map<Integer, BodyAcc> bodies = new HashMap<>(8); // 已收 HEADERS 但 body 未结束的流
        final Map<Integer, Map<String, String>> pending = new HashMap<>(8); // 已收 HEADERS、等 DATA 的流
        final Hpack hpack = new Hpack(headerTableSize);
        final Writer writer;
        final Object lock = new Object();
        // 发送流控（受 lock 保护）
        int connSendWindow = INITIAL_WINDOW;
        int peerInitialWindow = INITIAL_WINDOW;
        final Map<Integer, OutStream> outStreams = new HashMap<>(8);
        final ArrayDeque<OutStream> ready = new ArrayDeque<>();
        final ConcurrentHashMap<Integer, StreamState> streams = new ConcurrentHashMap<>();
        boolean closed;
        Thread writerThread;

        Conn(Socket socket, InputStream in, BufferedOutputStream out, String principal, Map<String, Route> routes) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.writer = new Writer(out);
            this.principal = principal;
            this.routes = routes;
        }

        void run() throws Exception {
            int lastPeerStreamId = 0;
            long rateWindowStart = System.currentTimeMillis();
            int rstCount = 0, pingCount = 0;
            ByteArrayOutputStream contBlock = null;
            int contStreamId = 0, contFlags = 0;
            long connBodyBytes = 0;
            try {
                synchronized (lock) {
                    writer.frame(0x04, 0x00, 0, settingsPayload, 0, settingsPayload.length); // 服务端 SETTINGS（含头表/流窗口/并发/头列表上限）
                    writer.windowUpdate(0, CONN_RECV_WINDOW - INITIAL_WINDOW); // 连接级接收窗口同时扩到 1 MiB
                    out.flush();
                }
                Map<Integer, Integer> streamPending = new HashMap<>(8); // 流级接收窗口攒批计数
                byte[] fh = new byte[9]; // 复用帧头缓冲，避免每帧分配
                byte[] payload = new byte[1 << 16]; // 复用帧负载缓冲（非 DATA 帧）
                int connPending = 0; // 连接级接收窗口攒批计数（仅 DATA payload 计入流控）
                while (true) {
                    if (!readFully(in, fh, fh.length)) return;
                    int len = ((fh[0] & 0xFF) << 16) | ((fh[1] & 0xFF) << 8) | (fh[2] & 0xFF);
                    int type = fh[3] & 0xFF;
                    int flags = fh[4] & 0xFF;
                    int streamId = ((fh[5] & 0x7F) << 24) | ((fh[6] & 0xFF) << 16)
                            | ((fh[7] & 0xFF) << 8) | (fh[8] & 0xFF);
                    if (streamId > lastPeerStreamId) lastPeerStreamId = streamId;
                    // 主题 11：RST_STREAM / 非 ACK PING 速率限流（每连接 1s 窗口），超限 GOAWAY(ENHANCE_YOUR_CALM)
                    if (type == 0x03 || (type == 0x06 && (flags & 0x01) == 0)) {
                        long now = System.currentTimeMillis();
                        if (now - rateWindowStart >= 1000) {
                            rateWindowStart = now;
                            rstCount = 0;
                            pingCount = 0;
                        }
                        if (type == 0x03 && ++rstCount > RST_RATE_LIMIT) {
                            throw new H2Violation(0x0b, "too many RST_STREAM");
                        }
                        if (type == 0x06 && ++pingCount > PING_RATE_LIMIT) {
                            throw new H2Violation(0x0b, "too many PING");
                        }
                    }

                    if (type == 0x00 && (flags & 0x08) == 0) { // DATA（无 PADDED）：直接读入请求体数组，省一次中转拷贝
                        StreamState dst = streams.isEmpty() ? null : streams.get(streamId);
                        boolean liveDuplex = dst != null && dst.route.duplex() != null && !dst.cancelled;
                        boolean liveBody = bodies.get(streamId) != null || pending.get(streamId) != null;
                        if (!liveDuplex && !liveBody) {
                            // 已关闭/拒绝流上的迟到 DATA（B4）：只读掉丢弃，不补流级 WINDOW_UPDATE
                            if (len > 0) {
                                if (len > payload.length) payload = new byte[Math.max(len, payload.length * 2)];
                                if (!readFully(in, payload, 0, len)) return;
                            }
                            streamPending.remove(streamId);
                            connPending += len;
                            if (connPending >= 65535) { sendWindowUpdate(0, connPending); connPending = 0; }
                            if (in.available() == 0) flushLocked();
                            continue;
                        }
                        int sp = streamPending.getOrDefault(streamId, 0) + len;
                        if (sp >= (1 << 20)) { // 流接收窗口 1 MiB，消费满即整批补回
                            sendWindowUpdate(streamId, sp);
                            sp = 0;
                        }
                        streamPending.put(streamId, sp);
                        if (liveDuplex) {
                            if (len > 0 && !readDuplexData(dst, in, len)) return;
                            if ((flags & 0x01) != 0) {
                                dst.requestHalfClosed = true;
                                dst.inbound.offer(Event.HALF_CLOSE);
                                maybeRemoveStream(dst);
                            }
                            connPending += len;
                            if (connPending >= 65535) { sendWindowUpdate(0, connPending); connPending = 0; }
                            if (in.available() == 0) flushLocked();
                            continue;
                        }
                        if ((flags & 0x01) != 0) {
                            streamPending.remove(streamId);
                            BodyAcc acc = bodies.remove(streamId);
                            byte[] body;
                            long actualLen;
                            if (acc == null) {
                                body = new byte[len];
                                if (len > 0 && !readFully(in, body, 0, len)) return;
                                actualLen = len;
                            } else {
                                connBodyBytes -= acc.len;
                                actualLen = acc.total + len;
                                if (actualLen > maxRequestBodyBytes(pending.get(streamId))) { // 超默认上限：只读掉不累积（结束时回 DUBBOX_MESSAGE_TOO_LARGE）
                                    if (len > 0) {
                                        if (len > payload.length) payload = new byte[Math.max(len, payload.length * 2)];
                                        if (!readFully(in, payload, 0, len)) return;
                                    }
                                    body = acc.finish();
                                } else {
                                    acc.ensure(len);
                                    if (len > 0 && !readFully(in, acc.buf, acc.len, len)) return;
                                    acc.len += len;
                                    acc.total = actualLen;
                                    body = acc.finish();
                                }
                            }
                            Map<String, String> headers = pending.remove(streamId);
                            handleRequest(streamId, headers == null ? Map.of() : headers, body, actualLen);
                        } else {
                            BodyAcc acc = bodies.get(streamId);
                            if (acc == null) {
                                int expect = contentLength(pending.get(streamId));
                                acc = new BodyAcc(expect > 0 ? expect : Math.max(len, 128));
                                bodies.put(streamId, acc);
                            }
                            long next = acc.total + len;
                            if (next > maxRequestBodyBytes(pending.get(streamId))) {
                                // 单流超默认上限：保留已收字节（用于错误体 actual_bytes），后续数据读掉不累积
                                acc.total = next;
                                if (len > 0) {
                                    if (len > payload.length) payload = new byte[Math.max(len, payload.length * 2)];
                                    if (!readFully(in, payload, 0, len)) return;
                                }
                            } else if (connBodyBytes + len > MAX_CONN_BODY_BYTES) {
                                // 连接级并发未完成请求体累积超限：RST_STREAM(ENHANCE_YOUR_CALM) 并丢弃该流状态
                                bodies.remove(streamId);
                                pending.remove(streamId);
                                streamPending.remove(streamId);
                                connBodyBytes -= acc.len;
                                if (len > 0) {
                                    if (len > payload.length) payload = new byte[Math.max(len, payload.length * 2)];
                                    if (!readFully(in, payload, 0, len)) return;
                                }
                                synchronized (lock) {
                                    if (!closed) writer.rstStream(streamId, 0x0b);
                                }
                            } else {
                                acc.ensure(len);
                                if (len > 0 && !readFully(in, acc.buf, acc.len, len)) return;
                                acc.len += len;
                                acc.total = next;
                                connBodyBytes += len;
                            }
                        }
                        connPending += len;
                        if (connPending >= 65535) {
                            sendWindowUpdate(0, connPending);
                            connPending = 0;
                        }
                        if (in.available() == 0) flushLocked();
                        continue;
                    }

                    if (len > payload.length) payload = new byte[Math.max(len, payload.length * 2)];
                    if (len > 0 && !readFully(in, payload, len)) return;
                    if (contBlock != null && type != 0x09) {
                        throw new H2Violation(0x01, "expected CONTINUATION");
                    }

                    switch (type) {
                        case 0x01 -> { // HEADERS（支持 HEADERS 不带 END_HEADERS + CONTINUATION 分片，RFC 9113 §6.10）
                            if (contBlock != null) throw new H2Violation(0x01, "HEADERS inside CONTINUATION");
                            int off = (flags & 0x20) != 0 ? 5 : 0; // PRIORITY 字段
                            int end = len;
                            if ((flags & 0x08) != 0) { // PADDED
                                int pad = payload[end - 1] & 0xFF;
                                off++;
                                end -= pad;
                            }
                            if (end < off || end - off > MAX_HEADER_LIST_SIZE) {
                                throw new H2Violation(0x0b, "header block too large");
                            }
                            if ((flags & 0x04) != 0) { // END_HEADERS
                                onHeaders(streamId, flags, payload, off, end - off);
                            } else {
                                contBlock = new ByteArrayOutputStream(256);
                                contBlock.write(payload, off, end - off);
                                contStreamId = streamId;
                                contFlags = flags;
                            }
                        }
                        case 0x09 -> { // CONTINUATION：同一流连续分片，END_HEADERS 到达后统一解码
                            if (contBlock == null || streamId != contStreamId) {
                                throw new H2Violation(0x01, "unexpected CONTINUATION");
                            }
                            if (contBlock.size() + len > MAX_HEADER_LIST_SIZE) {
                                throw new H2Violation(0x0b, "header block too large");
                            }
                            contBlock.write(payload, 0, len);
                            if ((flags & 0x04) != 0) {
                                byte[] block = contBlock.toByteArray();
                                int f = contFlags;
                                contBlock = null;
                                contFlags = 0;
                                contStreamId = 0;
                                onHeaders(streamId, f, block, 0, block.length);
                            }
                        }
                        case 0x00 -> { // DATA（带 PADDED 的回退路径：拷贝进 BodyAcc）
                            StreamState dst = streams.isEmpty() ? null : streams.get(streamId);
                            boolean liveDuplex = dst != null && dst.route.duplex() != null && !dst.cancelled;
                            if (!liveDuplex && bodies.get(streamId) == null && pending.get(streamId) == null) {
                                streamPending.remove(streamId); // 拒绝/关闭流不补流级 WINDOW_UPDATE（B4）
                                break;
                            }
                            int sp = streamPending.getOrDefault(streamId, 0) + len;
                            if (sp >= (1 << 20)) {
                                sendWindowUpdate(streamId, sp);
                                sp = 0;
                            }
                            streamPending.put(streamId, sp);
                            if (liveDuplex) {
                                feedDuplex(dst, payload, 0, len);
                                if ((flags & 0x01) != 0) {
                                    dst.requestHalfClosed = true;
                                    dst.inbound.offer(Event.HALF_CLOSE);
                                    maybeRemoveStream(dst);
                                }
                                break;
                            }
                            if ((flags & 0x01) != 0) {
                                streamPending.remove(streamId);
                                BodyAcc acc = bodies.remove(streamId);
                                byte[] body;
                                long actualLen;
                                if (acc == null) {
                                    body = java.util.Arrays.copyOf(payload, len);
                                    actualLen = len;
                                } else {
                                    connBodyBytes -= acc.len;
                                    actualLen = acc.total + len;
                                    if (actualLen > maxRequestBodyBytes(pending.get(streamId))) {
                                        body = acc.finish();
                                    } else {
                                        acc.append(payload, 0, len);
                                        acc.total = actualLen;
                                        body = acc.finish();
                                    }
                                }
                                Map<String, String> headers = pending.remove(streamId);
                                handleRequest(streamId, headers == null ? Map.of() : headers, body, actualLen);
                            } else {
                                BodyAcc acc = bodies.get(streamId);
                                if (acc == null) {
                                    int expect = contentLength(pending.get(streamId));
                                    acc = new BodyAcc(expect > 0 ? expect : Math.max(len, 128));
                                    bodies.put(streamId, acc);
                                }
                                long next = acc.total + len;
                                if (next > maxRequestBodyBytes(pending.get(streamId))) {
                                    acc.total = next;
                                } else if (connBodyBytes + len > MAX_CONN_BODY_BYTES) {
                                    bodies.remove(streamId);
                                    pending.remove(streamId);
                                    streamPending.remove(streamId);
                                    connBodyBytes -= acc.len;
                                    synchronized (lock) {
                                        if (!closed) writer.rstStream(streamId, 0x0b);
                                    }
                                } else {
                                    acc.append(payload, 0, len);
                                    acc.total = next;
                                    connBodyBytes += len;
                                }
                            }
                        }
                        case 0x04 -> { // SETTINGS：解析对端 INITIAL_WINDOW_SIZE；非 ACK 时回 ACK
                            if ((flags & 0x01) == 0) {
                                applySettings(payload, len);
                                synchronized (lock) {
                                    writer.frame(0x04, 0x01, 0, EMPTY, 0, 0);
                                }
                            }
                        }
                        case 0x06 -> { // PING：非 ACK 时原样回 ACK
                            if ((flags & 0x01) == 0 && len == 8) {
                                synchronized (lock) {
                                    writer.frame(0x06, 0x01, 0, payload, 0, len);
                                }
                            }
                        }
                        case 0x08 -> { // WINDOW_UPDATE：连接级 / 流级发送窗口
                            if (len >= 4) {
                                int inc = ((payload[0] & 0x7F) << 24) | ((payload[1] & 0xFF) << 16)
                                        | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
                                applyWindowUpdate(streamId, inc);
                            }
                        }
                        case 0x03 -> { // RST_STREAM
                            BodyAcc dropped = bodies.remove(streamId);
                            if (dropped != null) connBodyBytes -= dropped.len;
                            pending.remove(streamId);
                            streamPending.remove(streamId);
                            resetStream(streamId);
                        }
                        case 0x07 -> { // GOAWAY
                            return;
                        }
                        default -> { }
                    }
                    if (type == 0x00) connPending += len;
                    if (connPending >= 65535) {
                        sendWindowUpdate(0, connPending);
                        connPending = 0;
                    }
                    if (in.available() == 0) flushLocked(); // 仅当输入缓冲已空（即将阻塞读）时 flush
                }
            } catch (H2Violation v) {
                try {
                    synchronized (lock) {
                        if (!closed) {
                            writer.goaway(lastPeerStreamId, v.code, v.getMessage());
                            out.flush();
                        }
                    }
                    // 半关闭写方向后短暂排空对端数据，避免 close 时未读数据触发 TCP RST 丢掉已写的 GOAWAY
                    try {
                        socket.shutdownOutput();
                    } catch (IOException ignored) {
                    }
                    try {
                        socket.setSoTimeout(100);
                        byte[] sink = new byte[8192];
                        int drained = 0;
                        while (drained < (1 << 20)) {
                            int n = in.read(sink);
                            if (n < 0) break;
                            drained += n;
                        }
                    } catch (IOException ignored) {
                    }
                } catch (IOException ignored) {
                }
            } finally {
                close();
            }
        }

        // ---- 发送流控 / 写调度 ----

        void applySettings(byte[] p, int len) {
            synchronized (lock) {
                for (int off = 0; off + 6 <= len; off += 6) {
                    int id = ((p[off] & 0xFF) << 8) | (p[off + 1] & 0xFF);
                    int val = ((p[off + 2] & 0xFF) << 24) | ((p[off + 3] & 0xFF) << 16)
                            | ((p[off + 4] & 0xFF) << 8) | (p[off + 5] & 0xFF);
                    if (id == 0x04) { // SETTINGS_INITIAL_WINDOW_SIZE：增量作用于所有已打开流
                        int delta = val - peerInitialWindow;
                        peerInitialWindow = val;
                        for (OutStream os : outStreams.values()) os.sendWindow += delta;
                    }
                }
                lock.notifyAll();
            }
        }

        void applyWindowUpdate(int streamId, int inc) {
            if (inc <= 0) return;
            synchronized (lock) {
                if (streamId == 0) {
                    connSendWindow += inc;
                } else {
                    OutStream os = outStreams.get(streamId);
                    if (os != null) os.sendWindow += inc;
                }
                lock.notifyAll();
            }
        }

        void resetStream(int streamId) {
            StreamState st;
            boolean first = false;
            synchronized (lock) {
                OutStream os = outStreams.remove(streamId);
                if (os != null) {
                    os.cancelled = true;
                    os.data.clear();
                    os.queuedBytes = 0;
                    ready.remove(os);
                    os.queued = false;
                }
                st = streams.get(streamId);
                if (st != null && !st.cancelled) {
                    st.cancelled = true;
                    st.requestHalfClosed = true;
                    cancelledStreams.incrementAndGet();
                    first = true;
                }
                lock.notifyAll();
            }
            if (st != null && first) {
                if (st.deadlineFuture != null) st.deadlineFuture.cancel(false);
                Thread ht = st.handlerThread;
                if (ht != null) ht.interrupt();
                st.inbound.offer(Event.CANCEL);
                maybeRemoveStream(st);
            }
        }

        void sendWindowUpdate(int streamId, int inc) throws IOException {
            synchronized (lock) {
                if (!closed) writer.windowUpdate(streamId, inc);
            }
        }

        void flushLocked() throws IOException {
            synchronized (lock) {
                if (!closed) out.flush();
            }
        }

        /** unary 响应：窗口足够走读线程内联单次写（热路径）；否则挂入流队列由写调度线程按窗口/轮转发。 */
        void sendUnary(int streamId, byte[] body, boolean grpc, boolean replay) throws IOException {
            byte[] headers = writer.responseHeaders(body.length, grpc, replay);
            synchronized (lock) {
                if (closed) return;
                int bl = body.length;
                if (bl <= connSendWindow && bl <= peerInitialWindow) {
                    writer.response(streamId, headers, body, grpc);
                    connSendWindow -= bl;
                    return;
                }
                OutStream os = new OutStream(streamId, peerInitialWindow);
                outStreams.put(streamId, os);
                writer.writeHeaders(streamId, headers, false);
                os.data.addLast(new Chunk(body, 0, bl));
                os.queuedBytes = bl;
                if (grpc) {
                    os.endOnData = false;
                    os.trailers = OK_TRAILERS; // gRPC 客户端要求 DATA 后跟 trailers(grpc-status: 0)
                } else {
                    os.endOnData = true;
                }
                enqueueReadyLocked(os);
                ensureWriterLocked();
            }
        }

        void sendError(int streamId, DubboxException e, boolean grpc) throws IOException {
            synchronized (lock) {
                if (!closed) writer.error(streamId, e, grpc);
            }
        }

        void sendResponseHeaders(int streamId, boolean grpc) throws IOException {
            synchronized (lock) {
                if (!closed) {
                    writer.writeHeaders(streamId, grpc ? Hpack.GRPC_RESPONSE_HEADERS : Hpack.RESPONSE_HEADERS, false);
                }
            }
        }

        void sendStreamTrailers(int streamId, DubboxException e) throws IOException {
            synchronized (lock) {
                if (!closed) writer.writeHeaders(streamId, buildTrailers(e), true);
            }
        }

        /** 流式消息入队：gRPC 帧前缀 + 消息，受流级/连接级发送窗口与 1 MiB 流级背压水位约束。 */
        void enqueueStreamMessage(StreamState st, byte[] message) throws IOException {
            int total = 5 + message.length;
            synchronized (lock) {
                if (closed) throw new IOException("connection closed");
                if (st.cancelled) throw new IOException("stream cancelled");
                OutStream cur = outStreams.get(st.id);
                // 热路径（全双工逐条回显）：该流无排队数据且连接/流窗口足够时，handler 线程内联直写并 flush，
                // 免去入队/唤醒写线程与整包 framed 拷贝（流式吞吐关键路径）。
                if ((cur == null || (cur.data.isEmpty() && cur.trailers == null && !cur.queued))
                        && total <= connSendWindow
                        && total <= (cur == null ? peerInitialWindow : cur.sendWindow)) {
                    if (cur == null) {
                        cur = new OutStream(st.id, peerInitialWindow);
                        outStreams.put(st.id, cur);
                    }
                    writer.streamMessage(st.id, message);
                    cur.sendWindow -= total;
                    connSendWindow -= total;
                    out.flush();
                    return;
                }
                while (!st.cancelled && !closed && outQueuedLocked(st.id) > STREAM_HIGH_WATER) {
                    try {
                        lock.wait(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted while waiting for stream backpressure");
                    }
                }
                if (closed) throw new IOException("connection closed");
                if (st.cancelled) throw new IOException("stream cancelled");
                byte[] framed = new byte[total];
                framed[1] = (byte) (message.length >>> 24);
                framed[2] = (byte) (message.length >>> 16);
                framed[3] = (byte) (message.length >>> 8);
                framed[4] = (byte) message.length;
                System.arraycopy(message, 0, framed, 5, message.length);
                OutStream os = outStreams.get(st.id);
                if (os == null) {
                    os = new OutStream(st.id, peerInitialWindow);
                    outStreams.put(st.id, os);
                }
                os.data.addLast(new Chunk(framed, 0, framed.length));
                os.queuedBytes += framed.length;
                enqueueReadyLocked(os);
                ensureWriterLocked();
            }
        }

        private long outQueuedLocked(int streamId) {
            OutStream os = outStreams.get(streamId);
            return os == null ? 0 : os.queuedBytes;
        }

        /** 结束响应：挂入 trailers（数据清空后发送）；dropPending=true 用于 deadline/取消时丢弃未发数据立即发 trailers。 */
        void finishStreamLocked(StreamState st, DubboxException e, boolean dropPending) {
            if (closed) return;
            if (st.cancelled && (e == null || !dropPending)) return; // 客户端取消后不再写 trailers
            OutStream os = outStreams.get(st.id);
            if (os == null) {
                os = new OutStream(st.id, peerInitialWindow);
                outStreams.put(st.id, os);
            }
            if (dropPending) {
                os.data.clear();
                os.queuedBytes = 0;
            }
            os.endOnData = false;
            os.trailers = e == null ? OK_TRAILERS : buildTrailers(e);
            enqueueReadyLocked(os);
            ensureWriterLocked();
        }

        private void ensureWriterLocked() {
            if (writerThread == null) {
                writerThread = new Thread(this::writerLoop, "dubbox-h2-writer");
                writerThread.setDaemon(true);
                writerThread.start();
            } else {
                lock.notifyAll();
            }
        }

        private void enqueueReadyLocked(OutStream os) {
            if (!os.queued && !os.cancelled && !os.responseDone) {
                ready.addLast(os);
                os.queued = true;
            }
        }

        private boolean canSendLocked(OutStream os) {
            if (!os.data.isEmpty()) return os.sendWindow > 0 && connSendWindow > 0;
            return os.trailers != null;
        }

        private boolean hasWorkLocked() {
            for (OutStream os : ready) {
                if (!os.cancelled && canSendLocked(os)) return true;
            }
            return false;
        }

        /** 按流轮转取下一个可发送的流（取出的流重新入队尾）。 */
        private OutStream nextWritableLocked() {
            int n = ready.size();
            for (int i = 0; i < n; i++) {
                OutStream os = ready.pollFirst();
                if (os == null) return null;
                os.queued = false;
                if (os.cancelled || os.responseDone) continue;
                if (os.data.isEmpty() && os.trailers == null) continue;
                boolean writable = canSendLocked(os);
                enqueueReadyLocked(os); // 仍在队列尾；若本轮发送完成由 removeOutStreamLocked 移除
                if (writable) return os;
            }
            return null;
        }

        private void sendOneFrameLocked(OutStream os) throws IOException {
            Chunk c = os.data.peekFirst();
            if (c != null) {
                int avail = Math.min(c.len, MAX_FRAME);
                avail = Math.min(avail, os.sendWindow);
                avail = Math.min(avail, connSendWindow);
                if (avail <= 0) return;
                boolean lastChunk = os.data.size() == 1 && c.len == avail;
                boolean end = lastChunk && os.endOnData;
                writer.writeDataFrame(os.id, c.buf, c.off, avail, end);
                c.off += avail;
                c.len -= avail;
                os.queuedBytes -= avail;
                connSendWindow -= avail;
                os.sendWindow -= avail;
                if (c.len == 0) os.data.removeFirst();
                if (end) {
                    os.responseDone = true;
                    removeOutStreamLocked(os);
                } else if (os.data.isEmpty() && os.trailers != null) {
                    writer.writeHeaders(os.id, os.trailers, true);
                    os.responseDone = true;
                    removeOutStreamLocked(os);
                }
                lock.notifyAll(); // 唤醒流级背压等待者
            } else if (os.trailers != null) {
                writer.writeHeaders(os.id, os.trailers, true);
                os.responseDone = true;
                removeOutStreamLocked(os);
            }
        }

        private void removeOutStreamLocked(OutStream os) {
            os.queued = false;
            ready.remove(os);
            outStreams.remove(os.id);
        }

        private void writerLoop() {
            try {
                while (true) {
                    synchronized (lock) {
                        while (!closed && !hasWorkLocked()) lock.wait();
                        if (closed) return;
                        int budget = 8; // 单次持锁最多 8 帧（约 128 KiB），避免阻塞读线程的小响应内联写
                        while (budget-- > 0) {
                            OutStream os = nextWritableLocked();
                            if (os == null) break;
                            sendOneFrameLocked(os);
                        }
                        out.flush();
                    }
                }
            } catch (Exception e) {
                synchronized (lock) {
                    closeLocked();
                }
            }
        }

        private void closeLocked() {
            if (closed) return;
            closed = true;
            ready.clear();
            outStreams.clear();
            lock.notifyAll();
            try { out.flush(); } catch (IOException ignored) {}
        }

        void close() {
            synchronized (lock) {
                closeLocked();
            }
        }

        // ---- 请求处理 ----

        /**
         * HEADERS（或 HEADERS+CONTINUATION 重组后的完整头块）统一入口：
         * 解码异常 → GOAWAY(COMPRESSION_ERROR)；头数/头列表大小超限 → GOAWAY(ENHANCE_YOUR_CALM)；
         * 并发流超上限 → RST_STREAM(REFUSED_STREAM)，不建状态、不起线程（主题 11）。
         */
        private void onHeaders(int streamId, int flags, byte[] src, int off, int len) throws IOException {
            if (streamId == 0) throw new H2Violation(0x01, "HEADERS on stream 0");
            Map<String, String> headers;
            try {
                headers = hpack.decode(src, off, len);
            } catch (RuntimeException e) {
                throw new H2Violation(0x09, "header decode error: " + e.getMessage());
            }
            try {
                Hpack.validateRequestHeaders(headers);
            } catch (IllegalArgumentException e) {
                throw new H2Violation(0x01, "invalid request headers: " + e.getMessage());
            }
            int headerBytes = 0;
            for (Map.Entry<String, String> e : headers.entrySet()) {
                headerBytes += e.getKey().length() + e.getValue().length() + 32;
            }
            if (headers.size() > MAX_HEADER_COUNT || headerBytes > MAX_HEADER_LIST_SIZE) {
                throw new H2Violation(0x0b, "header list too large");
            }
            if (pending.containsKey(streamId) || bodies.containsKey(streamId) || streams.containsKey(streamId)) {
                throw new H2Violation(0x01, "duplicate stream id");
            }
            int active = pending.size() + bodies.size() + streams.size();
            if (active >= MAX_CONCURRENT_STREAMS || globalStreams.get() >= maxGlobalStreams) {
                synchronized (lock) {
                    if (!closed) writer.rstStream(streamId, 0x07); // REFUSED_STREAM
                }
                return;
            }
            headers = applyGrpcTimeout(headers, System.currentTimeMillis());
            Route duplexRoute = null;
            if (!duplexHandlers.isEmpty()) {
                Route r = routes.get(headers.getOrDefault(":path", ""));
                if (r != null && r.duplex() != null) duplexRoute = r;
            }
            if (duplexRoute != null) { // 全双工/客户端流：HEADERS 到达即建流并启动 handler 线程
                startDuplexStream(streamId, headers, duplexRoute, (flags & 0x01) != 0);
            } else if ((flags & 0x01) != 0) { // END_STREAM：无 body，立即处理
                handleRequest(streamId, headers, EMPTY, 0);
            } else {
                pending.put(streamId, headers);
            }
        }

        private void handleRequest(int streamId, Map<String, String> h, byte[] body, long actualBodyLen) throws IOException {
            String path = h.getOrDefault(":path", "");
            String method = path.startsWith("/") ? path.substring(1) : path;
            boolean grpc = isGrpc(h);
            Route route = routes.get(path);
            if (route == null) {
                long started = System.nanoTime();
                DubboxException e = DubboxException.unknownMethod(method);
                sendError(streamId, e, grpc);
                recordServer(null, method, principal, e.code(), e.grpcCode(), 1, body,
                        System.nanoTime() - started, null);
                return;
            }
            long started = System.nanoTime();
            CallContext ctx = null;
            String status = "OK";
            int grpcCode = 0;
            String policyId = null;
            boolean streamStarted = false;
            boolean async = false;
            try {
                // 迁移桥端点（route.bridge）跳过信封校验：存量调用方不带信封头可通（spec §7.3）
                long validateNow = System.currentTimeMillis();
                if (!route.bridge()) {
                    dev.dubbox.core.EnvelopeValidator.validate(h, method, route.write(), expectedSchemaHash, validateNow);
                }
                verifyBudget(h, validateNow, route.bridge());
                ctx = CallContext.fromWire(h, principal);
                Interceptor ic = interceptor;
                if (ic != null) {
                    // 拦截器在信封校验之后、策略判定之前执行；拒绝以 DubboxException 抛出（fail-closed）
                    ic.onRequest(new Request(path, h, body));
                }
                // 主题 11：规范 §2 规则 4 默认单消息上限 4 MiB，不依赖 PolicySource（超限已在上游丢弃数据，不占内存）
                // gRPC 兼容形态：上限约束消息体（HTTP 请求体 = 5 字节帧前缀 + 消息体），actual_bytes 仍报原始请求体字节
                if (messageBodyBytes(actualBodyLen, grpc) > DEFAULT_MAX_MESSAGE_BYTES) {
                    throw DubboxException.messageTooLarge(DEFAULT_MAX_MESSAGE_BYTES,
                            (int) Math.min(actualBodyLen, Integer.MAX_VALUE));
                }
                if (policySource != null && !route.bridge()) {
                    PolicySnapshot snap = policySource.current();
                    MethodPolicy mp = snap.method(method);
                    if (mp != null && mp.deny()) {
                        policyId = mp.policyId();
                        throw DubboxException.policyDenied(mp.policyId(), mp.fixHint());
                    }
                    // spec §4.5：判定顺序 deny → max_message_bytes → max_qps_per_principal → handler
                    if (messageBodyBytes(body.length, grpc) > snap.maxMessageBytes()) {
                        throw DubboxException.messageTooLarge(snap.maxMessageBytes(), body.length);
                    }
                    if (mp != null && mp.maxQpsPerPrincipal() > 0
                            && !qpsLimiter.tryAcquire(method, principal, mp.maxQpsPerPrincipal(), System.nanoTime())) {
                        throw DubboxException.rateLimited(mp.maxQpsPerPrincipal(),
                                QpsLimiter.retryAfterMs(mp.maxQpsPerPrincipal()));
                    }
                }
                if (route.stream() != null) {
                    // 流式响应：HEADERS（不带 END_STREAM）→ 若干 DATA（gRPC 帧）→ trailers（grpc-status: 0）
                    sendResponseHeaders(streamId, grpc);
                    streamStarted = true;
                    async = true;
                    startLegacyStream(streamId, route, ctx, body, method, principal, started, policyId);
                } else {
                    byte[] respBody = route.handler().handle(ctx, body);
                    if (ic != null) {
                        Response r = ic.onResponse(new Response(200, "ok", 0, Map.of(), respBody));
                        if (r != null && r.body() != null) respBody = r.body();
                    }
                    sendUnary(streamId, respBody, grpc, ctx != null && ctx.idempotentReplay());
                }
            } catch (DubboxException e) {
                status = e.code();
                grpcCode = e.grpcCode();
                if (streamStarted) sendStreamTrailers(streamId, e); else sendError(streamId, e, grpc);
            } catch (Exception e) {
                DubboxException de = DubboxException.internal(
                        e.getMessage() == null ? "stream handler failed" : e.getMessage());
                status = de.code();
                grpcCode = de.grpcCode();
                if (streamStarted) sendStreamTrailers(streamId, de); else sendError(streamId, de, grpc);
            } finally {
                if (!async) {
                    recordServer(ctx, method, principal, status, grpcCode, 1, body,
                            System.nanoTime() - started, policyId);
                }
            }
        }

        // ---- 流式生命周期（P3-3：全双工 / 客户端流 / 取消 / deadline） ----

        private void startDuplexStream(int streamId, Map<String, String> h, Route route, boolean endStream)
                throws IOException {
            String path = h.getOrDefault(":path", "");
            String method = path.startsWith("/") ? path.substring(1) : path;
            boolean grpc = isGrpc(h);
            long started = System.nanoTime();
            CallContext ctx = null;
            boolean headersSent = false;
            try {
                long validateNow = System.currentTimeMillis();
                if (!route.bridge()) {
                    dev.dubbox.core.EnvelopeValidator.validate(h, method, route.write(), expectedSchemaHash, validateNow);
                }
                verifyBudget(h, validateNow, route.bridge());
                ctx = CallContext.fromWire(h, principal);
                String policyId = null;
                if (policySource != null && !route.bridge()) {
                    PolicySnapshot snap = policySource.current();
                    MethodPolicy mp = snap.method(method);
                    if (mp != null && mp.deny()) {
                        policyId = mp.policyId();
                        throw DubboxException.policyDenied(mp.policyId(), mp.fixHint());
                    }
                    if (mp != null && mp.maxQpsPerPrincipal() > 0
                            && !qpsLimiter.tryAcquire(method, principal, mp.maxQpsPerPrincipal(), System.nanoTime())) {
                        throw DubboxException.rateLimited(mp.maxQpsPerPrincipal(),
                                QpsLimiter.retryAfterMs(mp.maxQpsPerPrincipal()));
                    }
                }
                sendResponseHeaders(streamId, grpc); // 立即发响应头，客户端可据此进入全双工读写
                headersSent = true;
                StreamState st = new StreamState(streamId, route, ctx, method, principal, 0, started, policyId);
                st.sink = new StreamSinkImpl(this, st);
                streams.put(streamId, st);
                activeStreams.incrementAndGet();
                globalStreams.incrementAndGet();
                scheduleDeadline(st);
                if (endStream) {
                    st.requestHalfClosed = true;
                    st.inbound.offer(Event.HALF_CLOSE);
                }
                DuplexStreamHandler handler = route.duplex();
                try {
                    st.handlerThread = startThread("dubbox-stream", () -> runDuplexHandler(st, handler));
                } catch (RuntimeException ex) {
                    globalStreams.decrementAndGet();
                    activeStreams.decrementAndGet();
                    streams.remove(streamId, st);
                    synchronized (lock) { if (!closed) writer.rstStream(streamId, 0x07); }
                    return;
                }
                if (st.cancelled) st.handlerThread.interrupt();
            } catch (DubboxException e) {
                if (headersSent) sendStreamTrailers(streamId, e); else sendError(streamId, e, grpc);
                recordServer(ctx, method, principal, e.code(), e.grpcCode(), 1, EMPTY,
                        System.nanoTime() - started, null);
            } catch (Exception e) {
                DubboxException de = DubboxException.internal(
                        e.getMessage() == null ? "stream handler failed" : e.getMessage());
                if (headersSent) sendStreamTrailers(streamId, de); else sendError(streamId, de, grpc);
                recordServer(ctx, method, principal, de.code(), de.grpcCode(), 1, EMPTY,
                        System.nanoTime() - started, null);
            }
        }

        private void startLegacyStream(int streamId, Route route, CallContext ctx, byte[] body,
                                       String method, String principal, long started, String policyId) {
            StreamState st = new StreamState(streamId, route, ctx, method, principal, body.length, started, policyId);
            st.legacyBody = body;
            st.requestHalfClosed = true; // 请求体已收齐（legacy 路径），流可随 handler 结束而回收
            st.sink = new StreamSinkImpl(this, st);
            streams.put(streamId, st);
            activeStreams.incrementAndGet();
            globalStreams.incrementAndGet();
            scheduleDeadline(st);
            StreamHandler handler = route.stream();
            try {
                st.handlerThread = startThread("dubbox-stream", () -> runLegacyHandler(st, handler, body));
            } catch (RuntimeException ex) {
                globalStreams.decrementAndGet();
                activeStreams.decrementAndGet();
                streams.remove(streamId, st);
                try { synchronized (lock) { if (!closed) writer.rstStream(streamId, 0x07); } }
                catch (IOException ignored) { }
                return;
            }
            if (st.cancelled) st.handlerThread.interrupt();
        }

        private void scheduleDeadline(StreamState st) {
            long deadline = st.ctx == null ? 0 : st.ctx.deadlineMs();
            if (deadline <= 0) return;
            long delay = deadline - System.currentTimeMillis();
            if (delay <= 0) {
                timeoutStream(st);
                return;
            }
            st.deadlineFuture = TIMER.schedule(() -> timeoutStream(st), delay, TimeUnit.MILLISECONDS);
        }

        private void timeoutStream(StreamState st) {
            synchronized (lock) {
                if (st.cancelled || st.sink.ended() || st.handlerDone) return;
                st.cancelled = true;
                st.requestHalfClosed = true;
                cancelledStreams.incrementAndGet();
                lock.notifyAll();
            }
            DubboxException de = DubboxException.deadlineExpired(st.ctx != null ? st.ctx.deadlineMs() : 0);
            st.status = de.code();
            st.grpcCode = de.grpcCode();
            st.sink.endWithError(de, true); // 丢弃未发数据，立即写错误 trailers
            Thread ht = st.handlerThread;
            if (ht != null) ht.interrupt();
            st.inbound.offer(Event.CANCEL);
            maybeRemoveStream(st);
        }

        private void runDuplexHandler(StreamState st, DuplexStreamHandler handler) {
            try {
                handler.onStart(st.ctx, st.sink);
                while (!st.cancelled && !st.sink.ended()) {
                    Event ev;
                    try {
                        ev = st.inbound.poll(50, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        if (st.cancelled) break;
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (ev == null) continue;
                    if (ev == Event.CANCEL) break;
                    if (ev == Event.HALF_CLOSE) {
                        handler.onHalfClose(st.sink);
                        if (!st.sink.ended() && !st.cancelled) st.sink.end();
                        break;
                    }
                    try {
                        handler.onMessage(ev.message, st.sink);
                    } finally {
                        if (ev.message != null) st.inboundBytes.addAndGet(-ev.message.length);
                    }
                }
            } catch (Throwable t) {
                if (!st.cancelled && !st.sink.ended()) {
                    DubboxException de = t instanceof DubboxException d ? d
                            : DubboxException.internal(t.getMessage() == null ? "stream handler failed" : t.getMessage());
                    st.status = de.code();
                    st.grpcCode = de.grpcCode();
                    try {
                        st.sink.endWithError(de);
                    } catch (IOException ignored) {
                    }
                }
            } finally {
                if (st.cancelled) {
                    try {
                        handler.onCancel();
                    } catch (Throwable ignored) {
                    }
                }
                finishStreamState(st);
            }
        }

        private void runLegacyHandler(StreamState st, StreamHandler handler, byte[] body) {
            try {
                handler.handle(st.ctx, body, st.sink);
                if (!st.sink.ended() && !st.cancelled) st.sink.end();
            } catch (Throwable t) {
                if (!st.cancelled && !st.sink.ended()) {
                    DubboxException de = t instanceof DubboxException d ? d
                            : DubboxException.internal(t.getMessage() == null ? "stream handler failed" : t.getMessage());
                    st.status = de.code();
                    st.grpcCode = de.grpcCode();
                    try {
                        st.sink.endWithError(de);
                    } catch (IOException ignored) {
                    }
                }
            } finally {
                finishStreamState(st);
            }
        }

        private void finishStreamState(StreamState st) {
            st.handlerDone = true;
            if (st.deadlineFuture != null) st.deadlineFuture.cancel(false);
            if (st.route.duplex() != null && !st.requestHalfClosed && !st.cancelled) {
                // 服务端提前结束响应：按 gRPC 惯例发 RST_STREAM(NO_ERROR) 停止客户端继续上传
                try {
                    synchronized (lock) {
                        if (!closed) writer.frame(0x03, 0x00, st.id, rstNoError(), 0, 4);
                    }
                } catch (IOException ignored) {
                }
                st.requestHalfClosed = true;
            }
            maybeRemoveStream(st);
            activeStreams.decrementAndGet();
            globalStreams.decrementAndGet();
            recordServer(st.ctx, st.method, st.principal, st.status, st.grpcCode, 1,
                    st.legacyBody, System.nanoTime() - st.startedNanos, st.policyId);
        }

        private void maybeRemoveStream(StreamState st) {
            if (st.handlerDone && st.requestHalfClosed) streams.remove(st.id, st);
        }

        /**
         * 全双工入站 gRPC 帧解析（内存版，PADDED 回退路径）：按「5 字节帧头 → 精确长度消息体」状态机
         * 直接写入目标消息数组，完整消息入队交给 handler 线程（不再经过整包 parseBuf + 二次拷贝）。
         */
        private void feedDuplex(StreamState st, byte[] src, int off, int n) {
            if (st.cancelled || n <= 0) return;
            int p = off, end = off + n;
            while (p < end) {
                if (st.curMsg == null) {
                    int need = 5 - st.parseLen;
                    int take = Math.min(need, end - p);
                    System.arraycopy(src, p, st.parseBuf, st.parseLen, take);
                    st.parseLen += take;
                    p += take;
                    if (st.parseLen == 5) {
                        int mlen = ((st.parseBuf[1] & 0xFF) << 24) | ((st.parseBuf[2] & 0xFF) << 16)
                                | ((st.parseBuf[3] & 0xFF) << 8) | (st.parseBuf[4] & 0xFF);
                        st.parseLen = 0;
                        if (mlen < 0 || mlen > (4 << 20)) return; // 非法帧长度：丢弃后续
                        if (mlen == 0) {
                            if (!offerDuplexMessage(st, new byte[0])) return;
                            continue;
                        }
                        st.curMsg = new byte[mlen];
                        st.curLen = 0;
                    }
                } else {
                    int take = Math.min(st.curMsg.length - st.curLen, end - p);
                    System.arraycopy(src, p, st.curMsg, st.curLen, take);
                    st.curLen += take;
                    p += take;
                    if (st.curLen == st.curMsg.length) {
                        byte[] done = st.curMsg;
                        st.curMsg = null;
                        if (!offerDuplexMessage(st, done)) return;
                    }
                }
            }
        }

        /**
         * 全双工入站 gRPC 帧解析（DATA 无 PADDED 热路径）：直接从连接读入目标消息数组
         * （帧头 5 字节 + 消息体按 DATA 分片），零中间拷贝；读满返回 true。
         */
        private boolean readDuplexData(StreamState st, InputStream in, int len) throws IOException {
            if (st.cancelled) {
                return len == 0 || skipFully(in, len);
            }
            int remaining = len;
            while (remaining > 0) {
                if (st.curMsg == null) {
                    int need = Math.min(5 - st.parseLen, remaining);
                    if (!readFully(in, st.parseBuf, st.parseLen, need)) return false;
                    st.parseLen += need;
                    remaining -= need;
                    if (st.parseLen == 5) {
                        int mlen = ((st.parseBuf[1] & 0xFF) << 24) | ((st.parseBuf[2] & 0xFF) << 16)
                                | ((st.parseBuf[3] & 0xFF) << 8) | (st.parseBuf[4] & 0xFF);
                        st.parseLen = 0;
                        if (mlen < 0 || mlen > (4 << 20)) return skipFully(in, remaining); // 非法帧长度
                        if (mlen == 0) {
                            if (!offerDuplexMessage(st, new byte[0])) return skipFully(in, remaining);
                            continue;
                        }
                        st.curMsg = new byte[mlen];
                        st.curLen = 0;
                    }
                } else {
                    int take = Math.min(st.curMsg.length - st.curLen, remaining);
                    if (!readFully(in, st.curMsg, st.curLen, take)) return false;
                    st.curLen += take;
                    remaining -= take;
                    if (st.curLen == st.curMsg.length) {
                        byte[] done = st.curMsg;
                        st.curMsg = null;
                        if (!offerDuplexMessage(st, done)) return skipFully(in, remaining);
                    }
                }
            }
            return true;
        }

        /** 全双工入站消息入队：条数 + 字节双上限（B3），超限 → RST_STREAM(ENHANCE_YOUR_CALM) + 取消流。 */
        private boolean offerDuplexMessage(StreamState st, byte[] msg) {
            if (st.cancelled) return false;
            long next = st.inboundBytes.addAndGet(msg.length);
            if (st.inbound.size() >= MAX_DUPLEX_INBOUND_QUEUE || next > maxDuplexInboundBytes) {
                duplexQueueOverflow(st);
                return false;
            }
            st.inbound.offer(Event.message(msg));
            return true;
        }

        /** 全双工入站队列上限（主题 11 + B3）：超限 → RST_STREAM(ENHANCE_YOUR_CALM) + 取消流，避免慢消费者内存放大。 */
        private void duplexQueueOverflow(StreamState st) {
            if (st.cancelled) return;
            try {
                synchronized (lock) {
                    if (!closed) writer.rstStream(st.id, 0x0b);
                }
            } catch (IOException ignored) {
            }
            resetStream(st.id);
            st.inbound.clear();
            st.inboundBytes.set(0);
        }

        private boolean skipFully(InputStream in, int n) throws IOException {
            if (n <= 0) return true;
            byte[] sink = new byte[Math.min(n, 1 << 16)];
            int left = n;
            while (left > 0) {
                int take = Math.min(sink.length, left);
                if (!readFully(in, sink, 0, take)) return false;
                left -= take;
            }
            return true;
        }
    }

    /** 流式响应写端：send → DATA（gRPC 帧，受发送窗口约束），end → trailers（幂等）。 */
    private final class StreamSinkImpl implements StreamSink {
        private final Conn conn;
        private final StreamState state;
        private volatile boolean ended;

        StreamSinkImpl(Conn conn, StreamState state) {
            this.conn = conn;
            this.state = state;
        }

        @Override
        public void send(byte[] message) throws IOException {
            if (ended) throw new IOException("stream already ended");
            if (state.cancelled) throw new IOException("stream cancelled");
            conn.enqueueStreamMessage(state, message);
        }

        @Override
        public void end() throws IOException {
            endWithError(null, false);
        }

        @Override
        public void endWithError(DubboxException error) throws IOException {
            endWithError(error, false);
        }

        void endWithError(DubboxException error, boolean dropPending) {
            synchronized (conn.lock) {
                if (ended) return;
                ended = true;
                conn.finishStreamLocked(state, error, dropPending);
            }
        }

        boolean ended() {
            return ended;
        }

        @Override
        public boolean isCancelled() {
            return state.cancelled;
        }
    }

    /** 流式调用状态：handler 线程 + 入站事件队列 + 出站 sink + deadline 定时器。 */
    private static final class StreamState {
        final int id;
        final Route route;
        final CallContext ctx;
        final String method;
        final String principal;
        final int requestBytes;
        final long startedNanos;
        final String policyId;
        final LinkedBlockingQueue<Event> inbound = new LinkedBlockingQueue<>();
        final AtomicLong inboundBytes = new AtomicLong(); // 全双工入站队列字节记账（B3）
        final byte[] parseBuf = new byte[5];
        int parseLen;
        byte[] curMsg;
        int curLen;
        byte[] legacyBody;
        volatile StreamSinkImpl sink;
        volatile boolean cancelled;
        volatile boolean requestHalfClosed;
        volatile boolean handlerDone;
        volatile Thread handlerThread;
        volatile ScheduledFuture<?> deadlineFuture;
        volatile String status = "OK";
        volatile int grpcCode;

        StreamState(int id, Route route, CallContext ctx, String method, String principal,
                    int requestBytes, long startedNanos, String policyId) {
            this.id = id;
            this.route = route;
            this.ctx = ctx;
            this.method = method;
            this.principal = principal;
            this.requestBytes = requestBytes;
            this.startedNanos = startedNanos;
            this.policyId = policyId;
        }
    }

    private static final class Event {
        static final Event CANCEL = new Event(0, null);
        static final Event HALF_CLOSE = new Event(1, null);
        final int kind;
        final byte[] message;

        Event(int kind, byte[] message) {
            this.kind = kind;
            this.message = message;
        }

        static Event message(byte[] m) {
            return new Event(2, m);
        }
    }

    // 主题 15：服务端遥测属性 Map 按（方法, status, grpcCode）缓存（调用方只读；sink 不得修改）。
    private final ConcurrentHashMap<String, Map<String, String>> serverAttrCache = new ConcurrentHashMap<>();
    private final ThreadLocal<ServerAttrLast> serverAttrLast = ThreadLocal.withInitial(ServerAttrLast::new);

    private static final class ServerAttrLast {
        String method;
        String status;
        int grpcCode;
        Map<String, String> attrs;
    }

    private Map<String, String> serverAttrs(String method, String status, int grpcCode) {
        ServerAttrLast last = serverAttrLast.get();
        if (last.attrs != null && last.grpcCode == grpcCode && last.method.equals(method)
                && (last.status == status || (last.status != null && last.status.equals(status)))) {
            return last.attrs; // 热路径：同方法/状态/码零分配
        }
        String key = method + '|' + status + '|' + grpcCode;
        Map<String, String> m = serverAttrCache.get(key);
        if (m == null) {
            m = Map.of("rpc.method", method, "status", status, "rpc.grpc.status_code", Integer.toString(grpcCode));
            if (serverAttrCache.size() >= 512) serverAttrCache.clear();
            serverAttrCache.putIfAbsent(key, m);
        }
        last.method = method; last.status = status; last.grpcCode = grpcCode; last.attrs = m;
        return m;
    }

    private void recordServer(CallContext ctx, String method, String injectedPrincipal, String status,
                              int grpcCode, int attempts, byte[] body, long durationNanos, String policyId) {
        boolean needLedger = ledger != null && ledger != CallLedger.NOOP;
        boolean needTelemetry = telemetry != null && telemetry != TelemetrySink.NOOP;
        if (!needLedger && !needTelemetry) return;
        try {
            if (needTelemetry) {
                telemetry.emit(TelemetrySink.SERVER_DURATION, "ms", durationNanos / 1_000_000.0,
                        serverAttrs(method, status, grpcCode));
                if ("DUBBOX_POLICY_DENIED".equals(status)) {
                    telemetry.emit(TelemetrySink.POLICY_DENIED, "1", 1, Map.of("rpc.method", method));
                } else if ("DUBBOX_BUDGET_EXHAUSTED".equals(status)) {
                    telemetry.emit(TelemetrySink.BUDGET_EXHAUSTED, "1", 1, Map.of("rpc.method", method));
                } else if ("DUBBOX_RATE_LIMITED".equals(status)) {
                    telemetry.emit(TelemetrySink.RATE_LIMITED, "1", 1, Map.of("rpc.method", method));
                } else if ("DUBBOX_MESSAGE_TOO_LARGE".equals(status)) {
                    telemetry.emit(TelemetrySink.MESSAGE_TOO_LARGE, "1", 1, Map.of("rpc.method", method));
                }
            }
            if (needLedger) {
                ledger.record(CallRecord.threadLocalBuilder()
                        .timestampMs(System.currentTimeMillis())
                        .side("server")
                        .method(method)
                        .principal(ctx != null ? ctx.principal() : injectedPrincipal)
                        .tenant(ctx == null ? null : ctx.tenant())
                        .intent(ctx == null ? null : ctx.intent())
                        .delegationHash(ctx == null || ctx.delegation() == null ? null : Hashes.sha256Hex(ctx.delegation()))
                        .schemaHash(ctx == null ? null : ctx.schemaHash())
                        .budgetId(CallRecord.budgetIdOf(ctx == null ? null : ctx.budgetToken()))
                        .attempts(attempts)
                        .status(status)
                        .grpcCode(grpcCode)
                        .latencyNanos(durationNanos)
                        .requestBytes(body == null ? 0 : body.length)
                        .requestBody(body)
                        .policyId(policyId)
                        .build());
            }
        } catch (RuntimeException ignored) {
            // 遥测/审计失败不得影响请求
        }
    }

    /**
     * 连接级写缓冲：小响应把 HEADERS+DATA 拼进同一缓冲区后一次 write（热路径）；
     * 大响应/受流控帧按 9 字节帧头 + 原始 payload 区间直接写连接 BufferedOutputStream（64 KiB），
     * 不再为整个响应体分配/拷贝临时数组。所有方法调用方须持有连接 lock。
     */
    private static final class Writer {
        private final OutputStream out;
        private byte[] buf = new byte[1024];
        private final byte[] hdr9 = new byte[9];
        private final byte[] prefix5 = new byte[5];
        private int cachedContentLength = -1;
        private byte[] cachedResponseHeaders;
        private int cachedGrpcLength = -1;
        private byte[] cachedGrpcHeaders;

        Writer(OutputStream out) { this.out = out; }

        /** 重放命中（spec 0.6 §6.1）：追加 dubbox-idempotent-replay: true（罕见路径不缓存，热路径零改动）。 */
        byte[] responseHeadersWithReplay(int contentLength, boolean grpc) {
            return Hpack.responseHeadersWithReplay(contentLength, grpc);
        }

        /** 每连接缓存上一次的 unary 响应头块（基准/服务场景响应体长度稳定时零分配）。 */
        byte[] responseHeaders(int contentLength, boolean grpc, boolean replay) {
            if (replay) return responseHeadersWithReplay(contentLength, grpc);
            if (grpc) {
                if (contentLength == cachedGrpcLength) return cachedGrpcHeaders;
                byte[] h = Hpack.grpcResponseHeaders(contentLength);
                cachedGrpcLength = contentLength;
                cachedGrpcHeaders = h;
                return h;
            }
            if (contentLength == cachedContentLength) return cachedResponseHeaders;
            byte[] h = Hpack.responseHeaders(contentLength);
            cachedContentLength = contentLength;
            cachedResponseHeaders = h;
            return h;
        }

        private void ensure(int n) {
            if (buf.length < n) buf = new byte[Math.max(n, buf.length * 2)];
        }

        private int header(int p, int type, int flags, int streamId, int len) {
            buf[p] = (byte) (len >>> 16);
            buf[p + 1] = (byte) (len >>> 8);
            buf[p + 2] = (byte) len;
            buf[p + 3] = (byte) type;
            buf[p + 4] = (byte) flags;
            buf[p + 5] = (byte) ((streamId >>> 24) & 0x7F);
            buf[p + 6] = (byte) (streamId >>> 16);
            buf[p + 7] = (byte) (streamId >>> 8);
            buf[p + 8] = (byte) streamId;
            return p + 9;
        }

        private static void writeHeader(byte[] b, int type, int flags, int streamId, int len) {
            b[0] = (byte) (len >>> 16);
            b[1] = (byte) (len >>> 8);
            b[2] = (byte) len;
            b[3] = (byte) type;
            b[4] = (byte) flags;
            b[5] = (byte) ((streamId >>> 24) & 0x7F);
            b[6] = (byte) (streamId >>> 16);
            b[7] = (byte) (streamId >>> 8);
            b[8] = (byte) streamId;
        }

        void frame(int type, int flags, int streamId, byte[] payload, int off, int len) throws IOException {
            ensure(9 + len);
            int p = header(0, type, flags, streamId, len);
            if (len > 0) System.arraycopy(payload, off, buf, p, len);
            out.write(buf, 0, p + len);
        }

        void writeHeaders(int streamId, byte[] block, boolean endStream) throws IOException {
            int hl = block.length;
            ensure(9 + hl);
            int p = header(0, 0x01, endStream ? (0x04 | 0x01) : 0x04, streamId, hl);
            System.arraycopy(block, 0, buf, p, hl);
            out.write(buf, 0, p + hl);
        }

        void writeDataFrame(int streamId, byte[] payload, int off, int len, boolean endStream) throws IOException {
            writeHeader(hdr9, 0x00, endStream ? 0x01 : 0x00, streamId, len);
            out.write(hdr9, 0, 9);
            if (len > 0) out.write(payload, off, len);
        }

        /**
         * 小响应（≤16 KiB）热路径：HEADERS(END_HEADERS) + DATA(END_STREAM) 合并为一次 write；
         * 大响应（对端窗口足够大时内联）走 HEADERS + 16 KiB 分片直写。
         * grpcTrailers=true（gRPC 兼容形态）：DATA 不带 END_STREAM，末尾追加 trailers(grpc-status: 0)。
         */
        void response(int streamId, byte[] headers, byte[] body, boolean grpcTrailers) throws IOException {
            int hl = headers.length, bl = body.length;
            if (bl > MAX_FRAME) {
                writeHeaders(streamId, headers, false);
                int off = 0;
                while (off < bl) {
                    int n = Math.min(MAX_FRAME, bl - off);
                    writeDataFrame(streamId, body, off, n, !grpcTrailers && off + n >= bl);
                    off += n;
                }
                if (grpcTrailers) writeHeaders(streamId, OK_TRAILERS, true);
                return;
            }
            int tl = grpcTrailers ? OK_TRAILERS.length : 0;
            ensure(9 + hl + 9 + bl + (grpcTrailers ? 9 + tl : 0));
            int p = header(0, 0x01, 0x04, streamId, hl);
            System.arraycopy(headers, 0, buf, p, hl);
            p += hl;
            if (bl == 0) {
                p = header(p, 0x00, grpcTrailers ? 0x00 : 0x01, streamId, 0);
            } else {
                p = header(p, 0x00, grpcTrailers ? 0x00 : 0x01, streamId, bl);
                System.arraycopy(body, 0, buf, p, bl);
                p += bl;
            }
            if (grpcTrailers) {
                p = header(p, 0x01, 0x04 | 0x01, streamId, tl);
                System.arraycopy(OK_TRAILERS, 0, buf, p, tl);
                p += tl;
            }
            out.write(buf, 0, p);
        }

        void error(int streamId, DubboxException e, boolean grpc) throws IOException {
            byte[] block = buildErrorHeaders(e, grpc);
            // trailers-only：HEADERS 携带 grpc-status/grpc-message + dubbox-error-* 摘要，END_STREAM
            frame(0x01, 0x04 | 0x01, streamId, block, 0, block.length);
        }

        /**
         * 流式消息直写（调用方持锁且窗口足够）：5 字节 gRPC 前缀 + 消息体按 16 KiB 分片写 DATA 帧，
         * 不分配整包 framed 缓冲、不二次拷贝（前缀与消息体分段写入连接写缓冲）。
         */
        void streamMessage(int streamId, byte[] message) throws IOException {
            int total = 5 + message.length;
            prefix5[0] = 0;
            prefix5[1] = (byte) (message.length >>> 24);
            prefix5[2] = (byte) (message.length >>> 16);
            prefix5[3] = (byte) (message.length >>> 8);
            prefix5[4] = (byte) message.length;
            int off = 0;
            while (off < total) {
                int n = Math.min(MAX_FRAME, total - off);
                writeHeader(hdr9, 0x00, 0x00, streamId, n);
                out.write(hdr9, 0, 9);
                int p = 0;
                if (off < 5) {
                    int pn = Math.min(n, 5 - off);
                    out.write(prefix5, off, pn);
                    p += pn;
                }
                if (p < n) {
                    out.write(message, off + p - 5, n - p);
                }
                off += n;
            }
        }

        /** 一条流式消息：gRPC 帧前缀（1B 压缩标志 + 4B 大端长度）+ 消息，超过 16 KiB 分片为多个 DATA 帧。 */
        void streamData(int streamId, byte[] message) throws IOException {
            int total = 5 + message.length;
            byte[] framed = new byte[total];
            framed[0] = 0;
            framed[1] = (byte) (message.length >>> 24);
            framed[2] = (byte) (message.length >>> 16);
            framed[3] = (byte) (message.length >>> 8);
            framed[4] = (byte) message.length;
            System.arraycopy(message, 0, framed, 5, message.length);
            int off = 0;
            while (off < total) {
                int n = Math.min(MAX_FRAME, total - off);
                frame(0x00, 0x00, streamId, framed, off, n);
                off += n;
            }
            out.flush();
        }

        /** 流结束 trailers：HEADERS(END_HEADERS|END_STREAM)，仅尾部头（不带 :status 伪头）；e=null 表示 grpc-status 0。 */
        void streamTrailers(int streamId, DubboxException e) throws IOException {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (e == null) {
                writeLiteral(bo, "grpc-status", "0");
            } else {
                appendErrorFields(bo, e);
            }
            byte[] block = bo.toByteArray();
            frame(0x01, 0x04 | 0x01, streamId, block, 0, block.length);
            out.flush();
        }

        void windowUpdate(int streamId, int inc) throws IOException {
            ensure(13);
            int p = header(0, 0x08, 0x00, streamId, 4);
            buf[p] = (byte) (inc >>> 24);
            buf[p + 1] = (byte) (inc >>> 16);
            buf[p + 2] = (byte) (inc >>> 8);
            buf[p + 3] = (byte) inc;
            out.write(buf, 0, p + 4);
        }

        /** RST_STREAM（流级错误码：REFUSED_STREAM 0x07 / ENHANCE_YOUR_CALM 0x0b）。 */
        void rstStream(int streamId, int errorCode) throws IOException {
            ensure(13);
            int p = header(0, 0x03, 0x00, streamId, 4);
            buf[p] = (byte) (errorCode >>> 24);
            buf[p + 1] = (byte) (errorCode >>> 16);
            buf[p + 2] = (byte) (errorCode >>> 8);
            buf[p + 3] = (byte) errorCode;
            out.write(buf, 0, p + 4);
        }

        /** GOAWAY：lastStreamId(4) + errorCode(4) + 截断的 debug 字节（≤256）。 */
        void goaway(int lastStreamId, int errorCode, String debug) throws IOException {
            byte[] dbg = debug == null ? EMPTY : debug.getBytes(StandardCharsets.UTF_8);
            int dl = Math.min(dbg.length, 256);
            ensure(9 + 8 + dl);
            int p = header(0, 0x07, 0x00, 0, 8 + dl);
            buf[p] = (byte) ((lastStreamId >>> 24) & 0x7F);
            buf[p + 1] = (byte) (lastStreamId >>> 16);
            buf[p + 2] = (byte) (lastStreamId >>> 8);
            buf[p + 3] = (byte) lastStreamId;
            buf[p + 4] = (byte) (errorCode >>> 24);
            buf[p + 5] = (byte) (errorCode >>> 16);
            buf[p + 6] = (byte) (errorCode >>> 8);
            buf[p + 7] = (byte) errorCode;
            if (dl > 0) System.arraycopy(dbg, 0, buf, p + 8, dl);
            out.write(buf, 0, p + 8 + dl);
        }
    }

    /** 请求体累加器：按 content-length 预分配，避免 ByteArrayOutputStream 多次扩容与 toByteArray 二次拷贝。 */
    private static final class BodyAcc {
        private byte[] buf;
        private int len;
        long total; // 已接收字节总数（含超限后丢弃的部分，用于错误体 actual_bytes）

        BodyAcc(int initial) {
            this.buf = new byte[Math.max(initial, 1)];
        }

        void ensure(int n) {
            int need = len + n;
            if (need > buf.length) {
                int cap = Math.max(need, buf.length * 2);
                buf = java.util.Arrays.copyOf(buf, cap);
            }
        }

        void append(byte[] src, int off, int n) {
            ensure(n);
            System.arraycopy(src, off, buf, len, n);
            len += n;
        }

        byte[] finish() {
            return len == buf.length ? buf : java.util.Arrays.copyOf(buf, len);
        }
    }

    private static int contentLength(Map<String, String> hdrs) {
        if (hdrs == null) return 0;
        String v = hdrs.get("content-length");
        if (v == null) return 0;
        try {
            int n = Integer.parseInt(v);
            return n > 0 && n <= (8 << 20) ? n : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static final byte[] OK_TRAILERS = buildTrailers(null);
    private static final byte[] RST_NO_ERROR = new byte[]{0, 0, 0, 0};

    private static byte[] rstNoError() {
        return RST_NO_ERROR;
    }

    /** 流 trailers 头块（HEADERS END_STREAM）：e=null → grpc-status: 0；否则带 grpc-status/grpc-message/dubbox-error-*。 */
    private static byte[] buildTrailers(DubboxException e) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (e == null) {
            writeLiteral(bo, "grpc-status", "0");
        } else {
            appendErrorFields(bo, e);
        }
        return bo.toByteArray();
    }

    /**
     * 统一 deadline（P3-3）：gRPC 标准头 {@code grpc-timeout}（如 {@code 100m}）换算为绝对截止时间；
     * 与 {@code dubbox-deadline} 同时存在时取更严格（更早）者；缺失 dubbox-deadline 时由它补齐。
     */
    static Map<String, String> applyGrpcTimeout(Map<String, String> h, long nowMs) {
        String gt = h.get("grpc-timeout");
        if (gt == null) return h;
        long ms = parseGrpcTimeoutMs(gt);
        if (ms <= 0) return h;
        long deadline = nowMs + ms;
        String dl = h.get("dubbox-deadline");
        if (dl != null) {
            long existing;
            try {
                existing = Long.parseLong(dl);
            } catch (NumberFormatException e) {
                return h; // 非法 dubbox-deadline 交由 EnvelopeValidator 报 DUBBOX_DEADLINE_INVALID
            }
            if (existing <= deadline) return h;
        }
        Map<String, String> copy = new HashMap<>(h);
        copy.put("dubbox-deadline", Long.toString(deadline));
        return copy;
    }

    /** gRPC timeout 语法：1–8 位十进制数字 + 单位 H/M/S/m/u/n；非法返回 0（忽略）。 */
    static long parseGrpcTimeoutMs(String s) {
        if (s == null || s.length() < 2) return 0;
        char unit = s.charAt(s.length() - 1);
        int digits = s.length() - 1;
        if (digits > 8) return 0;
        long v = 0;
        for (int i = 0; i < digits; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return 0;
            v = v * 10 + (c - '0');
        }
        long unitNanos = switch (unit) {
            case 'H' -> 3_600_000_000_000L;
            case 'M' -> 60_000_000_000L;
            case 'S' -> 1_000_000_000L;
            case 'm' -> 1_000_000L;
            case 'u' -> 1_000L;
            case 'n' -> 1L;
            default -> 0L;
        };
        if (unitNanos == 0) return 0;
        if (v > Long.MAX_VALUE / unitNanos) return Long.MAX_VALUE / 1_000_000L;
        long nanos = v * unitNanos;
        if (nanos == 0) return 1; // 0n 等：按 1ms 最小超时处理
        return Math.max(1, (nanos + 999_999L) / 1_000_000L);
    }

    private Thread startThread(String name, Runnable task) {
        if (isVirtualThreadSupported()) {
            try {
                Method m = Thread.class.getMethod("startVirtualThread", Runnable.class);
                return (Thread) m.invoke(null, task);
            } catch (Exception ignored) {
                // Java 17：回退平台线程
            }
        }
        if (platformThreads.get() >= maxWorkerThreads) {
            throw new IllegalStateException("platform worker thread limit reached: " + maxWorkerThreads);
        }
        platformThreads.incrementAndGet();
        Thread t = new Thread(() -> {
            try { task.run(); } finally { platformThreads.decrementAndGet(); }
        }, name);
        t.setDaemon(true);
        try {
            t.start();
        } catch (RuntimeException e) {
            platformThreads.decrementAndGet();
            throw e;
        }
        return t;
    }

    private static byte[] buildErrorHeaders(DubboxException e, boolean grpc) {
        // 静态索引：:status 200（0x88）+ 字面量头（无索引）：grpc-status、grpc-message、dubbox-error-* 摘要；
        // gRPC 兼容形态额外带 content-type: application/grpc（gRPC 客户端校验响应内容类型）
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (grpc) {
            out.write(Hpack.GRPC_RESPONSE_HEADERS, 0, Hpack.GRPC_RESPONSE_HEADERS.length);
        } else {
            out.write(0x88);
        }
        appendErrorFields(out, e);
        return out.toByteArray();
    }

    /** gRPC 兼容形态的 5 字节帧前缀：不计入「单消息」上限（spec §4.5 澄清）。 */
    private static final int GRPC_FRAME_PREFIX = 5;

    /**
     * 请求体的原始字节上限（读路径累积用）：非 gRPC = 4 MiB；gRPC = 4 MiB + 5（帧前缀）。
     * 单消息上限约束的是消息体，不是 HTTP 请求体（spec §4.5：actual_bytes 仍报告原始请求体字节）。
     */
    private static int maxRequestBodyBytes(Map<String, String> headers) {
        return DEFAULT_MAX_MESSAGE_BYTES + (isGrpc(headers) ? GRPC_FRAME_PREFIX : 0);
    }

    /** 该请求体的「消息体」字节数（gRPC 兼容形态扣除 5 字节帧前缀；不足 5 按 0）。 */
    private static long messageBodyBytes(long actualBodyLen, boolean grpc) {
        if (!grpc) return actualBodyLen;
        return actualBodyLen > GRPC_FRAME_PREFIX ? actualBodyLen - GRPC_FRAME_PREFIX : 0;
    }

    /** 请求 content-type 以 application/grpc 开头即按 gRPC 兼容形态响应（spec §2）。 */
    private static boolean isGrpc(Map<String, String> h) {
        String ct = h.get("content-type");
        return ct != null && ct.startsWith("application/grpc");
    }

    /** 错误摘要字段（grpc-status / grpc-message / dubbox-error-*）：trailers-only 头块与流 trailers 共用。 */
    private static void appendErrorFields(ByteArrayOutputStream out, DubboxException e) {
        writeLiteral(out, "grpc-status", Integer.toString(e.grpcCode()));
        writeLiteral(out, "grpc-message", e.fixHint());
        writeLiteral(out, "dubbox-error-code", e.code());
        writeLiteral(out, "dubbox-error-retryable", Boolean.toString(e.retryable()));
        writeLiteral(out, "dubbox-error-retry-after-ms", Long.toString(e.retryAfterMs()));
        e.details().forEach((k, v) -> writeLiteral(out, "dubbox-error-details-" + k, v));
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

    /** 宣告 HPACK 动态表上限（RFC 9113 §6.5.2）；0 = 禁用动态表，默认 4,096。 */
    public H2Server headerTableSize(int maxBytes) {
        if (maxBytes < 0 || maxBytes > (1 << 24)) {
            throw new IllegalArgumentException("invalid SETTINGS_HEADER_TABLE_SIZE: " + maxBytes);
        }
        this.headerTableSize = maxBytes;
        this.settingsPayload = buildSettings(maxBytes);
        return this;
    }

    int headerTableSize() {
        return headerTableSize;
    }

    private static byte[] buildSettings(int headerTableSize) {
        // INITIAL_WINDOW_SIZE = 1 MiB（窗口足够大，避免每请求 WINDOW_UPDATE 帧）；
        // SETTINGS 条目 = 2 字节 ID + 4 字节值 = 6 字节
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeSetting(out, 0x01, headerTableSize); // SETTINGS_HEADER_TABLE_SIZE（F6：HPACK 动态表上限协商）
        writeSetting(out, 0x04, 1 << 20); // SETTINGS_INITIAL_WINDOW_SIZE
        writeSetting(out, 0x03, MAX_CONCURRENT_STREAMS); // SETTINGS_MAX_CONCURRENT_STREAMS（抗 DoS 默认 100）
        writeSetting(out, 0x06, MAX_HEADER_LIST_SIZE); // SETTINGS_MAX_HEADER_LIST_SIZE
        return out.toByteArray();
    }

    private static void writeSetting(ByteArrayOutputStream out, int id, int value) {
        out.write((id >>> 8) & 0xFF);
        out.write(id & 0xFF);
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static boolean readFully(InputStream in, byte[] b, int len) throws IOException {
        return readFully(in, b, 0, len);
    }

    private static boolean readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        int p = off, end = off + len;
        while (p < end) {
            int n = in.read(b, p, end - p);
            if (n < 0) return false;
            p += n;
        }
        return true;
    }

    private static byte[] readNBytes(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        if (!readFully(in, buf, n)) throw new EOFException();
        return buf;
    }

    @Override
    public Response handle(Request request) {
        throw new UnsupportedOperationException("H2Server.handle 由帧循环驱动");
    }
}
