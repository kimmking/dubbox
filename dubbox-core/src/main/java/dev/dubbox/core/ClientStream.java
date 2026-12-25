package dev.dubbox.core;

import java.util.Map;

/**
 * 客户端流式调用句柄（与 Go/TS SDK 的 ClientStream 对等）：
 * {@link #send} 按 gRPC 消息帧增量写出，{@link #closeSend} 半关闭请求，
 * {@link #recv} 逐条读取响应消息，{@link #cancel} 发送 RST_STREAM(CANCEL)。
 * 单写者/单读者：send/closeSend 与 recv 可并发调用。
 */
public interface ClientStream extends AutoCloseable {
    void send(byte[] message) throws DubboxException;

    void closeSend() throws DubboxException;

    /** @return 下一条响应消息；正常结束返回 {@code null}；错误 trailers 抛 {@link DubboxException} */
    byte[] recv() throws DubboxException;

    /** 等待服务端响应头（初始 HEADERS 或 trailers-only 错误头）。 */
    Map<String, String> responseHeaders() throws DubboxException;

    /** 幂等取消流（RST_STREAM(CANCEL=8)）。 */
    void cancel();

    @Override
    void close();
}
