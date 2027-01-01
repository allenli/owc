package com.openweb.owc.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-26：T2-1 把响应序列化（含 {@link HttpDate#now()}）从 1–2 个 Poller 线程扩展到最多 200 个 Worker 线程，
 * 放大了既有 HttpDate 秒缓存竞态（两个独立 volatile）→ 改为单一 volatile record 的回归测试。
 */
class HttpDateTest {

    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.ENGLISH);

    private static String expected(long second) {
        return FMT.format(ZonedDateTime.ofInstant(Instant.ofEpochSecond(second), ZoneOffset.UTC));
    }

    @Test
    void formatMatchesRfc1123AndIsStable() {
        // 2026-12-26 R6 H5：IMF-fixdate day 两位补零（旧 JDK RFC_1123_DATE_TIME 输出 "Thu, 1 Jan ..." 不合规）
        assertThat(HttpDate.format(0L)).isEqualTo("Thu, 01 Jan 1970 00:00:00 GMT");
        assertThat(HttpDate.format(0L)).isEqualTo("Thu, 01 Jan 1970 00:00:00 GMT");
        assertThat(HttpDate.format(1_700_000_000_999L)).isEqualTo(expected(1_700_000_000L));
        assertThat(HttpDate.now()).endsWith("GMT");
    }

    @Test
    void concurrentFormatAcrossAdjacentSecondsAlwaysMatchesInputSecond() throws Exception {
        // 旧实现下：并发 reader 可能读到「新 second + 旧 value」或并发写互相覆盖 → 返回相邻秒 Date。
        // 修复后：任何线程对入参 second 的返回值必须等于该 second 的 IMF-fixdate。
        long base = 1_700_000_000L;
        String exp0 = expected(base);
        String exp1 = expected(base + 1);
        int threads = 8;
        int loops = 5_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < loops; i++) {
                        long second = base + ((i + tid) & 1);
                        String got = HttpDate.format(second * 1000L + (i & 7) * 100L);
                        String want = second == base ? exp0 : exp1;
                        if (!want.equals(got)) {
                            throw new AssertionError("second=" + second + " got=" + got + " want=" + want);
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        // 两种秒在并发后仍可正确格式化（缓存未被并发写坏）
        assertThat(HttpDate.format(base * 1000L)).isEqualTo(exp0);
        assertThat(HttpDate.format((base + 1) * 1000L)).isEqualTo(exp1);
    }
}
