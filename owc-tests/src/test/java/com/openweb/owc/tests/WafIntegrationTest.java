package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * Phase 10 P1：WAF 端到端（OWC-DESIGN-009）。
 *
 * <p>覆盖：默认关闭零影响 / detect 只记录不阻断 / block 403（容器自有响应，不进应用） /
 * 正常请求放行 / 敏感路径 / exclusions allow / 日志脱敏 / 访问日志记录 403 / 响应头。</p>
 */
class WafIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    public static class OkServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok:" + req.getRequestURI());
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok-post:" + req.getParameter("account"));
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

    private void start(String wafJson) throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Path cfg = conf.resolve("server.json");
        Files.writeString(cfg, "{ \"waf\": " + wafJson + " }", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(cfg).port(0)
                .webapp(ctx -> ctx.addServlet("ok", OkServlet.class).addMapping("/echo"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final String SQLI = "/echo?id=1%27%20OR%20%271%27%3D%271";
    private static final String XSS = "/echo?q=%3Cscript%3Ealert(1)%3C/script%3E";

    // ------------------------------------------------------------------

    @Test
    void disabledWafDoesNotAffectRequests() throws Exception {
        start("{ \"enabled\": false, \"mode\": \"block\" }");
        HttpResponse<String> r = get(SQLI);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("ok:/echo");
        assertThat(r.headers().firstValue("X-OWC-WAF")).isEmpty();
        assertThat(server.wafManager().active()).isFalse();
        assertThat(server.wafManager().valveAttached()).isFalse();
        assertThat(Files.exists(tempDir.resolve("logs/waf.log"))).isFalse();
    }

    @Test
    void detectModeLogsButDoesNotBlock() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"detect\" }");
        HttpResponse<String> r = get(SQLI);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).startsWith("ok:");
        assertThat(r.headers().firstValue("X-OWC-WAF")).contains("detected");

        Map<String, Object> st = server.wafManager().status();
        assertThat(st.get("enabled")).isEqualTo(true);
        assertThat(st.get("mode")).isEqualTo("detect");
        assertThat(st.get("active")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) st.get("stats");
        assertThat(((Number) stats.get("detected")).longValue()).isGreaterThanOrEqualTo(1);
        assertThat(((Number) stats.get("blocked")).longValue()).isZero();

        Path log = tempDir.resolve("logs/waf.log");
        assertThat(Files.exists(log)).isTrue();
        String text = Files.readString(log, StandardCharsets.UTF_8);
        assertThat(text).contains("\"action\":\"detected\"");
        assertThat(text).contains("\"ruleId\":980002");
        assertThat(text).contains("\"requestId\":\"owc-");
        // 内置默认排除 920350（Host 为 IP 字面量，OWC 按 IP:port 访问常见）→ 不应出现
        assertThat(text).doesNotContain("\"ruleId\":920350");
        // 默认不记 query/body（隐私最小化）
        assertThat(text).doesNotContain("%27").doesNotContain("OR%20").doesNotContain("1' OR");
    }

    @Test
    void blockModeBlocksSqliWithContainerResponse() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"block\" }");
        HttpResponse<String> r = get(SQLI);
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(r.headers().firstValue("X-OWC-WAF")).contains("blocked");
        assertThat(r.headers().firstValue("X-OWC-Request-Id")).isPresent();
        assertThat(r.body()).contains("Request blocked by OWC WAF");
        assertThat(r.body()).doesNotContain("ok:");
        assertThat(r.body()).doesNotContain("942190").doesNotContain("owc-crs");
        assertThat(r.headers().firstValue("Content-Type")).get().asString().contains("text/html");

        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) server.wafManager().status().get("stats");
        assertThat(((Number) stats.get("blocked")).longValue()).isGreaterThanOrEqualTo(1);
        // 访问日志在 WAF 之前 → 被拦请求仍有 403 访问记录
        server.stop();
        String access = Files.readString(tempDir.resolve("logs/access.log"), StandardCharsets.UTF_8);
        assertThat(access).contains(" 403 ");
        String wafLog = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(wafLog).contains("\"action\":\"blocked\"");
    }

    @Test
    void blockModeBlocksXssAndAllowsBenign() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"block\" }");
        HttpResponse<String> xss = get(XSS);
        assertThat(xss.statusCode()).isEqualTo(403);
        assertThat(xss.body()).contains("Request blocked by OWC WAF");

        HttpResponse<String> ok = get("/echo?q=hello&name=%E5%BC%A0%E4%B8%89");
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.headers().firstValue("X-OWC-WAF")).isEmpty();

        HttpResponse<String> form = post("/echo", "account=001&password=Abc%40123456&checkDigit=1234");
        assertThat(form.statusCode()).isEqualTo(200);
        assertThat(form.body()).startsWith("ok-post:");
    }

    @Test
    void sensitivePathIsBlockedDirectly() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"block\" }");
        HttpResponse<String> git = get("/.git/config");
        assertThat(git.statusCode()).isEqualTo(403);
        assertThat(git.headers().firstValue("X-OWC-WAF")).contains("blocked");
        HttpResponse<String> env = get("/.env");
        assertThat(env.statusCode()).isEqualTo(403);
    }

    @Test
    void exclusionsAllowListSkipsWafForPath() throws Exception {
        Files.createDirectories(tempDir.resolve("conf/waf"));
        Files.writeString(tempDir.resolve("conf/waf/exclusions.json"), """
                { "version": 1, "allow": [ { "path": "^/echo$" } ] }
                """, StandardCharsets.UTF_8);
        start("{ \"enabled\": true, \"mode\": \"block\" }");
        HttpResponse<String> r = get(SQLI);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("X-OWC-WAF")).isEmpty();
    }

    @Test
    void ruleExclusionDisablesRuleByPathAndArg() throws Exception {
        Files.createDirectories(tempDir.resolve("conf/waf"));
        Files.writeString(tempDir.resolve("conf/waf/exclusions.json"), """
                { "version": 1, "rules": [ { "path": "^/echo$", "arg": "^id$", "reason": "test" } ] }
                """, StandardCharsets.UTF_8);
        start("{ \"enabled\": true, \"mode\": \"block\" }");
        // 排除该 path 下全部规则 → 放行
        HttpResponse<String> r = get(SQLI);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("X-OWC-WAF")).isEmpty();
    }

    @Test
    void wafStatusAndReloadAvailableThroughManager() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"detect\" }");
        Map<String, Object> st = server.wafManager().status();
        @SuppressWarnings("unchecked")
        Map<String, Object> rs = (Map<String, Object>) st.get("ruleset");
        assertThat(rs.get("loaded")).isEqualTo(true);
        assertThat(rs.get("name")).isEqualTo("owc-crs");
        assertThat(rs.get("version")).isEqualTo("4.25.2");
        int included = ((Number) rs.get("included")).intValue();
        assertThat(included).isGreaterThan(300);
        assertThat(((Number) rs.get("skipped")).intValue()).isGreaterThan(0);
        var rr = server.wafManager().reload();
        assertThat(rr.ok()).isTrue();
        assertThat(rr.included()).isEqualTo(included);
        assertThat(server.wafManager().rules(false).get("name")).isEqualTo("owc-crs");
    }
}
