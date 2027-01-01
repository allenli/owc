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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestAttributeEvent;
import jakarta.servlet.ServletRequestAttributeListener;
import jakarta.servlet.ServletResponse;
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
 * R7-CONT-01（M11 回归）回归：access log 完成回调必须记录**原始请求 URI + query**
 * （而非 ERROR / ASYNC 派发后改写的错误页/目标 URI）；M11 的最终 status/bytes/duration 仍正确。
 * 同时覆盖 m2（error.method/query_string 属性）、R7-CONT-04（ERROR_* 属性回调 TCCL）、
 * m5（%{Header}o 读响应头）。2026-12-26。
 */
class R7FixAccessLogUriTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path base;

    public static class BoomServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            throw new IllegalStateException("boom-for-access-log");
        }
    }

    public static class ForbiddenServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.sendError(403, "forbidden-for-access-log");
        }
    }

    /** Servlet error page：回显 error.* 属性（不重置状态）。 */
    public static class ErrorEchoServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ERR"
                    + "|dispatch=" + req.getDispatcherType()
                    + "|uri=" + req.getRequestURI()
                    + "|errUri=" + req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI)
                    + "|errStatus=" + req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)
                    + "|errMethod=" + req.getAttribute("jakarta.servlet.error.method")
                    + "|errQuery=" + req.getAttribute("jakarta.servlet.error.query_string"));
        }
    }

    public static class AsyncStartServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ac = req.startAsync(req, resp);
            ac.start(() -> ac.dispatch("/async-target?z=3"));
        }
    }

    public static class AsyncTargetServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ASYNC-TARGET");
        }
    }

    public static class HelloServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("hello");
        }
    }

    public static class HeaderServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setHeader("X-Test-Out", "out-value");
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("hdr");
        }
    }

    /** R7-CONT-04：记录 ERROR_* 属性写入（attributeAdded）时回调线程的 TCCL 简单类名。 */
    public static class ErrorAttrTcclListener implements ServletRequestAttributeListener {
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();

        @Override
        public void attributeAdded(ServletRequestAttributeEvent srae) {
            if (srae.getName() != null && srae.getName().startsWith("jakarta.servlet.error.")) {
                ClassLoader cl = Thread.currentThread().getContextClassLoader();
                ClassLoader app = srae.getServletContext() == null ? null : srae.getServletContext().getClassLoader();
                EVENTS.add(srae.getName() + "|" + (cl == null ? "null" : cl.getClass().getSimpleName())
                        + "|" + (app == null ? "null" : app.getClass().getSimpleName()));
            }
        }

        @Override
        public void attributeRemoved(ServletRequestAttributeEvent srae) {
        }

        @Override
        public void attributeReplaced(ServletRequestAttributeEvent srae) {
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
        base = tempDir.resolve("base-" + System.nanoTime());
        Files.createDirectories(base.resolve("conf"));
        String pattern = "\"%r\" %>s %b %D %U %q %{X-Test-Out}o %{X-Test-In}i";
        String json = "{ \"accessLog\": { \"enabled\": true, \"pattern\": \""
                + pattern.replace("\\", "\\\\").replace("\"", "\\\"") + "\", \"dir\": \"logs\" } }";
        Path conf = base.resolve("conf").resolve("server.json");
        Files.writeString(conf, json, StandardCharsets.UTF_8);
        ErrorAttrTcclListener.EVENTS.clear();
        server = OwcServerBuilder.create().baseDir(base).configFile(conf).port(0)
                .webapp(app -> {
                    app.addServlet("boom", BoomServlet.class).addMapping("/boom");
                    app.addServlet("forbidden", ForbiddenServlet.class).addMapping("/forbidden");
                    app.addServlet("hello", HelloServlet.class).addMapping("/hello");
                    app.addServlet("hdr", HeaderServlet.class).addMapping("/hdr");
                    app.addServlet("err", ErrorEchoServlet.class).addMapping("/err");
                    var async = app.addServlet("async", AsyncStartServlet.class);
                    async.setAsyncSupported(true);
                    async.addMapping("/async-start");
                    var target = app.addServlet("asyncTarget", AsyncTargetServlet.class);
                    target.setAsyncSupported(true);
                    target.addMapping("/async-target");
                    app.addListener(new ErrorAttrTcclListener());
                })
                .context(ctx -> ctx.addErrorPage(500, "/err")
                        .addErrorPage(IllegalStateException.class, "/err")
                        .addErrorPage(404, "/err")
                        .addErrorPage(403, "/err"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String awaitAccessLogContaining(String needle) throws Exception {
        Path log = base.resolve("logs").resolve("access.log");
        long deadline = System.currentTimeMillis() + 5_000;
        String text = "";
        while (System.currentTimeMillis() < deadline) {
            if (Files.isRegularFile(log)) {
                text = Files.readString(log, StandardCharsets.UTF_8);
                if (text.contains(needle)) {
                    return text;
                }
            }
            Thread.sleep(20);
        }
        return text;
    }

    private static String lineContaining(String text, String needle) {
        return text.lines().filter(l -> l.contains(needle)).findFirst().orElse("");
    }

    // ==================================================================
    // R7-CONT-01：异常 + error-page → 日志记原始 URI/query
    // ==================================================================
    @Test
    void exceptionErrorPageLogsOriginalRequestUriAndQuery() throws Exception {
        start();
        HttpResponse<String> r = get("/boom?err=1");
        assertThat(r.statusCode()).as("servlet error-page must keep 500; body=" + r.body()).isEqualTo(500);
        assertThat(r.body()).contains("|dispatch=ERROR")
                .contains("|errUri=/boom")
                .contains("|errMethod=GET")
                .contains("|errQuery=err=1");

        String text = awaitAccessLogContaining("\"GET /boom?err=1 HTTP/1.1\"");
        assertThat(text).as("access log must record original request, not error page URI")
                .contains("\"GET /boom?err=1 HTTP/1.1\" 500")
                .doesNotContain("\"GET /err");
        String line = lineContaining(text, "\"GET /boom?err=1 HTTP/1.1\"");
        assertThat(line).contains(" /boom ").contains(" ?err=1 ").contains(" - ");
        // status/bytes/duration 仍为最终值：error-page 体 "ERR|..." 非 0 字节，且耗时 >= 0
        String[] parts = line.split(" ");
        assertThat(parts.length).isGreaterThanOrEqualTo(9);
        assertThat(parts[3]).as("final status").isEqualTo("500");
        assertThat(Long.parseLong(parts[4])).as("final body bytes").isGreaterThan(0L);
        assertThat(Long.parseLong(parts[5])).as("elapsed micros").isGreaterThanOrEqualTo(0L);

        // R7-CONT-04：ERROR_* 属性写入回调 TCCL = WebappClassLoader
        List<String> tccl = new ArrayList<>(ErrorAttrTcclListener.EVENTS);
        assertThat(tccl).as("ERROR_* attributeAdded events should fire").isNotEmpty();
        assertThat(tccl).allSatisfy(e -> {
            String[] p = e.split("\\|");
            assertThat(p).hasSize(3);
            assertThat(p[1]).as("ERROR_* attribute callback TCCL should equal application classloader")
                    .isEqualTo(p[2]);
        });
    }

    // ==================================================================
    // R7-CONT-01：404 + error-page → 日志记原始 URI/query
    // ==================================================================
    @Test
    void notFoundErrorPageLogsOriginalRequestUriAndQuery() throws Exception {
        start();
        HttpResponse<String> r = get("/does-not-exist?m=2");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(404);
        assertThat(r.body()).contains("|dispatch=ERROR")
                .contains("|errUri=/does-not-exist")
                .contains("|errMethod=GET")
                .contains("|errQuery=m=2");

        String text = awaitAccessLogContaining("\"GET /does-not-exist?m=2 HTTP/1.1\"");
        assertThat(text).contains("\"GET /does-not-exist?m=2 HTTP/1.1\" 404")
                .doesNotContain("\"GET /err");
        assertThat(lineContaining(text, "\"GET /does-not-exist?m=2 HTTP/1.1\""))
                .contains(" /does-not-exist ").contains(" ?m=2 ");
    }

    // ==================================================================
    // R7-CONT-01：sendError(403) + error-page → 原始 URI；m2 属性
    // ==================================================================
    @Test
    void sendErrorErrorPageLogsOriginalUriAndSetsErrorAttributes() throws Exception {
        start();
        HttpResponse<String> r = get("/forbidden?f=3");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(403);
        assertThat(r.body()).contains("|errUri=/forbidden")
                .contains("|errMethod=GET")
                .contains("|errQuery=f=3");

        String text = awaitAccessLogContaining("\"GET /forbidden?f=3 HTTP/1.1\"");
        assertThat(text).contains("\"GET /forbidden?f=3 HTTP/1.1\" 403")
                .doesNotContain("\"GET /err");
        assertThat(lineContaining(text, "\"GET /forbidden?f=3 HTTP/1.1\""))
                .contains(" /forbidden ").contains(" ?f=3 ");
    }

    // ==================================================================
    // R7-CONT-01：AsyncContext.dispatch → 日志记原始入口 URI/query（非 dispatch 目标）
    // ==================================================================
    @Test
    void asyncDispatchLogsOriginalRequestUriAndQuery() throws Exception {
        start();
        HttpResponse<String> r = get("/async-start?w=4");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("ASYNC-TARGET");

        String text = awaitAccessLogContaining("\"GET /async-start?w=4 HTTP/1.1\"");
        assertThat(text).as("async dispatch must not replace logged URI with dispatch target")
                .contains("\"GET /async-start?w=4 HTTP/1.1\" 200")
                .doesNotContain("\"GET /async-target");
        assertThat(lineContaining(text, "\"GET /async-start?w=4 HTTP/1.1\""))
                .contains(" /async-start ").contains(" ?w=4 ");
    }

    // ==================================================================
    // 同步正常请求 + m5：%{Header}o 读响应头 / %{Header}i 读请求头
    // ==================================================================
    @Test
    void syncRequestAndResponseHeaderTokenAreLoggedCorrectly() throws Exception {
        start();
        HttpResponse<String> r = get("/hello?x=1", "X-Test-In", "in-value");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("hello");
        String text = awaitAccessLogContaining("\"GET /hello?x=1 HTTP/1.1\"");
        assertThat(text).contains("\"GET /hello?x=1 HTTP/1.1\" 200 5");
        String line = lineContaining(text, "\"GET /hello?x=1 HTTP/1.1\"");
        assertThat(line).endsWith(" /hello ?x=1 - in-value");

        HttpResponse<String> h = get("/hdr", "X-Test-In", "in-value");
        assertThat(h.statusCode()).isEqualTo(200);
        assertThat(h.headers().firstValue("x-test-out")).contains("out-value");
        String hText = awaitAccessLogContaining("\"GET /hdr HTTP/1.1\"");
        String hLine = lineContaining(hText, "\"GET /hdr HTTP/1.1\"");
        assertThat(hLine).as("%{X-Test-Out}o must read the RESPONSE header, %{X-Test-In}i the request header")
                .endsWith(" /hdr  out-value in-value");
    }

    // ==================================================================
    // R7-CONT-04：部署式（WebappClassLoader）应用的 ERROR_* 属性回调 TCCL
    // ==================================================================
    @Test
    void errorAttributeCallbacksUseWebappClassLoaderInDeployedApp() throws Exception {
        Path b = tempDir.resolve("deployed-" + System.nanoTime());
        Files.createDirectories(b.resolve("conf"));
        Files.createDirectories(b.resolve("apps").resolve("eapp").resolve("WEB-INF"));
        Files.writeString(b.resolve("conf").resolve("server.json"),
                "{ \"accessLog\": { \"enabled\": true, \"pattern\": \"\\\"%r\\\" %>s\", \"dir\": \"logs\" } }",
                StandardCharsets.UTF_8);
        Files.writeString(b.resolve("apps").resolve("eapp").resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <listener><listener-class>com.openweb.owc.tests.R7FixAccessLogUriTest$ErrorAttrTcclListener</listener-class></listener>
                  <servlet><servlet-name>boom</servlet-name><servlet-class>com.openweb.owc.tests.R7FixAccessLogUriTest$BoomServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>boom</servlet-name><url-pattern>/boom</url-pattern></servlet-mapping>
                  <servlet><servlet-name>err</servlet-name><servlet-class>com.openweb.owc.tests.R7FixAccessLogUriTest$ErrorEchoServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>err</servlet-name><url-pattern>/err</url-pattern></servlet-mapping>
                  <error-page><error-code>500</error-code><location>/err</location></error-page>
                </web-app>
                """, StandardCharsets.UTF_8);
        ErrorAttrTcclListener.EVENTS.clear();
        server = OwcServerBuilder.create().baseDir(b).port(0)
                .deploy(b.resolve("apps"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && get("/eapp/boom").statusCode() == 404) {
            Thread.sleep(100);
        }
        ErrorAttrTcclListener.EVENTS.clear();
        HttpResponse<String> r = get("/eapp/boom?d=1");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(500);
        assertThat(r.body()).contains("|errUri=/eapp/boom").contains("|errQuery=d=1");
        List<String> tccl = new ArrayList<>(ErrorAttrTcclListener.EVENTS);
        assertThat(tccl).isNotEmpty();
        assertThat(tccl).allSatisfy(e -> {
            String[] p = e.split("\\|");
            assertThat(p).hasSize(3);
            assertThat(p[1]).as("deployed app ERROR_* attribute callback TCCL should be WebappClassLoader")
                    .isEqualTo("WebappClassLoader").isEqualTo(p[2]);
        });
    }
}
