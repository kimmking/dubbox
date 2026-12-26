package dev.dubbox.core.gov;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.Client;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Hashes;
import dev.dubbox.core.Interceptor;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.Transport;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

/**
 * 客户端治理执行点（白皮书 6.6 内核最小集）：
 * Resolver → PolicyCache（deny）→ 3 选 1 Balancer → Transport → RetryBudget（全抖动退避）
 * → Call Ledger / Telemetry。仅安全方法或带幂等键的写调用允许重试；预算/策略拒绝不重试。
 */
public final class GovernedClient implements Client {
    private static final byte[] EMPTY = new byte[0];

    private final Resolver resolver;
    private final Balancer balancer;
    private final PolicySource policySource;
    private final PolicyEngine policyEngine; // ROADMAP 主题 5：可插拔策略评估点（本地快照 / OPA / Cedar）
    private final RetryBudget retryBudget;
    private final TransportFactory transportFactory;
    private final CallLedger ledger;
    private final TelemetrySink telemetry;
    private final List<Interceptor> interceptors;
    private final long backoffBaseMs;
    private final long backoffCapMs;
    private final LongSupplier clockMs;
    private final Sleeper sleeper;
    private final Map<String, Transport> transports = new ConcurrentHashMap<>();
    // 主题 15（性能残留收口）：按方法名缓存解析结果（full / service / "/"+full），消除每次调用的字符串拼接与 substring；
    // 有界（≤ 1024 方法），超限清空重建（与 WasmModule 模块缓存同策略）。
    private final ConcurrentHashMap<String, MethodParts> methodParts = new ConcurrentHashMap<>();
    // 主题 15：遥测属性 Map 复用（rpc.method 固定、status/grpc_code 有限）——避免每次调用 2 个 Map.of + Integer.toString 分配。
    private final ConcurrentHashMap<String, Map<String, String>> attrCache = new ConcurrentHashMap<>();
    private static final int METHOD_CACHE_LIMIT = 1024;
    private static final int ATTR_CACHE_LIMIT = 512;
    private record MethodParts(String full, String service, String path) {}

