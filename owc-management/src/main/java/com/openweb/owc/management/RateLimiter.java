package com.openweb.owc.management;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 按来源的令牌桶限流（默认 10 req/s；超出 → 429）。
 */
public final class RateLimiter {

    private final int permitsPerSecond;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimiter(int permitsPerSecond) {
        this.permitsPerSecond = Math.max(0, permitsPerSecond);
    }

    public int permitsPerSecond() {
        return permitsPerSecond;
    }

    public boolean tryAcquire(String key) {
        if (permitsPerSecond <= 0) {
            return true;
        }
        Bucket bucket = buckets.computeIfAbsent(key == null ? "unknown" : key, k -> new Bucket());
        return bucket.take(permitsPerSecond);
    }

    private static final class Bucket {
        private double tokens = -1; // 首次按满桶初始化
        private long lastNanos = System.nanoTime();

        synchronized boolean take(int rate) {
            long now = System.nanoTime();
            if (tokens < 0) {
                tokens = rate;
            } else {
                double elapsedSec = (now - lastNanos) / 1_000_000_000.0;
                tokens = Math.min(rate, tokens + elapsedSec * rate);
            }
            lastNanos = now;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
