package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.monitor.MetricNames;
import com.openweb.owc.monitor.MetricsSnapshot;
import com.openweb.owc.servlet.DefaultServlet;

/**
 * 2026-12-26 第四轮：静态资源缓存统计接入 owc-monitor（P1-4）。
 *
 * <p>两次静态请求（miss + hit）后：{@link DefaultServlet#staticCacheStats()} 与
 * {@link OwcServer#metrics()} 中的 5 个 gauge 一致（lookups / hits / sizeBytes / evictions / instances）。</p>
 */
class StaticCacheMetricsIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void staticCacheStatsAreExposedAsOwcMonitorGauges() throws Exception {
        Files.writeString(tempDir.resolve("hello.txt"), "hello-static", StandardCharsets.UTF_8);
        OwcServer server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .managementDisabled()
                .webapp(ctx -> ctx.addServlet("static", new DefaultServlet(tempDir)).addMapping("/"))
                .start();
        try {
            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3)).build();
            URI uri = URI.create("http://127.0.0.1:" + server.port() + "/hello.txt");
            for (int i = 0; i < 2; i++) {
                HttpResponse<String> r = client.send(HttpRequest.newBuilder(uri).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(r.statusCode()).isEqualTo(200);
                assertThat(r.body()).isEqualTo("hello-static");
            }

            DefaultServlet.StaticCacheStats stats = DefaultServlet.staticCacheStats();
            assertThat(stats.lookups()).as("lookups >= 2 (miss+hit)").isGreaterThanOrEqualTo(2);
            assertThat(stats.hits()).as("hits >= 1").isGreaterThanOrEqualTo(1);
            assertThat(stats.sizeBytes()).as("sizeBytes > 0 after caching").isPositive();
            assertThat(stats.instances()).isGreaterThanOrEqualTo(1);

            MetricsSnapshot snap = server.metrics();
            Map<String, Double> v = snap.values();
            assertThat(v).containsKeys(
                    MetricNames.HTTP_STATIC_CACHE_LOOKUPS, MetricNames.HTTP_STATIC_CACHE_HITS,
                    MetricNames.HTTP_STATIC_CACHE_SIZE_BYTES, MetricNames.HTTP_STATIC_CACHE_EVICTIONS,
                    MetricNames.HTTP_STATIC_CACHE_INSTANCES);
            assertThat(v.get(MetricNames.HTTP_STATIC_CACHE_LOOKUPS)).isEqualTo((double) stats.lookups());
            assertThat(v.get(MetricNames.HTTP_STATIC_CACHE_HITS)).isEqualTo((double) stats.hits());
            assertThat(v.get(MetricNames.HTTP_STATIC_CACHE_SIZE_BYTES)).isEqualTo((double) stats.sizeBytes());
            assertThat(v.get(MetricNames.HTTP_STATIC_CACHE_EVICTIONS)).isEqualTo((double) stats.evictions());
            assertThat(v.get(MetricNames.HTTP_STATIC_CACHE_INSTANCES)).isEqualTo((double) stats.instances());
        } finally {
            server.stop();
        }
    }
}
