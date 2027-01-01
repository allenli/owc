package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletMapping;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;

/**
 * R8 C3a 回归：
 * <ul>
 *   <li><b>S-14(b)</b>：ASYNC 派发目标内 {@code isAsyncStarted()==false}、{@code getAsyncContext()} 仍可用；
 *       容器仍等待目标完成、响应完整；{@code jakarta.servlet.async.*} 原始路径属性（m3 ②）且重复派发不被覆盖。</li>
 *   <li><b>m3 ①</b>：async 超时未 complete → 500 error dispatch（app {@code <error-page>500</error-page>} 命中）；
 *       无错误页时给 500 + 默认错误体；onTimeout/onComplete 各一次。</li>
 *   <li><b>S-20</b>：context request/response 字符编码默认生效（reader / urlencoded 参数 / writer 默认编码与
 *       Content-Type charset）；显式请求 charset 优先；urlencoded body 无 charset 默认 ISO-8859-1；
 *       web.xml {@code <request-character-encoding>}/{@code <response-character-encoding>} 解析透传。</li>
 *   <li><b>R8-SERVLET-01</b>：{@code getParameterValues()} 返回副本（修改不回写容器内部参数）。</li>
 * </ul>
 */
class R8FixC3aTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    @BeforeEach
    void setUp() {
        AsyncDispatchStateServlet.reset();
        TimeoutErrorPageServlet.reset();
        TimeoutNoPageServlet.reset();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (server != null) {
                if (server.getState() == LifecycleState.STARTED) {
                    server.stop();
                }
                if (server.getState() != LifecycleState.DESTROYED) {
                    server.destroy();
                }
            }
        } finally {
            server = null;
            http = null;
        }
    }

    private void start(java.util.function.Consumer<ApplicationContextImpl> app,
                       java.util.function.Consumer<com.openweb.owc.container.StandardContext> std) throws Exception {
        OwcServerBuilder b = OwcServerBuilder.create().baseDir(tempDir).port(0);
        b.webapp(app);
        if (std != null) {
            b.context(std);
        }
        server = b.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(String path, String contentType, byte[] body, Charset responseCharset)
            throws Exception {
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        HttpResponse<byte[]> raw = http.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
        String text = new String(raw.body(), responseCharset);
        return new StringResponse(raw, text);
    }

    /** 简单 HttpResponse&lt;String&gt; 包装（保留状态/头，body 按指定 charset 解码）。 */
    private static final class StringResponse implements HttpResponse<String> {
        private final HttpResponse<byte[]> raw;
        private final String body;

        StringResponse(HttpResponse<byte[]> raw, String body) {
            this.raw = raw;
            this.body = body;
        }

        @Override
        public int statusCode() {
            return raw.statusCode();
        }

        @Override
        public HttpRequest request() {
            return raw.request();
        }

        @Override
        public java.util.Optional<HttpResponse<String>> previousResponse() {
            return java.util.Optional.empty();
        }

        @Override
        public java.net.http.HttpHeaders headers() {
            return raw.headers();
        }

        @Override
        public String body() {
            return body;
        }

        @Override
        public java.util.Optional<javax.net.ssl.SSLSession> sslSession() {
            return raw.sslSession();
        }

        @Override
        public URI uri() {
            return raw.uri();
        }

        @Override
        public java.net.http.HttpClient.Version version() {
            return raw.version();
        }
    }

    private static String readAll(java.io.Reader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[1024];
        int n;
        while ((n = reader.read(buf)) >= 0) {
            sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    private static String hex(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            sb.append(String.format("%04x", (int) s.charAt(i)));
        }
        return sb.toString();
    }

    // ==================================================================
    // 1) S-14(b) + m3 ②: ASYNC target state, async.* attributes, container wait
    // ==================================================================

    public static class AsyncDispatchStateServlet extends HttpServlet {
        static volatile AsyncContext AC;
        static final AtomicInteger TARGET_HITS = new AtomicInteger();
        static final List<String> TARGET_FACTS = new CopyOnWriteArrayList<>();

        static void reset() {
            AC = null;
            TARGET_HITS.set(0);
            TARGET_FACTS.clear();
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            if (req.getDispatcherType() == DispatcherType.ASYNC) {
                target(req, resp);
                return;
            }
            AsyncContext ac = req.startAsync();
            AC = ac;
            ac.start(() -> {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ac.dispatch("/dispatch-target?x=1");
                // 第二次 dispatch 会因 ASYNC 周期已结束而抛 ISE；此处仅验证失败不影响已完成的响应。
                try {
                    ac.dispatch("/dispatch-target?x=2");
                    TARGET_FACTS.add("secondDispatch=allowed");
                } catch (IllegalStateException expected) {
                    TARGET_FACTS.add("secondDispatch=ISE");
                }
            });
        }

        private static void target(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            TARGET_HITS.incrementAndGet();
            HttpServletMapping mapping = (HttpServletMapping) req.getAttribute("jakarta.servlet.async.mapping");
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("started=" + req.isAsyncStarted()
                    + ";ctxEnabled=" + (req.getAsyncContext() != null)
                    + ";sameCtx=" + (req.getAsyncContext() == AC)
                    + ";disp=" + req.getDispatcherType()
                    + ";targetUri=" + req.getRequestURI()
                    + ";targetQuery=" + req.getQueryString()
                    + ";asyncUri=" + req.getAttribute("jakarta.servlet.async.request_uri")
                    + ";asyncCtx=" + req.getAttribute("jakarta.servlet.async.context_path")
                    + ";asyncServlet=" + req.getAttribute("jakarta.servlet.async.servlet_path")
                    + ";asyncPathInfo=" + req.getAttribute("jakarta.servlet.async.path_info")
                    + ";asyncQuery=" + req.getAttribute("jakarta.servlet.async.query_string")
                    + ";asyncMapping=" + (mapping == null ? "null"
                            : mapping.getPattern() + "|" + mapping.getMappingMatch() + "|"
                            + mapping.getServletName()));
        }
    }

    @Test
    void asyncDispatchTargetSeesNotAsyncStartedButUsableContextAndContainerStillWaits() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic d = app.addServlet("asyncstate", AsyncDispatchStateServlet.class);
            d.setAsyncSupported(true);
            d.addMapping("/dispatch-start", "/dispatch-target");
        }, null);

        HttpResponse<String> r = get("/dispatch-start?orig=1&a=2");
        assertThat(r.statusCode()).isEqualTo(200);
        // 容器必须等待 ASYNC 目标完成（旧实现若在 pipeline 返回后因 isAsyncStarted=false 提前 commit，body 会丢）
        assertThat(r.body())
                .as("response must be complete (container awaits async completion using pending flag)")
                .isEqualTo("started=false;ctxEnabled=true;sameCtx=true;disp=ASYNC"
                        + ";targetUri=/dispatch-target;targetQuery=x=1"
                        + ";asyncUri=/dispatch-start;asyncCtx=;asyncServlet=/dispatch-start"
                        + ";asyncPathInfo=null;asyncQuery=orig=1&a=2"
                        + ";asyncMapping=/dispatch-start|EXACT|asyncstate");
        assertThat(AsyncDispatchStateServlet.TARGET_HITS.get()).isEqualTo(1);
    }

    // ==================================================================
    // 2) m3 ①: async timeout => 500 error dispatch (app error-page 500)
    // ==================================================================

    public static class TimeoutErrorPageServlet extends HttpServlet {
        static final AtomicInteger ON_TIMEOUT = new AtomicInteger();
        static final AtomicInteger ON_COMPLETE = new AtomicInteger();
        /** 事件顺序：验证 onTimeout → error-page 派发 → onComplete（对齐 Tomcat）。 */
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();

        static void reset() {
            ON_TIMEOUT.set(0);
            ON_COMPLETE.set(0);
            EVENTS.clear();
            TimeoutErrPageTargetServlet.COMPLETE_IN_ERROR_PAGE = false;
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ac = req.startAsync();
            ac.setTimeout(120);
            ac.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                    ON_COMPLETE.incrementAndGet();
                    EVENTS.add("onComplete");
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    ON_TIMEOUT.incrementAndGet();
                    EVENTS.add("onTimeout");
                }

                @Override
                public void onError(AsyncEvent event) {
                }

                @Override
                public void onStartAsync(AsyncEvent event) {
                }
            });
            // 永不 complete：超时后容器必须做 500 error dispatch。
        }
    }

    public static class TimeoutErrPageTargetServlet extends HttpServlet {
        static final List<String> HITS = new CopyOnWriteArrayList<>();
        static volatile boolean COMPLETE_IN_ERROR_PAGE;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            TimeoutErrorPageServlet.EVENTS.add("errorPage");
            String fact = "status=" + req.getAttribute("jakarta.servlet.error.status_code")
                    + ";uri=" + req.getAttribute("jakarta.servlet.error.request_uri")
                    + ";method=" + req.getAttribute("jakarta.servlet.error.method")
                    + ";qs=" + req.getAttribute("jakarta.servlet.error.query_string")
                    + ";servlet=" + req.getAttribute("jakarta.servlet.error.servlet_name")
                    + ";disp=" + req.getDispatcherType();
            HITS.add(fact);
            if (COMPLETE_IN_ERROR_PAGE) {
                // 规范：错误页可调用 AsyncContext.complete()；容器不再额外 complete。
                try {
                    TimeoutErrorPageServlet.EVENTS.add("completeInErrorPage");
                    req.getAsyncContext().complete();
                } catch (RuntimeException e) {
                    TimeoutErrorPageServlet.EVENTS.add("completeFailed:" + e);
                }
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("CUSTOM-TIMEOUT-500|" + fact);
        }
    }

    @Test
    void asyncTimeoutPerforms500ErrorPageDispatch() throws Exception {
        TimeoutErrPageTargetServlet.HITS.clear();
        start(app -> {
            ServletRegistration.Dynamic t = app.addServlet("timeout", TimeoutErrorPageServlet.class);
            t.setAsyncSupported(true);
            t.addMapping("/timeout");
            app.addServlet("timeoutErr", TimeoutErrPageTargetServlet.class).addMapping("/timeout-err");
        }, std -> std.addErrorPage(500, "/timeout-err"));

        long t0 = System.nanoTime();
        HttpResponse<String> r = get("/timeout?q=9");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertThat(r.statusCode()).as("async timeout must perform 500 error dispatch (body=" + r.body() + ")")
                .isEqualTo(500);
        assertThat(r.body())
                .as("m3: <error-page><error-code>500</error-code> must be dispatched with error.* attributes")
                .isEqualTo("CUSTOM-TIMEOUT-500|status=500;uri=/timeout;method=GET;qs=q=9"
                        + ";servlet=timeout;disp=ERROR");
        assertThat(TimeoutErrPageTargetServlet.HITS).hasSize(1);
        assertThat(TimeoutErrorPageServlet.ON_TIMEOUT.get()).isEqualTo(1);
        assertThat(TimeoutErrorPageServlet.ON_COMPLETE.get()).isEqualTo(1);
        assertThat(TimeoutErrorPageServlet.EVENTS)
                .as("m3 order: onTimeout → error-page dispatch → onComplete")
                .containsExactly("onTimeout", "errorPage", "onComplete");
        assertThat(elapsedMs).as("timeout callback should fire promptly (~120ms)").isLessThan(3000);
    }

    @Test
    void asyncTimeoutErrorPageCanCompleteAsyncContextAndOnCompleteFiresOnce() throws Exception {
        TimeoutErrPageTargetServlet.COMPLETE_IN_ERROR_PAGE = true;
        try {
            start(app -> {
                ServletRegistration.Dynamic t = app.addServlet("timeout", TimeoutErrorPageServlet.class);
                t.setAsyncSupported(true);
                t.addMapping("/timeout");
                app.addServlet("timeoutErr", TimeoutErrPageTargetServlet.class).addMapping("/timeout-err");
            }, std -> std.addErrorPage(500, "/timeout-err"));

            HttpResponse<String> r = get("/timeout");
            assertThat(r.statusCode()).isEqualTo(500);
            assertThat(r.body()).contains("CUSTOM-TIMEOUT-500");
            assertThat(TimeoutErrorPageServlet.ON_TIMEOUT.get()).isEqualTo(1);
            assertThat(TimeoutErrorPageServlet.ON_COMPLETE.get()).isEqualTo(1);
            assertThat(TimeoutErrorPageServlet.EVENTS)
                    .as("error page calling complete() must be legal during timeout error dispatch")
                    .containsExactly("onTimeout", "errorPage", "completeInErrorPage", "onComplete");
        } finally {
            TimeoutErrPageTargetServlet.COMPLETE_IN_ERROR_PAGE = false;
        }
    }

    public static class TimeoutNoPageServlet extends HttpServlet {
        static final AtomicInteger ON_TIMEOUT = new AtomicInteger();
        static final AtomicInteger ON_COMPLETE = new AtomicInteger();

        static void reset() {
            ON_TIMEOUT.set(0);
            ON_COMPLETE.set(0);
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ac = req.startAsync();
            ac.setTimeout(100);
            ac.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                    ON_COMPLETE.incrementAndGet();
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    ON_TIMEOUT.incrementAndGet();
                }

                @Override
                public void onError(AsyncEvent event) {
                }

                @Override
                public void onStartAsync(AsyncEvent event) {
                }
            });
        }
    }

    @Test
    void asyncTimeoutWithoutErrorPageStill500WithDefaultBody() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic t = app.addServlet("timeout-nopage", TimeoutNoPageServlet.class);
            t.setAsyncSupported(true);
            t.addMapping("/timeout-nopage");
        }, null);
        HttpResponse<String> r = get("/timeout-nopage");
        assertThat(r.statusCode()).isEqualTo(500);
        assertThat(r.body()).as("500 default error body should not be empty").contains("500");
        assertThat(TimeoutNoPageServlet.ON_TIMEOUT.get()).isEqualTo(1);
        assertThat(TimeoutNoPageServlet.ON_COMPLETE.get()).isEqualTo(1);
    }

    // ==================================================================
    // 3) S-20: context request/response character encoding
    // ==================================================================

    public static class CharsetServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            if ("/regenc".equals(req.getPathInfo())) {
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().print("req=" + req.getServletContext().getRequestCharacterEncoding()
                        + ";resp=" + req.getServletContext().getResponseCharacterEncoding());
                return;
            }
            if ("/query".equals(req.getPathInfo())) {
                // query string 解码不受 request charset 影响（对齐 Tomcat URIEncoding 默认 UTF-8）。
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().print("q=" + hex(req.getParameter("q")));
                return;
            }
            // 故意不带 charset：writer 应使用 context response-character-encoding（未配置则 ISO-8859-1）。
            resp.setContentType("text/plain");
            resp.getWriter().print("enc=" + resp.getCharacterEncoding()
                    + ";ct=" + resp.getContentType() + ";body=中文");
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String path = req.getPathInfo();
            if ("/reader".equals(path)) {
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().print("reqEnc=" + req.getCharacterEncoding() + ";reader="
                        + hex(readAll(req.getReader())));
                return;
            }
            if ("/params".equals(path)) {
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().print("reqEnc=" + req.getCharacterEncoding() + ";p="
                        + hex(req.getParameter("p")));
                return;
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("reqEnc=" + req.getCharacterEncoding() + ";p="
                    + hex(req.getParameter("p")));
        }
    }

    private static final String CONTENT_TYPE_NO_CHARSET = "application/x-www-form-urlencoded";

    @Test
    void contextCharacterEncodingsApplyToReaderParametersAndWriter() throws Exception {
        start(app -> {
            app.setRequestCharacterEncoding("UTF-8");
            app.setResponseCharacterEncoding("UTF-8");
            ServletRegistration.Dynamic d = app.addServlet("charset", CharsetServlet.class);
            d.addMapping("/charset/*");
        }, null);

        // context getter 透传
        HttpResponse<String> enc = get("/charset/regenc");
        assertThat(enc.statusCode()).isEqualTo(200);
        assertThat(enc.body()).isEqualTo("req=UTF-8;resp=UTF-8");

        // reader: raw UTF-8 bytes, no charset in Content-Type → context request encoding UTF-8
        byte[] raw = "中文".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> reader = post("/charset/reader", "text/plain", raw, StandardCharsets.UTF_8);
        assertThat(reader.statusCode()).isEqualTo(200);
        assertThat(reader.body()).isEqualTo("reqEnc=UTF-8;reader=" + hex("中文"));

        // urlencoded parameters: body without charset uses context request encoding UTF-8
        String encoded = "p=%E4%B8%AD%E6%96%87";
        HttpResponse<String> params = post("/charset/params", CONTENT_TYPE_NO_CHARSET,
                encoded.getBytes(StandardCharsets.US_ASCII), StandardCharsets.UTF_8);
        assertThat(params.statusCode()).isEqualTo(200);
        assertThat(params.body()).isEqualTo("reqEnc=UTF-8;p=" + hex("中文"));

        // writer default charset = context response encoding; Content-Type carries charset (setContentType was
        // called without charset).
        HttpResponse<byte[]> w = getBytes("/charset/writer");
        assertThat(w.statusCode()).isEqualTo(200);
        assertThat(w.headers().firstValue("content-type").orElse(""))
                .isEqualTo("text/plain;charset=UTF-8");
        assertThat(new String(w.body(), StandardCharsets.UTF_8))
                .isEqualTo("enc=UTF-8;ct=text/plain;charset=UTF-8;body=中文");
    }

    @Test
    void contextRequestEncodingGbkAndExplicitHeaderCharsetOverride() throws Exception {
        Charset gbk = Charset.forName("GBK");
        start(app -> {
            app.setRequestCharacterEncoding("GBK");
            ServletRegistration.Dynamic d = app.addServlet("charset", CharsetServlet.class);
            d.addMapping("/charset/*");
        }, null);
        // reader: GBK bytes, no charset → context default GBK
        HttpResponse<String> r = post("/charset/reader", "text/plain", "中文".getBytes(gbk),
                StandardCharsets.UTF_8);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("reqEnc=GBK;reader=" + hex("中文"));

        // urlencoded: GBK bytes → context default GBK
        HttpResponse<String> p = post("/charset/params", CONTENT_TYPE_NO_CHARSET,
                "p=%D6%D0%CE%C4".getBytes(StandardCharsets.US_ASCII), StandardCharsets.UTF_8);
        assertThat(p.statusCode()).isEqualTo(200);
        assertThat(p.body()).isEqualTo("reqEnc=GBK;p=" + hex("中文"));

        // explicit request charset in Content-Type overrides context default
        HttpResponse<String> explicit = post("/charset/reader", "text/plain; charset=UTF-8",
                "中文".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        assertThat(explicit.statusCode()).isEqualTo(200);
        assertThat(explicit.body()).isEqualTo("reqEnc=UTF-8;reader=" + hex("中文"));

        // query string stays UTF-8 (Tomcat URIEncoding default) even though context request charset is GBK
        HttpResponse<String> q = get("/charset/query?q=%E4%B8%AD");
        assertThat(q.statusCode()).isEqualTo(200);
        assertThat(q.body()).as("query string is decoded with UTF-8, independent of request charset")
                .isEqualTo("q=" + hex("中"));
    }

    @Test
    void urlencodedBodyWithoutCharsetDefaultsToIso88591() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic d = app.addServlet("charset", CharsetServlet.class);
            d.addMapping("/charset/*");
        }, null);
        // %C3%A9 are UTF-8 bytes for é; default form encoding ISO-8859-1 yields "Ã©" (U+00C3 U+00A9).
        HttpResponse<String> r = post("/charset/params", CONTENT_TYPE_NO_CHARSET,
                "p=%C3%A9".getBytes(StandardCharsets.US_ASCII), StandardCharsets.UTF_8);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .as("S-20: urlencoded body without charset must default to ISO-8859-1 (Tomcat behavior)")
                .isEqualTo("reqEnc=null;p=" + hex("Ã©"));

        // explicit charset still wins (UTF-8 → é)
        HttpResponse<String> utf8 = post("/charset/params", CONTENT_TYPE_NO_CHARSET + "; charset=UTF-8",
                "p=%C3%A9".getBytes(StandardCharsets.US_ASCII), StandardCharsets.UTF_8);
        assertThat(utf8.statusCode()).isEqualTo(200);
        assertThat(utf8.body()).isEqualTo("reqEnc=UTF-8;p=" + hex("é"));
    }

    // ==================================================================
    // 4) S-20: web.xml <request-character-encoding>/<response-character-encoding>
    // ==================================================================

    @Test
    void webXmlCharacterEncodingElementsAreParsedAndApplied() throws Exception {
        Path b = tempDir.resolve("webxmlenc-" + System.nanoTime());
        Files.createDirectories(b.resolve("conf"));
        Files.createDirectories(b.resolve("apps").resolve("wenc").resolve("WEB-INF"));
        Files.writeString(b.resolve("apps").resolve("wenc").resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <request-character-encoding>UTF-8</request-character-encoding>
                  <response-character-encoding>UTF-8</response-character-encoding>
                  <servlet><servlet-name>charset</servlet-name>
                    <servlet-class>com.openweb.owc.tests.R8FixC3aTest$CharsetServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>charset</servlet-name><url-pattern>/charset/*</url-pattern></servlet-mapping>
                </web-app>
                """, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(b).port(0).deploy(b.resolve("apps")).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 10_000;
        HttpResponse<String> reg = null;
        while (System.currentTimeMillis() < deadline) {
            reg = get("/wenc/charset/regenc");
            if (reg.statusCode() == 200) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(reg).isNotNull();
        assertThat(reg.statusCode()).as("deployed webapp should become reachable").isEqualTo(200);
        assertThat(reg.body()).as("web.xml character encoding elements must reach ServletContext")
                .isEqualTo("req=UTF-8;resp=UTF-8");

        // form body without charset → context request encoding UTF-8 from web.xml
        HttpResponse<String> p = post("/wenc/charset/params", CONTENT_TYPE_NO_CHARSET,
                "p=%E4%B8%AD%E6%96%87".getBytes(StandardCharsets.US_ASCII), StandardCharsets.UTF_8);
        assertThat(p.statusCode()).isEqualTo(200);
        assertThat(p.body()).isEqualTo("reqEnc=UTF-8;p=" + hex("中文"));

        // writer default charset from web.xml response-character-encoding
        HttpResponse<byte[]> w = getBytes("/wenc/charset/writer");
        assertThat(w.statusCode()).isEqualTo(200);
        assertThat(w.headers().firstValue("content-type").orElse(""))
                .isEqualTo("text/plain;charset=UTF-8");
        assertThat(new String(w.body(), StandardCharsets.UTF_8))
                .isEqualTo("enc=UTF-8;ct=text/plain;charset=UTF-8;body=中文");
    }

    // ==================================================================
    // 5) R8-SERVLET-01: getParameterValues returns a defensive copy
    // ==================================================================

    public static class ParamValuesServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            String[] first = req.getParameterValues("a");
            String before = req.getParameter("a");
            if (first != null) {
                first[0] = "MUTATED";
            }
            String after = req.getParameter("a");
            String[] second = req.getParameterValues("a");
            String mapVal = req.getParameterMap().get("a")[0];
            String missing = String.valueOf(req.getParameterValues("missing"));
            String secondMut = second[0];
            if (second.length > 1) {
                second[1] = "MUTATED2";
            }
            String[] third = req.getParameterValues("a");
            resp.getWriter().print("before=" + before + ";after=" + after
                    + ";second=" + secondMut + ";mapVal=" + mapVal
                    + ";third0=" + third[0] + ";third1=" + (third.length > 1 ? third[1] : "-")
                    + ";sameArray=" + (first == second)
                    + ";missing=" + missing);
        }
    }

    @Test
    void getParameterValuesReturnsDefensiveCopy() throws Exception {
        start(app -> app.addServlet("pv", ParamValuesServlet.class).addMapping("/pv"), null);
        HttpResponse<String> r = get("/pv?a=orig&a=two");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .as("R8-SERVLET-01: mutating the returned array must not change container parameters")
                .isEqualTo("before=orig;after=orig;second=orig;mapVal=orig"
                        + ";third0=orig;third1=two;sameArray=false;missing=null");
    }

    // ==================================================================
    // 6) S-22: Cookie header quotes / quoted semicolons
    // ==================================================================

    public static class CookieEchoServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            StringBuilder sb = new StringBuilder();
            jakarta.servlet.http.Cookie[] cs = req.getCookies();
            if (cs != null) {
                for (jakarta.servlet.http.Cookie c : cs) {
                    sb.append(c.getName()).append('=').append(c.getValue()).append(';');
                }
            }
            resp.getWriter().print(sb.toString());
        }
    }

    @Test
    void cookieHeaderQuotesAreStrippedAndQuotedSemicolonIsNotSplit() throws Exception {
        start(app -> app.addServlet("cookies", CookieEchoServlet.class).addMapping("/cookies"), null);
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/cookies"))
                .timeout(Duration.ofSeconds(20))
                .header("Cookie", "a=plain; b=\"quoted-value\"; c=\"x;y\"")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .as("S-22: outer quotes stripped; semicolon inside quotes must not split the cookie")
                .isEqualTo("a=plain;b=quoted-value;c=x;y;");
    }
}
