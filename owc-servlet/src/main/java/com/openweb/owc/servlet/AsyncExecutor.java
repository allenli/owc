package com.openweb.owc.servlet;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 异步执行器（{@code AsyncContext.start(Runnable)} 与 async 超时定时器）的进程级有界实现。
 *
 * <p>背景：此前 {@code AsyncContextImpl} 使用无界缓存线程池（每任务新建 {@code owc-async-N} 线程），
 * 并发 async 任务多时会无限创建线程。现改为：</p>
 * <ul>
 *   <li>{@code owc-async-N}：固定上界线程池（默认 64，系统属性 {@code owc.async.maxThreads}），
 *       线程名保持 {@code owc-async-N} 语义（N 为进程内全局递增序号）；</li>
 *   <li>等待队列为有界 {@link ArrayBlockingQueue}（默认 256，系统属性 {@code owc.async.queueSize}）；
 *       队列满且线程全部繁忙 → 立即 {@link ThreadPoolExecutor.AbortPolicy} 拒绝（不无界排队、不 OOM）；</li>
 *   <li>饱和时抛 {@link AsyncExecutionRejectedException}（{@link RuntimeException}）→
 *       容器（{@code ContainerAdapter}）规范化为 <b>503 Service Unavailable</b> + {@code Retry-After: 1}；</li>
 *   <li>{@code owc-async-timer}：单线程 daemon 定时器（async 超时），保持不变；</li>
 *   <li>服务器 stop 时调用 {@link #shutdown(long)} 关闭线程池并在剩余 grace 内等待（超时/grace=0 → 立即中断）；
 *       之后若再次提交任务会按需惰性重建（嵌入式多次 start/stop / 测试友好）。</li>
 * </ul>
 *
 * <p>注意：执行器是进程级（JVM 内 static）共享的；默认配置无需任何 {@code server.json} 顶层键，
 * 以免影响配置 schema。</p>
 */
public final class AsyncExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncExecutor.class);

    /** 系统属性：owc-async 线程池最大线程数（默认 {@value #DEFAULT_MAX_THREADS}）。 */
    public static final String MAX_THREADS_PROPERTY = "owc.async.maxThreads";
    /** 系统属性：owc-async 等待队列容量（默认 {@value #DEFAULT_QUEUE_SIZE}）。 */
    public static final String QUEUE_SIZE_PROPERTY = "owc.async.queueSize";

    public static final int DEFAULT_MAX_THREADS = 64;
    public static final int DEFAULT_QUEUE_SIZE = 256;

    /**
     * 系统属性：async 超时回调专用执行器的线程数（默认 {@value #DEFAULT_TIMEOUT_THREADS}）。
     * 2026-12-26 R7-SERVLET-01：超时回调与 {@code AsyncContext.start()} 的应用池隔离，防止应用任务占满
     * {@code owc-async} 池时全 JVM 的 async 超时被排队延迟/拒绝。
     */
    public static final String TIMEOUT_THREADS_PROPERTY = "owc.async.timeoutThreads";
    /** 系统属性：async 超时回调专用执行器的等待队列容量（默认 {@value #DEFAULT_TIMEOUT_QUEUE_SIZE}）。 */
    public static final String TIMEOUT_QUEUE_SIZE_PROPERTY = "owc.async.timeoutQueueSize";

    public static final int DEFAULT_TIMEOUT_THREADS = 4;
    public static final int DEFAULT_TIMEOUT_QUEUE_SIZE = 1024;

    private static final AtomicLong THREAD_SEQ = new AtomicLong(1);
    private static final AtomicLong TIMEOUT_THREAD_SEQ = new AtomicLong(1);
    private static final AtomicLong REJECTED = new AtomicLong();
    private static final AtomicLong TIMEOUT_REJECTED = new AtomicLong();

    private static final Object LOCK = new Object();
    private static ThreadPoolExecutor starter;
    /** 超时回调专用有界执行器（与 {@link #starter} 隔离；线程名 {@code owc-timeout-N}）。 */
    private static ThreadPoolExecutor timeoutExecutor;
    private static ScheduledExecutorService timer;
    private static volatile int maxThreads;
    private static volatile int queueSize;
    private static volatile int timeoutThreads;
    private static volatile int timeoutQueueSize;

    private AsyncExecutor() {
    }

    /** 提交一个 {@code AsyncContext.start(Runnable)} 任务；饱和（或执行器正在关闭）→ 抛 {@link AsyncExecutionRejectedException}。 */
    public static void execute(Runnable run) {
        if (run == null) {
            throw new NullPointerException("run must not be null");
        }
        ThreadPoolExecutor pool = starter();
        try {
            pool.execute(run);
        } catch (RejectedExecutionException e) {
            long rejected = REJECTED.incrementAndGet();
            String reason = pool.isShutdown()
                    ? "owc-async executor is shutting down"
                    : "owc-async pool saturated (maxThreads=" + maxThreads + ", queueSize=" + queueSize
                            + ", active=" + pool.getActiveCount() + ", queued=" + pool.getQueue().size() + ")";
            LOG.warn("Async task rejected [{}] (totalRejected={})", reason, rejected);
            throw new AsyncExecutionRejectedException(
                    "Async task rejected: " + reason, e);
        }
    }

    /**
     * 提交一个 async 超时回调（{@code AsyncContextImpl.handleTimeout}）。2026-12-26 R7-SERVLET-01：
     * 使用与 {@link #execute(Runnable)}（app {@code AsyncContext.start()}）<b>完全隔离</b>的独立有界执行器，
     * 因此应用把 {@code owc-async} 池占满时，超时回调仍可按时执行。
     *
     * @return {@code true} 已入队；{@code false} 被拒绝（超时执行器饱和/关闭中）——调用方必须兜底完成请求
     *         （且不得在 {@code owc-async-timer} 线程执行应用监听器回调）
     */
    public static boolean executeTimeout(Runnable run) {
        if (run == null) {
            throw new NullPointerException("run must not be null");
        }
        ThreadPoolExecutor pool = timeoutStarter();
        try {
            pool.execute(run);
            return true;
        } catch (RejectedExecutionException e) {
            long rejected = TIMEOUT_REJECTED.incrementAndGet();
            String reason = pool.isShutdown()
                    ? "owc-timeout executor is shutting down"
                    : "owc-timeout pool saturated (timeoutThreads=" + timeoutThreads + ", timeoutQueueSize="
                            + timeoutQueueSize + ", active=" + pool.getActiveCount()
                            + ", queued=" + pool.getQueue().size() + ")";
            LOG.warn("Async timeout callback rejected [{}] (totalTimeoutRejected={})", reason, rejected);
            return false;
        }
    }

    /** async 超时回调专用执行器（有界；线程名 {@code owc-timeout-N}，与 {@code owc-async-N} 应用池隔离）；惰性创建。 */
    private static ThreadPoolExecutor timeoutStarter() {
        synchronized (LOCK) {
            if (timeoutExecutor == null) {
                int configuredThreads = positiveInt(System.getProperty(TIMEOUT_THREADS_PROPERTY),
                        DEFAULT_TIMEOUT_THREADS);
                int configuredQueue = positiveInt(System.getProperty(TIMEOUT_QUEUE_SIZE_PROPERTY),
                        DEFAULT_TIMEOUT_QUEUE_SIZE);
                ThreadPoolExecutor pool = new ThreadPoolExecutor(configuredThreads, configuredThreads,
                        60L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(configuredQueue),
                        r -> {
                            Thread t = new Thread(r, "owc-timeout-" + TIMEOUT_THREAD_SEQ.getAndIncrement());
                            t.setDaemon(true);
                            // SR-7：共享池线程不得继承调用者（可能是某个 webapp 的 WebappClassLoader）的 TCCL，
                            // 否则线程会钉住该 ClassLoader（超时线程空闲不退出 → 卸载后泄漏）；app 回调的 TCCL
                            // 由 AsyncContextImpl 在每次回调处显式切到目标 webapp 的 ClassLoader。
                            t.setContextClassLoader(AsyncExecutor.class.getClassLoader());
                            return t;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
                pool.allowCoreThreadTimeOut(true);
                timeoutExecutor = pool;
                timeoutThreads = configuredThreads;
                timeoutQueueSize = configuredQueue;
                LOG.info("owc async timeout executor initialized (timeoutThreads={}, timeoutQueueSize={})",
                        configuredThreads, configuredQueue);
            }
            return timeoutExecutor;
        }
    }

    /** 异步超时定时器（单线程 daemon，线程名 {@code owc-async-timer}）；惰性创建。 */
    static ScheduledExecutorService timer() {
        synchronized (LOCK) {
            if (timer == null) {
                ScheduledThreadPoolExecutor service = new ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(r, "owc-async-timer");
                    t.setDaemon(true);
                    // SR-7：timer 线程常驻（无 idle 回收）——绝不继承/钉住某个 webapp 的 ClassLoader。
                    t.setContextClassLoader(AsyncExecutor.class.getClassLoader());
                    return t;
                });
                // 取消的超时任务立即移出队列；shutdown 时丢弃尚未到期的延迟任务，避免 stop 被残留的
                // 30s 超时任务拖住（否则 awaitTermination 会等满整个 grace）。
                service.setRemoveOnCancelPolicy(true);
                service.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                service.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
                timer = service;
            }
            return timer;
        }
    }

    private static ThreadPoolExecutor starter() {
        synchronized (LOCK) {
            if (starter == null) {
                int configuredMax = positiveInt(System.getProperty(MAX_THREADS_PROPERTY), DEFAULT_MAX_THREADS);
                int configuredQueue = positiveInt(System.getProperty(QUEUE_SIZE_PROPERTY), DEFAULT_QUEUE_SIZE);
                ThreadPoolExecutor pool = new ThreadPoolExecutor(configuredMax, configuredMax,
                        60L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(configuredQueue),
                        r -> {
                            Thread t = new Thread(r, "owc-async-" + THREAD_SEQ.getAndIncrement());
                            t.setDaemon(true);
                            // SR-7：同 timeout 池——共享池线程的中性 TCCL + 每次任务显式恢复 webapp CL。
                            t.setContextClassLoader(AsyncExecutor.class.getClassLoader());
                            return t;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
                // 允许核心线程空闲回收（保持线程上界，不长期占用 64 个空闲线程）
                pool.allowCoreThreadTimeOut(true);
                starter = pool;
                maxThreads = configuredMax;
                queueSize = configuredQueue;
                LOG.info("owc async executor initialized (maxThreads={}, queueSize={})", configuredMax, configuredQueue);
            }
            return starter;
        }
    }

    /**
     * 关闭 async 线程池（服务器 stop / 测试重置）。
     *
     * <p>先优雅 shutdown 并在 {@code awaitMillis} 内等待；若仍有关闭中的任务（drain 超时 / grace=0）→
     * {@code shutdownNow()} 中断。同时关闭 {@code owc-async-timer}。之后的提交会惰性重建新的执行器。</p>
     *
     * @param awaitMillis 最多等待毫秒数；{@code <= 0} 表示立即强制关闭
     */
    public static void shutdown(long awaitMillis) {
        ThreadPoolExecutor pool;
        ThreadPoolExecutor timeoutPool;
        ScheduledExecutorService timerService;
        synchronized (LOCK) {
            pool = starter;
            timeoutPool = timeoutExecutor;
            timerService = timer;
            starter = null;
            timeoutExecutor = null;
            timer = null;
        }
        if (pool == null && timeoutPool == null && timerService == null) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, awaitMillis));
        boolean interrupted = false;
        try {
            if (pool != null) {
                if (awaitMillis <= 0) {
                    pool.shutdownNow();
                } else {
                    pool.shutdown();
                }
                long remaining = Math.max(0L, deadline - System.nanoTime());
                if (!pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    pool.shutdownNow();
                    pool.awaitTermination(200L, TimeUnit.MILLISECONDS);
                }
            }
            if (timeoutPool != null) {
                if (awaitMillis <= 0) {
                    timeoutPool.shutdownNow();
                } else {
                    timeoutPool.shutdown();
                }
                long remaining = Math.max(0L, deadline - System.nanoTime());
                if (!timeoutPool.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    timeoutPool.shutdownNow();
                    timeoutPool.awaitTermination(200L, TimeUnit.MILLISECONDS);
                }
            }
            if (timerService != null) {
                if (awaitMillis <= 0) {
                    timerService.shutdownNow();
                } else {
                    timerService.shutdown();
                    long remaining = Math.max(0L, deadline - System.nanoTime());
                    if (!timerService.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                        timerService.shutdownNow();
                    }
                }
            }
        } catch (InterruptedException e) {
            interrupted = true;
            if (pool != null) {
                pool.shutdownNow();
            }
            if (timeoutPool != null) {
                timeoutPool.shutdownNow();
            }
            if (timerService != null) {
                timerService.shutdownNow();
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        LOG.info("owc async executor shut down (await {} ms)", awaitMillis);
    }

    /** 线程池是否已创建/存活（诊断用）。 */
    public static boolean isActive() {
        synchronized (LOCK) {
            return starter != null;
        }
    }

    /** 当前配置的最大 async 线程数（未初始化时读取系统属性/默认值）。 */
    public static int maxThreads() {
        synchronized (LOCK) {
            return starter != null ? maxThreads : positiveInt(System.getProperty(MAX_THREADS_PROPERTY), DEFAULT_MAX_THREADS);
        }
    }

    /** 当前配置的等待队列容量（未初始化时读取系统属性/默认值）。 */
    public static int queueSize() {
        synchronized (LOCK) {
            return starter != null ? queueSize : positiveInt(System.getProperty(QUEUE_SIZE_PROPERTY), DEFAULT_QUEUE_SIZE);
        }
    }

    /** 因饱和（或关闭中）被拒绝的 async 任务累计数（诊断/测试/日志）。 */
    public static long rejectedCount() {
        return REJECTED.get();
    }

    /** 因超时执行器饱和（或关闭中）被拒绝的 async 超时回调累计数（诊断/测试/日志；R7-SERVLET-01）。 */
    public static long timeoutRejectedCount() {
        return TIMEOUT_REJECTED.get();
    }

    /** 当前正在执行的 async 任务数（执行器未初始化 → 0；`/api/v1/threads` 的 asyncPool 用）。 */
    public static int activeCount() {
        ThreadPoolExecutor pool;
        synchronized (LOCK) {
            pool = starter;
        }
        return pool == null ? 0 : pool.getActiveCount();
    }

    /** 当前等待队列中的 async 任务数（执行器未初始化 → 0）。 */
    public static int queuedCount() {
        ThreadPoolExecutor pool;
        synchronized (LOCK) {
            pool = starter;
        }
        return pool == null ? 0 : pool.getQueue().size();
    }

    /** 当前 owc-async 线程池中的线程数（执行器未初始化 → 0）。 */
    public static int threadCount() {
        ThreadPoolExecutor pool;
        synchronized (LOCK) {
            pool = starter;
        }
        return pool == null ? 0 : pool.getPoolSize();
    }

    /** 重置拒绝计数（测试用）。 */
    static void resetRejectedCount() {
        REJECTED.set(0);
    }

    private static int positiveInt(String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            LOG.warn("Invalid async executor property value [{}]; using default {}", value, fallback);
            return fallback;
        }
    }
}
