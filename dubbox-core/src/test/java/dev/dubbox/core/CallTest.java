package dev.dubbox.core;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class CallTest {
    @Test void singleAttemptStateMachine() {
        Call call = new Call();
        assertEquals(Call.State.NEW, call.state());
        String r = call.attempt(() -> "ok");
        assertEquals("ok", r);
        assertEquals(Call.State.DONE, call.state());
        assertEquals(1, call.attempts());
        assertThrows(IllegalStateException.class, () -> call.attempt(() -> "again"));
    }

    @Test void failureMarksFailed() {
        Call call = new Call();
        assertThrows(DubboxException.class, () -> call.attempt(() -> { throw DubboxException.internal("x"); }));
        assertEquals(Call.State.FAILED, call.state());
    }
}
