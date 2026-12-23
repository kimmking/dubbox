package dev.dubbox.wasm;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Interceptor;
import dev.dubbox.core.Request;
import java.nio.charset.StandardCharsets;

/**
 * WASM 拦截器（原型）：{@link Interceptor#onRequest} 把请求压成三个 i32 参数
 * （method 哈希、principal 哈希、body 长度）调用模块导出函数 {@code on_call}，
 * 返回值 0 = 放行，非 0 = 拒绝（{@code DUBBOX_POLICY_DENIED}，policy_id = {@code wasm:<name>}）。
 *
 * <p>决策逻辑由 WASM 模块提供（与语言无关、可替换）；解释失败按 {@code DUBBOX_INTERNAL} 失败关闭。
 * 哈希用 FNV-1a 32 位（稳定、跨语言可实现）。</p>
 */
public final class WasmInterceptor implements Interceptor {
    public static final String DEFAULT_EXPORT = "on_call";

    private final String name;
    private final WasmModule module;
    private final String export;

    public WasmInterceptor(String name, WasmModule module) {
        this(name, module, DEFAULT_EXPORT);
    }

    public WasmInterceptor(String name, WasmModule module, String export) {
        this.name = name;
        this.module = module;
        this.export = export;
    }

    @Override
    public Request onRequest(Request request) {
        int methodCode = fnv1a(request.method() == null ? "" : request.method());
        int principalCode = fnv1a(request.headers() == null ? "" : request.headers().getOrDefault("dubbox-principal", ""));
        int bodyLen = request.body() == null ? 0 : request.body().length;
        int decision;
        try {
            decision = module.invoke(export, methodCode, principalCode, bodyLen);
        } catch (RuntimeException e) {
            throw DubboxException.internal("wasm interceptor '" + name + "' failed: " + e.getMessage());
        }
        if (decision != 0) {
            throw DubboxException.policyDenied("wasm:" + name,
                    "Blocked by WASM interceptor '" + name + "' (decision=" + decision + ").");
        }
        return request;
    }

    /** FNV-1a 32 位：与语言无关的稳定哈希（UTF-8 字节）。 */
    public static int fnv1a(String s) {
        int h = 0x811c9dc5;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xFF;
            h *= 0x01000193;
        }
        return h;
    }
}
