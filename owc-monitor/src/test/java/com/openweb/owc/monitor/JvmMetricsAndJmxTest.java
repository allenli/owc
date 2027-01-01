package com.openweb.owc.monitor;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.management.ManagementFactory;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import org.junit.jupiter.api.Test;

class JvmMetricsAndJmxTest {

    @Test
    void jvmMetricsAreRegisteredAndReadable() {
        DefaultMetricsRegistry registry = new DefaultMetricsRegistry();
        JvmMetrics.register(registry);

        MetricsSnapshot snapshot = registry.snapshot();
        assertThat(snapshot.contains(MetricNames.JVM_MEMORY_HEAP_USED)).isTrue();
        assertThat(snapshot.get(MetricNames.JVM_MEMORY_HEAP_USED)).isGreaterThan(0);
        assertThat(snapshot.get(MetricNames.JVM_THREADS_LIVE)).isGreaterThan(0);
        assertThat(snapshot.get(MetricNames.JVM_UPTIME_MS)).isGreaterThanOrEqualTo(0);
        assertThat(snapshot.get(MetricNames.JVM_AVAILABLE_PROCESSORS)).isGreaterThanOrEqualTo(1);
        assertThat(snapshot.contains(MetricNames.JVM_GC_COUNT)).isTrue();
        assertThat(snapshot.contains(MetricNames.JVM_CPU_LOAD)).isTrue();
    }

    @Test
    void aggregatorProducesLatestSnapshot() {
        DefaultMetricsRegistry registry = new DefaultMetricsRegistry();
        registry.counter("owc.http.requests").increment();
        MetricsAggregator aggregator = new MetricsAggregator(registry);

        assertThat(aggregator.latest().size()).isZero();
        assertThat(aggregator.intervalMs()).isEqualTo(MetricsAggregator.DEFAULT_INTERVAL_MS);

        aggregator.run();
        assertThat(aggregator.latest().get("owc.http.requests")).isEqualTo(1.0);
        assertThat(aggregator.latest().timestampMs()).isPositive();
    }

    @Test
    void jmxExporterPublishesAndUnregistersMBean() throws Exception {
        DefaultMetricsRegistry registry = new DefaultMetricsRegistry();
        registry.counter(MetricNames.HTTP_REQUESTS).add(5);
        JvmMetrics.register(registry);

        JmxMetricsExporter exporter = new JmxMetricsExporter(registry, "OpenWeb Container/test");
        ObjectName name = new ObjectName("owc:type=Metrics,port=1");
        exporter.register(name);

        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        assertThat(server.isRegistered(name)).isTrue();
        assertThat(server.getAttribute(name, "ServerInfo")).isEqualTo("OpenWeb Container/test");
        assertThat((Long) server.getAttribute(name, "UptimeMs")).isGreaterThanOrEqualTo(0);

        // JMX 将 Map<String,Double> 属性转为 TabularData（key/value 复合行）
        javax.management.openmbean.TabularData table =
                (javax.management.openmbean.TabularData) server.getAttribute(name, "Metrics");
        Double requestsValue = null;
        boolean hasThreads = false;
        for (Object rowValue : table.values()) {
            javax.management.openmbean.CompositeData row = (javax.management.openmbean.CompositeData) rowValue;
            String key = String.valueOf(row.get("key"));
            if (MetricNames.HTTP_REQUESTS.equals(key)) {
                requestsValue = ((Number) row.get("value")).doubleValue();
            }
            if (MetricNames.JVM_THREADS_LIVE.equals(key)) {
                hasThreads = true;
            }
        }
        assertThat(requestsValue).isEqualTo(5.0);
        assertThat(hasThreads).isTrue();
        assertThat(table.size()).isGreaterThan(3);

        exporter.unregister();
        assertThat(server.isRegistered(name)).isFalse();
        exporter.unregister(); // 幂等
    }
}