    private GovernedClient(Builder b) {
        if (b.resolver == null) throw new IllegalArgumentException("resolver required");
        if (b.transportFactory == null) throw new IllegalArgumentException("transportFactory required");
        this.resolver = b.resolver;
        this.balancer = b.balancer == null ? new RoundRobinBalancer() : b.balancer;
        this.policySource = b.policySource;
        this.policyEngine = b.policyEngine;
        this.retryBudget = b.retryBudget == null ? new RetryBudget(0.10) : b.retryBudget;
        this.transportFactory = b.transportFactory;
        this.ledger = b.ledger == null ? CallLedger.NOOP : b.ledger;
        this.telemetry = b.telemetry == null ? TelemetrySink.NOOP : b.telemetry;
        this.interceptors = b.interceptors == null ? List.of() : List.copyOf(b.interceptors);
        this.backoffBaseMs = Math.max(0, b.backoffBaseMs);
        this.backoffCapMs = Math.max(this.backoffBaseMs, b.backoffCapMs);
        this.clockMs = b.clockMs == null ? System::currentTimeMillis : b.clockMs;
        this.sleeper = b.sleeper == null ? ms -> {
            if (ms <= 0) return;
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedException("call sleep interrupted");
            }
        } : b.sleeper;
    }

    public static Builder builder(Resolver resolver, TransportFactory transportFactory) {
        return new Builder(resolver, transportFactory);
    }

    public Balancer balancer() { return balancer; }
    public RetryBudget retryBudget() { return retryBudget; }

    @Override
    public byte[] call(String method, CallContext context, byte[] body) throws DubboxException {
        long startNs = System.nanoTime();
        MethodParts parts = methodParts(method);
        String full = parts.full();
        String service = parts.service();
        String path = parts.path();
        byte[] requestBody = body == null ? EMPTY : body;
        int attempts = 0;
        int grpcCode = 0;
        String endpointAddress = null;
        String status = "OK";
        String policyId = null;

        try {
            PolicySnapshot snap = policySource == null ? PolicySnapshot.defaults() : policySource.current();
            if (policySource != null && retryBudget.ratio() != snap.retryBudgetRatio()) {
                retryBudget.setRatio(snap.retryBudgetRatio());
            }
            MethodPolicy mp = snap.method(full);
            if (mp != null && mp.deny()) {
                policyId = mp.policyId();
                throw DubboxException.policyDenied(mp.policyId(), mp.fixHint());
            }
            // spec §4.5：客户端同口径预检 max_message_bytes，省一次网络往返
            if (requestBody.length > snap.maxMessageBytes()) {
                throw DubboxException.messageTooLarge(snap.maxMessageBytes(), requestBody.length);
            }
            if (policyEngine != null) {
                PolicyEngine.Decision d = policyEngine.evaluate(PolicyEngine.Input.of(
                        full, context.principal(), context.write(), requestBody.length, clockMs.getAsLong()));
                if (!d.allow()) {
                    policyId = d.policyId();
                    throw DubboxException.policyDenied(d.policyId(), d.fixHint());
                }
            }
            EndpointSet set = resolver.resolve(service);
            List<Endpoint> healthy = set == null ? List.of() : set.healthy();
            if (healthy.isEmpty()) throw DubboxException.unavailable(full);

            long deadlineMs = context.deadlineMs();
            while (true) {
                if (clockMs.getAsLong() >= deadlineMs) throw DubboxException.deadlineExpired(deadlineMs);
                Endpoint endpoint = balancer.pick(healthy);
                if (endpoint == null) throw DubboxException.unavailable(full);
                endpointAddress = endpoint.address();
                Transport transport = transports.computeIfAbsent(endpoint.address(), a -> transportFactory.create(endpoint));
                attempts++;
                retryBudget.recordCall();
                balancer.onStart(endpoint);
                long attemptStart = System.nanoTime();
                try {
                    Request request = new Request(path, context.toHeaders(), requestBody);
                    for (Interceptor ic : interceptors) request = ic.onRequest(request);
                    Response response = transport.send(request);
                    for (int i = interceptors.size() - 1; i >= 0; i--) response = interceptors.get(i).onResponse(response);
                    balancer.onResult(endpoint, System.nanoTime() - attemptStart, null);
                    return response.body();
                } catch (DubboxException e) {
                    DubboxException mapped = e;
                    for (int i = interceptors.size() - 1; i >= 0; i--) mapped = interceptors.get(i).onError(mapped);
                    if ("DUBBOX_BUDGET_EXHAUSTED".equals(mapped.code())) {
                        for (Interceptor ic : interceptors) ic.onBudgetExhausted(mapped);
                    }
                    balancer.onResult(endpoint, System.nanoTime() - attemptStart, mapped);
                    if (mapped != e) throw mapped;
                    boolean retrySafe = !context.write() || context.idempotencyKey() != null;
                    boolean codeAllowed = snap.retryableCodes().contains(e.grpcCode());
                    if (!e.retryable() || !retrySafe || !codeAllowed) throw e;
                    long delayMs = backoffMs(attempts, e.retryAfterMs());
                    if (clockMs.getAsLong() + delayMs >= deadlineMs) throw e;
                    if (!retryBudget.tryRetry()) throw e;
                    try {
                        sleeper.sleep(delayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                                "Call interrupted while waiting to retry.", Map.of("method", full));
                    }
                }
            }
        } catch (DubboxException e) {
            status = e.code();
            grpcCode = e.grpcCode();
            if (policyId == null && "DUBBOX_POLICY_DENIED".equals(e.code())) {
                policyId = e.details().get("policy_id");
            }
            throw e;
        } finally {
            long durationNanos = System.nanoTime() - startNs;
            recordTelemetry(full, status, grpcCode, durationNanos);
            recordLedger(context, full, status, grpcCode, attempts, endpointAddress,
                    policyId, durationNanos, requestBody);
        }
    }

    private MethodParts methodParts(String method) {
        MethodParts p = methodParts.get(method);
        if (p != null) return p;
        String full = method.startsWith("/") ? method.substring(1) : method;
        String service = full.contains("/") ? full.substring(0, full.indexOf('/')) : full;
        String path = method.startsWith("/") ? method : "/" + method;
        MethodParts fresh = new MethodParts(full, service, path);
        if (methodParts.size() >= METHOD_CACHE_LIMIT) methodParts.clear();
        methodParts.putIfAbsent(method, fresh);
        return fresh;
    }

    private long backoffMs(int attempt, long retryAfterMs) {
        if (backoffBaseMs <= 0) return 0;
        long exp = backoffBaseMs << Math.min(20, Math.max(0, attempt - 1));
        long cap = Math.min(backoffCapMs, Math.max(exp, 0));
        long bound = Math.max(cap, retryAfterMs);
        if (bound <= 0) return 0;
        return ThreadLocalRandom.current().nextLong(bound + 1); // 全抖动
    }

    private void recordTelemetry(String fullMethod, String status, int grpcCode, long durationNanos) {
        if (telemetry == TelemetrySink.NOOP) return;
        try {
            telemetry.emit(TelemetrySink.CLIENT_DURATION, "ms", durationNanos / 1_000_000.0,
                    durationAttrs(fullMethod, status, grpcCode));
            telemetry.emit(TelemetrySink.RETRY_BUDGET_REMAINING, "1", retryBudget.remaining(),
                    methodAttrs(fullMethod));
            if ("DUBBOX_POLICY_DENIED".equals(status)) {
                telemetry.emit(TelemetrySink.POLICY_DENIED, "1", 1, methodAttrs(fullMethod));
            } else if ("DUBBOX_BUDGET_EXHAUSTED".equals(status)) {
                telemetry.emit(TelemetrySink.BUDGET_EXHAUSTED, "1", 1, methodAttrs(fullMethod));
            } else if ("DUBBOX_RATE_LIMITED".equals(status)) {
                telemetry.emit(TelemetrySink.RATE_LIMITED, "1", 1, methodAttrs(fullMethod));
            } else if ("DUBBOX_MESSAGE_TOO_LARGE".equals(status)) {
                telemetry.emit(TelemetrySink.MESSAGE_TOO_LARGE, "1", 1, methodAttrs(fullMethod));
            }
        } catch (RuntimeException ignored) {
            // 遥测永不阻塞/破坏热路径
        }
    }

    /** 主题 15：按（方法, status, grpcCode）缓存属性 Map（调用方只读；sink 不得修改）。 */
    private Map<String, String> durationAttrs(String fullMethod, String status, int grpcCode) {
        LastAttrs la = lastAttrs.get();
        if (la.duration != null && la.grpcCode == grpcCode && la.method == fullMethod
                && (la.status == status || (la.status != null && la.status.equals(status)))) {
            return la.duration; // 热路径：同方法/状态/码零分配
        }
        String key = fullMethod + '|' + status + '|' + grpcCode;
        Map<String, String> m = attrCache.get(key);
        if (m == null) {
            m = Map.of("rpc.method", fullMethod, "status", status, "rpc.grpc.status_code", Integer.toString(grpcCode));
            if (attrCache.size() >= ATTR_CACHE_LIMIT) attrCache.clear();
            attrCache.putIfAbsent(key, m);
        }
        la.method = fullMethod; la.status = status; la.grpcCode = grpcCode; la.duration = m;
        return m;
    }

    private Map<String, String> methodAttrs(String fullMethod) {
        LastAttrs la = lastAttrs.get();
        if (la.methodOnly != null && la.method == fullMethod) return la.methodOnly;
        String key = fullMethod + '|';
        Map<String, String> m = attrCache.get(key);
        if (m == null) {
            m = Map.of("rpc.method", fullMethod);
            if (attrCache.size() >= ATTR_CACHE_LIMIT) attrCache.clear();
            attrCache.putIfAbsent(key, m);
        }
        la.method = fullMethod; la.methodOnly = m;
        return m;
    }

    private static final class LastAttrs {
        String method;
        String status;
        int grpcCode;
        Map<String, String> duration;
        Map<String, String> methodOnly;
    }
    private final ThreadLocal<LastAttrs> lastAttrs = ThreadLocal.withInitial(LastAttrs::new);

    private void recordLedger(CallContext context, String fullMethod, String status, int grpcCode,
                              int attempts, String endpointAddress, String policyId,
                              long durationNanos, byte[] requestBody) {
        if (ledger == CallLedger.NOOP) return;
        try {
            ledger.record(CallRecord.threadLocalBuilder()
                    .timestampMs(clockMs.getAsLong())
                    .side("client")
                    .method(fullMethod)
                    .principal(context.principal())
                    .tenant(context.tenant())
                    .intent(context.intent())
                    .delegationHash(context.delegation() == null ? null : Hashes.sha256Hex(context.delegation()))
                    .schemaHash(context.schemaHash())
                    .budgetId(CallRecord.budgetIdOf(context.budgetToken()))
                    .attempts(attempts)
                    .endpoint(endpointAddress)
                    .status(status)
                    .grpcCode(grpcCode)
                    .latencyNanos(durationNanos)
                    .requestBytes(requestBody.length)
                    .requestBody(requestBody)
                    .policyId(policyId)
                    .build());
        } catch (RuntimeException ignored) {
            // 审计失败不影响调用结果
        }
    }

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    public static final class Builder {
        private final Resolver resolver;
        private final TransportFactory transportFactory;
        private Balancer balancer;
        private PolicySource policySource;
        private PolicyEngine policyEngine;
        private RetryBudget retryBudget;
        private CallLedger ledger;
        private TelemetrySink telemetry;
        private List<Interceptor> interceptors;
        private long backoffBaseMs = 10;
        private long backoffCapMs = 200;
        private LongSupplier clockMs;
        private Sleeper sleeper;

        private Builder(Resolver resolver, TransportFactory transportFactory) {
            this.resolver = resolver;
            this.transportFactory = transportFactory;
        }

        public Builder balancer(Balancer v) { this.balancer = v; return this; }
        public Builder policySource(PolicySource v) { this.policySource = v; return this; }
        public Builder policyEngine(PolicyEngine v) { this.policyEngine = v; return this; }
        public Builder retryBudget(RetryBudget v) { this.retryBudget = v; return this; }
        public Builder ledger(CallLedger v) { this.ledger = v; return this; }
        public Builder telemetry(TelemetrySink v) { this.telemetry = v; return this; }
        public Builder interceptors(List<Interceptor> v) { this.interceptors = v; return this; }
        public Builder backoff(long baseMs, long capMs) {
            this.backoffBaseMs = baseMs;
            this.backoffCapMs = capMs;
            return this;
        }
        public Builder clock(LongSupplier v) { this.clockMs = v; return this; }
        public Builder sleeper(Sleeper v) { this.sleeper = v; return this; }
        public GovernedClient build() { return new GovernedClient(this); }
    }
}
