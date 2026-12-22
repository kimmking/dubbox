package dev.dubbox.core.gov;

/** Call Ledger 出口：默认 NOOP；文件实现见 {@link JsonlCallLedger}；也可接审计后端。 */
@FunctionalInterface
public interface CallLedger {
    void record(CallRecord record);

    CallLedger NOOP = record -> {};

    default void close() {}
}
