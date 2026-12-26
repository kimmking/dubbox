package dev.dubbox.controlplane;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 控制面 CLI（便于实验与轮换演练）：
 *
 * <pre>
 * ControlPlaneMain serve <port> [--key-store path] [--admin-token t] [--allow-prefix spiffe://dubbox.local/]
 * ControlPlaneMain sign --key-hex &lt;hex&gt; --kid k1 --id tok-1 --calls N --bytes N --cost N --depth N --ttl S [--now epoch]
 * ControlPlaneMain rotate-demo --key-store path --conformance
 * </pre>
 *
 * <p>{@code rotate-demo} 用固定测试密钥 {@code k1}（与 conformance 夹具同值）签发一枚令牌，
 * 轮换到新 kid 后再签一枚，最后给出两枚令牌在数据面验签集合上的判定（含吊销后的 unknown_kid）。</p>
 */
public final class ControlPlaneMain {
    /** 与 spec/conformance/golden/budget-vectors.json 同值的测试密钥（仅演示/测试）。 */
    public static final byte[] TEST_KEY = java.util.HexFormat.of().parseHex(
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");

    private ControlPlaneMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            return;
        }
        switch (args[0]) {
            case "serve" -> serve(args);
            case "sign" -> sign(args);
            case "rotate-demo" -> rotateDemo(args);
            default -> usage();
        }
    }

    private static void usage() {
        System.err.println("""
                usage:
                  ControlPlaneMain serve <port> [--key-store path] [--admin-token t] [--allow-prefix p]
                  ControlPlaneMain sign --key-hex <hex> --kid k1 --id tok-1 --calls N --bytes N --cost N --depth N --ttl S [--now epoch]
                  ControlPlaneMain rotate-demo [--key-store path]""");
    }

    private static void serve(String[] args) throws Exception {
        int port = Integer.parseInt(args[1]);
        Path keyStore = null;
        String admin = null;
        String prefix = "spiffe://dubbox.local/";
        for (int i = 2; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--key-store" -> keyStore = Path.of(args[i + 1]);
                case "--admin-token" -> admin = args[i + 1];
                case "--allow-prefix" -> prefix = args[i + 1];
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        KeyRing ring;
        if (keyStore != null && java.nio.file.Files.exists(keyStore)) {
            ring = KeyRing.load(keyStore);
        } else {
            ring = new KeyRing();
            ring.rotate("k1");
            if (keyStore != null) ring.save(keyStore);
        }
        IssuePolicy policy = new IssuePolicy().allowPrefix(prefix);
        BudgetIssuer issuer = new BudgetIssuer(ring, policy);
        try (ControlPlaneServer server = new ControlPlaneServer(port, issuer, admin, keyStore)) {
            server.start();
            System.out.println("READY dubbox-controlplane port=" + server.port() + " kid=" + ring.activeKid());
            Thread.currentThread().join();
        }
    }

    private static void sign(String[] args) throws Exception {
        Map<String, String> opt = new LinkedHashMap<>();
        for (int i = 1; i + 1 < args.length; i += 2) opt.put(args[i], args[i + 1]);
        byte[] key = java.util.HexFormat.of().parseHex(required(opt, "--key-hex"));
        String kid = required(opt, "--kid");
        String id = required(opt, "--id");
        long calls = Long.parseLong(required(opt, "--calls"));
        long bytes = Long.parseLong(required(opt, "--bytes"));
        long cost = Long.parseLong(required(opt, "--cost"));
        int depth = Integer.parseInt(required(opt, "--depth"));
        long ttl = Long.parseLong(required(opt, "--ttl"));
        long now = Long.parseLong(opt.getOrDefault("--now", Long.toString(System.currentTimeMillis() / 1000L)));
        long exp = now + ttl;
        String payload = dev.dubbox.core.Budget.canonical(id, calls, bytes, cost, depth, exp, kid);
        System.out.println(payload + ";sig=" + dev.dubbox.core.Budget.sign(payload, key));
    }

    private static String required(Map<String, String> opt, String k) {
        String v = opt.get(k);
        if (v == null) throw new IllegalArgumentException("missing " + k);
        return v;
    }

    private static void rotateDemo(String[] args) throws Exception {
        Path store = null;
        for (int i = 1; i + 1 < args.length; i += 2) {
            if ("--key-store".equals(args[i])) store = Path.of(args[i + 1]);
        }
        KeyRing ring = new KeyRing();
        ring.add("k1", TEST_KEY);
        ring.activate("k1");
        BudgetIssuer issuer = new BudgetIssuer(ring, new IssuePolicy().allowPrefix("spiffe://dubbox.local/"));
        long now = 1798000000L;
        BudgetIssuer.IssueResult t1 = issuer.issueAt(
                new BudgetIssuer.IssueRequest("spiffe://dubbox.local/ns/default/sa/web", "tok-demo-1",
                        3, 1048576, 500000, 3, 600), now);
        ring.rotate("k2");
        BudgetIssuer.IssueResult t2 = issuer.issueAt(
                new BudgetIssuer.IssueRequest("spiffe://dubbox.local/ns/default/sa/web", "tok-demo-2",
                        3, 1048576, 500000, 3, 600), now);
        System.out.println("issued kid=" + t1.kid() + " token=" + t1.token());
        System.out.println("issued kid=" + t2.kid() + " token=" + t2.token());
        boolean k1StillVerifies;
        boolean k2Verifies;
        boolean k1AfterRetire;
        try {
            dev.dubbox.core.Budget.parse(t1.token(), ring.verificationKeys(), now);
            k1StillVerifies = true;
        } catch (RuntimeException e) {
            k1StillVerifies = false;
        }
        try {
            dev.dubbox.core.Budget.parse(t2.token(), ring.verificationKeys(), now);
            k2Verifies = true;
        } catch (RuntimeException e) {
            k2Verifies = false;
        }
        ring.retire("k1");
        try {
            dev.dubbox.core.Budget.parse(t1.token(), ring.verificationKeys(), now);
            k1AfterRetire = true;
        } catch (RuntimeException e) {
            k1AfterRetire = false;
            System.out.println("retired k1 -> " + e.getMessage());
        }
        System.out.println("k1_overlap_verifies=" + k1StillVerifies + " k2_verifies=" + k2Verifies
                + " k1_after_retire=" + k1AfterRetire);
        if (store != null) {
            ring.save(store);
            KeyRing reloaded = KeyRing.load(store);
            System.out.println("restored active=" + reloaded.activeKid() + " kids=" + reloaded.verificationKeys().keySet());
        }
    }
}
