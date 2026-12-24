package dev.dubbox.core;

/**
 * 全双工 / 客户端流式处理器（P3-3，spec §2 四种流）：
 * 生命周期由传输层驱动——{@link #onStart}（收到请求 HEADERS、响应流已建立）→
 * {@link #onMessage}（每条完整 gRPC 消息，按到达顺序，与客户端是否半关闭无关）→
 * {@link #onHalfClose}（客户端 END_STREAM）；处理器通过 {@link StreamSink#end()} /
 * {@link StreamSink#endWithError} 结束响应。客户端 RST_STREAM 取消或 deadline 到期时触发
 * {@link #onCancel}（释放资源），此时后续 {@code send} 抛 IOException。
 *
 * <p>与 {@link StreamHandler} 的区别：后者按「收齐整个请求体后一次性回调」工作（server-stream /
 * half-duplex bidi），本接口支持消息级增量交错（full-duplex / client-stream）。</p>
 */
public interface DuplexStreamHandler {
    /** 流建立（HEADERS 已通过信封校验、响应 HEADERS 已发出）。可立即 send 实现 server-stream。 */
    default void onStart(CallContext ctx, StreamSink sink) throws Exception {}

    /** 收到一条完整消息（5 字节 gRPC 帧前缀已由传输层剥离）。 */
    default void onMessage(byte[] message, StreamSink sink) throws Exception {}

    /** 客户端半关闭（END_STREAM）：处理器应完成聚合并发送最终响应；返回后若未 end 由传输层自动 end。 */
    default void onHalfClose(StreamSink sink) throws Exception {}

    /** 流被取消（RST_STREAM）或 deadline 到期；在处理器线程上调用一次，用于释放资源。 */
    default void onCancel() {}
}
