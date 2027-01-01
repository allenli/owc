package com.openweb.owc.monitor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class DefaultMetricsRegistryTest {

    @Test
    void countersAccumulateAndAppearInSnapshot() {
        DefaultMetricsRegistry registry = new DefaultMetricsRegistry();
        Counter requests = registry.counter("owc.http.requests");
        Counter bytes = registry.counter("owc.http.bytes.sent");

        requests.increment();
        requests.increment();
        requests.add(10);
        requests.add(-5); // 负数忽略
        bytes.add(1024);

        assertThat(requests.get()).isEqualTo(12);
        assertThat(bytes.get()).isEqualTo(1024);
        assertThat(registry.counter("owc.http.requests")).isSameAs(requests);

        MetricsSnapshot snapshot = registry.snapshot();
        assertThat(snapshot.get("owc.http.requests")).isEqualTo(12.0);
        assertThat(snapshot.get("owc.http.bytes.sent")).isEqualTo(1024.0);
        assertThat(snapshot.timestampMs()).isPositive();
        assertThat(new java.util.ArrayList<>(snapshot.values().keySet())).isSorted();
    }

    @Test
    void gaugesAreEvaluatedAtSnapshotTime() {
        DefaultMetricsRegistry registry = new DefaultMetricsRegistry();
        AtomicLong live = new AtomicLong(3);
        registry.gauge("owc.connections.active", live::get);

        assertThat(registry.snapshot().get("owc.connections.active")).isEqualTo(3.0);
        live.set(7);
        assertThat(registry.snapshot().get("owc.connections.active")).isEqualTo(7.0);
    }

    @Test
    void failingGaugeDoesNotBreakSnapshot() {
        DefaultMetricsRegistry registry = new DefaultMetricsRegistry();
        registry.gauge("broken", () -> {
            throw new IllegalStateException("boom");
        });
        registry.counter("ok").increment();

        MetricsSnapshot snapshot = registry.snapshot();
        assertThat(snapshot.get("ok")).isEqualTo(1.0);
        assertThat(snapshot.get("broken")).isNaN();
    }

    @Test
    void namesAndResetCounters() {
        DefaultMetricsRegistry registry = new DefaultMetricsRegistry();
        registry.counter("b.counter").increment();
        registry.gauge("a.gauge", () -> 1.0);

        assertThat(registry.names()).containsExactly("a.gauge", "b.counter");
        registry.resetCounters();
        assertThat(registry.snapshot().get("b.counter")).isEqualTo(0.0);
    }

    @Test
    void emptySnapshotIsUsable() {
        MetricsSnapshot empty = MetricsSnapshot.empty();
        assertThat(empty.size()).isZero();
        assertThat(empty.contains("x")).isFalse();
        assertThat(empty.timestampMs()).isPositive();
    }
}
