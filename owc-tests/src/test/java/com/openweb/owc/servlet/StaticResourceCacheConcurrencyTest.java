package com.openweb.owc.servlet;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 2026-12-26 R6 严格审查回归（r6-cross F4）：StaticResourceCache 并发过期同一 Entry 时只允许成功 remove 的
 * 线程扣减 sizeBytes；sizeBytes 不得为负、容量/淘汰记账不失真。
 */
class StaticResourceCacheConcurrencyTest {

    @TempDir
    Path tmp;

    private static StaticResourceCache.Entry entry(Path file, long length, byte[] content) {
        return new StaticResourceCache.Entry(file, length, 1L, null, content);
    }

    @Test
    void twoConcurrentExpiredGetsAccountSizeOnce() throws Exception {
        AtomicLong now = new AtomicLong(1_000L);
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger barrierParty = new AtomicInteger(2);
        StaticResourceCache cache = new StaticResourceCache(true, 10_000_000, 512 * 1024, 1000,
                () -> {
                    if (barrierParty.get() > 0) {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            barrierParty.decrementAndGet();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                    return now.get();
                });
        Path f = tmp.resolve("a.txt");
        byte[] content = "0123456789".getBytes(StandardCharsets.UTF_8);

        // put() also reads the clock; do it before arming the barrier.
        barrierParty.set(0);
        cache.put("/a.txt", entry(f, 10, content));
        long afterPut = cache.sizeBytes();
        System.out.println("[R6CACHE] after put: entryCount=" + cache.entryCount() + " sizeBytes=" + afterPut);
        assertThat(afterPut).isGreaterThan(0);

        now.set(10_000L); // expired
        barrierParty.set(2);
        Thread t1 = new Thread(() -> cache.get("/a.txt"));
        Thread t2 = new Thread(() -> cache.get("/a.txt"));
        t1.start();
        t2.start();
        t1.join(5000);
        t2.join(5000);

        System.out.println("[R6CACHE] after 2 concurrent expired gets: entryCount=" + cache.entryCount()
                + " sizeBytes=" + cache.sizeBytes());
        // correct accounting: map empty, sizeBytes == 0.
        assertThat(cache.entryCount()).isZero();
        assertThat(cache.sizeBytes())
                .as("F4 修复后并发过期只扣减一次 → sizeBytes == 0")
                .isEqualTo(0L);
    }

    @Test
    void concurrentExpiryDoesNotBreakCapacityAccounting() throws Exception {
        AtomicLong now = new AtomicLong(1_000L);
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger barrierParty = new AtomicInteger(0);
        StaticResourceCache cache = new StaticResourceCache(true, 2000, 512 * 1024, 1000,
                () -> {
                    if (barrierParty.get() > 0) {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            barrierParty.decrementAndGet();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                    return now.get();
                });
        Path f = tmp.resolve("x.bin");
        byte[] content = new byte[600];
        cache.put("/a.txt", entry(f, 600, content));
        now.set(10_000L);
        barrierParty.set(2);
        Thread t1 = new Thread(() -> cache.get("/a.txt"));
        Thread t2 = new Thread(() -> cache.get("/a.txt"));
        t1.start();
        t2.start();
        t1.join(5000);
        t2.join(5000);
        long afterRace = cache.sizeBytes();
        System.out.println("[R6CACHE] after race: sizeBytes=" + afterRace + " entries=" + cache.entryCount());

        // Now insert 20 entries (~1100 B each) into a 2000 B cache; with a negative running total the
        // overflow check never fires and no eviction happens.
        for (int i = 0; i < 20; i++) {
            cache.put("/p" + i + ".txt", entry(f, 600, content));
        }
        System.out.println("[R6CACHE] after 20 puts (max=2000): entryCount=" + cache.entryCount()
                + " sizeBytes=" + cache.sizeBytes() + " evictionCount=" + cache.evictionCount());
        assertThat(cache.sizeBytes()).as("F4 修复后容量记账不为负").isGreaterThanOrEqualTo(0L);
        assertThat(cache.entryCount()).as("F4 修复后容量/淘汰记账正确（≤3 条）").isLessThanOrEqualTo(3);
    }
}
