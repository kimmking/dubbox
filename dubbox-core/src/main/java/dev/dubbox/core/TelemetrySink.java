package dev.dubbox.core;

import java.util.Map;

/**
 * 遥测出口（可观测扩展点）：只发射、不阻塞热路径；内核只定义接口与 OTel 语义命名，
 * 实际导出（OTLP / JSONL / 测试收集器）由装配注入。
 */
@FunctionalInterface
public interface TelemetrySink {
    void emit(String name, String unit, double value, Map<String, String> attributes);

    TelemetrySink NOOP = (name, unit, value, attributes) -> {};

    default void close() {}

    // OTel 语义约定下的最小指标集（白皮书 6.10）
    String CLIENT_DURATION = "rpc.dubbox.client.duration";
    String SERVER_DURATION = "rpc.dubbox.server.duration";
    String RETRY_BUDGET_REMAINING = "rpc.dubbox.retry.budget.remaining";
    String BUDGET_EXHAUSTED = "rpc.dubbox.budget.exhausted";
    String POLICY_DENIED = "rpc.dubbox.policy.denied";
    String RATE_LIMITED = "rpc.dubbox.rate.limited";
    String MESSAGE_TOO_LARGE = "rpc.dubbox.message.too.large";
}
