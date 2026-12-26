package dev.dubbox.wasm;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Interceptor;
import dev.dubbox.core.Request;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

/**
 * WASM 拦截器：{@link Interceptor#onRequest} 把请求压成三个 i32 参数
 * （method 哈希、principal 哈希、body 长度）调用模块导出函数 {@code on_call}，
 * 返回值 0 = 放行，非 0 = 拒绝（{@code DUBBOX_POLICY_DENIED}，policy_id = {@code wasm:<name>}）。
 *
 * <p>此外通过宿主 ABI（import 模块名 {@code dubbox}，只读视图、不拷贝到 guest 内存）暴露当前请求的
 * method / principal / headers 字节：{@code method_len()}、{@code method_byte(i)}、{@code principal_len()}、
 * {@code principal_byte(i)}、{@code header_count()}、{@code header_len(i)}、{@code header_byte(i,pos)}
 * （header 行格式 {@code name:value}，name 小写，UTF-8）。</p>
 *
 * <p>解释失败 / 燃料耗尽 / 未知导入按 {@code DUBBOX_INTERNAL}（13/500）<b>失败关闭</b>。
 * 哈希用 FNV-1a 32 位（稳定、跨语言可实现）。模块用 {@link WasmModule#parseCached(byte[])} 按 SHA-256 缓存解析结果。</p>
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

    /**
     * 从 wasm 字节构造（解析/编译结果按模块 SHA-256 缓存）。
     * 恶意/畸形模块在解析期即失败关闭：统一转为 {@code DUBBOX_INTERNAL}，不向上抛出未受检异常。
     */
    public static WasmInterceptor load(String name, byte[] wasm) {
        try {
            return new WasmInterceptor(name, WasmModule.parseCached(wasm));
        } catch (RuntimeException e) {
            throw DubboxException.internal("wasm interceptor '" + name + "' rejected: " + e.getMessage());
        }
    }

    public WasmModule module() {
        return module;
    }

    @Override
    public Request onRequest(Request request) {
        int methodCode = fnv1a(request.method() == null ? "" : request.method());
        int principalCode = fnv1a(request.headers() == null ? "" : request.headers().getOrDefault("dubbox-principal", ""));
        int bodyLen = request.body() == null ? 0 : request.body().length;
        // 主题 15：复用线程本地 RequestHostView 与三参数零分配 invoke3（原实现每次分配 host view + varargs 数组 + 参数数组 + 燃料数组）
        RequestHostView view = HOST_VIEW.get();
        view.reset(request);
        int decision;
        try {
            decision = module.invoke3(export, view, methodCode, principalCode, bodyLen);
        } catch (RuntimeException e) {
            throw DubboxException.internal("wasm interceptor '" + name + "' failed: " + e.getMessage());
        }
        if (decision != 0) {
            throw DubboxException.policyDenied("wasm:" + name,
                    "Blocked by WASM interceptor '" + name + "' (decision=" + decision + ").");
        }
        return request;
    }

    private static final ThreadLocal<RequestHostView> HOST_VIEW = ThreadLocal.withInitial(RequestHostView::new);

    /** FNV-1a 32 位：与语言无关的稳定哈希（UTF-8 字节）。 */
    public static int fnv1a(String s) {
        int h = 0x811c9dc5;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xFF;
            h *= 0x01000193;
        }
        return h;
    }

    /**
     * 宿主只读视图：method / principal / header 行直接按需编码成 UTF-8 字节数组（lazy），
     * WASM 通过 {@code dubbox.*} 导入函数按字节读，不把整包拷贝进 guest 线性内存。
     */
    static final class RequestHostView implements WasmModule.WasmHostContext {
        private Request req;
        private byte[] method;
        private byte[] principal;
        private byte[][] headerLines;

        RequestHostView() {
        }

        /** 测试/外部直接构造用。 */
        RequestHostView(Request req) {
            reset(req);
        }

        /** 复用实例：重置为下一次请求（延迟字段全部清空）。 */
        void reset(Request req) {
            this.req = req;
            this.method = null;
            this.principal = null;
            this.headerLines = null;
        }

        @Override
        public byte[] method() {
            if (method == null) method = (req.method() == null ? "" : req.method()).getBytes(StandardCharsets.UTF_8);
            return method;
        }

        @Override
        public byte[] principal() {
            if (principal == null) {
                Map<String, String> h = req.headers();
                String p = h == null ? "" : h.getOrDefault("dubbox-principal", "");
                principal = (p == null ? "" : p).getBytes(StandardCharsets.UTF_8);
            }
            return principal;
        }

        @Override
        public int headerCount() {
            ensureHeaders();
            return headerLines.length;
        }

        @Override
        public byte[] headerLine(int index) {
            ensureHeaders();
            if (index < 0 || index >= headerLines.length) return null;
            return headerLines[index];
        }

        private void ensureHeaders() {
            if (headerLines != null) return;
            Map<String, String> h = req.headers();
            if (h == null || h.isEmpty()) {
                headerLines = new byte[0][];
                return;
            }
            Map<String, String> sorted = new TreeMap<>();
            for (Map.Entry<String, String> e : h.entrySet()) {
                if (e.getKey() == null) continue;
                sorted.put(e.getKey().toLowerCase(java.util.Locale.ROOT), e.getValue() == null ? "" : e.getValue());
            }
            byte[][] lines = new byte[sorted.size()][];
            int i = 0;
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                lines[i++] = (e.getKey() + ":" + e.getValue()).getBytes(StandardCharsets.UTF_8);
            }
            headerLines = lines;
        }
    }
}