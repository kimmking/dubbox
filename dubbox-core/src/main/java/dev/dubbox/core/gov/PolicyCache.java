package dev.dubbox.core.gov;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * last-known-good 策略缓存（白皮书 6.6 / E5 内核化）：
 * <ul>
 *   <li>版本严格单调递增：{@code apply} 收到 ≤ 当前版本直接拒绝并计 {@code staleRejected}；</li>
 *   <li>每次生效原子落盘（tmp + ATOMIC_MOVE），进程重启从磁盘 LKG 恢复；</li>
 *   <li>控制面断连 / 落盘失败都不影响已生效快照（fail-static）。</li>
 * </ul>
 * 文件格式为 {@link Properties}（无第三方依赖；{@code method.<name>.<field>}）。
 */
public final class PolicyCache implements PolicySource {
    private final Path lkgPath;
    private volatile PolicySnapshot current;
    private final List<Consumer<PolicySnapshot>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong applied = new AtomicLong();
    private final AtomicLong staleRejected = new AtomicLong();
    private final AtomicLong lkgWriteErrors = new AtomicLong();
    private final AtomicLong lkgLoadErrors = new AtomicLong();

    /** 纯内存缓存（无 LKG 落盘；测试/静态模式）。 */
    public PolicyCache() {
        this(null);
    }

    /** @param lkgPath LKG 文件路径；null = 不落盘。构造时自动尝试加载已有 LKG。 */
    public PolicyCache(Path lkgPath) {
        this.lkgPath = lkgPath;
        PolicySnapshot loaded = loadLkg(lkgPath, lkgLoadErrors);
        this.current = loaded == null ? PolicySnapshot.defaults() : loaded;
    }

    /** 应用新策略：仅当 version 严格大于当前版本时生效并落盘；否则记为 stale 拒绝。 */
    public synchronized boolean apply(PolicySnapshot next) {
        if (next == null || next.version() <= current.version()) {
            staleRejected.incrementAndGet();
            return false;
        }
        current = next;
        if (lkgPath != null) saveLkg(next);
        applied.incrementAndGet();
        for (Consumer<PolicySnapshot> l : listeners) {
            try { l.accept(next); } catch (RuntimeException ignored) {}
        }
        return true;
    }

    @Override
    public PolicySnapshot current() { return current; }

    @Override
    public void watch(Consumer<PolicySnapshot> listener) { listeners.add(listener); }

    public long version() { return current.version(); }
    public long appliedCount() { return applied.get(); }
    public long staleRejectedCount() { return staleRejected.get(); }
    public long lkgWriteErrorCount() { return lkgWriteErrors.get(); }
    public long lkgLoadErrorCount() { return lkgLoadErrors.get(); }
    public Path lkgPath() { return lkgPath; }

    // ---- LKG 序列化（Properties，原子写） ----

    private void saveLkg(PolicySnapshot s) {
        Path tmp = lkgPath.resolveSibling(lkgPath.getFileName() + ".tmp");
        try {
            Path parent = lkgPath.toAbsolutePath().getParent();
            if (parent != null && !Files.isDirectory(parent)) Files.createDirectories(parent);
            Properties p = toProperties(s);
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                p.store(w, "dubbox last-known-good policy");
            }
            try {
                Files.move(tmp, lkgPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, lkgPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            lkgWriteErrors.incrementAndGet();
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
    }

    private static PolicySnapshot loadLkg(Path path, AtomicLong errors) {
        if (path == null || !Files.isRegularFile(path)) return null;
        try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            Properties p = new Properties();
            p.load(r);
            long version = Long.parseLong(p.getProperty("version", "0").trim());
            double ratio = Double.parseDouble(p.getProperty("retry_budget_ratio",
                    Double.toString(PolicySnapshot.DEFAULT_RETRY_RATIO)).trim());
            long maxBytes = Long.parseLong(p.getProperty("max_message_bytes",
                    Long.toString(PolicySnapshot.DEFAULT_MAX_MESSAGE_BYTES)).trim());
            java.util.Set<Integer> codes = new java.util.LinkedHashSet<>();
            String rc = p.getProperty("retryable_codes", "14").trim();
            if (!rc.isEmpty()) {
                for (String s : rc.split(",")) {
                    String t = s.trim();
                    if (!t.isEmpty()) codes.add(Integer.parseInt(t));
                }
            }
            Map<String, Map<String, String>> perMethod = new HashMap<>();
            for (String key : p.stringPropertyNames()) {
                if (!key.startsWith("method.")) continue;
                String rest = key.substring("method.".length());
                int dot = rest.lastIndexOf('.');
                if (dot <= 0 || dot == rest.length() - 1) continue;
                String method = rest.substring(0, dot);
                String field = rest.substring(dot + 1);
                perMethod.computeIfAbsent(method, k -> new HashMap<>()).put(field, p.getProperty(key));
            }
            Map<String, MethodPolicy> methods = new TreeMap<>();
            for (Map.Entry<String, Map<String, String>> e : perMethod.entrySet()) {
                Map<String, String> f = e.getValue();
                boolean deny = Boolean.parseBoolean(f.getOrDefault("deny", "false"));
                String policyId = f.getOrDefault("policy_id", "");
                String fixHint = f.getOrDefault("fix_hint", "");
                int maxQps = Integer.parseInt(f.getOrDefault("max_qps_per_principal", "0"));
                methods.put(e.getKey(), new MethodPolicy(deny, policyId, fixHint, maxQps));
            }
            return new PolicySnapshot(version, ratio, codes, maxBytes, methods);
        } catch (IOException | RuntimeException e) {
            errors.incrementAndGet();
            return null;
        }
    }

    private static Properties toProperties(PolicySnapshot s) {
        Properties p = new Properties();
        p.setProperty("version", Long.toString(s.version()));
        p.setProperty("retry_budget_ratio", Double.toString(s.retryBudgetRatio()));
        p.setProperty("max_message_bytes", Long.toString(s.maxMessageBytes()));
        StringBuilder codes = new StringBuilder();
        for (Integer c : new java.util.TreeSet<>(s.retryableCodes())) {
            if (codes.length() > 0) codes.append(',');
            codes.append(c);
        }
        p.setProperty("retryable_codes", codes.toString());
        for (Map.Entry<String, MethodPolicy> e : new TreeMap<>(s.methods()).entrySet()) {
            String prefix = "method." + e.getKey() + ".";
            MethodPolicy m = e.getValue();
            p.setProperty(prefix + "deny", Boolean.toString(m.deny()));
            p.setProperty(prefix + "policy_id", m.policyId());
            p.setProperty(prefix + "fix_hint", m.fixHint());
            p.setProperty(prefix + "max_qps_per_principal", Integer.toString(m.maxQpsPerPrincipal()));
        }
        return p;
    }
}
