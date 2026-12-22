package dev.dubbox.core;

/** 传输层抽象：core 只依赖接口，不知道 HTTP 实现（依赖规则 ①）。 */
public interface Transport {
    Response send(Request request) throws DubboxException;
}
