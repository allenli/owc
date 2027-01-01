package com.openweb.owc.core.scheduler;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 统一调度器：全部容器周期任务与超时清扫的唯一入口（守护线程）。
 *
 * <p>纪律（docs/design/lifecycle.md 第 7 节）：容器内部禁止自行创建非守护线程；
 * 周期任务随生命周期 stop 时由调度器统一关闭。</p>
 */
public interface Scheduler {

    ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long initialDelay, long period, TimeUnit unit);

    ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit);

    void shutdown();
}
