package dev.dubbox.core;

/**
 * 流式方法处理器（spec §2：unary + 四种流；内核当前覆盖 server-stream 与 bidi）：
 * 一次调用可写多条消息（gRPC 帧），由 {@link StreamSink} 逐条写出。
 *
 * <p>内核的 bidi 为 half-duplex：请求体可携带多条消息帧，handler 在收齐后逐条回写；
 * 不做增量交错（边界见 dubbox-transport-http/README 与 P2-RESULTS）。</p>
 */
public interface StreamHandler {
    void handle(CallContext ctx, byte[] body, StreamSink sink) throws Exception;
}
