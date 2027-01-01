package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.security.Pbkdf2PasswordHash;

/**
 * Phase 6：管理面（独立连接器 + REST API + 认证/RBAC/限流/审计/健康检查）端到端测试。
 */
class ManagementIntegrationTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private OwcServer server;
    private HttpClient http;
    private Path baseDir;
    private Path appBase;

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

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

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
        appBase = baseDir.resolve("apps");
        Files.createDirectories(appBase);
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private OwcServer start(boolean deployEnabled) throws Exception {
        return start(deployEnabled, -1);
    }

    /** rateLimitPerSec > 0 → 写 conf/server.json 覆盖 management.rateLimitPerSec（高频测试用；默认仍 10）。 */
    private OwcServer start(boolean deployEnabled, int rateLimitPerSec) throws Exception {
        prepare();
        if (rateLimitPerSec > 0) {
            Files.writeString(baseDir.resolve("conf").resolve("server.json"),
                    "{\"management\":{\"rateLimitPerSec\":" + rateLimitPerSec + "}}", StandardCharsets.UTF_8);
        }
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(baseDir).port(0).management(0);
        if (deployEnabled) {
            builder.deploy(appBase)
                    .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build());
        }
        server = builder.start();
        return server;
    }

    private String mgmtUri(String path) {
        return "http://127.0.0.1:" + server.management().port() + path;
    }

    private HttpResponse<String> mgmt(String method, String path, String token, String jsonBody) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(mgmtUri(path)))
                .timeout(Duration.ofSeconds(10));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (jsonBody != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> biz(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response) throws Exception {
        return mapper.readTree(response.body());
    }

    // ------------------------------------------------------------------
    // 1. 健康检查（免认证）
    // ------------------------------------------------------------------

    @Test
    void healthEndpointsArePublicAndReportLivenessAndReadiness() throws Exception {
        start(false);

        HttpResponse<String> health = mgmt("GET", "/api/v1/health", null, null);
        assertThat(health.statusCode()).isEqualTo(200);
        JsonNode node = json(health);
        assertThat(node.get("status").asText()).isEqualTo("UP");
        assertThat(node.get("liveness").asText()).isEqualTo("UP");
        assertThat(node.get("readiness").asText()).isEqualTo("UP");
        assertThat(node.get("httpPort").asInt()).isEqualTo(server.port());
        assertThat(node.get("server").asText()).contains("OpenWeb Container");

        assertThat(mgmt("GET", "/api/v1/health/live", null, null).statusCode()).isEqualTo(200);
        assertThat(mgmt("GET", "/api/v1/health/ready", null, null).statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 2. 认证
    // ------------------------------------------------------------------

    @Test
    void requestsWithoutValidBearerTokenAreRejected() throws Exception {
        start(false);

        HttpResponse<String> noToken = mgmt("GET", "/api/v1/status", null, null);
        assertThat(noToken.statusCode()).isEqualTo(401);
        assertThat(json(noToken).get("error").asText()).isEqualTo("unauthorized");

        HttpResponse<String> badToken = mgmt("GET", "/api/v1/status", "wrong-token", null);
        assertThat(badToken.statusCode()).isEqualTo(401);

        HttpResponse<String> ok = mgmt("GET", "/api/v1/status", "viewer-token", null);
        assertThat(ok.statusCode()).isEqualTo(200);
        JsonNode status = json(ok);
        assertThat(status.get("uptimeMs").asLong()).isGreaterThanOrEqualTo(0);
        assertThat(status.get("httpPort").asInt()).isEqualTo(server.port());
        assertThat(status.get("ready").asBoolean()).isTrue();
        // 2026-12-26：/api/v1/status 增加 draining（drain 中为 true；正常运行时 false）
        assertThat(status.path("draining").isBoolean()).isTrue();
        assertThat(status.get("draining").asBoolean()).isFalse();

        // 非 Bearer 方案亦拒绝
        HttpResponse<String> basic = http.send(HttpRequest.newBuilder(URI.create(mgmtUri("/api/v1/status")))
                .header("Authorization", "Basic dXNlcjpwYXNz").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(basic.statusCode()).isEqualTo(401);
    }

    // ------------------------------------------------------------------
    // 3. RBAC
    // ------------------------------------------------------------------

    @Test
    void rbacEnforcesViewerOperatorAdminRoles() throws Exception {
        start(false);

        // viewer：可读，不可操作
        assertThat(mgmt("GET", "/api/v1/status", "viewer-token", null).statusCode()).isEqualTo(200);
        assertThat(mgmt("GET", "/api/v1/applications", "viewer-token", null).statusCode()).isEqualTo(200);
        assertThat(mgmt("POST", "/api/v1/server/shutdown", "viewer-token", null).statusCode()).isEqualTo(403);
        assertThat(mgmt("GET", "/api/v1/audit", "viewer-token", null).statusCode()).isEqualTo(403);

        // operator：可操作应用，不可关闭服务器/读审计
        assertThat(mgmt("GET", "/api/v1/status", "operator-token", null).statusCode()).isEqualTo(200);
        assertThat(mgmt("POST", "/api/v1/server/shutdown", "operator-token", null).statusCode()).isEqualTo(403);
        assertThat(mgmt("GET", "/api/v1/audit", "operator-token", null).statusCode()).isEqualTo(403);

        // admin：全部
        assertThat(mgmt("GET", "/api/v1/audit", "admin-token", null).statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 4. 指标
    // ------------------------------------------------------------------

    @Test
    void metricsEndpointExposesHttpAndJvmMetrics() throws Exception {
        start(false);

        assertThat(biz("/echo-metrics").statusCode()).isEqualTo(200);

        HttpResponse<String> res = mgmt("GET", "/api/v1/metrics", "viewer-token", null);
        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = json(res);
        assertThat(body.get("timestampMs").asLong()).isPositive();
        JsonNode metrics = body.get("metrics");
        assertThat(metrics.has("owc.jvm.memory.heap.used")).isTrue();
        assertThat(metrics.has("owc.jvm.threads.live")).isTrue();
        assertThat(metrics.has("owc.jvm.uptime.ms")).isTrue();
        assertThat(metrics.get("owc.http.requests").asDouble()).isGreaterThanOrEqualTo(1.0);
        assertThat(metrics.get("owc.http.bytes.sent").asDouble()).isGreaterThan(0.0);
        assertThat(metrics.has("owc.connections.active")).isTrue();
        assertThat(metrics.has("owc.http.workers.max")).isTrue();
        assertThat(metrics.get("owc.http.workers.max").asDouble())
                .isEqualTo((double) com.openweb.owc.connector.ConnectorConfig.DEFAULT_MAX_THREADS);

        // 2026-12-26：drain / async / 周期泄漏检测指标
        assertThat(metrics.has("owc.http.drain.inflight")).isTrue();
        assertThat(metrics.get("owc.http.drain.inflight").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(metrics.has("owc.http.drain.seconds")).isTrue();
        assertThat(metrics.has("owc.http.drain.completed")).isTrue();
        assertThat(metrics.has("owc.http.drain.timeouts")).isTrue();
        assertThat(metrics.has("owc.async.active")).isTrue();
        assertThat(metrics.get("owc.async.active").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(metrics.has("owc.async.queued")).isTrue();
        assertThat(metrics.has("owc.async.maxThreads")).isTrue();
        assertThat(metrics.get("owc.async.maxThreads").asDouble()).isPositive();
        assertThat(metrics.has("owc.async.queueSize")).isTrue();
        assertThat(metrics.has("owc.async.rejected")).isTrue();
        assertThat(metrics.get("owc.async.rejected").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(metrics.has("owc.deployer.leakDetect.runs")).isTrue();
        assertThat(metrics.has("owc.deployer.leakDetect.leaks")).isTrue();
    }

    // ------------------------------------------------------------------
    // 5. 限流
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 1b. 运行时只读视图（2026-12-25）：GET /api/v1/config · /threads · /connections
    // ------------------------------------------------------------------

    @Test
    void configEndpointReturnsRedactedReadOnlyView() throws Exception {
        start(false);
        Path cfg = baseDir.resolve("conf").resolve("server.json");
        Files.writeString(cfg, "{\"server\":{\"name\":\"test-srv\"},\"limits\":{\"maxThreads\":123,"
                + "\"adminToken\":\"secret-value\"},\"connectors\":[{\"tls\":{\"keyStorePassword\":\"pw123\",\"keyStore\":\"conf/ks.p12\"}}]}",
                StandardCharsets.UTF_8);

        HttpResponse<String> r = mgmt("GET", "/api/v1/config", "viewer-token", null);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode j = json(r);
        assertThat(j.path("readOnly").asBoolean()).isTrue();
        assertThat(j.path("exists").asBoolean()).isTrue();
        assertThat(j.path("configFile").asText()).endsWith("conf/server.json");
        assertThat(j.path("config").path("server").path("name").asText()).isEqualTo("test-srv");
        assertThat(j.path("config").path("limits").path("maxThreads").asInt()).isEqualTo(123);
        // 敏感键脱敏（*token* / *password* → ***）；普通键保留
        assertThat(j.path("config").path("limits").path("adminToken").asText()).isEqualTo("***");
        assertThat(j.path("config").path("connectors").get(0).path("tls").path("keyStorePassword").asText()).isEqualTo("***");
        assertThat(j.path("config").path("connectors").get(0).path("tls").path("keyStore").asText()).isEqualTo("conf/ks.p12");

        // 只读：无 PUT/POST（knownPath → 405）；无 token → 401
        assertThat(mgmt("PUT", "/api/v1/config", "admin-token", "{}").statusCode()).isEqualTo(405);
        assertThat(mgmt("POST", "/api/v1/config", "admin-token", "{}").statusCode()).isEqualTo(405);
        assertThat(mgmt("GET", "/api/v1/config", null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void threadsAndConnectionsExposeRuntimeSnapshot() throws Exception {
        start(false);
        HttpResponse<String> rt = mgmt("GET", "/api/v1/threads", "viewer-token", null);
        assertThat(rt.statusCode()).isEqualTo(200);
        JsonNode tj = json(rt);
        assertThat(tj.path("total").asInt()).isGreaterThan(0);
        assertThat(tj.path("threads").isArray()).isTrue();
        assertThat(tj.path("threads").size()).isGreaterThan(0);
        JsonNode wp = tj.path("workerPool");
        assertThat(wp.path("name").asText()).isEqualTo("owc-http-worker");
        assertThat(wp.has("poolSize")).isTrue();
        assertThat(wp.has("activeCount")).isTrue();
        assertThat(wp.has("queueSize")).isTrue();
        assertThat(wp.has("completedTaskCount")).isTrue();
        // 2026-12-26：/api/v1/threads 增加 asyncPool（AsyncContext.start 的 owc-async-N 线程池）
        JsonNode ap = tj.path("asyncPool");
        assertThat(ap.isObject()).isTrue();
        assertThat(ap.path("name").asText()).isEqualTo("owc-async");
        assertThat(ap.path("maxThreads").asInt()).isGreaterThan(0);
        assertThat(ap.path("queueSize").asInt()).isGreaterThan(0);
        assertThat(ap.path("active").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(ap.path("queued").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(ap.path("poolSize").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(ap.path("rejected").asLong()).isGreaterThanOrEqualTo(0);
        assertThat(ap.path("initialized").isBoolean()).isTrue();
        assertThat(tj.path("byState").size()).isGreaterThan(0);

        // 打开一条业务端口连接（不发送请求）→ /connections 应能看到它
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", server.port())) {
            int localPort = socket.getLocalPort();
            JsonNode cj = null;
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                HttpResponse<String> cr = mgmt("GET", "/api/v1/connections", "viewer-token", null);
                assertThat(cr.statusCode()).isEqualTo(200);
                cj = json(cr);
                boolean seen = false;
                for (JsonNode c : cj.path("connections")) {
                    if (c.path("remotePort").asInt() == localPort) {
                        seen = true;
                        break;
                    }
                }
                if (seen) {
                    break;
                }
                Thread.sleep(50);
            }
            assertThat(cj).isNotNull();
            assertThat(cj.path("active").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(cj.path("maxConnections").asInt()).isGreaterThan(0);
            boolean found = false;
            for (JsonNode c : cj.path("connections")) {
                if (c.path("remotePort").asInt() == localPort) {
                    found = true;
                    assertThat(c.path("remoteAddr").asText()).isNotBlank();
                    assertThat(c.path("state").asText()).isNotBlank();
                    assertThat(c.has("idleMs")).isTrue();
                    assertThat(c.has("requestCount")).isTrue();
                }
            }
            assertThat(found).as("connection for local port %d should be listed", localPort).isTrue();
        }
        // 方法限制：POST /threads、/connections → 405（knownPath）
        assertThat(mgmt("POST", "/api/v1/threads", "viewer-token", "{}").statusCode()).isEqualTo(405);
        assertThat(mgmt("POST", "/api/v1/connections", "viewer-token", "{}").statusCode()).isEqualTo(405);
    }

    @Test
    void statusReportsRolesOfCurrentToken() throws Exception {
        start(false);
        JsonNode viewer = json(mgmt("GET", "/api/v1/status", "viewer-token", null));
        assertThat(viewer.path("roles").isArray()).isTrue();
        assertThat(viewer.path("roles").toString()).contains("viewer");
        JsonNode operator = json(mgmt("GET", "/api/v1/status", "operator-token", null));
        assertThat(operator.path("roles").toString()).contains("operator");
        JsonNode admin = json(mgmt("GET", "/api/v1/status", "admin-token", null));
        assertThat(admin.path("roles").toString()).contains("admin");
    }

    @Test
    void nonLoopbackManagementBindIsRefusedWithClearError() throws Exception {
        // 威胁模型 §4.1 运行时强制（2026-12-25）：非回环 management.bind 必须 allowRemote + TLS，否则拒绝启动
        prepare();
        Files.writeString(baseDir.resolve("conf").resolve("server.json"),
                "{\"management\":{\"bind\":\"0.0.0.0\",\"port\":9099,\"auth\":\"token\",\"audit\":true}}",
                StandardCharsets.UTF_8);
        assertThat(refusedStartMessage(() -> OwcServerBuilder.create().baseDir(baseDir).port(0).management(9099).start()))
                .contains("allowRemote");
        // allowRemote=true 但未配置 management.tls（keyStore）→ 仍拒绝
        Files.writeString(baseDir.resolve("conf").resolve("server.json"),
                "{\"management\":{\"bind\":\"0.0.0.0\",\"port\":9099,\"auth\":\"token\",\"audit\":true,\"allowRemote\":true}}",
                StandardCharsets.UTF_8);
        assertThat(refusedStartMessage(() -> OwcServerBuilder.create().baseDir(baseDir).port(0).management(9099).start()))
                .contains("management.tls");
    }

    @FunctionalInterface
    private interface StartCall {
        OwcServer start() throws Exception;
    }

    private static String refusedStartMessage(StartCall starter) {
        try {
            OwcServer s = starter.start();
            try {
                s.stop();
                s.destroy();
            } catch (Exception ignored) {
                // best effort
            }
            return "server unexpectedly started";
        } catch (Throwable t) {
            return String.valueOf(t.getMessage()) + " / " + String.valueOf(t.getCause());
        }
    }

    @Test
    void rateLimitRejectsBurstsWith429() throws Exception {
        start(false);
        int tooMany = 0;
        for (int i = 0; i < 40; i++) {
            HttpResponse<String> res = mgmt("GET", "/api/v1/status", "viewer-token", null);
            if (res.statusCode() == 429) {
                tooMany++;
            }
        }
        assertThat(tooMany).isGreaterThan(0);
    }

    // ------------------------------------------------------------------
    // 6. 连续失败锁定
    // ------------------------------------------------------------------

    @Test
    void fiveFailedLoginsLockTheSource() throws Exception {
        start(false);
        for (int i = 0; i < 5; i++) {
            assertThat(mgmt("GET", "/api/v1/status", "wrong-token", null).statusCode()).isEqualTo(401);
        }
        HttpResponse<String> locked = mgmt("GET", "/api/v1/status", "viewer-token", null);
        assertThat(locked.statusCode()).isEqualTo(423);
        assertThat(json(locked).get("error").asText()).isEqualTo("locked");
    }

    // ------------------------------------------------------------------
    // 7. 审计
    // ------------------------------------------------------------------

    @Test
    void auditLogRecordsRequestsAndIsReadableByAdmin() throws Exception {
        start(false);

        assertThat(mgmt("GET", "/api/v1/status", "viewer-token", null).statusCode()).isEqualTo(200);
        assertThat(mgmt("GET", "/api/v1/status", null, null).statusCode()).isEqualTo(401);
        assertThat(mgmt("GET", "/api/v1/health", null, null).statusCode()).isEqualTo(200); // 健康检查不记审计

        Path auditFile = baseDir.resolve("logs").resolve("audit.jsonl");
        assertThat(auditFile).exists();
        List<String> lines = Files.readAllLines(auditFile, StandardCharsets.UTF_8);
        assertThat(lines).hasSize(2);
        JsonNode first = mapper.readTree(lines.get(0));
        assertThat(first.get("actor").asText()).isEqualTo("viewer");
        assertThat(first.get("action").asText()).isEqualTo("status");
        assertThat(first.get("status").asInt()).isEqualTo(200);
        assertThat(first.get("method").asText()).isEqualTo("GET");
        assertThat(first.get("remote").asText()).isNotBlank();
        JsonNode second = mapper.readTree(lines.get(1));
        assertThat(second.get("status").asInt()).isEqualTo(401);
        assertThat(second.get("actor").asText()).isEqualTo("-");

        HttpResponse<String> api = mgmt("GET", "/api/v1/audit?limit=10", "admin-token", null);
        assertThat(api.statusCode()).isEqualTo(200);
        JsonNode entries = json(api).get("entries");
        assertThat(entries.size()).isGreaterThanOrEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 8. 应用管理（经管理 API 部署/重载/卸载）
    // ------------------------------------------------------------------

    @Test
    void applicationsEndpointManagesDeployments() throws Exception {
        Path war = buildWar(tempDir.resolve("wars").resolve("m-app.war"));
        start(true);

        HttpResponse<String> empty = mgmt("GET", "/api/v1/applications", "viewer-token", null);
        assertThat(empty.statusCode()).isEqualTo(200);
        assertThat(json(empty).get("applications").size()).isZero();

        // viewer 不能部署
        assertThat(mgmt("POST", "/api/v1/applications", "viewer-token",
                mapper.writeValueAsString(Map.of("path", war.toString()))).statusCode()).isEqualTo(403);

        // operator 部署
        HttpResponse<String> deploy = mgmt("POST", "/api/v1/applications", "operator-token",
                mapper.writeValueAsString(Map.of("path", war.toString())));
        assertThat(deploy.statusCode()).isEqualTo(201);
        assertThat(json(deploy).get("contextPath").asText()).isEqualTo("/m-app");
        assertThat(json(deploy).get("state").asText()).isEqualTo("RUNNING");
        assertThat(biz("/m-app/hello").body()).isEqualTo("managed-hello");

        HttpResponse<String> list = mgmt("GET", "/api/v1/applications", "viewer-token", null);
        JsonNode apps = json(list).get("applications");
        assertThat(apps.size()).isEqualTo(1);
        assertThat(apps.get(0).get("contextPath").asText()).isEqualTo("/m-app");
        assertThat(apps.get(0).get("state").asText()).isEqualTo("RUNNING");

        // reload
        HttpResponse<String> reload = mgmt("POST", "/api/v1/applications/reload", "operator-token",
                mapper.writeValueAsString(Map.of("contextPath", "/m-app")));
        assertThat(reload.statusCode()).isEqualTo(200);
        assertThat(biz("/m-app/hello").body()).isEqualTo("managed-hello");

        // undeploy
        HttpResponse<String> undeploy = mgmt("POST", "/api/v1/applications/undeploy", "operator-token",
                mapper.writeValueAsString(Map.of("contextPath", "/m-app")));
        assertThat(undeploy.statusCode()).isEqualTo(200);
        assertThat(json(undeploy).get("state").asText()).isEqualTo("UNDEPLOYED");
        assertThat(biz("/m-app/hello").statusCode()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // 8.1 目录（exploded）部署：管理面 JSON path（相对路径 + apps/ 外手工部署）
    // ------------------------------------------------------------------

    @Test
    void applicationsEndpointDeploysExplodedDirectoriesIncludingExternalPath() throws Exception {
        start(true);
        // 1) 相对路径（按 baseDir/$OWC_HOME 解析）：apps/ 内目录 → 自动部署管理、重启可发现
        Path appDir = appBase.resolve("dir-http-app");
        Files.createDirectories(appDir);
        Files.writeString(appDir.resolve("index.html"), "http-dir-app-v1", StandardCharsets.UTF_8);
        HttpResponse<String> relDeploy = mgmt("POST", "/api/v1/applications", "operator-token",
                mapper.writeValueAsString(Map.of("path", "apps/dir-http-app")));
        assertThat(relDeploy.statusCode()).isEqualTo(201);
        assertThat(json(relDeploy).get("contextPath").asText()).isEqualTo("/dir-http-app");
        assertThat(json(relDeploy).get("state").asText()).isEqualTo("RUNNING");
        assertThat(biz("/dir-http-app/").body()).contains("http-dir-app-v1");

        // 2) apps/ 外绝对路径目录：手工部署；autoDeploy=true 扫描多轮后仍保持 RUNNING
        Path externalDir = tempDir.resolve("external-dir-app");
        Files.createDirectories(externalDir);
        Files.writeString(externalDir.resolve("index.html"), "external-dir-app-v1", StandardCharsets.UTF_8);
        HttpResponse<String> extDeploy = mgmt("POST", "/api/v1/applications", "operator-token",
                mapper.writeValueAsString(Map.of("path", externalDir.toString())));
        assertThat(extDeploy.statusCode()).isEqualTo(201);
        assertThat(json(extDeploy).get("contextPath").asText()).isEqualTo("/external-dir-app");
        assertThat(biz("/external-dir-app/").body()).contains("external-dir-app-v1");
        Thread.sleep(450); // scanIntervalMs=100 → ≥4 轮扫描；不应被自动卸载
        assertThat(biz("/external-dir-app/").statusCode()).isEqualTo(200);
        assertThat(biz("/external-dir-app/").body()).contains("external-dir-app-v1");
        JsonNode apps = json(mgmt("GET", "/api/v1/applications", "viewer-token", null)).get("applications");
        Map<String, String> states = new LinkedHashMap<>();
        for (JsonNode app : apps) {
            states.put(app.get("contextPath").asText(), app.get("state").asText());
        }
        assertThat(states).containsEntry("/dir-http-app", "RUNNING")
                .containsEntry("/external-dir-app", "RUNNING");

        // 3) 卸载 apps/ 外手工部署：源目录保留、HTTP 404
        HttpResponse<String> undeployExt = mgmt("POST", "/api/v1/applications/undeploy", "operator-token",
                mapper.writeValueAsString(Map.of("contextPath", "/external-dir-app")));
        assertThat(undeployExt.statusCode()).isEqualTo(200);
        assertThat(json(undeployExt).get("state").asText()).isEqualTo("UNDEPLOYED");
        assertThat(Files.isRegularFile(externalDir.resolve("index.html"))).isTrue();
        assertThat(biz("/external-dir-app/").statusCode()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // 9. 管理 API 优雅关闭
    // ------------------------------------------------------------------

    @Test
    void adminCanShutdownServerViaManagementApi() throws Exception {
        start(false);
        String mgmtUri = mgmtUri("/api/v1/health");

        HttpResponse<String> res = mgmt("POST", "/api/v1/server/shutdown", "admin-token", null);
        assertThat(res.statusCode()).isEqualTo(202);
        assertThat(json(res).get("status").asText()).isEqualTo("shutting-down");

        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline
                && server.getState() != LifecycleState.STOPPED
                && server.getState() != LifecycleState.DESTROYED) {
            Thread.sleep(50);
        }
        assertThat(server.getState()).isIn(LifecycleState.STOPPED, LifecycleState.DESTROYED);

        assertThatThrownBy(() -> http.send(HttpRequest.newBuilder(URI.create(mgmtUri))
                .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);
    }

    // ------------------------------------------------------------------
    // 运行时编译 / WAR 打包辅助
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 10. 单应用详情 + start/stop（2026-12-25）
    // ------------------------------------------------------------------

    @Test
    void applicationDetailAndStartStopLifecycle() throws Exception {
        Path war = buildWar(tempDir.resolve("wars").resolve("m-app.war"));
        start(true, 200);
        assertThat(mgmt("POST", "/api/v1/applications", "operator-token",
                mapper.writeValueAsString(Map.of("path", war.toString()))).statusCode()).isEqualTo(201);

        HttpResponse<String> detail = mgmt("GET", "/api/v1/applications/m-app", "viewer-token", null);
        assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
        JsonNode dj = json(detail);
        assertThat(dj.get("contextPath").asText()).isEqualTo("/m-app");
        assertThat(dj.get("state").asText()).isEqualTo("RUNNING");
        assertThat(dj.get("sourcePath").asText()).endsWith("m-app.war");
        assertThat(dj.has("deployTime")).isTrue();
        assertThat(dj.has("updatedAt")).isTrue();
        assertThat(biz("/m-app/hello").body()).isEqualTo("managed-hello");

        // 未知应用 → 404；viewer 可读不可操作（stop → 403）
        assertThat(mgmt("GET", "/api/v1/applications/nope", "viewer-token", null).statusCode()).isEqualTo(404);
        assertThat(mgmt("POST", "/api/v1/applications/m-app/stop", "viewer-token", null).statusCode()).isEqualTo(403);

        // stop（operator）→ 200 STOPPED；应用不再服务
        HttpResponse<String> stop = mgmt("POST", "/api/v1/applications/m-app/stop", "operator-token", null);
        assertThat(stop.statusCode()).as(stop.body()).isEqualTo(200);
        assertThat(json(stop).get("state").asText()).isEqualTo("STOPPED");
        assertThat(biz("/m-app/hello").statusCode()).isNotEqualTo(200);
        assertThat(json(mgmt("GET", "/api/v1/applications/m-app", "viewer-token", null)).get("state").asText())
                .isEqualTo("STOPPED");

        // start（operator）→ 200 RUNNING；再次可访问（Context 重新启动）
        HttpResponse<String> st = mgmt("POST", "/api/v1/applications/m-app/start", "operator-token", null);
        assertThat(st.statusCode()).as(st.body()).isEqualTo(200);
        assertThat(json(st).get("state").asText()).isEqualTo("RUNNING");
        assertThat(biz("/m-app/hello").body()).isEqualTo("managed-hello");

        // 幂等：RUNNING 再 start → 200 RUNNING
        assertThat(json(mgmt("POST", "/api/v1/applications/m-app/start", "operator-token", null))
                .get("state").asText()).isEqualTo("RUNNING");
        // 未知应用 start → 404；GET start → 405
        assertThat(mgmt("POST", "/api/v1/applications/nope/start", "operator-token", null).statusCode()).isEqualTo(404);
        assertThat(mgmt("GET", "/api/v1/applications/m-app/start", "operator-token", null).statusCode()).isEqualTo(405);

        // undeploy 仍可（清理）
        assertThat(mgmt("POST", "/api/v1/applications/undeploy", "operator-token",
                mapper.writeValueAsString(Map.of("contextPath", "/m-app"))).statusCode()).isEqualTo(200);
        // undeploy 后 statuses 仍保留 UNDEPLOYED 条目（与列表一致）→ detail 200 + state=UNDEPLOYED
        HttpResponse<String> gone = mgmt("GET", "/api/v1/applications/m-app", "viewer-token", null);
        assertThat(gone.statusCode()).isEqualTo(200);
        assertThat(json(gone).get("state").asText()).isEqualTo("UNDEPLOYED");
    }

    // ------------------------------------------------------------------
    // 11. 日志尾部 GET /api/v1/logs（脱敏 + RBAC）— 2026-12-25
    // ------------------------------------------------------------------

    @Test
    void logsEndpointTailsAndMasks() throws Exception {
        start(false, 200);
        mgmt("GET", "/api/v1/status", "viewer-token", null); // 触发一条审计

        Path logs = baseDir.resolve("logs");
        Files.createDirectories(logs);
        Files.writeString(logs.resolve("access.log"),
                "1.2.3.4 - - [t] \"GET /a?token=supersecret123 HTTP/1.1\" 200 5\n"
                        + "1.2.3.4 - - [t] \"GET /b HTTP/1.1\" 200 6\n"
                        + "5.6.7.8 - - [t] \"GET /c HTTP/1.1\" 200 7\n", StandardCharsets.UTF_8);

        // tail=2 → 最后两行（/b、/c）
        HttpResponse<String> last2 = mgmt("GET", "/api/v1/logs?name=access&tail=2", "operator-token", null);
        assertThat(last2.statusCode()).as(last2.body()).isEqualTo(200);
        JsonNode lj = json(last2);
        assertThat(lj.get("exists").asBoolean()).isTrue();
        assertThat(lj.get("count").asInt()).isEqualTo(2);
        assertThat(lj.get("lines").get(1).asText()).contains("/c");
        assertThat(lj.get("lines").get(0).asText()).contains("/b");

        // 脱敏：明文 token 不出现，出现 token=***
        HttpResponse<String> all = mgmt("GET", "/api/v1/logs?name=access&tail=3", "operator-token", null);
        String joined = json(all).get("lines").toString();
        assertThat(joined).doesNotContain("supersecret123").contains("token=***");

        // audit 日志可读（包含审计条目）
        HttpResponse<String> audit = mgmt("GET", "/api/v1/logs?name=audit&tail=5", "admin-token", null);
        assertThat(audit.statusCode()).as(audit.body()).isEqualTo(200);
        assertThat(json(audit).get("exists").asBoolean()).isTrue();
        assertThat(json(audit).get("count").asInt()).isGreaterThan(0);
        assertThat(audit.body()).contains("status");

        // 缺省 name=owc（文件可能不存在 → 200 exists=false）
        HttpResponse<String> def = mgmt("GET", "/api/v1/logs?tail=5", "operator-token", null);
        assertThat(def.statusCode()).isEqualTo(200);
        assertThat(json(def).get("name").asText()).isEqualTo("owc");

        // 权限：viewer → 403；未知 name / 路径 traversal → 400
        assertThat(mgmt("GET", "/api/v1/logs?name=audit", "viewer-token", null).statusCode()).isEqualTo(403);
        assertThat(mgmt("GET", "/api/v1/logs?name=../../etc/passwd", "operator-token", null).statusCode())
                .isEqualTo(400);
    }

    // ------------------------------------------------------------------
    // 12. multipart WAR 上传部署 POST /api/v1/applications（2026-12-25）
    // ------------------------------------------------------------------

    private static byte[] multipartBody(String boundary, String fieldName, String filename, byte[] fileBytes)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        if (filename == null) {
            out.write(("Content-Disposition: form-data; name=\"" + fieldName + "\"\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.write("note-value".getBytes(StandardCharsets.UTF_8));
        } else {
            out.write(("Content-Disposition: form-data; name=\"" + fieldName + "\"; filename=\"" + filename
                    + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.write(fileBytes);
        }
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private HttpResponse<String> mgmtRaw(String method, String path, String token, String contentType, byte[] body)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(mgmtUri(path))).timeout(Duration.ofSeconds(30))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void multipartWarUploadDeploysAndValidates() throws Exception {
        Path war = buildWar(tempDir.resolve("wars").resolve("u-app.war"));
        byte[] warBytes = Files.readAllBytes(war);
        start(true, 200);
        String boundary = "----owcBoundary7MA4YWxkTrZu0gW";
        String ct = "multipart/form-data; boundary=" + boundary;
        byte[] body = multipartBody(boundary, "file", "m-up.war", warBytes);

        // viewer 不能上传
        assertThat(mgmtRaw("POST", "/api/v1/applications", "viewer-token", ct, body).statusCode()).isEqualTo(403);

        // operator 上传 → 201；部署到 /m-up；可访问
        HttpResponse<String> up = mgmtRaw("POST", "/api/v1/applications", "operator-token", ct, body);
        assertThat(up.statusCode()).as(up.body()).isEqualTo(201);
        JsonNode uj = json(up);
        assertThat(uj.get("contextPath").asText()).isEqualTo("/m-up");
        assertThat(uj.get("state").asText()).isEqualTo("RUNNING");
        assertThat(uj.get("uploaded").asText()).isEqualTo("m-up.war");
        assertThat(uj.get("size").asInt()).isEqualTo(warBytes.length);
        assertThat(biz("/m-up/hello").body()).isEqualTo("managed-hello");
        assertThat(Files.isRegularFile(appBase.resolve("m-up.war"))).isTrue();
        assertThat(mgmt("GET", "/api/v1/applications/m-up", "viewer-token", null).statusCode()).isEqualTo(200);

        // 错误：非 .war 文件名 → 400；无文件 part → 400；garbage multipart → 400
        byte[] badName = multipartBody(boundary, "file", "evil.txt", "x".getBytes(StandardCharsets.UTF_8));
        assertThat(mgmtRaw("POST", "/api/v1/applications", "operator-token", ct, badName).statusCode()).isEqualTo(400);
        byte[] noFile = multipartBody(boundary, "note", null, null);
        assertThat(mgmtRaw("POST", "/api/v1/applications", "operator-token", ct, noFile).statusCode()).isEqualTo(400);
        assertThat(mgmtRaw("POST", "/api/v1/applications", "operator-token", ct,
                "not-a-multipart-body".getBytes(StandardCharsets.UTF_8)).statusCode()).isEqualTo(400);

        // 既有 JSON {"path": ...} 部署路径仍可用
        Path war2 = buildWar(tempDir.resolve("wars").resolve("u-app2.war"));
        assertThat(mgmt("POST", "/api/v1/applications", "operator-token",
                mapper.writeValueAsString(Map.of("path", war2.toString()))).statusCode()).isEqualTo(201);
    }

    private Path buildWar(Path warFile) throws Exception {
        Path src = tempDir.resolve("m-src");
        Path classes = tempDir.resolve("m-classes");
        Files.createDirectories(classes);
        Path java = src.resolve("demo").resolve("ManagedServlet.java");
        Files.createDirectories(java.getParent());
        Files.writeString(java, """
                package demo;
                import java.io.IOException;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                public class ManagedServlet extends HttpServlet {
                    @Override
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("managed-hello");
                    }
                }
                """, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        int rc = compiler.run(null, null, null, "-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path"), java.toString());
        assertThat(rc).isZero();

        Files.createDirectories(warFile.getParent());
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(warFile))) {
            put(out, "WEB-INF/classes/demo/ManagedServlet.class",
                    Files.readAllBytes(classes.resolve("demo").resolve("ManagedServlet.class")));
            put(out, "WEB-INF/web.xml", ("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                      <servlet><servlet-name>managed</servlet-name><servlet-class>demo.ManagedServlet</servlet-class></servlet>
                      <servlet-mapping><servlet-name>managed</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
                    </web-app>
                    """).getBytes(StandardCharsets.UTF_8));
        }
        return warFile;
    }

    private static void put(ZipOutputStream out, String name, byte[] bytes) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(bytes);
        out.closeEntry();
    }

    /** 保留：便于调试的输出列表。 */
    @SuppressWarnings("unused")
    private static List<String> lines(String text) {
        return new ArrayList<>(List.of(text.split("\n")));
    }
}
