package com.openweb.owc.monitor;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * 指标快照（不可变）：时间戳 + 指标名 → 值。
 */
public final class MetricsSnapshot {

    private final long timestampMs;
    private final Map<String, Double> values;

    public MetricsSnapshot(long timestampMs, Map<String, Double> values) {
        this.timestampMs = timestampMs;
        this.values = Collections.unmodifiableMap(new TreeMap<>(values));
    }

    public static MetricsSnapshot empty() {
        return new MetricsSnapshot(System.currentTimeMillis(), Collections.emptyMap());
    }

    public long timestampMs() {
        return timestampMs;
    }

    public Map<String, Double> values() {
        return values;
    }

    public Double get(String name) {
        return values.get(name);
    }

    public boolean contains(String name) {
        return values.containsKey(name);
    }

    public int size() {
        return values.size();
    }

    @Override
    public String toString() {
        return "MetricsSnapshot[" + timestampMs + ", " + values + "]";
    }
}
