package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;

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
 * WAF 剩余增强（§18.10）端到端：
 * 管理台 API 内置默认 allow（block 模式不误拦、/waf-demo 仍拦、可关）；
 * deflate 响应体解压扫描（zlib + raw）；XML 请求体扫描（元素文本/属性/XXE）；
 * TX 门控参数限额（920360/920370/920380）与 UTF-8 校验（920250）的 block 语义/配置开关。
 */
class WafResidualIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    private static final String LEAK_HTML = "<html><head><title>Index of /secret</title></head><body>"
            + "<h1>Index of /secret</h1><a href=\"../\">Parent</a></body></html>";
    private static final String NORMAL_HTML = "<html><body><h1>Normal page</h1><p>hello</p></body></html>";
    private static final String SCRIPT_PAYLOAD = "&lt;script&gt;alert(1)&lt;/script&gt;";

    public static class EchoServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok:" + req.getRequestURI());
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            byte[] body = req.getInputStream().readAllBytes();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok-post:" + body.length);
        }
    }

    /** 管理台 API 模拟：任意 JSON 写请求只要到达 Servlet 即返回 200 JSON。 */
    public static class AdminConsoleApiServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write("{\"ok\":true}");
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            byte[] body = req.getInputStream().readAllBytes();
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write("{\"ok\":true,\"received\":" + body.length + "}");
        }
    }

    /** /waf-demo/sqli 模拟：WAF block 模式下必须 403（内置 allow 只覆盖 /admin-console/api/）。 */
    public static class WafDemoSqliServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("demo-sqli-reached");
        }
    }

    private static byte[] deflate(byte[] content, boolean raw) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(bos,
                new Deflater(Deflater.DEFAULT_COMPRESSION, raw))) {
            out.write(content);
        }
        return bos.toByteArray();
    }

    private static byte[] inflate(byte[] def, boolean raw) throws IOException {
        Inflater inf = new Inflater(raw);
        try {
            inf.setInput(def);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inf.finished()) {
                int n;
                try {
                    n = inf.inflate(buf);
                } catch (java.util.zip.DataFormatException e) {
                    throw new IOException(e);
                }
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) {
                    break;
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            inf.end();
        }
    }

    private static void writeDeflate(HttpServletResponse resp, String contentType, byte[] content, boolean raw)
            throws IOException {
        byte[] def = deflate(content, raw);
        resp.setContentType(contentType);
        resp.setHeader("Content-Encoding", "deflate");
        resp.setContentLengthLong(def.length);
        resp.getOutputStream().write(def);
    }

    public static class DeflateLeakServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            writeDeflate(resp, "text/html;charset=UTF-8", LEAK_HTML.getBytes(StandardCharsets.UTF_8), false);
        }
    }

    public static class DeflatePageServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            writeDeflate(resp, "text/html;charset=UTF-8", NORMAL_HTML.getBytes(StandardCharsets.UTF_8), false);
        }
    }

    public static class RawDeflateLeakServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            writeDeflate(resp, "text/html;charset=UTF-8", LEAK_HTML.getBytes(StandardCharsets.UTF_8), true);
        }
    }

    public static class RawDeflatePageServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            writeDeflate(resp, "text/html;charset=UTF-8", NORMAL_HTML.getBytes(StandardCharsets.UTF_8), true);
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
                .webapp(ctx -> {
                    ctx.addServlet("echo", EchoServlet.class).addMapping("/echo");
                    ctx.addServlet("adminApi", AdminConsoleApiServlet.class).addMapping("/admin-console/api/*");
                    ctx.addServlet("demo", WafDemoSqliServlet.class).addMapping("/waf-demo/sqli");
                    ctx.addServlet("defLeak", DeflateLeakServlet.class).addMapping("/deflate-leak");
                    ctx.addServlet("defPage", DeflatePageServlet.class).addMapping("/deflate-page");
                    ctx.addServlet("rawLeak", RawDeflateLeakServlet.class).addMapping("/raw-deflate-leak");
                    ctx.addServlet("rawPage", RawDeflatePageServlet.class).addMapping("/raw-deflate-page");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> post(String path, String contentType, byte[] body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String text(HttpResponse<byte[]> r) {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    /** 表单 body：args 个参数（名固定 4 字符 f000…；值 valueLen 个 x）→ ARGS_COMBINED_SIZE = args*(4+valueLen)。 */
    private static String formBody(int args, int valueLen) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args; i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(String.format("f%03d=", i)).append("x".repeat(valueLen));
        }
        return sb.toString();
    }

    // ================================================================== 1) 管理台 API 内置默认 allow

    @Test
    void builtinAllowSkipsAdminConsoleApiInBlockModeButStillBlocksWafDemo() throws Exception {
        start("""
                { "enabled": true, "mode": "block" }
                """);
        // 会触发 CRS 的管理台写请求 JSON（../ 路径、keyStore 空串、XSS 字符串）：内置 allow → 200 到达 Servlet
        for (String payload : new String[] {
                "{\"from\":\"../server.json\"}",
                "{\"raw\":\"{\\\"keyStore\\\":\\\"\\\"}\"}",
                "{\"q\":\"<script>alert(1)</script>\"}"}) {
            HttpResponse<byte[]> r = post("/admin-console/api/config/raw", "application/json",
                    payload.getBytes(StandardCharsets.UTF_8));
            assertThat(r.statusCode()).as("admin-console API payload=%s", payload).isEqualTo(200);
            assertThat(r.headers().firstValue("X-OWC-WAF")).as("builtin allow skips WAF").isEmpty();
            assertThat(text(r)).contains("\"ok\":true");
        }
        // GET 管理台 API 同样放行
        assertThat(get("/admin-console/api/overview").statusCode()).isEqualTo(200);

        // 内置 allow 仅 /admin-console/api/：/waf-demo/sqli 仍被 block（smoke-waf-demo 31/31 语义不变）
        HttpResponse<byte[]> demo = get("/waf-demo/sqli?id=1%27%20OR%20%271%27%3D%271");
        assertThat(demo.statusCode()).isEqualTo(403);
        assertThat(demo.headers().firstValue("X-OWC-WAF")).contains("blocked");
        assertThat(text(demo)).contains("Request blocked by OWC WAF");
        // 普通路径上的 XSS 仍被拦（内置 allow 无泛化）
        assertThat(get("/echo?q=%3Cscript%3Ealert(1)%3C/script%3E").statusCode()).isEqualTo(403);

        // status：exclusions.allow 仍是配置 allow 计数（0），内置 allow 单独字段说明；crs 配置可见
        @SuppressWarnings("unchecked")
        Map<String, Object> st = server.wafManager().status();
        @SuppressWarnings("unchecked")
        Map<String, Object> ex = (Map<String, Object>) st.get("exclusions");
        assertThat(((Number) ex.get("allow")).intValue()).as("exclusions.allow 不含内置 allow").isZero();
        assertThat((List<String>) ex.get("builtinAllow")).containsExactly("^/admin-console/api/");
        assertThat(ex.get("defaultExclusions")).isEqualTo(true);

        @SuppressWarnings("unchecked")
        Map<String, Object> crs = (Map<String, Object>) st.get("crs");
        assertThat(((Number) crs.get("maxNumArgs")).intValue()).isEqualTo(255);
        assertThat(((Number) crs.get("argNameLength")).intValue()).isEqualTo(100);
        assertThat(((Number) crs.get("argLength")).intValue()).isEqualTo(400);
        assertThat(((Number) crs.get("totalArgLength")).intValue()).as("§18.11 totalArgLength").isEqualTo(64000);
        assertThat(crs.get("validateUtf8Encoding")).isEqualTo(false);
        assertThat(crs.get("xmlAttrInspect")).isEqualTo(true);
        assertThat((List<Integer>) crs.get("activeTxGatedRules"))
                .containsExactly(920360, 920370, 920380, 920390, 920400, 920410);
    }

    @Test
    void builtinAllowCanBeDisabledWithDefaultExclusionsFalse() throws Exception {
        start("""
                { "enabled": true, "mode": "block", "defaultExclusions": false }
                """);
        // 关闭内置排除（含 920350 与 /admin-console/api/ allow）→ 管理台 API 的 XSS JSON 正文回到 CRS 拦截
        HttpResponse<byte[]> r = post("/admin-console/api/config/raw", "application/json",
                "{\"q\":\"<script>alert(1)</script>\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(r.headers().firstValue("X-OWC-WAF")).contains("blocked");
    }

    // ================================================================== 2) deflate 响应体解压扫描

    @Test
    void deflateResponseIsScannedAndBlockedWithPlain403() throws Exception {
        start("""
                { "enabled": true, "mode": "block", "anomalyThreshold": 4,
                  "response": { "enabled": true, "crs": true, "phishing": false } }
                """);
        for (String path : new String[] {"/deflate-leak", "/raw-deflate-leak"}) {
            HttpResponse<byte[]> r = get(path);
            assertThat(r.statusCode()).as("%s", path).isEqualTo(403);
            assertThat(r.headers().firstValue("X-OWC-WAF")).as("%s", path).contains("blocked");
            // 403 拦截页为明文：不得残留 Content-Encoding: deflate
            assertThat(r.headers().firstValue("Content-Encoding")).as("%s", path).isEmpty();
            assertThat(text(r)).contains("Request blocked by OWC WAF").doesNotContain("Index of /secret");
        }
        // 正常 deflate 页面不受影响（原样返回压缩体）
        for (String[] c : new String[][] {{"/deflate-page", "false"}, {"/raw-deflate-page", "true"}}) {
            HttpResponse<byte[]> ok = get(c[0]);
            assertThat(ok.statusCode()).as("%s", c[0]).isEqualTo(200);
            assertThat(ok.headers().firstValue("X-OWC-WAF")).as("%s", c[0]).isEmpty();
            assertThat(ok.headers().firstValue("Content-Encoding")).as("%s", c[0]).contains("deflate");
            assertThat(new String(inflate(ok.body(), Boolean.parseBoolean(c[1])), StandardCharsets.UTF_8))
                    .as("%s", c[0]).isEqualTo(NORMAL_HTML);
        }
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":950130").contains("\"action\":\"blocked\"");
        // 解压后上下文不带 Content-Encoding → 950010 不会把 950 族跳过
        assertThat(log).doesNotContain("\"ruleId\":950010");
    }

    @Test
    void deflateResponseIsDetectedInDetectModeWithoutModifyingBody() throws Exception {
        start("""
                { "enabled": true, "mode": "detect", "anomalyThreshold": 4,
                  "response": { "enabled": true, "crs": true, "phishing": false } }
                """);
        for (String[] c : new String[][] {{"/deflate-leak", "false"}, {"/raw-deflate-leak", "true"}}) {
            HttpResponse<byte[]> r = get(c[0]);
            assertThat(r.statusCode()).as("%s", c[0]).isEqualTo(200);
            assertThat(r.headers().firstValue("X-OWC-WAF")).as("%s", c[0]).contains("detected");
            assertThat(r.headers().firstValue("Content-Encoding")).as("%s", c[0]).contains("deflate");
            // detect 模式响应体原样返回（仍压缩）
            assertThat(new String(inflate(r.body(), Boolean.parseBoolean(c[1])), StandardCharsets.UTF_8))
                    .as("%s", c[0]).isEqualTo(LEAK_HTML);
        }
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":950130").contains("\"action\":\"detected\"");
    }

    // ================================================================== 3) XML 请求体扫描

    @Test
    void xmlRequestBodyIsScannedInBlockMode() throws Exception {
        start("""
                { "enabled": true, "mode": "block" }
                """);
        // 元素文本中的 XSS（XML 实体解码后）→ 941160 命中 → 403
        HttpResponse<byte[]> textHit = post("/echo", "application/xml",
                ("<root><msg>" + SCRIPT_PAYLOAD + "</msg></root>").getBytes(StandardCharsets.UTF_8));
        assertThat(textHit.statusCode()).as("XML element text XSS").isEqualTo(403);
        assertThat(textHit.headers().firstValue("X-OWC-WAF")).contains("blocked");

        // 属性值中的 XSS（GHSA-6jp8-c2w2-x7wr 形态；OWC 默认 xmlAttrInspect=true）→ 403
        HttpResponse<byte[]> attrHit = post("/echo", "text/xml; charset=UTF-8",
                ("<root><a probe=\"" + SCRIPT_PAYLOAD + "\"/></root>").getBytes(StandardCharsets.UTF_8));
        assertThat(attrHit.statusCode()).as("XML attribute XSS").isEqualTo(403);

        // 正常 XML 放行
        HttpResponse<byte[]> benign = post("/echo", "application/xml",
                "<root><msg>hello</msg></root>".getBytes(StandardCharsets.UTF_8));
        assertThat(benign.statusCode()).isEqualTo(200);
        assertThat(text(benign)).startsWith("ok-post:");

        // XXE：外部实体指向含 XSS 的本地文件；禁 DTD/外部实体 → 不解析、不泄露 → 不命中、正常 200
        Path secret = tempDir.resolve("secret.txt");
        Files.writeString(secret, "<script>alert(1)</script>", StandardCharsets.UTF_8);
        String xxe = "<?xml version=\"1.0\"?>\n"
                + "<!DOCTYPE root [<!ENTITY xxe SYSTEM \"" + secret.toUri() + "\">]>\n"
                + "<root><msg>&xxe;</msg></root>";
        HttpResponse<byte[]> xxeR = post("/echo", "application/xml", xxe.getBytes(StandardCharsets.UTF_8));
        assertThat(xxeR.statusCode()).as("XXE body must not be resolved into XSS rules").isEqualTo(200);

        // billion laughs（10 层 × 每层 10 次引用）：禁 DOCTYPE + 不展开实体 → 快速放行，不 OOM/不误报
        StringBuilder bomb = new StringBuilder("<?xml version=\"1.0\"?><!DOCTYPE lolz [<!ENTITY lol \"lol\">");
        for (int i = 2; i <= 10; i++) {
            bomb.append("<!ENTITY lol").append(i).append(" \"")
                    .append(("&lol" + (i == 2 ? "" : String.valueOf(i - 1)) + ";").repeat(10)).append("\">");
        }
        bomb.append("]><lolz>&lol10;</lolz>");
        long t0 = System.nanoTime();
        HttpResponse<byte[]> bombR = post("/echo", "application/xml", bomb.toString().getBytes(StandardCharsets.UTF_8));
        assertThat(bombR.statusCode()).as("billion laughs rejected safely (no entity expansion)").isEqualTo(200);
        assertThat((System.nanoTime() - t0) / 1_000_000L).as("billion laughs bounded").isLessThan(3000);
    }

    // ================================================================== 4) TX 门控参数限额 / UTF-8

    @Test
    void crsArgLimitsApplyInBlockMode() throws Exception {
        start("""
                { "enabled": true, "mode": "block", "scanBudgetMs": 2000 }
                """);
        // 920370：值长度 > 400 → 403；恰好 400 放行
        HttpResponse<byte[]> longValue = get("/echo?q=" + "a".repeat(401));
        assertThat(longValue.statusCode()).as("920370 arg value > 400").isEqualTo(403);
        assertThat(longValue.headers().firstValue("X-OWC-WAF")).contains("blocked");
        assertThat(get("/echo?q=" + "a".repeat(400)).statusCode()).as("exactly 400 is allowed").isEqualTo(200);
        // 正常短值放行
        assertThat(get("/echo?q=hello").statusCode()).isEqualTo(200);

        // 920360：参数名长度 > 100 → 403
        HttpResponse<byte[]> longName = get("/echo?" + "n".repeat(101) + "=v");
        assertThat(longName.statusCode()).as("920360 arg name > 100").isEqualTo(403);
        // 920380：参数个数 > 255 → 403
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            if (i > 0) {
                many.append('&');
            }
            many.append('a').append(i).append("=1");
        }
        HttpResponse<byte[]> tooMany = get("/echo?" + many);
        assertThat(tooMany.statusCode()).as("920380 args > 255").isEqualTo(403);
        // 920390（§18.11）：ARGS_COMBINED_SIZE（参数名+值长度之和）> total_arg_length（默认 64000）→ 403。
        // 本用例显式把预算调到 2000ms（与 crsTotalArgLengthCanBeConfigured 一致）：默认 50ms 在慢 runner 上
        // 扫描 256 个参数会先触发 §18.11.A fail-open 边界，掩盖 920380/920390 的结果。
        // 这里用「单参数大值」形态验证默认阈值：q=63999 字符 → 1+63999=64000 恰好不命中 920390
        // （但 920370 值 >400 先命中 → 403）；q=64000 字符 → 64001 → 920390 命中。
        HttpResponse<byte[]> atTotal = post("/echo", "application/x-www-form-urlencoded",
                ("q=" + "x".repeat(63_999)).getBytes(StandardCharsets.UTF_8));
        assertThat(atTotal.statusCode()).as("63999+1=64000 exactly → 920390 not hit (920370 hits)").isEqualTo(403);
        String logAt = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(logAt).contains("\"ruleId\":920370").doesNotContain("\"ruleId\":920390");
        HttpResponse<byte[]> overTotal = post("/echo", "application/x-www-form-urlencoded",
                ("q=" + "x".repeat(64_000)).getBytes(StandardCharsets.UTF_8));
        assertThat(overTotal.statusCode()).as("920390 total arg size > 64000").isEqualTo(403);
        assertThat(overTotal.headers().firstValue("X-OWC-WAF")).contains("blocked");
        String wafLog = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(wafLog).contains("\"ruleId\":920390");
        // 920250 默认关（CRS 默认 crs_validate_utf8_encoding=0）：非法字节解码为 U+FFFD 但不受该规则阻断
        assertThat(get("/echo?q=%FF").statusCode()).as("920250 off by default").isEqualTo(200);
    }

    @Test
    void crsArgLimitsCanBeDisabledByConfig() throws Exception {
        start("""
                { "enabled": true, "mode": "block",
                  "crs": { "maxNumArgs": 0, "argNameLength": 0, "argLength": 0, "totalArgLength": 0,
                           "maxFileSize": 0, "combinedFileSizes": 0 } }
                """);
        // 限额 0 = 不启用（不写 TX，门控规则惰性）→ 超长值 / 超长名 / 256 参数都不被限额规则拦
        assertThat(get("/echo?q=" + "a".repeat(401)).statusCode()).isEqualTo(200);
        assertThat(get("/echo?" + "n".repeat(101) + "=v").statusCode()).isEqualTo(200);
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            if (i > 0) {
                many.append('&');
            }
            many.append('a').append(i).append("=1");
        }
        assertThat(get("/echo?" + many).statusCode()).isEqualTo(200);
        // 单参数 64001 字符（1+64000）→ 总长 >64000：totalArgLength=0 → 920390 惰性；argLength=0 → 920370 也关 → 200
        assertThat(post("/echo", "application/x-www-form-urlencoded",
                ("q=" + "x".repeat(64_000)).getBytes(StandardCharsets.UTF_8)).statusCode())
                .as("920390 dormant when totalArgLength=0").isEqualTo(200);
        // validateUtf8Encoding 默认关（CRS 默认 0）→ 非法字节解码为 U+FFFD 但不被 920250 拦
        assertThat(get("/echo?q=%FF").statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> crs = (Map<String, Object>) server.wafManager().status().get("crs");
        assertThat(crs.get("validateUtf8Encoding")).isEqualTo(false);
        assertThat(((Number) crs.get("totalArgLength")).intValue()).isZero();
        assertThat((List<Integer>) crs.get("activeTxGatedRules")).as("limits disabled → no TX-gated rule active").isEmpty();
    }

    @Test
    void crsTotalArgLengthCanBeConfigured() throws Exception {
        // §18.11：waf.crs.totalArgLength 自定义阈值（其余限额关闭以隔离 920390）
        start("""
                { "enabled": true, "mode": "block", "scanBudgetMs": 2000,
                  "crs": { "totalArgLength": 500, "maxNumArgs": 0, "argNameLength": 0, "argLength": 0,
                           "maxFileSize": 0, "combinedFileSizes": 0 } }
                """);
        // a= + 499 字符 → 1+499 = 500 恰好 → 200；500 字符 → 501 → 403（920390）
        assertThat(post("/echo", "application/x-www-form-urlencoded",
                ("a=" + "x".repeat(499)).getBytes(StandardCharsets.UTF_8)).statusCode())
                .as("exactly 500 allowed").isEqualTo(200);
        HttpResponse<byte[]> over = post("/echo", "application/x-www-form-urlencoded",
                ("a=" + "x".repeat(500)).getBytes(StandardCharsets.UTF_8));
        assertThat(over.statusCode()).as("totalArgLength=500 custom threshold").isEqualTo(403);
        assertThat(over.headers().firstValue("X-OWC-WAF")).contains("blocked");
        // 多参数形态（名字+值合计）：200 参数 × (4 字符名 + 317 字符值) = 64200 > 500 → 403（920390）。
        // 该形态扫描耗时 > 默认 scanBudgetMs=50，故本用例把预算调到 2000（§18.11.A 边界）。
        HttpResponse<byte[]> many = post("/echo", "application/x-www-form-urlencoded",
                formBody(200, 317).getBytes(StandardCharsets.UTF_8));
        assertThat(many.statusCode()).as("200 args combined 64200 > 500").isEqualTo(403);
        assertThat(many.headers().firstValue("X-OWC-WAF")).contains("blocked");
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":920390");
        @SuppressWarnings("unchecked")
        Map<String, Object> crs = (Map<String, Object>) server.wafManager().status().get("crs");
        assertThat(((Number) crs.get("totalArgLength")).intValue()).isEqualTo(500);
        assertThat((List<Integer>) crs.get("activeTxGatedRules")).containsExactly(920390);
    }

    @Test
    void utf8ValidationCanBeEnabledByConfig() throws Exception {
        // validateUtf8Encoding=true → 920250 激活（WARNING 3 分；阈值调到 3 以验证 block 语义）
        start("""
                { "enabled": true, "mode": "block", "anomalyThreshold": 3,
                  "crs": { "validateUtf8Encoding": true } }
                """);
        HttpResponse<byte[]> bad = get("/echo?q=%FF");
        assertThat(bad.statusCode()).as("920250 enabled via waf.crs.validateUtf8Encoding").isEqualTo(403);
        assertThat(bad.headers().firstValue("X-OWC-WAF")).contains("blocked");
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":920250");
        // 合法 UTF-8 中文放行
        assertThat(get("/echo?q=%E5%BC%A0%E4%B8%89").statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> crs = (Map<String, Object>) server.wafManager().status().get("crs");
        assertThat(crs.get("validateUtf8Encoding")).isEqualTo(true);
        assertThat((List<Integer>) crs.get("activeTxGatedRules")).contains(920250);
    }

    // ================================================================== 5) §18.12 FILES* / REQBODY_PROCESSOR（multipart）

    /** 测试用 multipart part：filename==null 表示普通表单字段。 */
    private record MpPart(String name, String filename, byte[] content) {
    }

    private static MpPart mpFile(String name, String filename, String content) {
        return new MpPart(name, filename, content.getBytes(StandardCharsets.UTF_8));
    }

    private static MpPart mpField(String name, String content) {
        return new MpPart(name, null, content.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] multipartBody(String boundary, MpPart... parts) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (MpPart p : parts) {
            bos.writeBytes(("--" + boundary + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String cd = "Content-Disposition: form-data; name=\"" + p.name() + "\"";
            if (p.filename() != null) {
                cd += "; filename=\"" + p.filename() + "\"";
            }
            bos.writeBytes((cd + "\r\n").getBytes(StandardCharsets.UTF_8));
            if (p.filename() != null) {
                bos.writeBytes("Content-Type: application/octet-stream\r\n".getBytes(StandardCharsets.ISO_8859_1));
            }
            bos.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
            bos.writeBytes(p.content());
            bos.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        bos.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return bos.toByteArray();
    }

    @Test
    void crsCombinedFileSizeLimitAppliesToMultipartUploads() throws Exception {
        // §18.12：combinedFileSizes=64（920410 按真实文件内容字节合计判定；普通字段不计入）
        start("""
                { "enabled": true, "mode": "block", "crs": { "combinedFileSizes": 64 } }
                """);
        // 40 + 23 = 63 ≤ 64 → 放行
        byte[] ok = multipartBody("B", mpFile("f1", "a.bin", "a".repeat(40)),
                mpFile("f2", "b.bin", "b".repeat(23)));
        assertThat(post("/echo", "multipart/form-data; boundary=B", ok).statusCode())
                .as("combined files 63 <= 64").isEqualTo(200);
        // 普通字段 400 字节不计入 FILES_COMBINED_SIZE → 仍放行
        byte[] fieldOnly = multipartBody("B", mpFile("f1", "a.bin", "a".repeat(40)),
                mpField("note", "z".repeat(400)));
        assertThat(post("/echo", "multipart/form-data; boundary=B", fieldOnly).statusCode())
                .as("ordinary field not counted in FILES_COMBINED_SIZE").isEqualTo(200);
        // 40 + 25 = 65 > 64 → 920410（CRITICAL 5 → block 403）
        byte[] over = multipartBody("B", mpFile("f1", "a.bin", "a".repeat(40)),
                mpFile("f2", "b.bin", "b".repeat(25)));
        HttpResponse<byte[]> blocked = post("/echo", "multipart/form-data; boundary=B", over);
        assertThat(blocked.statusCode()).as("combined files 65 > 64 → 920410").isEqualTo(403);
        assertThat(blocked.headers().firstValue("X-OWC-WAF")).contains("blocked");
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":920410");
    }

    @Test
    void crsMaxFileSizeGatesMultipartByContentLength() throws Exception {
        // §18.12：maxFileSize=200 → 920400 按 CRS 原语义比较请求 Content-Length（仅 MULTIPART 处理器的请求）
        start("""
                { "enabled": true, "mode": "block",
                  "crs": { "maxFileSize": 200, "combinedFileSizes": 0 } }
                """);
        byte[] small = multipartBody("B", mpFile("file", "note.txt", "hello"));
        assertThat(small.length).as("small multipart CL < 200").isLessThan(200);
        assertThat(post("/echo", "multipart/form-data; boundary=B", small).statusCode())
                .as("small multipart under maxFileSize").isEqualTo(200);
        // 小文件 + 400 字节普通字段 → 整包 Content-Length > 200 → 920400（即使真实文件只有 1 字节）
        byte[] big = multipartBody("B", mpFile("file", "a.txt", "x"), mpField("note", "z".repeat(400)));
        assertThat(big.length).as("multipart CL > 200").isGreaterThan(200);
        HttpResponse<byte[]> blocked = post("/echo", "multipart/form-data; boundary=B", big);
        assertThat(blocked.statusCode()).as("multipart CL > maxFileSize → 920400").isEqualTo(403);
        assertThat(blocked.headers().firstValue("X-OWC-WAF")).contains("blocked");
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":920400");
        // 同样大小但 URLENCODED（REQBODY_PROCESSOR != MULTIPART）→ 不命中 920400 → 放行
        HttpResponse<byte[]> form = post("/echo", "application/x-www-form-urlencoded",
                ("q=" + "a".repeat(300)).getBytes(StandardCharsets.UTF_8));
        assertThat(form.statusCode()).as("urlencoded body > maxFileSize is not MULTIPART → 920400 must not hit")
                .isEqualTo(200);
    }

    @Test
    void crsRestrictedUploadFilenameIsBlockedViaFiles() throws Exception {
        // §18.12：932180 解锁后按 FILES（客户端文件名）匹配 restricted-upload.data
        start("""
                { "enabled": true, "mode": "block" }
                """);
        HttpResponse<byte[]> bad = post("/echo", "multipart/form-data; boundary=B",
                multipartBody("B", mpFile("file", ".htaccess", "x")));
        assertThat(bad.statusCode()).as("restricted upload filename .htaccess → 932180").isEqualTo(403);
        assertThat(bad.headers().firstValue("X-OWC-WAF")).contains("blocked");
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":932180");
        // 正常文件名不误报
        HttpResponse<byte[]> ok = post("/echo", "multipart/form-data; boundary=B",
                multipartBody("B", mpFile("file", "note.txt", "hello")));
        assertThat(ok.statusCode()).as("benign upload note.txt allowed").isEqualTo(200);
    }
}
