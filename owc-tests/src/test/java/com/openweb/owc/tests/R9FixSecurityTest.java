package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.EnumSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.security.Pbkdf2PasswordHash;

/**
 * R9 安全修复回归：R9-SEC-01（配置 600）、R9-SEC-02（admin-console Host/Origin 校验）、
 * R9-SEC-03（operator 不得经 logs?name=audit 读审计）、R9-SEC-04（TRACE 默认拒绝 + allowTrace 接线）。
 * 2026-12-26。
 */
class R9FixSecurityTest {

    private static final Set<PosixFilePermission> OWNER_ONLY = EnumSet.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private OwcServer server;
    private HttpClient http;
    private Path baseDir;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
            server = null;
        }
    }

    private void prepareBase(Path base) throws Exception {
        baseDir = base;
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        String users = "admin:admin:" + hasher.hash("admin-token") + "\n"
                + "operator:operator:" + hasher.hash("operator-token") + "\n"
                + "viewer:viewer:" + hasher.hash("viewer-token") + "\n";
        Path usersFile = conf.resolve("mgmt-users");
        Files.writeString(usersFile, users, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(usersFile, OWNER_ONLY);
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private HttpResponse<String> send(String url, String method, String token, String contentType,
                                      byte[] body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String raw(int port, String rawRequest) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(8000);
            s.getOutputStream().write(rawRequest.getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String firstLine(String raw) {
        int i = raw.indexOf("\r\n");
        return i < 0 ? raw : raw.substring(0, i);
    }

    private static boolean is403(String raw) {
        return firstLine(raw).contains(" 403 ");
    }

    private static boolean is200(String raw) {
        return firstLine(raw).contains(" 200 ");
    }

    // ------------------------------------------------------------------
    // R9-SEC-03：operator 不得经 logs?name=audit 读取 admin-only 审计
    // ------------------------------------------------------------------
    @Test
    void operatorCannotReadAuditViaLogsEndpoint() throws Exception {
        Path base = tempDir.resolve("audit-base");
        prepareBase(base);
        Files.writeString(baseDir.resolve("conf").resolve("server.json"),
                "{\"management\":{\"rateLimitPerSec\":500}}", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).management(0).start();
        String mgmt = "http://127.0.0.1:" + server.management().port();

        assertThat(send(mgmt + "/api/v1/status", "GET", "viewer-token", null, null).statusCode()).isEqualTo(200);
        assertThat(send(mgmt + "/api/v1/audit?limit=10", "GET", "admin-token", null, null).statusCode())
                .isEqualTo(200);

        // /api/v1/audit：operator 仍 403
        assertThat(send(mgmt + "/api/v1/audit?limit=10", "GET", "operator-token", null, null).statusCode())
                .isEqualTo(403);
        // 修复：operator 经 logs?name=audit 也必须 403（与 /api/v1/audit 一致）
        HttpResponse<String> opAudit = send(mgmt + "/api/v1/logs?name=audit&tail=50", "GET",
                "operator-token", null, null);
        assertThat(opAudit.statusCode()).as("operator on logs?name=audit body=" + opAudit.body()).isEqualTo(403);
        assertThat(opAudit.body()).doesNotContain("\"actor\"");

        // admin 仍可读（200 + 内容），operator 其它日志名称保持可读
        HttpResponse<String> adminAudit = send(mgmt + "/api/v1/logs?name=audit&tail=50", "GET",
                "admin-token", null, null);
        assertThat(adminAudit.statusCode()).as("admin logs?name=audit body=" + adminAudit.body()).isEqualTo(200);
        JsonNode j = mapper.readTree(adminAudit.body());
        assertThat(j.get("exists").asBoolean()).isTrue();
        assertThat(j.get("count").asInt()).isGreaterThan(0);
        assertThat(send(mgmt + "/api/v1/logs?name=owc&tail=10", "GET", "operator-token", null, null).statusCode())
                .as("operator non-audit logs stay readable").isEqualTo(200);
        // viewport：viewer 仍 403（保持原权限）
        assertThat(send(mgmt + "/api/v1/logs?name=owc&tail=10", "GET", "viewer-token", null, null).statusCode())
                .isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // R9-SEC-04：TRACE 默认拒绝（h1/h2），allowTrace=true 才放行
    // ------------------------------------------------------------------
    public static class EchoServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("echo-ok");
        }
    }

    private static String traceRequest(String path, String host) {
        return "TRACE " + path + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "Authorization: Bearer TRACE-SECRET-TOKEN\r\n"
                + "Cookie: JSESSIONID=TRACE-COOKIE-VALUE\r\n"
                + "Connection: close\r\n\r\n";
    }

    @Test
    void traceIsRejectedByDefaultForH1AndH2() throws Exception {
        Path base = tempDir.resolve("trace-default");
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .webapp(ctx -> ctx.addServlet("echo", EchoServlet.class).addMapping("/echo"))
                .start();
        int port = server.port();
        String resp = raw(port, traceRequest("/echo", "127.0.0.1:" + port));
        assertThat(firstLine(resp)).as("TRACE must be rejected by default").contains(" 405 ");
        assertThat(resp).doesNotContain("TRACE-SECRET-TOKEN").doesNotContain("TRACE-COOKIE-VALUE")
                .doesNotContain("message/http");
        assertThat(resp.toLowerCase()).contains("allow:");

        // h2：:authority 同样受限；TRACE 不回显
        try (H2TestClient c = new H2TestClient(port)) {
            c.connectPriorKnowledge();
            c.sendHeaders(1, List.of(
                    new Hpack.Header(":method", "TRACE"),
                    new Hpack.Header(":scheme", "http"),
                    new Hpack.Header(":path", "/echo"),
                    new Hpack.Header(":authority", "127.0.0.1:" + port),
                    new Hpack.Header("authorization", "Bearer H2-TRACE-SECRET")), true);
            H2TestClient.Response r = c.awaitEnd(1, 5000);
            assertThat(r.status).as("h2 TRACE status").isEqualTo(405);
            assertThat(r.bodyText()).doesNotContain("H2-TRACE-SECRET").doesNotContain("message/http");
        }
    }

    @Test
    void traceAllowedOnlyWhenServerAllowTraceTrue() throws Exception {
        Path base = tempDir.resolve("trace-allow");
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), "{\"server\":{\"allowTrace\":true}}",
                StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).configFile(conf.resolve("server.json")).port(0)
                .webapp(ctx -> ctx.addServlet("echo", EchoServlet.class).addMapping("/echo"))
                .start();
        int port = server.port();
        String resp = raw(port, traceRequest("/echo", "127.0.0.1:" + port));
        assertThat(firstLine(resp)).as("allowTrace=true → existing HttpServlet.doTrace behavior")
                .contains(" 200 ");
        assertThat(resp).as("explicit opt-in allowTrace preserves TRACE echo").contains("TRACE /echo HTTP/1.1");
    }

    // ------------------------------------------------------------------
    // R9-SEC-01 + R9-SEC-02：admin-console 配置写入 600；Host/Origin 校验
    // ------------------------------------------------------------------
    private static Path adminConsoleWar() {
        // 版本无关：优先取最新构建的 admin-console-<ver>.war（避免版本 bump 后找不到旧 0.8.6 文件）；
        // 其次 dist/demo-wars 的 current 中央 WAR。两者都没有则 assumeTrue 跳过（不误报）。
        String[] targetDirs = {
                "owc-demos/admin-console/target",
                "../owc-demos/admin-console/target",
        };
        for (String d : targetDirs) {
            Path dir = Path.of(d);
            if (Files.isDirectory(dir)) {
                try (var s = Files.list(dir)) {
                    var newest = s.filter(p -> p.getFileName().toString().matches("admin-console-.*\\.war"))
                            .max(java.util.Comparator.comparingLong(p -> p.toFile().lastModified()));
                    if (newest.isPresent()) {
                        return newest.get();
                    }
                } catch (Exception ignored) {
                    // fall through to dist candidate
                }
            }
        }
        String[] distCandidates = {
                "dist/demo-wars/admin-console.war",
                "../dist/demo-wars/admin-console.war",
        };
        for (String c : distCandidates) {
            Path p = Path.of(c);
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        return null;
    }

    private static final String INITIAL_CONFIG = "{\n"
            + "  \"server\": { \"name\": \"R9-before\" },\n"
            + "  \"management\": { \"rateLimitPerSec\": 500 },\n"
            + "  \"session\": { \"jdbc\": { \"password\": \"Sup3rSecretTlsPass!\" } },\n"
            + "  \"connectors\": [ { \"tls\": { \"keyStoreType\": \"PKCS12\" } } ]\n"
            + "}\n";

    private static void assert600(Path file, String what) throws Exception {
        assertThat(Files.getPosixFilePermissions(file)).as(what + " must stay 0600").isEqualTo(OWNER_ONLY);
    }

    @Test
    void adminConsoleGuardsHostOriginAndKeepsConfigOwnerOnly() throws Exception {
        Path war = adminConsoleWar();
        assumeTrue(war != null, "admin-console WAR not built (run: mvn -o -f owc-demos/pom.xml -pl admin-console -am -DskipTests package)");

        Path base = tempDir.resolve("console-base");
        prepareBase(base);
        Path conf = base.resolve("conf");
        Path config = conf.resolve("server.json");
        Files.writeString(config, INITIAL_CONFIG, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(config, OWNER_ONLY);
        Path apps = base.resolve("apps");
        Files.createDirectories(apps);
        Files.copy(war, apps.resolve("admin-console.war"), StandardCopyOption.REPLACE_EXISTING);

        server = OwcServerBuilder.create().baseDir(base).configFile(config).port(0).management(0)
                .deploy(apps)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        int port = server.port();
        // admin-console 经 conf/server.json 的 management.port 访问管理面（.management(0) 为临时端口）：
        // 启动后把实际管理端口写回配置（保持 600），使 token 校验可达。
        int mgmtPort = server.management().port();
        Files.writeString(config, Files.readString(config, StandardCharsets.UTF_8).replace(
                "\"management\": { \"rateLimitPerSec\": 500 }",
                "\"management\": { \"port\": " + mgmtPort + ", \"rateLimitPerSec\": 500 }"),
                StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(config, OWNER_ONLY);
        String origin = "http://127.0.0.1:" + port;
        String console = origin + "/admin-console";

        HttpResponse<String> cfg = null;
        for (int i = 0; i < 100 && server != null; i++) {
            cfg = send(console + "/api/config", "GET", null, null, null);
            if (cfg.statusCode() == 200) {
                break;
            }
            Thread.sleep(150);
        }
        assertThat(cfg).isNotNull();
        assertThat(cfg.statusCode()).as("admin-console should deploy; body=" + (cfg == null ? "" : cfg.body()))
                .isEqualTo(200);
        assert600(config, "initial server.json");

        // ---- R9-SEC-02：Host 白名单 ----
        String validHost = "127.0.0.1:" + port;
        assertThat(is200(raw(port, "GET /admin-console/api/config HTTP/1.1\r\nHost: " + validHost
                + "\r\nConnection: close\r\n\r\n"))).as("valid Host 127.0.0.1:port").isTrue();
        assertThat(is200(raw(port, "GET /admin-console/api/config HTTP/1.1\r\nHost: localhost:" + port
                + "\r\nConnection: close\r\n\r\n"))).as("valid Host localhost:port").isTrue();
        assertThat(is200(raw(port, "GET /admin-console/api/config HTTP/1.1\r\nHost: [::1]:" + port
                + "\r\nConnection: close\r\n\r\n"))).as("valid Host [::1]:port").isTrue();

        String evilHost = "evil.example:" + port;
        for (String path : List.of("/admin-console/api/overview", "/admin-console/api/config",
                "/admin-console/api/logs?type=owc", "/admin-console/api/config/backups",
                "/admin-console/api/config/tls", "/admin-console/api/waf/exclusions")) {
            String r = raw(port, "GET " + path + " HTTP/1.1\r\nHost: " + evilHost + "\r\nConnection: close\r\n\r\n");
            assertThat(is403(r)).as("Host=evil must 403 for " + path + " (" + firstLine(r) + ")").isTrue();
        }
        assertThat(is403(raw(port, "GET /admin-console/api/config/raw HTTP/1.1\r\nHost: " + evilHost
                + "\r\nConnection: close\r\n\r\n"))).as("evil Host raw must be 403").isTrue();
        assertThat(is403(raw(port, "GET /admin-console/api/config HTTP/1.1\r\nHost: 127.0.0.1.evil.example:"
                + port + "\r\nConnection: close\r\n\r\n"))).as("Host suffix spoof must be 403").isTrue();
        assertThat(is403(raw(port, "GET /admin-console/api/config HTTP/1.0\r\nConnection: close\r\n\r\n")))
                .as("missing Host must be 403").isTrue();

        // 合法 Host 下 raw 仍需 admin token：无 token 401，带 token 200
        String rawNoToken = raw(port, "GET /admin-console/api/config/raw HTTP/1.1\r\nHost: " + validHost
                + "\r\nConnection: close\r\n\r\n");
        assertThat(firstLine(rawNoToken)).as("valid Host raw without token").contains(" 401 ");
        String rawWithToken = raw(port, "GET /admin-console/api/config/raw HTTP/1.1\r\nHost: " + validHost
                + "\r\nX-OWC-Token: admin-token\r\nConnection: close\r\n\r\n");
        assertThat(firstLine(rawWithToken)).as("valid Host raw with admin token").contains(" 200 ");

        // Origin：跨源拒绝；回环源允许；无 Origin 允许
        assertThat(is403(raw(port, "GET /admin-console/api/config HTTP/1.1\r\nHost: " + validHost
                + "\r\nOrigin: http://evil.example\r\nConnection: close\r\n\r\n"))).as("cross Origin GET").isTrue();
        assertThat(is200(raw(port, "GET /admin-console/api/config HTTP/1.1\r\nHost: " + validHost
                + "\r\nOrigin: " + origin + "\r\nConnection: close\r\n\r\n"))).as("loopback Origin GET").isTrue();

        String evilBody = "{\"changes\":{\"server.name\":\"EVIL\"}}";
        String evilPost = raw(port, "POST /admin-console/api/config HTTP/1.1\r\nHost: " + validHost
                + "\r\nOrigin: http://evil.example\r\nContent-Type: application/json\r\nX-OWC-Token: admin-token"
                + "\r\nContent-Length: " + evilBody.length() + "\r\nConnection: close\r\n\r\n" + evilBody);
        assertThat(is403(evilPost)).as("cross Origin POST must be 403 (" + firstLine(evilPost) + ")").isTrue();
        assertThat(Files.readString(config, StandardCharsets.UTF_8)).doesNotContain("EVIL");

        // h2 :authority 同样受限（h2 将 :authority 映射到 host）
        try (H2TestClient c = new H2TestClient(port)) {
            c.connectPriorKnowledge();
            c.sendHeaders(1, List.of(
                    new Hpack.Header(":method", "GET"),
                    new Hpack.Header(":scheme", "http"),
                    new Hpack.Header(":path", "/admin-console/api/config"),
                    new Hpack.Header(":authority", "evil.example:" + port)), true);
            H2TestClient.Response r = c.awaitEnd(1, 5000);
            assertThat(r.status).as("h2 :authority evil must be 403").isEqualTo(403);
        }
        try (H2TestClient c = new H2TestClient(port)) {
            c.connectPriorKnowledge();
            c.sendHeaders(1, List.of(
                    new Hpack.Header(":method", "GET"),
                    new Hpack.Header(":scheme", "http"),
                    new Hpack.Header(":path", "/admin-console/api/config"),
                    new Hpack.Header(":authority", "localhost:" + port)), true);
            H2TestClient.Response r = c.awaitEnd(1, 5000);
            assertThat(r.status).as("h2 :authority localhost must be 200").isEqualTo(200);
        }

        // ---- R9-SEC-01：saveConfig（回环 Origin 允许）→ 600 ----
        HttpResponse<String> save = send(console + "/api/config", "POST", null, "application/json",
                "{\"changes\":{\"server.name\":\"R9-after\"}}".getBytes(StandardCharsets.UTF_8),
                "X-OWC-Token", "admin-token", "Origin", origin);
        assertThat(save.statusCode()).as("saveConfig body=" + save.body()).isEqualTo(200);
        assertThat(Files.readString(config, StandardCharsets.UTF_8)).contains("R9-after");
        assert600(config, "server.json after saveConfig");
        assert600(conf.resolve("server.json.bak"), "server.json.bak after saveConfig");

        // ---- R9-SEC-01：saveRawConfig → 600 ----
        String rawText = Files.readString(config, StandardCharsets.UTF_8).replace("R9-after", "R9-raw");
        String rawBody = mapper.writeValueAsString(java.util.Map.of("raw", rawText));
        HttpResponse<String> saveRaw = send(console + "/api/config/raw", "POST", null,
                "application/json", rawBody.getBytes(StandardCharsets.UTF_8), "X-OWC-Token", "admin-token");
        assertThat(saveRaw.statusCode()).as("saveRawConfig body=" + saveRaw.body()).isEqualTo(200);
        assertThat(Files.readString(config, StandardCharsets.UTF_8)).contains("R9-raw");
        assert600(config, "server.json after saveRawConfig");
        assert600(conf.resolve("server.json.bak"), "server.json.bak after saveRawConfig");

        // ---- R9-SEC-01：saveTls（无 keyStore 的 tls 节点 → 移除 tls，走 writeConfigAtomically）→ 600 ----
        HttpResponse<String> saveTls = send(console + "/api/config/tls", "POST", null,
                "application/json", "{}".getBytes(StandardCharsets.UTF_8), "X-OWC-Token", "admin-token");
        assertThat(saveTls.statusCode()).as("saveTls body=" + saveTls.body()).isEqualTo(200);
        assertThat(Files.readString(config, StandardCharsets.UTF_8)).doesNotContain("\"tls\"");
        assert600(config, "server.json after saveTls");
        assert600(conf.resolve("server.json.bak"), "server.json.bak after saveTls");

        // ---- R9-SEC-01：rollbackConfig → 600 ----
        HttpResponse<String> rollback = send(console + "/api/config/rollback", "POST", null,
                "application/json", "{}".getBytes(StandardCharsets.UTF_8), "X-OWC-Token", "admin-token");
        assertThat(rollback.statusCode()).as("rollbackConfig body=" + rollback.body()).isEqualTo(200);
        assertThat(Files.readString(config, StandardCharsets.UTF_8))
                .as("rollback restores previous content").contains("R9-raw");
        assert600(config, "server.json after rollbackConfig");
        assert600(conf.resolve("server.json.bak"), "server.json.bak after rollbackConfig");

        // ---- R9-D5-05：两个并发 saveConfig 改不同键 → 串行化后两者都保留（无丢更新），仍 600 ----
        CountDownLatch go = new CountDownLatch(1);
        List<Throwable> errors = new ArrayList<>();
        List<Integer> statuses = new ArrayList<>();
        String[] bodies = {
                "{\"changes\":{\"server.name\":\"R9-conc-A\"}}",
                "{\"changes\":{\"limits.maxThreads\":64}}",
        };
        List<Thread> writers = new ArrayList<>();
        for (String body : bodies) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    HttpResponse<String> r = send(console + "/api/config", "POST", null,
                            "application/json", body.getBytes(StandardCharsets.UTF_8),
                            "X-OWC-Token", "admin-token", "Origin", origin);
                    synchronized (statuses) {
                        statuses.add(r.statusCode());
                    }
                } catch (Throwable t1) {
                    synchronized (errors) {
                        errors.add(t1);
                    }
                }
            });
            writers.add(t);
            t.start();
        }
        go.countDown();
        for (Thread t : writers) {
            t.join(15_000);
        }
        assertThat(errors).isEmpty();
        assertThat(statuses).containsExactlyInAnyOrder(200, 200);
        String merged = Files.readString(config, StandardCharsets.UTF_8);
        assertThat(merged).as("concurrent saveConfig must not lose either update")
                .contains("R9-conc-A").contains("\"maxThreads\" : 64");
        assert600(config, "server.json after concurrent saveConfig");
        assert600(conf.resolve("server.json.bak"), "server.json.bak after concurrent saveConfig");
    }
}
