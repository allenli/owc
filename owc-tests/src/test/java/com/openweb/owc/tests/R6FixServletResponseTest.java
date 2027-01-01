package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;

/**
 * R6 严格审查修复回归（r6-fix-servlet）——响应语义：S-02 / S-03 / S-09 / S-10。
 *
 * <ul>
 *   <li><b>S-02</b>：错误页派发重置 writer/stream 互斥标志（stream→writer、writer→stream、异常路径）。</li>
 *   <li><b>S-03</b>：sendError 先 flushWriter 再 body.reset —— Writer 残留不拼入错误体（无错误页场景）。</li>
 *   <li><b>S-09</b>：setContentType("text/html") + setCharacterEncoding("UTF-8") 两种顺序 →
 *       getContentType()/响应头带 {@code ;charset=UTF-8}，writer 写中文正确。</li>
 *   <li><b>S-10</b>：addCookie 输出 Cookie.getAttributes()（SameSite 等），标准属性去重，非法 name/value 拒绝。</li>
 * </ul>
 */
class R6FixServletResponseTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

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

    private void start(Consumer<ApplicationContextImpl> app, Consumer<StandardContext> std) throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir).port(0);
        builder.webapp(app);
        if (std != null) {
            builder.context(std);
        }
        server = builder.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    // ==================================================================
    // S-02 / S-03: error-page dispatch writer/stream reset & body hygiene
    // ==================================================================

    public static class StreamThenErrorServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            ServletOutputStream os = resp.getOutputStream();
            os.write("partial-output".getBytes(StandardCharsets.UTF_8));
            resp.sendError(404, "not here");
        }
    }

    public static class WriterThenErrorServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("partial-writer");
            resp.sendError(404, "not here");
        }
    }

    public static class StreamThenThrowServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getOutputStream().write("partial".getBytes(StandardCharsets.UTF_8));
            throw new IllegalStateException("kaboom");
        }
    }

    public static class ErrorPageWriterServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("CUSTOM-ERROR-WRITER status="
                    + req.getAttribute("jakarta.servlet.error.status_code"));
        }
    }

    public static class ErrorPageStreamServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getOutputStream().write(("CUSTOM-ERROR-STREAM status="
                    + req.getAttribute("jakarta.servlet.error.status_code")).getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void errorPageAfterOutputStreamCanUseWriter() throws Exception {
        start(app -> {
            app.addServlet("s", StreamThenErrorServlet.class).addMapping("/boom");
            app.addServlet("errW", ErrorPageWriterServlet.class).addMapping("/err-writer");
        }, ctx -> ctx.addErrorPage(404, "/err-writer")
                .addErrorPage(IllegalStateException.class, "/err-writer"));
        HttpResponse<String> r = get("/boom");
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).isEqualTo("CUSTOM-ERROR-WRITER status=404");
    }

    @Test
    void errorPageAfterWriterCanUseStream() throws Exception {
        start(app -> {
            app.addServlet("s", WriterThenErrorServlet.class).addMapping("/boom");
            app.addServlet("errS", ErrorPageStreamServlet.class).addMapping("/err-stream");
        }, ctx -> ctx.addErrorPage(404, "/err-stream"));
        HttpResponse<String> r = get("/boom");
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).isEqualTo("CUSTOM-ERROR-STREAM status=404");
    }

    @Test
    void errorPageAfterExceptionWithStreamOpenedCanUseWriter() throws Exception {
        start(app -> {
            app.addServlet("s", StreamThenThrowServlet.class).addMapping("/boom");
            app.addServlet("errW", ErrorPageWriterServlet.class).addMapping("/err-writer");
        }, ctx -> ctx.addErrorPage(500, "/err-writer")
                .addErrorPage(IllegalStateException.class, "/err-writer"));
        HttpResponse<String> r = get("/boom");
        assertThat(r.statusCode()).isEqualTo(500);
        assertThat(r.body()).isEqualTo("CUSTOM-ERROR-WRITER status=500");
    }

    @Test
    void sendErrorDropsBufferedWriterWithoutErrorPage() throws Exception {
        // 无错误页：body 必须精确为错误文本，Writer 缓冲的 partial-writer 不得残留/拼接
        start(app -> app.addServlet("s", WriterThenErrorServlet.class).addMapping("/boom"), null);
        HttpResponse<String> r = get("/boom");
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).isEqualTo("not here");
        assertThat(r.body()).doesNotContain("partial-writer");
    }

    @Test
    void sendErrorDropsPartialStreamWithoutErrorPage() throws Exception {
        start(app -> app.addServlet("s", StreamThenErrorServlet.class).addMapping("/boom"), null);
        HttpResponse<String> r = get("/boom");
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).isEqualTo("not here");
        assertThat(r.body()).doesNotContain("partial-output");
    }

    // ==================================================================
    // S-09: charset in getContentType()/header for both call orders
    // ==================================================================

    public static class CharsetTypeThenEncodingServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/html");
            resp.setCharacterEncoding("UTF-8");
            resp.getWriter().print("ct=[" + resp.getContentType() + "]中文-UTF8");
        }
    }

    public static class CharsetEncodingThenTypeServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setCharacterEncoding("UTF-8");
            resp.setContentType("text/html");
            resp.getWriter().print("ct=[" + resp.getContentType() + "]中文-UTF8");
        }
    }

    @Test
    void contentTypeThenCharacterEncodingAddsCharset() throws Exception {
        start(app -> app.addServlet("ct", CharsetTypeThenEncodingServlet.class).addMapping("/ct"), null);
        HttpResponse<byte[]> r = getBytes("/ct");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse(""))
                .isEqualToIgnoringCase("text/html;charset=UTF-8");
        assertThat(new String(r.body(), StandardCharsets.UTF_8))
                .isEqualTo("ct=[text/html;charset=UTF-8]中文-UTF8");
        assertThat(r.body()).isEqualTo("ct=[text/html;charset=UTF-8]中文-UTF8".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void characterEncodingThenContentTypeAddsCharset() throws Exception {
        start(app -> app.addServlet("ct", CharsetEncodingThenTypeServlet.class).addMapping("/ct"), null);
        HttpResponse<byte[]> r = getBytes("/ct");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse(""))
                .isEqualToIgnoringCase("text/html;charset=UTF-8");
        assertThat(r.body()).isEqualTo("ct=[text/html;charset=UTF-8]中文-UTF8".getBytes(StandardCharsets.UTF_8));
    }

    // ==================================================================
    // S-10: Cookie.setAttribute / SameSite output, dedupe, injection rejection
    // ==================================================================

    public static class CookieAttrServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            Cookie c = new Cookie("pref", "abc");
            c.setPath("/");
            c.setAttribute("SameSite", "Strict");
            c.setAttribute("Priority", "High");
            resp.addCookie(c);
            Cookie c2 = new Cookie("plain", "v");
            c2.setHttpOnly(true);
            resp.addCookie(c2);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("cookie-set");
        }
    }

    @Test
    void addCookieEmitsGenericAttributesSuchAsSameSite() throws Exception {
        start(app -> app.addServlet("c", CookieAttrServlet.class).addMapping("/cookie"), null);
        HttpResponse<String> r = get("/cookie");
        assertThat(r.statusCode()).isEqualTo(200);
        List<String> cookies = r.headers().allValues("set-cookie");
        assertThat(cookies).contains("plain=v; HttpOnly");
        String pref = cookies.stream().filter(c -> c.startsWith("pref=abc")).findFirst().orElseThrow();
        // 标准属性（Path）由 Cookie 专用字段输出；泛型属性 SameSite/Priority 必须出现；标准属性不得重复
        assertThat(pref).startsWith("pref=abc; Path=/;").contains("; SameSite=Strict").contains("; Priority=High");
        assertThat(pref.split("Path=", -1)).as("Path attribute must appear exactly once").hasSize(2);
    }

    public static class CookieInjectionServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String mode = req.getParameter("mode");
            try {
                Cookie c = new Cookie("pref", "abc");
                if ("value".equals(mode)) {
                    c.setValue("abc; Path=/evil");
                } else if ("attrValue".equals(mode)) {
                    c.setAttribute("SameSite", "Strict; Path=/evil");
                } else if ("attrName".equals(mode)) {
                    c.setAttribute("Bad\r\nName", "x");
                }
                resp.addCookie(c);
                resp.getWriter().print("ACCEPTED");
            } catch (IllegalArgumentException e) {
                resp.getWriter().print("REJECTED");
            }
        }
    }

    @Test
    void addCookieRejectsHeaderInjectionInNameValueAndAttributes() throws Exception {
        start(app -> app.addServlet("c", CookieInjectionServlet.class).addMapping("/cookie"), null);
        for (String mode : new String[] {"value", "attrValue", "attrName"}) {
            HttpResponse<String> r = get("/cookie?mode=" + mode);
            assertThat(r.body()).as("mode=" + mode).isEqualTo("REJECTED");
            assertThat(r.headers().allValues("set-cookie")).as("mode=" + mode)
                    .noneMatch(c -> c.contains("evil") || c.contains("Bad") || c.contains("\r") || c.contains("\n"));
        }
    }
}
