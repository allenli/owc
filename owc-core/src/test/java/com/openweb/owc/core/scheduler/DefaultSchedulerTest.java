package com.openweb.owc.core.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class DefaultSchedulerTest {

    @Test
    void fixedRateTaskRunsRepeatedly() throws Exception {
        Scheduler scheduler = new DefaultScheduler(2);
        AtomicInteger counter = new AtomicInteger();
        try {
            ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
                    counter::incrementAndGet, 0, 20, TimeUnit.MILLISECONDS);
            try {
                // fixed-rate 语义：任务必须周期性重复执行（R9-TEST-01：旧的 waitUntil 超时静默返回 → 恒绿；
                // 若 scheduleAtFixedRate 退化成 one-shot，只会执行 1 次，这里超时后断言失败）。
                boolean reachedThree = waitUntil(() -> counter.get() >= 3, 5_000);
                assertThat(reachedThree)
                        .as("fixed-rate task should run at least 3 times within 5s (counter=%d)", counter.get())
                        .isTrue();
                assertThat(counter.get()).isGreaterThanOrEqualTo(3);
                // 继续观察：确认不是"恰好跑 3 次就停"，而是持续按周期运行。
                int snapshot = counter.get();
                boolean keptRunning = waitUntil(() -> counter.get() >= snapshot + 2, 5_000);
                assertThat(keptRunning)
                        .as("fixed-rate task should keep repeating after %d runs (counter=%d)",
                                snapshot, counter.get())
                        .isTrue();
                assertThat(counter.get()).isGreaterThanOrEqualTo(snapshot + 2);
            } finally {
                future.cancel(false);
            }
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void oneShotTaskRunsOnce() throws Exception {
        Scheduler scheduler = new DefaultScheduler(1);
        AtomicInteger counter = new AtomicInteger();
        try {
            scheduler.schedule(counter::incrementAndGet, 10, TimeUnit.MILLISECONDS);
            assertThat(waitUntil(() -> counter.get() == 1, 5_000))
                    .as("one-shot task should run once within 5s (counter=%d)", counter.get())
                    .isTrue();
            Thread.sleep(150);
            assertThat(counter.get()).isEqualTo(1);
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void rejectsNewTasksAfterShutdown() {
        Scheduler scheduler = new DefaultScheduler(1);
        scheduler.shutdown();
        assertThatThrownBy(() -> scheduler.schedule(() -> {
        }, 1, TimeUnit.MILLISECONDS))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
    }

    /** 轮询等待条件成立；超时返回 false（调用方必须断言，禁止静默超时）。 */
    private static boolean waitUntil(java.util.function.BooleanSupplier condition, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }
}
