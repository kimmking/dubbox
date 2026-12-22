package dev.dubbox.core;

/** 一次尝试状态机：内核只做「一次尝试」，重试由 retry-budget 令牌桶约束。 */
public final class Call {
    public enum State { NEW, RUNNING, DONE, FAILED }

    private State state = State.NEW;
    private int attempts;

    public State state() { return state; }
    public int attempts() { return attempts; }

    public <T> T attempt(Callable<T> action) throws DubboxException {
        if (state != State.NEW) throw new IllegalStateException("call already finished: " + state);
        state = State.RUNNING;
        attempts++;
        try {
            T result = action.call();
            state = State.DONE;
            return result;
        } catch (DubboxException e) {
            state = State.FAILED;
            throw e;
        }
    }

    @FunctionalInterface
    public interface Callable<T> {
        T call() throws DubboxException;
    }
}
