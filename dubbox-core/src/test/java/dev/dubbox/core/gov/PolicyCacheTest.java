package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PolicyCacheTest {
    @TempDir Path dir;

    @Test void versionMustStrictlyIncrease() {
        PolicyCache cache = new PolicyCache();
        PolicySnapshot v1 = PolicySnapshot.builder(1).retryBudgetRatio(0.10)
                .method("svc/M", MethodPolicy.deny("pol-1", "deny v1")).build();
        PolicySnapshot v2 = PolicySnapshot.builder(2).retryBudgetRatio(0.25)
                .retryableCodes(14, 8).maxMessageBytes(2048)
                .method("svc/M", MethodPolicy.deny("pol-2", "deny v2")).build();
        assertTrue(cache.apply(v1));
        assertTrue(cache.apply(v2));
        assertFalse(cache.apply(v1)); // stale
        assertFalse(cache.apply(v2)); // same version also rejected
        assertEquals(2, cache.staleRejectedCount());
        assertEquals(2, cache.version());
        assertEquals("pol-2", cache.current().method("svc/M").policyId());
    }

    @Test void lkgSurvivesRestartAndStaleAfterRestartRejected() {
        Path lkg = dir.resolve("policy.lkg");
        PolicyCache cache = new PolicyCache(lkg);
        PolicySnapshot v2 = PolicySnapshot.builder(2).retryBudgetRatio(0.25)
                .retryableCodes(14, 8).maxMessageBytes(2048)
                .method("shop.v1.OrderService/RefundOrder",
                        MethodPolicy.deny("pol-deny-refund", "needs finance approval"))
                .build();
        assertTrue(cache.apply(v2));
        assertTrue(Files.isRegularFile(lkg));

        PolicyCache restarted = new PolicyCache(lkg);
        assertEquals(2, restarted.version());
        PolicySnapshot s = restarted.current();
        assertEquals(0.25, s.retryBudgetRatio(), 1e-9);
        assertEquals(Set.of(8, 14), s.retryableCodes());
        assertEquals(2048, s.maxMessageBytes());
        MethodPolicy m = s.method("shop.v1.OrderService/RefundOrder");
        assertNotNull(m);
        assertTrue(m.deny());
        assertEquals("pol-deny-refund", m.policyId());
        assertEquals("needs finance approval", m.fixHint());
        assertFalse(restarted.apply(PolicySnapshot.builder(1).build()));
        assertEquals(1, restarted.staleRejectedCount());
        assertEquals(2, restarted.version());
    }

    @Test void corruptLkgFallsBackToDefaults() throws Exception {
        Path lkg = dir.resolve("bad.lkg");
        Files.writeString(lkg, "version=not-a-number\n");
        PolicyCache cache = new PolicyCache(lkg);
        assertEquals(0, cache.version());
        assertEquals(1, cache.lkgLoadErrorCount());
        assertNotNull(cache.current());
    }

    @Test void watchersReceiveAppliedSnapshotsOnly() {
        PolicyCache cache = new PolicyCache();
        List<Long> seen = new ArrayList<>();
        cache.watch(s -> seen.add(s.version()));
        cache.apply(PolicySnapshot.builder(1).build());
        cache.apply(PolicySnapshot.builder(1).build()); // stale
        cache.apply(PolicySnapshot.builder(2).build());
        assertEquals(List.of(1L, 2L), seen);
    }
}
