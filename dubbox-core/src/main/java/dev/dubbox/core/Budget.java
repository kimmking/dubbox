package dev.dubbox.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 预算令牌（spec 0.6 §5，GA-16 关闭）：
 * {@code v1;id=…;calls=…;bytes=…;cost=…;depth=…;exp=<unix秒>;kid=<key-id>;sig=<64hex>}。
 * {@code sig} = HMAC-SHA256(控制面密钥[kid], {@code sig=} 之前的整个 ASCII 串) 小写 hex。
 * 数据面按 kid 查密钥验签并检查 exp（允许 30s 偏差）；任一不满足 → {@code DUBBOX_BUDGET_INVALID}
 * （cause = malformed | unknown_kid | bad_signature | expired）。
 * 数据面校验签名并扣减，MUST NOT 签发；任一维度超限 → {@link DubboxException#budgetExhausted}。
 */
public final class Budget {
    /** 允许的时钟偏差（秒）：now > exp + SKEW_SECONDS 才算过期。 */
    public static final long EXP_SKEW_SECONDS = 30;

    private final String id;
    private final long callsLimit;
    private final long bytesLimit;
    private final long costLimit;
    private final int depthLimit;
    private final long expEpochSec;
    private final String kid;
    private final String sig;
    private final byte[] key;

    private long callsUsed;
    private long bytesUsed;
    private long costUsed;
    private int depthUsed;

    private Budget(String id, long callsLimit, long bytesLimit, long costLimit, int depthLimit,
                   long expEpochSec, String kid, String sig, byte[] key) {
        this.id = id;
        this.callsLimit = callsLimit;
        this.bytesLimit = bytesLimit;
        this.costLimit = costLimit;
        this.depthLimit = depthLimit;
        this.expEpochSec = expEpochSec;
        this.kid = kid;
        this.sig = sig;
        this.key = key;
    }

    /** 令牌字段名顺序（规范序列化 = sig= 之前整串，字段顺序固定）。 */
    private static final String[] FIELDS = {
            "id", "calls", "bytes", "cost", "depth", "exp", "kid", "sig"};

    /**
     * 解析并验签（spec 0.6 §5）。{@code keys} 为 {kid → 密钥字节}（生产 ≥32 字节随机；测试用固定向量）；
     * {@code nowEpochSec} 为当前 Unix 秒。任何失败抛 {@code DUBBOX_BUDGET_INVALID} 带 cause（+ 可解析时的 token_id）。
     */
    public static Budget parse(String token, Map<String, byte[]> keys, long nowEpochSec) {
        String best = tokenIdOf(token);
        if (token == null || token.isEmpty()) throw DubboxException.budgetInvalid("malformed", null);
        String[] p = token.split(";", -1);
        if (p.length != 9 || !"v1".equals(p[0])) throw DubboxException.budgetInvalid("malformed", best);
        String[] v = new String[8];
        for (int i = 0; i < 8; i++) {
            String part = p[i + 1];
            int eq = part.indexOf('=');
            if (eq <= 0 || !part.substring(0, eq).equals(FIELDS[i])) {
                throw DubboxException.budgetInvalid("malformed", best);
            }
            v[i] = part.substring(eq + 1);
        }
        String id = v[0], kid = v[6], sig = v[7];
        if (id.isEmpty() || id.length() > 128) throw DubboxException.budgetInvalid("malformed", null);
        if (kid.isEmpty() || kid.length() > 32 || !kid.matches("[A-Za-z0-9._-]+")) {
            throw DubboxException.budgetInvalid("malformed", id);
        }
        if (sig.length() != 64 || !sig.matches("[0-9a-f]{64}")) {
            throw DubboxException.budgetInvalid("malformed", id);
        }
        long calls, bytes, cost, exp;
        int depth;
        try {
            calls = Long.parseLong(digits(v[1]));
            bytes = Long.parseLong(digits(v[2]));
            cost = Long.parseLong(digits(v[3]));
            depth = Integer.parseInt(digits(v[4]));
            exp = Long.parseLong(digits(v[5]));
        } catch (RuntimeException e) {
            throw DubboxException.budgetInvalid("malformed", id);
        }
        byte[] key = keys == null ? null : keys.get(kid);
        if (key == null) throw DubboxException.budgetInvalid("unknown_kid", id);
        String payload = token.substring(0, token.length() - 5 - 64); // 去掉 ";sig=" + 64 hex
        if (!verify(payload, key, sig)) throw DubboxException.budgetInvalid("bad_signature", id);
        if (nowEpochSec > exp + EXP_SKEW_SECONDS) throw DubboxException.budgetInvalid("expired", id);
        return new Budget(id, calls, bytes, cost, depth, exp, kid, sig, key);
    }

    private static String digits(String s) {
        if (s == null || s.isEmpty() || s.length() > 18) throw new IllegalArgumentException("bad number");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') throw new IllegalArgumentException("bad number");
        }
        return s;
    }

    /** 可解析时的令牌 id（尽力而为，用于错误 metadata）。 */
    private static String tokenIdOf(String token) {
        if (token == null) return null;
        for (String part : token.split(";", -1)) {
            if (part.startsWith("id=") && part.length() > 3) {
                String id = part.substring(3);
                return id.length() > 128 ? id.substring(0, 128) : id;
            }
        }
        return null;
    }

    /**
     * 规范序列化串（0.6 §5：{@code sig=} 之前的整串，字段顺序固定）。
     * 控制面签发与数据面验签 MUST 共用此口径（主题 16）。
     */
    public static String canonical(String id, long calls, long bytes, long cost, int depth, long expEpochSec, String kid) {
        return "v1;id=" + id + ";calls=" + calls + ";bytes=" + bytes + ";cost=" + cost
                + ";depth=" + depth + ";exp=" + expEpochSec + ";kid=" + kid;
    }

    /** 签名：{@code HMAC-SHA256(key, payload ASCII)} 小写 hex（控制面签发用；数据面只验签不签发）。 */
    public static String sign(String payload, byte[] key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** 签名计算：HMAC-SHA256(key, payload ASCII) 小写 hex；常量时间比较。 */
    public static boolean verify(String payload, byte[] key, String sigHex) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] want = mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII));
            byte[] got;
            try {
                got = HexFormat.of().parseHex(sigHex);
            } catch (IllegalArgumentException e) {
                return false;
            }
            return MessageDigest.isEqual(want, got);
        } catch (Exception e) {
            return false;
        }
    }

    /** 用解析时找到的密钥重算签名（解析已校验，保留供调用方显式复核）。 */
    public boolean verify() {
        return verify(signatureInput(), key, sig);
    }

    /** 规范序列化（sig= 之前的整串）。 */
    public String signatureInput() {
        return "v1;id=" + id + ";calls=" + callsLimit + ";bytes=" + bytesLimit
                + ";cost=" + costLimit + ";depth=" + depthLimit + ";exp=" + expEpochSec + ";kid=" + kid;
    }

    public String id() { return id; }
    public String kid() { return kid; }
    public long expEpochSec() { return expEpochSec; }
    public long callsLimit() { return callsLimit; }
    public long bytesLimit() { return bytesLimit; }
    public long costLimit() { return costLimit; }
    public int depthLimit() { return depthLimit; }
    /** 令牌剩余有效秒数（≤0 表示已过期；用于共享存储计数的 TTL）。 */
    public long remainingSeconds(long nowEpochSec) { return Math.max(0, expEpochSec + EXP_SKEW_SECONDS - nowEpochSec); }

    public void consumeCall() {
        if (callsUsed >= callsLimit) throw DubboxException.budgetExhausted("calls", callsLimit, 1000);
        callsUsed++;
    }

    public void consumeBytes(long n) {
        if (bytesUsed + n > bytesLimit) throw DubboxException.budgetExhausted("bytes", bytesLimit, 1000);
        bytesUsed += n;
    }

    public void consumeCost(long n) {
        if (costUsed + n > costLimit) throw DubboxException.budgetExhausted("cost", costLimit, 1000);
        costUsed += n;
    }

    /** depth 逐跳递减；减至 0 后再调用 MUST 拒绝（scope=depth）。 */
    public void enterDepth() {
        if (depthUsed >= depthLimit) throw DubboxException.budgetExhausted("depth", depthLimit, 1000);
        depthUsed++;
    }

    public void exitDepth() { depthUsed = Math.max(0, depthUsed - 1); }
}
