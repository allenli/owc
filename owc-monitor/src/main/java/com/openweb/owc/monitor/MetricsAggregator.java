package com.openweb.owc.monitor;

/**
 * 指标聚合任务：周期（默认 10s）对注册表求值并保存最近快照。
 */
public final class MetricsAggregator implements Runnable {

    public static final long DEFAULT_INTERVAL_MS = 10_000L;

    private final MetricsRegistry registry;
    private final long intervalMs;
    private volatile MetricsSnapshot latest = MetricsSnapshot.empty();

    public MetricsAggregator(MetricsRegistry registry, long intervalMs) {
        this.registry = registry;
        this.intervalMs = intervalMs;
    }

    public MetricsAggregator(MetricsRegistry registry) {
        this(registry, DEFAULT_INTERVAL_MS);
    }

    @Override
    public void run() {
        latest = registry.snapshot();
    }

    /** 最近一次聚合快照（尚未聚合时为空快照）。 */
    public MetricsSnapshot latest() {
        return latest;
    }

    public long intervalMs() {
        return intervalMs;
    }
}
