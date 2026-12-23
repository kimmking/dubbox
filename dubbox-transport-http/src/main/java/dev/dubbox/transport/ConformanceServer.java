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
    private static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        javax.net.ssl.SSLContext ctx = Pem.context(args[1], args[2], args[3]);

        // 静态策略：默认快照（4 MiB 上限）+ Deny + RateLimit 两个方法级策略
        PolicyCache policy = new PolicyCache();
        policy.apply(PolicySnapshot.builder(1)
                .deny("dubbox.conformance.v1.Echo/Deny", "pol-deny-pii-region", null)
                .method("dubbox.conformance.v1.Echo/RateLimit", new MethodPolicy(false, "", "", 50))
                .build());

        H2Server server = new H2Server(port, HASH, ctx, policy, null, null);
        server.register("dubbox.conformance.v1.Echo/Echo", (c, b) -> b);
        server.registerWrite("dubbox.conformance.v1.Echo/Create", (c, b) -> b);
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
        new Thread(() -> {
            try {
                server.start();
            } catch (Exception e) {
                // bind/启动失败必须可见：退出进程让测试端的 exit 回调拒绝，而不是静默吞掉
                e.printStackTrace();
                Runtime.getRuntime().exit(1);
            }
        }).start();
        Thread.currentThread().join(); // 常驻直到进程被杀
    }

    private ConformanceServer() { }
}
