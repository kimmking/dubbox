package dev.dubbox.controlplane;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.Budget;
import dev.dubbox.core.DubboxException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 主题 16：签发/授权/审计/密钥轮换（spec 0.8 §5.1）。 */
class BudgetIssuerTest {

    private static byte[] testKey() {
        return java.util.HexFormat.of().parseHex(
                "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
    }

    private static BudgetIssuer issuer(String... allowedPrefixes) {
        KeyRing ring = new KeyRing();
        ring.add("k1", testKey());
        ring.activate("k1");
        IssuePolicy policy = new IssuePolicy();
        for (String p : allowedPrefixes) policy.allowPrefix(p);
        return new BudgetIssuer(ring, policy);
    }

    @Test
    void issuedTokenVerifiesOnDataPlane() {
        BudgetIssuer iss = issuer("spiffe://dubbox.local/");
        long now = 1798000000L;
        BudgetIssuer.IssueResult r = iss.issueAt(new BudgetIssuer.IssueRequest(
                "spiffe://dubbox.local/ns/default/sa/web", "tok-1", 5, 1 << 20, 5000, 4, 600), now);
        assertTrue(r.ok(), r.error() + "/" + r.reason());
        assertEquals("k1", r.kid());
        assertEquals(now + 600, r.expEpochSec());
        Budget parsed = Budget.parse(r.token(), iss.keyRing().verificationKeys(), now + 599);
        assertEquals("tok-1", parsed.id());
        assertEquals("k1", parsed.kid());
        assertEquals("v1;id=tok-1;calls=5;bytes=1048576;cost=5000;depth=4;exp=" + (now + 600) + ";kid=k1",
                parsed.signatureInput());
        assertTrue(parsed.verify());
    }

    @Test
    void deniedWhenPrincipalNotAllowed() {
        BudgetIssuer iss = issuer("spiffe://dubbox.local/");
        BudgetIssuer.IssueResult r = iss.issueAt(new BudgetIssuer.IssueRequest(
                "spiffe://evil.example/ns/x/sa/y", "tok-1", 5, 1 << 20, 5000, 4, 600), 1798000000L);
        assertFalse(r.ok());
        assertEquals(BudgetIssuer.ERR_DENIED, r.error());
        assertEquals("principal_not_allowed", r.reason());
        assertEquals(1, iss.deniedCount());
        assertEquals(0, iss.issuedCount());
        assertTrue(iss.auditJsonl().contains("\"error\":\"CP_ISSUE_DENIED\""), iss.auditJsonl());
    }

    @Test
    void deniedWhenCapsExceeded() {
        BudgetIssuer iss = issuer("spiffe://dubbox.local/");
        BudgetIssuer.IssueResult r = iss.issueAt(new BudgetIssuer.IssueRequest(
                "spiffe://dubbox.local/ns/default/sa/web", "tok-1", 5, 1 << 20, 5000, 4, 999_999), 1798000000L);
        assertFalse(r.ok());
        assertEquals("ttl_exceeds_cap", r.reason());
    }

    @Test
    void failsClosedWithoutActiveKid() {
        KeyRing ring = new KeyRing();
        ring.add("k1", testKey()); // 未 activate
        BudgetIssuer iss = new BudgetIssuer(ring, new IssuePolicy().allowPrefix("spiffe://dubbox.local/"));
        BudgetIssuer.IssueResult r = iss.issueAt(new BudgetIssuer.IssueRequest(
                "spiffe://dubbox.local/ns/default/sa/web", "tok-1", 5, 1 << 20, 5000, 4, 600), 1798000000L);
        assertFalse(r.ok());
        assertEquals(BudgetIssuer.ERR_NO_KEY, r.error());
    }

    @Test
    void rotationKeepsOldKidVerifyingThenRetireFailsClosed() {
        BudgetIssuer iss = issuer("spiffe://dubbox.local/");
        long now = 1798000000L;
        BudgetIssuer.IssueResult t1 = iss.issueAt(new BudgetIssuer.IssueRequest(
                "spiffe://dubbox.local/ns/default/sa/web", "tok-1", 5, 1 << 20, 5000, 4, 600), now);
        assertEquals("k1", t1.kid());
        iss.keyRing().rotate("k2");
        BudgetIssuer.IssueResult t2 = iss.issueAt(new BudgetIssuer.IssueRequest(
                "spiffe://dubbox.local/ns/default/sa/web", "tok-2", 5, 1 << 20, 5000, 4, 600), now);
        assertEquals("k2", t2.kid());
        // 旧 kid 仍在验签集合（重叠窗口）：两枚令牌都可验
        Budget.parse(t1.token(), iss.keyRing().verificationKeys(), now);
        Budget.parse(t2.token(), iss.keyRing().verificationKeys(), now);
        // 吊销 k1 → 旧令牌 fail-closed unknown_kid
        assertTrue(iss.keyRing().retire("k1"));
        DubboxException e = assertThrows(DubboxException.class,
                () -> Budget.parse(t1.token(), iss.keyRing().verificationKeys(), now));
        assertEquals("DUBBOX_BUDGET_INVALID", e.code());
        assertEquals("unknown_kid", e.details().get("cause"));
        // 新 kid 仍可验
        Budget.parse(t2.token(), iss.keyRing().verificationKeys(), now);
    }

    @Test
    void keyRingPersistsAndReloadsWithoutLosingActiveKid() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("dubbox-cp");
        java.nio.file.Path store = dir.resolve("keys.properties");
        KeyRing ring = new KeyRing();
        ring.rotate("k1");
        ring.rotate("k2");
        ring.save(store);
        KeyRing reloaded = KeyRing.load(store);
        assertEquals("k2", reloaded.activeKid());
        assertEquals(2, reloaded.verificationKeys().size());
        assertArrayEquals(ring.activeKey(), reloaded.activeKey());
        assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                java.nio.file.Files.getPosixFilePermissions(store));
    }

    @Test
    void auditContainsNoTokenOrKeyMaterial() {
        BudgetIssuer iss = issuer("spiffe://dubbox.local/");
        BudgetIssuer.IssueResult r = iss.issueAt(new BudgetIssuer.IssueRequest(
                "spiffe://dubbox.local/ns/default/sa/web", "tok-1", 5, 1 << 20, 5000, 4, 600), 1798000000L);
        String audit = iss.auditJsonl();
        assertTrue(audit.contains("\"token_id\":\"tok-1\""));
        assertFalse(audit.contains("sig="), "audit 不得落令牌原文");
        assertFalse(audit.contains(java.util.HexFormat.of().formatHex(testKey())), "audit 不得落密钥");
        assertNotNull(r.token());
    }

    @Test
    void signMatchesConformanceGoldenVector() {
        KeyRing ring = new KeyRing();
        ring.add("k1", testKey());
        BudgetIssuer iss = new BudgetIssuer(ring, new IssuePolicy());
        String token = iss.sign("tok-budget-3", 3, 1048576, 500000, 3, 4102444800L, "k1", testKey());
        assertEquals("v1;id=tok-budget-3;calls=3;bytes=1048576;cost=500000;depth=3;exp=4102444800;kid=k1"
                        + ";sig=89ef6d6191d6fff4676e60b11181547f21c4be555dcb89f52d3537ee4fb4cb3b",
                token, "控制面签发口径必须与 spec/conformance/golden/budget-vectors.json 一致");
    }
}
