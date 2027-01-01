package com.openweb.owc.network;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 连接限额计数器（accept 层限流）。
 */
public final class ConnectionCounter {

    private final int max;
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicLong rejected = new AtomicLong();

    public ConnectionCounter(int max) {
        if (max < 1) {
            throw new IllegalArgumentException("max must be >= 1: " + max);
        }
        this.max = max;
    }

    /** 尝试占用一个连接名额；超过上限返回 false（调用方应关闭新连接）。 */
    public boolean tryAcquire() {
        while (true) {
            int current = active.get();
            if (current >= max) {
                return false;
            }
            if (active.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public void release() {
        active.decrementAndGet();
    }

    public void recordRejected() {
        rejected.incrementAndGet();
    }

    public int active() {
        return active.get();
    }

    public long rejectedCount() {
        return rejected.get();
    }

    public int max() {
        return max;
    }
}
