package com.openweb.owc.monitor;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.ThreadMXBean;

/**
 * JVM 指标注册（堆/非堆内存、GC、线程、运行时长、CPU 负载、CPU 数）。
 */
public final class JvmMetrics {

    private JvmMetrics() {
    }

    public static void register(MetricsRegistry registry) {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        registry.gauge(MetricNames.JVM_MEMORY_HEAP_USED, () -> memory.getHeapMemoryUsage().getUsed());
        registry.gauge(MetricNames.JVM_MEMORY_HEAP_COMMITTED, () -> memory.getHeapMemoryUsage().getCommitted());
        registry.gauge(MetricNames.JVM_MEMORY_HEAP_MAX, () -> memory.getHeapMemoryUsage().getMax());
        registry.gauge(MetricNames.JVM_MEMORY_NONHEAP_USED, () -> memory.getNonHeapMemoryUsage().getUsed());

        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        registry.gauge(MetricNames.JVM_THREADS_LIVE, threads::getThreadCount);
        registry.gauge(MetricNames.JVM_THREADS_DAEMON, threads::getDaemonThreadCount);

        registry.gauge(MetricNames.JVM_GC_COUNT, () -> {
            long total = 0;
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long count = gc.getCollectionCount();
                if (count > 0) {
                    total += count;
                }
            }
            return total;
        });
        registry.gauge(MetricNames.JVM_GC_TIME_MS, () -> {
            long total = 0;
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long time = gc.getCollectionTime();
                if (time > 0) {
                    total += time;
                }
            }
            return total;
        });

        registry.gauge(MetricNames.JVM_UPTIME_MS, () -> ManagementFactory.getRuntimeMXBean().getUptime());
        registry.gauge(MetricNames.JVM_AVAILABLE_PROCESSORS,
                () -> Runtime.getRuntime().availableProcessors());
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        registry.gauge(MetricNames.JVM_CPU_LOAD, os::getSystemLoadAverage);
    }
}
