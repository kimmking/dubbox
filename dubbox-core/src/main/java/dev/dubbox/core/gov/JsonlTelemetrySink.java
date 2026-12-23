package dev.dubbox.core.gov;

import dev.dubbox.core.TelemetrySink;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;

/** JSONL 遥测出口（OTel 语义命名的指标点，每行一点）；生产可替换为 OTLP 导出器。 */
public final class JsonlTelemetrySink implements TelemetrySink {
    private final BufferedWriter out;
    private boolean closed;

    public JsonlTelemetrySink(Path path) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) Files.createDirectories(parent);
        this.out = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    @Override
    public synchronized void emit(String name, String unit, double value, Map<String, String> attributes) {
        if (closed) return;
        try {
            StringBuilder b = new StringBuilder(160).append('{');
            Json.field(b, true, "ts_ms", System.currentTimeMillis());
            Json.field(b, false, "name", name);
            Json.field(b, false, "unit", unit);
            Json.field(b, false, "value", value);
            b.append(",\"attributes\":").append(Json.attributes(attributes)).append('}');
            out.write(b.toString());
            out.newLine();
            out.flush();
        } catch (IOException ignored) {}
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { out.flush(); out.close(); } catch (IOException ignored) {}
    }
}
