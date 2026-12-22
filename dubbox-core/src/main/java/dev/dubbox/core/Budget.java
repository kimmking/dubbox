package dev.dubbox.core;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 预算令牌（spec/dubbox-1.md §5）：文法 {@code v1;id=…;calls=…;bytes=…;cost=…;depth=…;sig=…}，
 * {@code sig} = HMAC-SHA256(控制面密钥, 前述字段规范序列化)。
 * 数据面校验签名并扣减，MUST NOT 签发；任一维度超限 → {@link DubboxException#budgetExhausted}。
 */
public final class Budget {
    private final String id;
    private final long callsLimit;
    private final long bytesLimit;
    private final long costLimit;
    private final int depthLimit;
    private final String sig;
    private final byte[] secret;

    private long callsUsed;
    private long bytesUsed;
    private long costUsed;
    private int depthUsed;

    private Budget(String id, long callsLimit, long bytesLimit, long costLimit, int depthLimit,
                   String sig, byte[] secret) {
        this.id = id;
        this.callsLimit = callsLimit;
        this.bytesLimit = bytesLimit;
        this.costLimit = costLimit;
        this.depthLimit = depthLimit;
        this.sig = sig;
        this.secret = secret;
    }

    /** 解析并验签。签名失败抛 {@code DUBBOX_INTERNAL}（数据面应升级为专门 reason，0.1 先用此占位）。 */
    public static Budget parse(String token, byte[] secret) {
        String[] parts = token.split(";", -1);
        if (parts.length != 7 || !"v1".equals(parts[0])) {
            throw DubboxException.internal("budget token must start with v1");
        }
        Map<String, String> f = new java.util.LinkedHashMap<>();
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            f.put(parts[i].substring(0, eq), parts[i].substring(eq + 1));
        }
        Budget b = new Budget(f.get("id"),
                Long.parseLong(f.get("calls")), Long.parseLong(f.get("bytes")),
                Long.parseLong(f.get("cost")), Integer.parseInt(f.get("depth")),
                f.get("sig"), secret);
        if (!b.verify()) throw DubboxException.internal("budget signature mismatch");
        return b;
    }

    public boolean verify() {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            String payload = "v1;id=" + id + ";calls=" + callsLimit + ";bytes=" + bytesLimit
                    + ";cost=" + costLimit + ";depth=" + depthLimit;
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII))).equals(sig);
        } catch (Exception e) {
            return false;
        }
    }

    public String id() { return id; }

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
