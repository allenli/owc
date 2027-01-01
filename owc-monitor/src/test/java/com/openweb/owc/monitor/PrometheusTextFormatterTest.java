package com.openweb.owc.monitor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Prometheus text exposition 0.0.4 格式化：命名转换（owc_ 前缀 + snake_case + counter 的 _total）、
 * TYPE/HELP/值格式、NaN/Inf、counter 判定。
 */
class PrometheusTextFormatterTest {

    @Test
    void convertsMetricNamesToOwcSnakeCase() {
        assertThat(PrometheusTextFormatter.metricName("owc.http.requests", true))
                .isEqualTo("owc_http_requests_total");
        assertThat(PrometheusTextFormatter.metricName("owc.http.requests", false))
                .isEqualTo("owc_http_requests");
        assertThat(PrometheusTextFormatter.metricName("owc.jvm.memory.heap.used", false))
                .isEqualTo("owc_jvm_memory_heap_used");
        assertThat(PrometheusTextFormatter.metricName("owc.async.maxThreads", false))
                .isEqualTo("owc_async_max_threads");
        assertThat(PrometheusTextFormatter.metricName("owc.async.queueSize", false))
                .isEqualTo("owc_async_queue_size");
        assertThat(PrometheusTextFormatter.metricName("owc.deployer.leakDetect.runs", false))
                .isEqualTo("owc_deployer_leak_detect_runs");
        assertThat(PrometheusTextFormatter.metricName("owc.http.bytes.received", true))
                .isEqualTo("owc_http_bytes_received_total");
        // 无 owc 前缀 → 补 owc_；已带 _total 不重复追加
        assertThat(PrometheusTextFormatter.metricName("custom.rate", false)).isEqualTo("owc_custom_rate");
        assertThat(PrometheusTextFormatter.metricName("owc.http.requests.total", true))
                .isEqualTo("owc_http_requests_total");
    }

    @Test
    void formatsSnapshotAsTextExpositionWithHelpTypeAndValue() {
        Map<String, Double> values = new LinkedHashMap<>();
        values.put("owc.http.requests", 7.0);
        values.put("owc.jvm.memory.heap.used", 1048576.0);
        values.put("custom.ratio", 0.5);
        MetricsSnapshot snapshot = new MetricsSnapshot(1234L, values);

        String text = PrometheusTextFormatter.format(snapshot, Set.of("owc.http.requests"));

        String[] lines = text.split("\n");
        // 3 个指标 × (HELP + TYPE + value) = 9 行
        assertThat(lines).hasSize(9);
        // 顺序按原始指标名排序：custom.ratio < owc.http.requests < owc.jvm.memory.heap.used
        assertThat(lines[0]).startsWith("# HELP owc_custom_ratio ");
        assertThat(lines[1]).isEqualTo("# TYPE owc_custom_ratio gauge");
        assertThat(lines[2]).isEqualTo("owc_custom_ratio 0.5");
        assertThat(lines[3]).startsWith("# HELP owc_http_requests_total ");
        assertThat(lines[4]).isEqualTo("# TYPE owc_http_requests_total counter");
        assertThat(lines[5]).isEqualTo("owc_http_requests_total 7");
        assertThat(lines[6]).startsWith("# HELP owc_jvm_memory_heap_used ");
        assertThat(lines[7]).isEqualTo("# TYPE owc_jvm_memory_heap_used gauge");
        assertThat(lines[8]).isEqualTo("owc_jvm_memory_heap_used 1048576");
        assertThat(text).endsWith("\n");
        assertThat(text).doesNotContain("\r");
    }

    @Test
    void nullCounterNamesMeansAllGauges() {
        MetricsSnapshot snapshot = new MetricsSnapshot(1L, Map.of("owc.http.requests", 3.0));
        String text = PrometheusTextFormatter.format(snapshot, null);
        assertThat(text).contains("# TYPE owc_http_requests gauge");
        assertThat(text).contains("owc_http_requests 3");
        assertThat(text).doesNotContain("_total");
    }

    @Test
    void formatsSpecialDoubleValues() {
        assertThat(PrometheusTextFormatter.formatValue(5.0)).isEqualTo("5");
        assertThat(PrometheusTextFormatter.formatValue(0.0)).isEqualTo("0");
        assertThat(PrometheusTextFormatter.formatValue(1.5)).isEqualTo("1.5");
        assertThat(PrometheusTextFormatter.formatValue(-2.0)).isEqualTo("-2");
        assertThat(PrometheusTextFormatter.formatValue(Double.NaN)).isEqualTo("NaN");
        assertThat(PrometheusTextFormatter.formatValue(Double.POSITIVE_INFINITY)).isEqualTo("+Inf");
        assertThat(PrometheusTextFormatter.formatValue(Double.NEGATIVE_INFINITY)).isEqualTo("-Inf");
    }

    @Test
    void defaultRegistryExposesCounterNamesForPrometheusType() {
        DefaultMetricsRegistry registry = new DefaultMetricsRegistry();
        registry.counter("owc.http.requests").increment();
        registry.gauge("owc.jvm.memory.heap.used", () -> 42.0);
        assertThat(registry.counterNames()).containsExactly("owc.http.requests");

        String text = PrometheusTextFormatter.format(registry.snapshot(), registry.counterNames());
        assertThat(text).contains("# TYPE owc_http_requests_total counter");
        assertThat(text).contains("owc_http_requests_total 1");
        assertThat(text).contains("# TYPE owc_jvm_memory_heap_used gauge");
        assertThat(text).contains("owc_jvm_memory_heap_used 42");
        // names() 仍包含 counter + gauge（既有 API 不变）
        assertThat(registry.names()).containsExactly("owc.http.requests", "owc.jvm.memory.heap.used");
    }
}
