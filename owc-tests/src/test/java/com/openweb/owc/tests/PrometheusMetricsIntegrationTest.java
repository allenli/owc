package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.EnumSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.security.Pbkdf2PasswordHash;

/**
 * Prometheus 文本指标端点 {@code GET /api/v1/metrics/prometheus} 端到端测试。
 *
 * <p>覆盖：鉴权/RBAC 与 {@code /api/v1/metrics} 一致（无 token 401、VIEWER 可读）、
 * Content-Type {@code text/plain; version=0.0.4; charset=utf-8}、{@code # HELP}/{@code # TYPE}/
 * {@code name value} 输出、计数器随业务请求递增、既有 JSON 指标端点不受影响、405/404 语义。</p>
 */
class PrometheusMetricsIntegrationTest {

    private static final String PROMETHEUS_CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path baseDir;
    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    private void prepare() throws Exception {
        baseDir = tempDir.resolve("base");
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        String content = "admin:admin:" + hasher.hash("admin-token") + "\n"
                + "operator:operator:" + hasher.hash("operator-token") + "\n"
                + "viewer:viewer:" + hasher.hash("viewer-token") + "\n";
        Path users = conf.resolve("mgmt-users");
        Files.writeString(users, content, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(users, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
        // 高频测试：放宽管理面限流，避免连续断言触发 429
        Files.writeString(conf.resolve("server.json"),
                "{\"management\":{\"rateLimitPerSec\":200}}", StandardCharsets.UTF_8);
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private OwcServer start() throws Exception {
        prepare();
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).management(0).start();
        return server;
    }

    private String mgmtUri(String path) {
        return "http://127.0.0.1:" + server.management().port() + path;
    }

    private HttpResponse<String> mgmt(String method, String path, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(mgmtUri(path)))
                .timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> businessGet(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static double metricValue(String text, String name) {
        for (String line : text.split("\n")) {
            if (line.startsWith(name + " ")) {
                return Double.parseDouble(line.substring(name.length() + 1).trim());
            }
        }
        throw new AssertionError("metric [" + name + "] not found in Prometheus output:\n" + text);
    }

    @Test
    void prometheusEndpointUsesSameAuthAsMetricsAndReturnsTextExposition() throws Exception {
        start();
        // 业务面先来一个请求：owc.http.requests 计数器由 NioConnection 首次计数时懒创建
        assertThat(businessGet("/").statusCode()).isEqualTo(200);

        // 无 token → 401（与 /api/v1/metrics 一致；不泄漏指标）
        HttpResponse<String> anonymous = mgmt("GET", "/api/v1/metrics/prometheus", null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(anonymous.body()).doesNotContain("# TYPE");
        // 错误 token → 401
        assertThat(mgmt("GET", "/api/v1/metrics/prometheus", "wrong-token").statusCode()).isEqualTo(401);

        // VIEWER 角色可读（与 /api/v1/metrics 相同 RBAC）
        HttpResponse<String> resp = mgmt("GET", "/api/v1/metrics/prometheus", "viewer-token");
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.headers().firstValue("Content-Type")).contains(PROMETHEUS_CONTENT_TYPE);
        assertThat(resp.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).contains("nosniff");

        String body = resp.body();
        assertThat(body).endsWith("\n");
        // OWC 自有计数器（counter → _total）/ gauge + JVM gauge
        assertThat(body).contains("# TYPE owc_http_requests_total counter");
        assertThat(body).contains("# TYPE owc_http_drain_completed_total counter");
        assertThat(body).contains("# TYPE owc_http_drain_timeouts_total counter");
        assertThat(body).contains("# TYPE owc_jvm_memory_heap_used gauge");
        assertThat(body).contains("# TYPE owc_container_contexts gauge");
        assertThat(body).contains("# TYPE owc_async_active gauge");
        assertThat(body).contains("# TYPE owc_async_max_threads gauge");
        assertThat(body).contains("# HELP owc_http_requests_total ");
        assertThat(body).contains("# HELP owc_jvm_memory_heap_used ");

        // 每个样本行都是 owc_ 前缀 + snake_case，值为合法 Prometheus 文本
        long sampleLines = 0;
        for (String line : body.split("\n")) {
            if (line.startsWith("#")) {
                assertThat(line).matches("^# (HELP|TYPE) owc_[a-z0-9_]+ .+$");
                continue;
            }
            sampleLines++;
            assertThat(line).matches("^owc_[a-z0-9_]+ (NaN|\\+Inf|-Inf|-?[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?)$");
        }
        assertThat(sampleLines).isGreaterThanOrEqualTo(20);

        // operator / admin 同样可读（VIEWER 及以上）
        assertThat(mgmt("GET", "/api/v1/metrics/prometheus", "operator-token").statusCode()).isEqualTo(200);
        assertThat(mgmt("GET", "/api/v1/metrics/prometheus", "admin-token").statusCode()).isEqualTo(200);
    }

    @Test
    void counterValueTracksHttpRequestsAndJsonMetricsEndpointStillWorks() throws Exception {
        start();
        // 预热一个业务请求，确保 owc.http.requests 计数器已注册
        assertThat(businessGet("/").statusCode()).isEqualTo(200);

        HttpResponse<String> first = mgmt("GET", "/api/v1/metrics/prometheus", "viewer-token");
        assertThat(first.statusCode()).isEqualTo(200);
        double before = metricValue(first.body(), "owc_http_requests_total");

        for (int i = 0; i < 3; i++) {
            assertThat(businessGet("/").statusCode()).isEqualTo(200);
        }

        HttpResponse<String> second = mgmt("GET", "/api/v1/metrics/prometheus", "viewer-token");
        assertThat(second.statusCode()).isEqualTo(200);
        double after = metricValue(second.body(), "owc_http_requests_total");
        assertThat(after).isGreaterThanOrEqualTo(before + 3.0);

        // 既有 JSON 指标端点保持原样（同快照；字段结构不变）
        HttpResponse<String> json = mgmt("GET", "/api/v1/metrics", "viewer-token");
        assertThat(json.statusCode()).isEqualTo(200);
        assertThat(json.headers().firstValue("Content-Type")).contains("application/json; charset=utf-8");
        JsonNode parsed = mapper.readTree(json.body());
        assertThat(parsed.has("timestampMs")).isTrue();
        assertThat(parsed.get("metrics").get("owc.http.requests").asDouble()).isGreaterThanOrEqualTo(after);

        // 未知路径 / 方法语义不变
        assertThat(mgmt("GET", "/api/v1/metrics/prometheus/extra", "viewer-token").statusCode()).isEqualTo(404);
        assertThat(mgmt("GET", "/api/v1/metrics/unknown", "viewer-token").statusCode()).isEqualTo(404);
        assertThat(mgmt("POST", "/api/v1/metrics/prometheus", "viewer-token").statusCode()).isEqualTo(405);
        assertThat(mgmt("POST", "/api/v1/metrics", "viewer-token").statusCode()).isEqualTo(405);
    }
}
