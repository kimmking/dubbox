package dev.dubbox.core;

import java.io.IOException;

/**
 * 流式响应写端：{@link #send(byte[])} 写一条消息（服务端负责加 gRPC 帧前缀并作为 DATA 帧发出），
 * {@link #end()} 写 trailers（grpc-status: 0）结束流。
 */
public interface StreamSink {
    void send(byte[] message) throws IOException;

    void end() throws IOException;

    /** 以结构化错误结束响应（trailers 携带 grpc-status / dubbox-error-*）；默认退化为 {@link #end()}。 */
    default void endWithError(DubboxException error) throws IOException {
        end();
    }

    /** 流是否已被取消（RST_STREAM / deadline）；取消后 {@code send} 抛 IOException。 */
    default boolean isCancelled() {
        return false;
    }
}
