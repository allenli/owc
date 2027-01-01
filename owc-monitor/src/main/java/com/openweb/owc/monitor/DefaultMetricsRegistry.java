package com.openweb.owc.monitor;

import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.DoubleSupplier;

/**
 * 默认指标注册表（线程安全，无锁计数）。
 */
public final class DefaultMetricsRegistry implements MetricsRegistry {

    private final ConcurrentHashMap<String, CounterImpl> counters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Gauge> gauges = new ConcurrentHashMap<>();

    @Override
    public Counter counter(String name) {
        Objects.requireNonNull(name, "name");
        // 2026-12-26 性能优化（Tier 1.5）：常见命中走 get 快路径（每请求 2–3 次计数查找，避免 computeIfAbsent 的开销）
        Counter existing = counters.get(name);
        return existing != null ? existing : counters.computeIfAbsent(name, key -> new CounterImpl());
    }

    @Override
    public Gauge gauge(String name, DoubleSupplier supplier) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(supplier, "supplier");
        Gauge gauge = new Gauge() {
            @Override
            public double get() {
                return supplier.getAsDouble();
            }
        };
        gauges.put(name, gauge);
        return gauge;
    }

    @Override
    public MetricsSnapshot snapshot() {
        TreeMap<String, Double> values = new TreeMap<>();
        counters.forEach((name, counter) -> values.put(name, (double) counter.get()));
        gauges.forEach((name, gauge) -> {
            try {
                values.put(name, gauge.get());
            } catch (RuntimeException e) {
                values.put(name, Double.NaN);
            }
        });
        return new MetricsSnapshot(System.currentTimeMillis(), values);
    }

    @Override
    public Set<String> names() {
        TreeSet<String> names = new TreeSet<>(counters.keySet());
        names.addAll(gauges.keySet());
        return names;
    }

    @Override
    public Set<String> counterNames() {
        return Collections.unmodifiableSet(new TreeSet<>(counters.keySet()));
    }

    /** 测试辅助：清零全部计数器。 */
    public void resetCounters() {
        counters.values().forEach(CounterImpl::reset);
    }

    private static final class CounterImpl implements Counter {
        private final LongAdder adder = new LongAdder();

        @Override
        public void increment() {
            adder.increment();
        }

        @Override
        public void add(long delta) {
            if (delta > 0) {
                adder.add(delta);
            }
        }

        @Override
        public long get() {
            return adder.sum();
        }

        void reset() {
            adder.reset();
        }
    }
}
