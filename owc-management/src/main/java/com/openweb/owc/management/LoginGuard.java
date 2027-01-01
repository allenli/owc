package com.openweb.owc.management;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 连续认证失败锁定：同一来源连续失败 5 次 → 锁定 15 分钟（威胁模型 §4）。
 */
public final class LoginGuard {

    public static final int MAX_FAILURES = 5;
    public static final long LOCK_MS = 15 * 60_000L;

    private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();

    public boolean isLocked(String key) {
        State state = states.get(key);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            if (state.lockedUntil > 0 && System.currentTimeMillis() >= state.lockedUntil) {
                states.remove(key, state);
                return false;
            }
            return state.lockedUntil > 0;
        }
    }

    /** 记录一次失败；达到阈值则进入锁定。 */
    public void recordFailure(String key) {
        State state = states.computeIfAbsent(key, k -> new State());
        synchronized (state) {
            long now = System.currentTimeMillis();
            if (state.lockedUntil > 0 && now >= state.lockedUntil) {
                state.lockedUntil = 0;
                state.failures = 0;
            }
            state.failures++;
            if (state.failures >= MAX_FAILURES) {
                state.lockedUntil = now + LOCK_MS;
            }
        }
    }

    public void reset(String key) {
        states.remove(key);
    }

    /** 诊断：当前失败次数（未锁定或已过期返回 0）。 */
    public int failures(String key) {
        State state = states.get(key);
        if (state == null) {
            return 0;
        }
        synchronized (state) {
            if (state.lockedUntil > 0 && System.currentTimeMillis() >= state.lockedUntil) {
                states.remove(key, state);
                return 0;
            }
            return state.failures;
        }
    }

    private static final class State {
        int failures;
        long lockedUntil;
    }
}
