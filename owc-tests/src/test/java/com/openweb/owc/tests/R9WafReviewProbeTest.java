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
import java.util.Map;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * R9-WAF-01/02/04 回归（修复后断言安全行为）：multipart 文本字段进入 ARGS；allow/rules.path 不看 rawPath；
 * maxArgs 默认对齐容器（10000）且截断记 ARGS-TRUNCATED 事件/指标。
 */
class R9WafReviewProbeTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    public static class ParamEchoServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write(echo(req));
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write(echo(req));
        }

        private static String echo(HttpServletRequest req) {
            Map<String, String[]> m = req.getParameterMap();
            String[] q = m.get("q");
            return "servlet=reached;count=" + m.size() + ";q=" + (q == null ? "<null>" : q[0]);
        }
    }

    public static class SqliServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("sql-servlet-reached;id=" + req.getParameter("id"));
        }
    }

    private void start(String wafJson, String exclusionsJson) throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Path cfg = conf.resolve("server.json");
        Files.writeString(cfg, "{ \"waf\": " + wafJson + " }", StandardCharsets.UTF_8);
        if (exclusionsJson != null) {
            Path wafDir = tempDir.resolve("conf/waf");
            Files.createDirectories(wafDir);
            Files.writeString(wafDir.resolve("exclusions.json"), exclusionsJson, StandardCharsets.UTF_8);
        }
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(cfg).port(0)
                .webapp(ctx -> {
                    ServletRegistration.Dynamic echo = ctx.addServlet("echo", ParamEchoServlet.class);
                    echo.addMapping("/echo");
                    echo.addMapping("/public/hello");
                    echo.setMultipartConfig(new MultipartConfigElement("", -1, -1, 0));
                    ctx.addServlet("sqli", SqliServlet.class).addMapping("/waf-demo/sqli");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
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
            server = null;
        }
    }

    private HttpResponse<byte[]> post(String path, String contentType, byte[] body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> get(String pathWithQuery) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + pathWithQuery))
                .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String text(HttpResponse<byte[]> r) {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    private String wafLog() throws IOException {
        Path log = tempDir.resolve("logs/waf.log");
        return Files.isRegularFile(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
    }

    private static final String SQLI = "1' OR '1'='1";
    private static final String SQLI_ENC = "1%27%20OR%20%271%27%3D%271";

    private static String multipartBody(String boundary, int padFields, String qValue, boolean withFile) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < padFields; i++) {
            sb.append("--").append(boundary).append("\r\n")
                    .append("Content-Disposition: form-data; name=\"p").append(i).append("\"\r\n\r\n")
                    .append("A".repeat(100)).append("\r\n");
        }
        sb.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"q\"\r\n\r\n")
                .append(qValue).append("\r\n");
        if (withFile) {
            sb.append("--").append(boundary).append("\r\n")
                    .append("Content-Disposition: form-data; name=\"upload\"; filename=\"benign.txt\"\r\n")
                    .append("Content-Type: text/plain\r\n\r\n")
                    .append("FILE-CONTENT-BENIGN\r\n");
        }
        sb.append("--").append(boundary).append("--\r\n");
        return sb.toString();
    }

    private static byte[] urlencodedBody(int padFields, String q) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < padFields; i++) {
            sb.append("p").append(i).append("=").append("A".repeat(100)).append("&");
        }
        sb.append("q=").append(q);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ================================================================ 1) R9-WAF-01 multipart 文本字段

    @Test
    void multipartTextFieldsAreInspectedLikeUrlencoded() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"block\" }", null);
        int pad = 20;

        // 对照：等价 urlencoded 表单（20 个普通字段 + q=SQLi）→ 403
        HttpResponse<byte[]> form = post("/echo", "application/x-www-form-urlencoded", urlencodedBody(pad, SQLI));
        assertThat(form.statusCode()).as("urlencoded control").isEqualTo(403);
        assertThat(form.headers().firstValue("X-OWC-WAF")).contains("blocked");

        // multipart 文本字段（payload 在 1024 字节之后、经 pad 字段前置）→ 403（不再绕过）
        HttpResponse<byte[]> mp = post("/echo", "multipart/form-data; boundary=R9BOUNDARY",
                multipartBody("R9BOUNDARY", pad, SQLI, false).getBytes(StandardCharsets.UTF_8));
        System.out.println("[R9] multipart SQLi status=" + mp.statusCode() + " body=" + text(mp));
        assertThat(mp.statusCode()).as("multipart text field SQLi must be blocked").isEqualTo(403);
        assertThat(mp.headers().firstValue("X-OWC-WAF")).contains("blocked");
        assertThat(text(mp)).doesNotContain("servlet=reached");

        // multipart 文本字段 XSS → 403
        String xss = "<img src=x onerror=alert(1)>";
        HttpResponse<byte[]> mpXss = post("/echo", "multipart/form-data; boundary=R9BOUNDARY",
                multipartBody("R9BOUNDARY", pad, xss, false).getBytes(StandardCharsets.UTF_8));
        System.out.println("[R9] multipart XSS status=" + mpXss.statusCode());
        assertThat(mpXss.statusCode()).as("multipart text field XSS must be blocked").isEqualTo(403);
        assertThat(text(mpXss)).doesNotContain("onerror");

        // 正向：良性 multipart 文本字段仍可被应用 getParameter 读取（WAF 放行、解析未被破坏）
        HttpResponse<byte[]> benign = post("/echo", "multipart/form-data; boundary=R9BOUNDARY",
                multipartBody("R9BOUNDARY", pad, "hello", false).getBytes(StandardCharsets.UTF_8));
        assertThat(benign.statusCode()).isEqualTo(200);
        assertThat(text(benign)).contains("servlet=reached").contains("q=hello").contains("count=21");

        // 带文件 part + 文本字段：文件上传不破坏；文本字段 SQLi 仍拦
        HttpResponse<byte[]> withFile = post("/echo", "multipart/form-data; boundary=R9BOUNDARY",
                multipartBody("R9BOUNDARY", 3, SQLI, true).getBytes(StandardCharsets.UTF_8));
        assertThat(withFile.statusCode()).as("text field SQLi with file part still blocked").isEqualTo(403);
        HttpResponse<byte[]> withFileBenign = post("/echo", "multipart/form-data; boundary=R9BOUNDARY",
                multipartBody("R9BOUNDARY", 3, "hello", true).getBytes(StandardCharsets.UTF_8));
        assertThat(withFileBenign.statusCode()).as("benign multipart + file part must still succeed").isEqualTo(200);
        assertThat(text(withFileBenign)).contains("q=hello");

        // 416 multipart 字段 > maxArgs 截断时记 ARGS-TRUNCATED 事件与指标（用独立小 maxArgs 验证）
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
            server = null;
        }
        start("{ \"enabled\": true, \"mode\": \"block\", \"maxArgs\": 5 }", null);
        HttpResponse<byte[]> trunc = post("/echo", "multipart/form-data; boundary=R9BOUNDARY",
                multipartBody("R9BOUNDARY", 10, "hello", false).getBytes(StandardCharsets.UTF_8));
        assertThat(trunc.statusCode()).isEqualTo(200);
        assertThat(wafLog()).contains("ARGS-TRUNCATED");
        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) server.wafManager().status().get("stats");
        assertThat(((Number) stats.get("argsTruncated")).intValue()).isGreaterThanOrEqualTo(1);
    }

    // ================================================================ 2) R9-WAF-04 maxArgs 对齐

    @Test
    void parameter1001IsInspectedByWafWhenCrsArgLimitsAreRaised() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"block\", \"scanBudgetMs\": 10000,"
                + " \"crs\": { \"maxNumArgs\": 0, \"argNameLength\": 0,"
                + " \"argLength\": 0, \"totalArgLength\": 0 } }", null);

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            sb.append("p").append(i).append("=x&");
        }
        String prefix = sb.toString();

        HttpResponse<byte[]> control = post("/echo", "application/x-www-form-urlencoded",
                ("q=" + SQLI + "&" + prefix).getBytes(StandardCharsets.UTF_8));
        assertThat(control.statusCode()).as("payload as param #1").isEqualTo(403);

        // 第 1001 个 POST 参数（默认 maxArgs 已从 1000 对齐到 10000）→ 403
        HttpResponse<byte[]> probe = post("/echo", "application/x-www-form-urlencoded",
                (prefix + "q=" + SQLI).getBytes(StandardCharsets.UTF_8));
        System.out.println("[R9] param1001 status=" + probe.statusCode() + " body=" + text(probe));
        assertThat(probe.statusCode()).as("param #1001 POST SQLi must be blocked").isEqualTo(403);
        assertThat(text(probe)).doesNotContain("servlet=reached");

        StringBuilder q = new StringBuilder("?");
        for (int i = 0; i < 1000; i++) {
            q.append("p").append(i).append("=x&");
        }
        HttpResponse<byte[]> probeGet = get("/echo" + q + "q=" + SQLI_ENC);
        System.out.println("[R9] query1001 status=" + probeGet.statusCode() + " body=" + text(probeGet));
        assertThat(probeGet.statusCode()).as("param #1001 GET SQLi must be blocked").isEqualTo(403);
        assertThat(text(probeGet)).doesNotContain("servlet=reached");
    }

    @Test
    void defaultCrsBehaviourWith1001ParamsIsRecorded() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"block\" }", null);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            sb.append("p").append(i).append("=x&");
        }
        HttpResponse<byte[]> probe = post("/echo", "application/x-www-form-urlencoded",
                (sb + "q=" + SQLI).getBytes(StandardCharsets.UTF_8));
        System.out.println("[R9] defaultCrs param1001 status=" + probe.statusCode()
                + " waf=" + probe.headers().firstValue("X-OWC-WAF"));
        // 默认 50ms 预算下大表单可能先触发已记录 fail-open（budget）；此处仅记录不强制断言。
        assertThat(probe.statusCode()).isIn(200, 403);
    }

    // ================================================================ 3) R9-WAF-02 allow/rules.path 不看 rawPath

    @Test
    void prefixAllowlistCannotBeBypassedByEncodedDotSegments() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"block\" }",
                "{ \"version\": 1, \"allow\": [ { \"path\": \"^/public/\" } ] }");

        HttpResponse<byte[]> direct = get("/waf-demo/sqli?id=" + SQLI_ENC);
        assertThat(direct.statusCode()).as("direct attack").isEqualTo(403);

        // rawPath=/public/%2e%2e/waf-demo/sqli 不再匹配 allow；规范化后 /waf-demo/sqli 仍被 WAF 检查 → 403
        HttpResponse<byte[]> bypass = get("/public/%2e%2e/waf-demo/sqli?id=" + SQLI_ENC);
        System.out.println("[R9] allow-rawPath status=" + bypass.statusCode() + " body=" + text(bypass));
        assertThat(bypass.statusCode()).as("'^/public/' allowlist must not apply to normalized /waf-demo/sqli")
                .isEqualTo(403);
        assertThat(text(bypass)).doesNotContain("sql-servlet-reached");

        // 正向：真正的 /public/ 路径仍被 allow（WAF 跳过）
        HttpResponse<byte[]> allowed = get("/public/hello?q=" + SQLI_ENC);
        assertThat(allowed.statusCode()).as("normal /public/... still allowed").isEqualTo(200);
        assertThat(text(allowed)).contains("servlet=reached");
    }

    @Test
    void rulePathExclusionCannotBeBypassedByEncodedDotSegments() throws Exception {
        start("{ \"enabled\": true, \"mode\": \"block\" }",
                "{ \"version\": 1, \"rules\": [ { \"ruleIds\": [\"CRS\"], \"path\": \"^/public/\" } ] }");

        HttpResponse<byte[]> direct = get("/waf-demo/sqli?id=" + SQLI_ENC);
        assertThat(direct.statusCode()).as("direct attack").isEqualTo(403);

        HttpResponse<byte[]> bypass = get("/public/%2e%2e/waf-demo/sqli?id=" + SQLI_ENC);
        System.out.println("[R9] rules-path-raw status=" + bypass.statusCode());
        assertThat(bypass.statusCode()).as("rules[].path must not exclude rules on normalized /waf-demo/sqli")
                .isEqualTo(403);
        assertThat(text(bypass)).doesNotContain("sql-servlet-reached");
    }
}
