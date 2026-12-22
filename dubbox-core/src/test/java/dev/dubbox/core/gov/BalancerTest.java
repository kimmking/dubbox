package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class BalancerTest {
    private static final Endpoint A = Endpoint.of("https://a:1");
    private static final Endpoint B = Endpoint.of("https://b:1");
    private static final Endpoint C = Endpoint.of("https://c:1");

    @Test void pickFirstTakesFirstHealthy() {
        Balancer b = new PickFirstBalancer();
        assertEquals(A, b.pick(List.of(A, B, C)));
        assertNull(b.pick(List.of()));
    }

    @Test void roundRobinCycles() {
        Balancer b = new RoundRobinBalancer();
        List<Endpoint> eps = List.of(A, B, C);
        assertEquals(A, b.pick(eps));
        assertEquals(B, b.pick(eps));
        assertEquals(C, b.pick(eps));
        assertEquals(A, b.pick(eps));
    }

    @Test void ewmaPrefersFasterEndpointAndPenalizesErrors() {
        EwmaLeastLoadedBalancer b = new EwmaLeastLoadedBalancer();
        List<Endpoint> eps = List.of(A, B);
        for (int i = 0; i < 5; i++) {
            b.onStart(A); b.onResult(A, 100_000L, null);
            b.onStart(B); b.onResult(B, 2_000_000L, null);
        }
        assertEquals(A, b.pick(eps));
        for (int i = 0; i < 5; i++) {
            b.onStart(A); b.onResult(A, 100_000L,
                    dev.dubbox.core.DubboxException.unavailable("svc/M"));
        }
        assertEquals(B, b.pick(eps));
    }

    @Test void ewmaWeightBiasesScore() {
        EwmaLeastLoadedBalancer b = new EwmaLeastLoadedBalancer();
        Endpoint heavy = Endpoint.of("https://a:1").withWeight(10);
        Endpoint light = Endpoint.of("https://b:1").withWeight(1);
        for (int i = 0; i < 5; i++) {
            b.onStart(heavy); b.onResult(heavy, 1_000_000L, null);
            b.onStart(light); b.onResult(light, 1_000_000L, null);
        }
        assertEquals(heavy, b.pick(List.of(heavy, light)));
    }
}
