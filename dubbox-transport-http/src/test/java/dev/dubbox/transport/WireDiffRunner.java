package dev.dubbox.transport;

import dev.dubbox.core.DubboxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * 主题 9 差分 fuzz 的 Java 侧执行器（无 JUnit 依赖，由 {@code spec/conformance/wire_fuzz.py} 调用）。
 *
 * <p>输入 TSV（由 wire_fuzz.py gen 生成）：每行 {@code id<TAB>header=value<TAB>header=value...}，
 * 头名一律小写——模拟「响应头已小写合并」的 wire 形态（spec §4.4 容错读取的输入）。</p>
 *
 * <p>输出 TSV：{@code id<TAB>ok=1} 或
 * {@code id<TAB>code=..<TAB>grpc=..<TAB>grpc_code=..<TAB>http_status=..<TAB>retryable=..<TAB>retry_after_ms=..<TAB>fix_hint=..<TAB>detail:<k>=<v>...}。
 * 走的就是 {@link HttpClientTransport#parseGrpcStatus}/{@link HttpClientTransport#wireError} 生产路径。</p>
 */
public final class WireDiffRunner {
    public static void main(String[] args) throws Exception {
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            if (line.isEmpty()) continue;
            String[] parts = line.split("\t", -1);
            Map<String, String> h = new LinkedHashMap<>();
            for (int i = 1; i < parts.length; i++) {
                int eq = parts[i].indexOf('=');
                if (eq > 0) h.put(parts[i].substring(0, eq), parts[i].substring(eq + 1));
            }
            StringBuilder b = new StringBuilder(parts[0]).append('\t');
            String raw = h.get("grpc-status");
            int code = raw == null ? 0 : HttpClientTransport.parseGrpcStatus(raw);
            if (code == 0) {
                b.append("ok=1");
            } else {
                DubboxException e = HttpClientTransport.wireError(code, h);
                b.append("code=").append(e.code())
                        .append("\tgrpc=").append(e.grpc())
                        .append("\tgrpc_code=").append(e.grpcCode())
                        .append("\thttp_status=").append(e.httpStatus())
                        .append("\tretryable=").append(e.retryable())
                        .append("\tretry_after_ms=").append(e.retryAfterMs())
                        .append("\tfix_hint=").append(e.fixHint());
                for (Map.Entry<String, String> d : new TreeMap<>(e.details()).entrySet()) {
                    b.append("\tdetail:").append(d.getKey()).append('=').append(d.getValue());
                }
            }
            System.out.println(b);
        }
    }
}