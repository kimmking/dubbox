package dev.dubbox.core.gov;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLong;

/** 追加式 JSONL Call Ledger（每行一条 {@link CallRecord}）；不落 payload 原文。 */
public final class JsonlCallLedger implements CallLedger {
    private final BufferedWriter out;
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private boolean closed;

    public JsonlCallLedger(Path path) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) Files.createDirectories(parent);
        this.out = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    @Override
    public synchronized void record(CallRecord record) {
        if (closed) {
            dropped.incrementAndGet();
            return;
        }
        try {
            out.write(record.toJson());
            out.newLine();
            out.flush();
            written.incrementAndGet();
        } catch (IOException e) {
            dropped.incrementAndGet();
        }
    }

    public long written() { return written.get(); }
    public long dropped() { return dropped.get(); }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { out.flush(); out.close(); } catch (IOException ignored) {}
    }
}
