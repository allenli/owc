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
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.security.Pbkdf2PasswordHash;

/**
 * Phase 10 P1：WAF 控制面（管理 API）集成测试。
 *
 * <p>/api/v1/waf/{status,rules,enable,disable,mode,reload,reset,update}：
 * RBAC（viewer 只读 / operator reload / admin 开关模式）、持久态 state.json、运行期生效、
 * 405/400/501 语义、审计。</p>
 */
class WafManagementIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    public static class HelloServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws java.io.IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("hello-waf");
        }
    }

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

    private void start() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        String users = "admin:admin:" + hasher.hash("admin-token") + "\n"
                + "operator:operator:" + hasher.hash("operator-token") + "\n"
                + "viewer:viewer:" + hasher.hash("viewer-token") + "\n";
        Path usersFile = conf.resolve("mgmt-users");
        Files.writeString(usersFile, users, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(usersFile, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
        Path cfg = conf.resolve("server.json");
        Files.writeString(cfg, """
                {
                  "management": { "bind": "127.0.0.1", "port": 0, "auth": "token", "audit": true },
                  "waf": { "enabled": false, "mode": "detect" }
                }
                """, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(cfg).port(0).management(0)
                .webapp(ctx -> ctx.addServlet("hello", HelloServlet.class).addMapping("/hello"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private HttpResponse<String> mgmt(String method, String path, String token, String jsonBody) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.management().port() + path))
                .timeout(Duration.ofSeconds(15));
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

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final String SQLI = "/hello?id=1%27%20OR%20%271%27%3D%271";

    @Test
    void statusAndRulesRequireViewerAndExposeWafInfo() throws Exception {
        start();
        assertThat(mgmt("GET", "/api/v1/waf/status", null, null).statusCode()).isEqualTo(401);
        HttpResponse<String> s = mgmt("GET", "/api/v1/waf/status", "viewer-token", null);
        assertThat(s.statusCode()).isEqualTo(200);
        JsonNode st = mapper.readTree(s.body());
        assertThat(st.get("enabled").asBoolean()).isFalse();
        assertThat(st.get("active").asBoolean()).isFalse();
        assertThat(st.get("mode").asText()).isEqualTo("detect");
        assertThat(st.get("ruleset").get("loaded").asBoolean()).isTrue();
        assertThat(st.get("ruleset").get("included").asInt()).isGreaterThan(300);
        assertThat(st.get("ruleset").get("skipped").asInt()).isGreaterThan(0);

        HttpResponse<String> r = mgmt("GET", "/api/v1/waf/rules?detail=1", "viewer-token", null);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode rn = mapper.readTree(r.body());
        assertThat(rn.get("included").asInt()).isGreaterThan(300);
        assertThat(rn.get("rules").size()).isGreaterThan(300);
        assertThat(rn.get("skippedDetail").size()).isGreaterThan(0);
    }

    @Test
    void enableModeDisableTakeEffectDynamicallyAndPersist() throws Exception {
        start();
        // 默认关闭 → 攻击请求正常放行
        assertThat(get(SQLI).statusCode()).isEqualTo(200);

        // viewer 不能 enable
        assertThat(mgmt("POST", "/api/v1/waf/enable", "viewer-token", null).statusCode()).isEqualTo(403);
        // admin enable → 默认 detect：放行 + 响应头 detected
        HttpResponse<String> en = mgmt("POST", "/api/v1/waf/enable", "admin-token", null);
        assertThat(en.statusCode()).isEqualTo(200);
        JsonNode enNode = mapper.readTree(en.body());
        assertThat(enNode.get("enabled").asBoolean()).isTrue();
        assertThat(enNode.get("active").asBoolean()).isTrue();
        HttpResponse<String> detected = get(SQLI);
        assertThat(detected.statusCode()).isEqualTo(200);
        assertThat(detected.headers().firstValue("X-OWC-WAF")).contains("detected");

        // mode block（admin）→ 立即 403
        HttpResponse<String> md = mgmt("POST", "/api/v1/waf/mode", "admin-token", "{\"mode\":\"block\"}");
        assertThat(md.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(md.body()).get("mode").asText()).isEqualTo("block");
        HttpResponse<String> blocked = get(SQLI);
        assertThat(blocked.statusCode()).isEqualTo(403);
        assertThat(blocked.headers().firstValue("X-OWC-WAF")).contains("blocked");

        // 持久态 state.json（600）
        Path state = tempDir.resolve("conf/waf/state.json");
        assertThat(Files.exists(state)).isTrue();
        assertThat(Files.readString(state, StandardCharsets.UTF_8)).contains("\"enabled\":true").contains("block");

        // admin disable → 立即放行
        HttpResponse<String> dis = mgmt("POST", "/api/v1/waf/disable", "admin-token", null);
        assertThat(dis.statusCode()).isEqualTo(200);
        assertThat(get(SQLI).statusCode()).isEqualTo(200);
        assertThat(server.wafManager().valveAttached()).isFalse();
    }

    @Test
    void modeValidationAndRoleChecks() throws Exception {
        start();
        assertThat(mgmt("POST", "/api/v1/waf/mode", "admin-token", "{\"mode\":\"nope\"}").statusCode()).isEqualTo(400);
        assertThat(mgmt("POST", "/api/v1/waf/mode", "operator-token", "{\"mode\":\"block\"}").statusCode()).isEqualTo(403);
        assertThat(mgmt("POST", "/api/v1/waf/enable", "operator-token", null).statusCode()).isEqualTo(403);
        assertThat(mgmt("GET", "/api/v1/waf/enable", "admin-token", null).statusCode()).isEqualTo(405);
        assertThat(mgmt("GET", "/api/v1/waf/nope", "admin-token", null).statusCode()).isEqualTo(404);
        // update 已实现但 waf.update.enabled=false（未启用调度器）→ 503 update_unavailable
        HttpResponse<String> up = mgmt("POST", "/api/v1/waf/update", "admin-token", "{}");
        assertThat(up.statusCode()).isEqualTo(503);
        assertThat(mapper.readTree(up.body()).get("error").asText()).isEqualTo("update_unavailable");
    }

    @Test
    void operatorCanReloadAndStateResetReturnsToConfig() throws Exception {
        start();
        assertThat(mgmt("POST", "/api/v1/waf/reload", "viewer-token", null).statusCode()).isEqualTo(403);
        HttpResponse<String> reload = mgmt("POST", "/api/v1/waf/reload", "operator-token", null);
        assertThat(reload.statusCode()).isEqualTo(200);
        JsonNode rn = mapper.readTree(reload.body());
        assertThat(rn.get("ok").asBoolean()).isTrue();
        assertThat(rn.get("included").asInt()).isGreaterThan(300);

        // enable → 写 state → reset → 回到 server.json 默认（enabled=false）
        mgmt("POST", "/api/v1/waf/enable", "admin-token", null);
        assertThat(server.wafManager().active()).isTrue();
        HttpResponse<String> reset = mgmt("POST", "/api/v1/waf/reset", "admin-token", null);
        assertThat(reset.statusCode()).isEqualTo(200);
        JsonNode st = mapper.readTree(reset.body());
        assertThat(st.get("enabled").asBoolean()).isFalse();
        assertThat(st.get("active").asBoolean()).isFalse();
        assertThat(Files.exists(tempDir.resolve("conf/waf/state.json"))).isFalse();
    }

    @Test
    void mutatingCallsAreAudited() throws Exception {
        start();
        mgmt("POST", "/api/v1/waf/enable", "admin-token", null);
        mgmt("POST", "/api/v1/waf/mode", "admin-token", "{\"mode\":\"block\"}");
        String audit = Files.readString(tempDir.resolve("logs/audit.jsonl"), StandardCharsets.UTF_8);
        assertThat(audit).contains("\"action\":\"waf.enable\"").contains("\"action\":\"waf.mode\"");
        assertThat(audit).contains("admin");
    }
}
