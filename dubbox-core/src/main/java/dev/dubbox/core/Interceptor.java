package dev.dubbox.core;

/** 拦截器钩子（≤ 5 类）：请求前后、错误、预算超限。 */
public interface Interceptor {
    default Request onRequest(Request request) { return request; }
    default Response onResponse(Response response) { return response; }
    default DubboxException onError(DubboxException error) { return error; }
    default void onBudgetExhausted(DubboxException error) {}
}
