package com.openweb.owc.core.scheduler;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link Scheduler} 默认实现（ScheduledThreadPoolExecutor，守护线程）。
 */
public final class DefaultScheduler implements Scheduler {

    private static final AtomicInteger SEQUENCE = new AtomicInteger(1);

    private final ScheduledThreadPoolExecutor executor;

    public DefaultScheduler(int corePoolSize) {
        this.executor = new ScheduledThreadPoolExecutor(corePoolSize, runnable -> {
            Thread thread = new Thread(runnable, "owc-scheduler-" + SEQUENCE.getAndIncrement());
            thread.setDaemon(true);
            // 容器基础设施线程的 TCCL 固定为容器 classloader，不继承提交者 TCCL：
            // 部署期 TCCL=WebappClassLoader 时（context.start 里首次 schedule backgroundProcess）
            // 懒创建的 scheduler 线程若继承 webapp TCCL，会长期持有 WebappClassLoader → 卸载泄漏
            // （DeploymentIntegrationTest/LeakSoakTest 的 GC 断言即暴露此问题）。
            thread.setContextClassLoader(DefaultScheduler.class.getClassLoader());
            return thread;
        });
        this.executor.setRemoveOnCancelPolicy(true);
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long initialDelay, long period, TimeUnit unit) {
        return executor.scheduleAtFixedRate(task, initialDelay, period, unit);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
        return executor.schedule(task, delay, unit);
    }

    @Override
    public void shutdown() {
        executor.shutdown();
    }
}
