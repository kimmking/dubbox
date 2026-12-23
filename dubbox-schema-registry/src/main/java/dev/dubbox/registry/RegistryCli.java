package dev.dubbox.registry;

import dev.dubbox.agent.DescriptorSchema;
import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.agent.Json;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Schema registry CLI（CI 门禁入口）：
 * <pre>
 * RegistryCli register &lt;registry.json&gt; &lt;descriptor.pb&gt; [version]
 * RegistryCli verify   &lt;registry.json&gt; &lt;descriptor.pb&gt;
 * RegistryCli check    &lt;old.pb&gt; &lt;new.pb&gt; [service]
 * RegistryCli lint     &lt;descriptor.pb&gt;
 * RegistryCli list     &lt;registry.json&gt;
 * </pre>
 * 退出码：0 通过；1 门禁失败（未注册 / 哈希漂移 / breaking / lint）；2 用法错误。
 */
public final class RegistryCli {

    private RegistryCli() {}

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            usage(err);
            return 2;
        }
        try {
            return switch (args[0]) {
                case "register" -> register(args, out, err);
                case "verify" -> verify(args, out, err);
                case "check" -> check(args, out, err);
                case "lint" -> lint(args, out, err);
                case "list" -> list(args, out, err);
                default -> {
                    usage(err);
                    yield 2;
                }
            };
        } catch (IOException | RuntimeException e) {
            err.println("error: " + e.getMessage());
            return 2;
        }
    }

    private static int register(String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 3) {
            usage(err);
            return 2;
        }
        Path regPath = Path.of(args[1]);
        byte[] descriptor = Files.readAllBytes(Path.of(args[2]));
        String version = args.length > 3 ? args[3] : "1";
        SchemaRegistry reg = SchemaRegistry.load(regPath);
        List<SchemaRegistry.Entry> added = reg.registerAll(descriptor, version);
        if (added.isEmpty()) {
            err.println("error: no service in descriptor set: " + args[2]);
            return 1;
        }
        reg.save();
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("registry", regPath.toString());
        doc.put("registered", added.size());
        List<Object> names = new ArrayList<>();
        for (SchemaRegistry.Entry e : added) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("service", e.service());
            m.put("schema_hash", e.schemaHash());
            m.put("methods", e.methods().size());
            names.add(m);
        }
        doc.put("entries", names);
        out.println(Json.pretty(doc));
        return 0;
    }

    private static int verify(String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 3) {
            usage(err);
            return 2;
        }
        SchemaRegistry reg = SchemaRegistry.load(Path.of(args[1]));
        byte[] descriptor = Files.readAllBytes(Path.of(args[2]));
        List<SchemaRegistry.VerifyResult> results = reg.verify(descriptor);
        boolean ok = !results.isEmpty();
        List<Object> list = new ArrayList<>();
        for (SchemaRegistry.VerifyResult r : results) {
            ok &= r.ok();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("service", r.service());
            m.put("status", r.status());
            m.put("registered_hash", r.registeredHash());
            m.put("actual_hash", r.actualHash());
            if (!r.methodDrift().isEmpty()) m.put("method_drift", r.methodDrift());
            list.add(m);
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("ok", ok);
        doc.put("results", list);
        out.println(Json.pretty(doc));
        if (results.isEmpty()) err.println("error: no service in descriptor set: " + args[2]);
        return ok ? 0 : 1;
    }

    private static int check(String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 3) {
            usage(err);
            return 2;
        }
        byte[] oldBytes = Files.readAllBytes(Path.of(args[1]));
        byte[] newBytes = Files.readAllBytes(Path.of(args[2]));
        String wanted = args.length > 3 ? args[3] : null;
        List<Service> oldSvcs = DescriptorSchema.parseAll(oldBytes);
        List<Service> newSvcs = DescriptorSchema.parseAll(newBytes);
        List<Object> reports = new ArrayList<>();
        boolean ok = true;
        for (Service ns : newSvcs) {
            if (wanted != null && !wanted.equals(ns.fullName())) continue;
            Service os = find(oldSvcs, ns.fullName());
            if (os == null) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("service", ns.fullName());
                m.put("status", "new_service");
                m.put("breaking", 0);
                m.put("changes", List.of());
                reports.add(m);
                continue;
            }
            List<Compat.Change> changes = Compat.diff(os, ns);
            int breaking = 0;
            List<Object> cl = new ArrayList<>();
            for (Compat.Change c : changes) {
                if (c.breaking()) breaking++;
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("kind", c.kind());
                cm.put("target", c.target());
                cm.put("detail", c.detail());
                cm.put("breaking", c.breaking());
                cl.add(cm);
            }
            List<String> lintErrors = SchemaRegistry.lint(newBytes);
            if (breaking > 0 || !lintErrors.isEmpty()) ok = false;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("service", ns.fullName());
            m.put("breaking", breaking);
            m.put("changes", cl);
            m.put("lint", lintErrors);
            reports.add(m);
        }
        if (reports.isEmpty()) {
            err.println("error: no matching service in " + args[2]);
            return 2;
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("ok", ok);
        doc.put("reports", reports);
        out.println(Json.pretty(doc));
        return ok ? 0 : 1;
    }

    private static int lint(String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 2) {
            usage(err);
            return 2;
        }
        byte[] descriptor = Files.readAllBytes(Path.of(args[1]));
        List<String> errors = SchemaRegistry.lint(descriptor);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("ok", errors.isEmpty());
        doc.put("errors", errors);
        out.println(Json.pretty(doc));
        return errors.isEmpty() ? 0 : 1;
    }

    private static int list(String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 2) {
            usage(err);
            return 2;
        }
        SchemaRegistry reg = SchemaRegistry.load(Path.of(args[1]));
        List<Object> list = new ArrayList<>();
        for (SchemaRegistry.Entry e : reg.entries()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("service", e.service());
            m.put("schema_hash", e.schemaHash());
            m.put("version", e.version());
            m.put("source_file", e.sourceFile());
            m.put("methods", e.methods().size());
            list.add(m);
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("count", list.size());
        doc.put("entries", list);
        out.println(Json.pretty(doc));
        return 0;
    }

    private static Service find(List<Service> list, String fullName) {
        for (Service s : list) if (s.fullName().equals(fullName)) return s;
        return null;
    }

    private static void usage(PrintStream out) {
        out.println("usage: RegistryCli <register|verify|check|lint|list> ...");
        out.println("  register <registry.json> <descriptor.pb> [version]");
        out.println("  verify   <registry.json> <descriptor.pb>");
        out.println("  check    <old.pb> <new.pb> [service]");
        out.println("  lint     <descriptor.pb>");
        out.println("  list     <registry.json>");
    }
}
