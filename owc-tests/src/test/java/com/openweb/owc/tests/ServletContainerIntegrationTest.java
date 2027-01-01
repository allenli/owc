package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestAttributeEvent;
import jakarta.servlet.ServletRequestAttributeListener;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionAttributeListener;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;

/**
 * Phase 4 验收：Servlet 6.0 容器端到端行为（真实 HTTP）。
 */
class ServletContainerIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    private void start(Consumer<ApplicationContextImpl> configurer) throws Exception {
        start("", null, configurer);
    }

    private void start(String contextPath, Consumer<com.openweb.owc.container.StandardContext> contextConfigurer,
                       Consumer<ApplicationContextImpl> configurer) throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir).port(0);
        builder.webapp(contextPath, configurer);
        if (contextConfigurer != null) {
            builder.context(contextConfigurer);
        }
        server = builder.start();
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
        }
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String contentType, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", contentType)
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // ==================================================================
    // 1. Servlet 基础 + HttpServlet 方法
    // ==================================================================

    @Test
    void helloWorldAndHttpServletMethods() throws Exception {
        start(ctx -> ctx.addServlet("hello", HelloServlet.class).addMapping("/hello"));

        HttpResponse<String> res = get("/hello");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("Hello, OWC");
        assertThat(res.headers().firstValue("content-type").orElse("")).contains("text/plain");

        // HEAD：无响应体但 Content-Length 正确（HttpServlet.doHead + NoBodyResponse）
        HttpResponse<String> head = http.send(
                HttpRequest.newBuilder(uri("/hello")).timeout(Duration.ofSeconds(10)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.body()).isEmpty();
        assertThat(head.headers().firstValue("content-length")).contains("10");

        // OPTIONS：HttpServlet.doOptions 输出 Allow
        HttpResponse<String> options = http.send(
                HttpRequest.newBuilder(uri("/hello")).timeout(Duration.ofSeconds(10)).method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(options.statusCode()).isEqualTo(200);
        assertThat(options.headers().firstValue("allow")).isPresent();
        assertThat(options.headers().firstValue("allow").get()).contains("GET");
    }

    // ==================================================================
    // 2. 映射优先级与 servletPath/pathInfo
    // ==================================================================

    @Test
    void mappingPriorityAndPathInfo() throws Exception {
        start(ctx -> {
            ctx.addServlet("exact", MappingServlet.class).addMapping("/items/special");
            ctx.addServlet("prefix", MappingServlet.class).addMapping("/items/*");
            ctx.addServlet("ext", MappingServlet.class).addMapping("*.json");
            ctx.addServlet("default", MappingServlet.class).addMapping("/");
            ctx.addServlet("api", MappingServlet.class).addMapping("/api/*");
        });

        HttpResponse<String> exact = get("/items/special");
        assertThat(exact.body()).contains("servlet=exact").contains("sp=/items/special").contains("pi=null")
                .contains("match=EXACT").contains("pattern=/items/special");

        HttpResponse<String> prefix = get("/items/123/detail");
        assertThat(prefix.body()).contains("servlet=prefix").contains("sp=/items").contains("pi=/123/detail")
                .contains("match=PATH");

        HttpResponse<String> ext = get("/data/report.json");
        assertThat(ext.body()).contains("servlet=ext").contains("sp=/data/report.json").contains("pi=null")
                .contains("match=EXTENSION");

        HttpResponse<String> def = get("/no/such/route");
        assertThat(def.body()).contains("servlet=default").contains("match=DEFAULT");

        HttpResponse<String> api = get("/api/v1/users");
        assertThat(api.body()).contains("servlet=api").contains("sp=/api").contains("pi=/v1/users");
    }

    // ==================================================================
    // 3. 参数（查询串 + 表单）与请求体
    // ==================================================================

    @Test
    void queryAndFormParameters() throws Exception {
        start(ctx -> {
            ctx.addServlet("params", ParamsServlet.class).addMapping("/params");
            ctx.addServlet("body", BodyServlet.class).addMapping("/body");
            ctx.addServlet("reader", ReaderServlet.class).addMapping("/reader");
        });

        HttpResponse<String> q = get("/params?x=1&x=2&y=a%20b&z=%E4%B8%AD");
        assertThat(q.body()).contains("x=1").contains("xs=[1, 2]").contains("y=a b").contains("z=中");

        HttpResponse<String> form = post("/params", "application/x-www-form-urlencoded; charset=UTF-8",
                "k=v1&k=v2&cn=%E4%B8%AD%E6%96%87");
        assertThat(form.body()).contains("k=v1").contains("ks=[v1, v2]").contains("cn=中文");

        HttpResponse<String> raw = post("/body", "text/plain; charset=UTF-8", "hello-body-中文");
        assertThat(raw.body()).contains("len=").contains("body=hello-body-中文");

        HttpResponse<String> reader = post("/reader", "text/plain; charset=UTF-8", "via-reader");
        assertThat(reader.body()).isEqualTo("reader:via-reader");
    }

    // ==================================================================
    // 4. 响应状态/头/Cookie/重定向/自定义状态码
    // ==================================================================

    @Test
    void responseStatusHeadersCookiesAndRedirect() throws Exception {
        start(ctx -> {
            ctx.addServlet("meta", MetaServlet.class).addMapping("/meta");
            ctx.addServlet("teapot", TeapotServlet.class).addMapping("/teapot");
            ctx.addServlet("redirect", RedirectServlet.class).addMapping("/redirect");
        });

        HttpResponse<String> res = http.send(HttpRequest.newBuilder(uri("/meta"))
                .header("Cookie", "in=out").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(201);
        assertThat(res.headers().firstValue("x-custom")).contains("v1");
        assertThat(res.headers().allValues("x-multi")).containsExactly("a", "b");
        List<String> setCookies = res.headers().allValues("set-cookie");
        assertThat(setCookies).anyMatch(v -> v.contains("c1=v1") && v.contains("HttpOnly"));
        assertThat(res.body()).isEqualTo("cookie=in=out");

        HttpResponse<String> teapot = get("/teapot");
        assertThat(teapot.statusCode()).isEqualTo(418);
        assertThat(teapot.body()).isEqualTo("teapot");

        HttpResponse<String> redirect = get("/redirect");
        assertThat(redirect.statusCode()).isEqualTo(302);
        // Servlet 6.0 §5.5：sendRedirect 根相对 Location 绝对化为 http://host:port/hello。
        assertThat(redirect.headers().firstValue("location").orElse("")).endsWith("/hello");
    }

    // ==================================================================
    // 5. 错误页（状态码与异常类型）
    // ==================================================================

    @Test
    void errorPagesForStatusAndException() throws Exception {
        start("",
                context -> context
                        .addErrorPage(404, "/err/status")
                        .addErrorPage(IllegalStateException.class, "/err/exception"),
                ctx -> {
                    ctx.addServlet("boom", BoomServlet.class).addMapping("/boom");
                    ctx.addServlet("errStatus", ErrorPageServlet.class).addMapping("/err/status");
                    ctx.addServlet("errException", ErrorPageServlet.class).addMapping("/err/exception");
                });

        HttpResponse<String> notFound = get("/does-not-exist");
        assertThat(notFound.statusCode()).isEqualTo(404);
        assertThat(notFound.body()).contains("error-page:404").contains("/does-not-exist");

        HttpResponse<String> boom = get("/boom");
        assertThat(boom.statusCode()).isEqualTo(500);
        assertThat(boom.body()).contains("error-page:500")
                .contains("exception=java.lang.IllegalStateException");
    }

    @Test
    void unmappedPathWithoutErrorPageReturns404() throws Exception {
        start(ctx -> ctx.addServlet("hello", HelloServlet.class).addMapping("/hello"));
        HttpResponse<String> res = get("/nothing-here");
        assertThat(res.statusCode()).isEqualTo(404);
        assertThat(res.body()).contains("404");
    }

    // ==================================================================
    // 6. Filter 链（顺序 / init-param / dispatcher 类型）
    // ==================================================================

    @Test
    void filterChainOrderAndInitParams() throws Exception {
        start(ctx -> {
            var f1 = ctx.addFilter("f1", FilterA.class);
            f1.setInitParameter("tag", "A");
            f1.addMappingForUrlPatterns(null, false, "/*");
            var f2 = ctx.addFilter("f2", FilterB.class);
            f2.setInitParameter("tag", "B");
            f2.addMappingForUrlPatterns(null, false, "/*");
            ctx.addServlet("hello", HelloServlet.class).addMapping("/hello");
        });

        HttpResponse<String> res = get("/hello");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("[A-in][B-in]Hello, OWC[B-out][A-out]");
    }

    @Test
    void filterDispatcherTypesAreRespected() throws Exception {
        start(ctx -> {
            var forwardOnly = ctx.addFilter("forwardOnly", TagFilter.class);
            forwardOnly.setInitParameter("tag", "FWD");
            forwardOnly.addMappingForUrlPatterns(EnumSet.of(DispatcherType.FORWARD), false, "/to");
            ctx.addServlet("from", FromServlet.class).addMapping("/from");
            ctx.addServlet("to", ToServlet.class).addMapping("/to");
        });

        HttpResponse<String> direct = get("/to");
        assertThat(direct.body()).doesNotContain("[FWD]").contains("to;dispatcher=REQUEST");

        HttpResponse<String> forwarded = get("/from");
        assertThat(forwarded.body()).contains("[FWD]").contains("dispatcher=FORWARD");
    }

    // ==================================================================
    // 7. 监听器（Context / Request / Session / Attribute）
    // ==================================================================

    @Test
    void contextAndRequestListeners() throws Exception {
        CountingContextListener.reset();
        CountingRequestListener.reset();

        start(ctx -> {
            ctx.addListener(new CountingContextListener());
            ctx.addListener(CountingRequestListener.class);
            ctx.addServlet("hello", HelloServlet.class).addMapping("/hello");
        });

        assertThat(CountingContextListener.initialized.get()).isEqualTo(1);

        HttpResponse<String> res = get("/hello");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(CountingRequestListener.initialized.get()).isEqualTo(1);
        assertThat(CountingRequestListener.destroyed.get()).isEqualTo(1);

        server.stop();
        assertThat(CountingContextListener.destroyed.get()).isEqualTo(1);
    }

    @Test
    void requestAttributeListenerReceivesEvents() throws Exception {
        AttrListenerRecorder.recorded.clear();
        start(ctx -> {
            ctx.addListener(new AttrListenerRecorder());
            ctx.addServlet("attr", AttrServlet.class).addMapping("/attr");
        });
        HttpResponse<String> res = get("/attr");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(AttrListenerRecorder.recorded).contains("added:k", "replaced:k", "removed:k");
    }

    // ==================================================================
    // 8. 会话：Cookie 往返 / isNew / 失效 / 轮换 / 监听器
    // ==================================================================

    @Test
    void sessionCookieRoundTripAndInvalidation() throws Exception {
        SessionEventsRecorder.reset();
        start(ctx -> {
            ctx.addListener(new SessionEventsRecorder());
            ctx.addServlet("session", SessionServlet.class).addMapping("/session");
            ctx.addServlet("logout", LogoutServlet.class).addMapping("/logout");
            ctx.addServlet("rotate", RotateSessionServlet.class).addMapping("/rotate");
        });

        HttpResponse<String> first = get("/session");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).contains("count=1").contains("new=true");
        String setCookie = first.headers().allValues("set-cookie").stream()
                .filter(v -> v.startsWith("JSESSIONID=")).findFirst().orElseThrow();
        assertThat(setCookie).contains("HttpOnly").contains("SameSite=Lax");
        String cookiePair = setCookie.split(";", 2)[0];

        HttpResponse<String> second = http.send(HttpRequest.newBuilder(uri("/session")).header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(second.body()).contains("count=2").contains("new=false");

        // 登录/轮换会话 ID：旧 Cookie 失效，新 Cookie 生效
        HttpResponse<String> rotated = http.send(HttpRequest.newBuilder(uri("/rotate")).header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(rotated.statusCode()).isEqualTo(200);
        String newSetCookie = rotated.headers().allValues("set-cookie").stream()
                .filter(v -> v.startsWith("JSESSIONID=")).findFirst().orElseThrow();
        String newCookiePair = newSetCookie.split(";", 2)[0];
        assertThat(newCookiePair).isNotEqualTo(cookiePair);

        HttpResponse<String> oldCookie = http.send(HttpRequest.newBuilder(uri("/session")).header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(oldCookie.body()).contains("new=true"); // 旧会话已失效 → 新会话

        // 显式 invalidate
        HttpResponse<String> logout = http.send(HttpRequest.newBuilder(uri("/logout")).header("Cookie", newCookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(logout.body()).isEqualTo("invalidated");
        assertThat(SessionEventsRecorder.created.get()).isGreaterThanOrEqualTo(2);
        assertThat(SessionEventsRecorder.destroyed.get()).isGreaterThanOrEqualTo(1);
        assertThat(SessionEventsRecorder.attributeEvents).contains("added:count");
    }

    // ==================================================================
    // 9. forward / include
    // ==================================================================

    @Test
    void forwardAndIncludeSemantics() throws Exception {
        start(ctx -> {
            ctx.addServlet("from", FromServlet.class).addMapping("/from");
            ctx.addServlet("to", ToServlet.class).addMapping("/to");
            ctx.addServlet("inc", IncludeServlet.class).addMapping("/inc");
            ctx.addServlet("frag", FragmentServlet.class).addMapping("/frag");
        });

        HttpResponse<String> forward = get("/from");
        assertThat(forward.statusCode()).isEqualTo(200);
        assertThat(forward.body()).contains("dispatcher=FORWARD")
                .contains("fwd.uri=/from").contains("fwd.sp=/from")
                .contains("sp=/to").contains("q=z=9").contains("z=9");

        HttpResponse<String> include = get("/inc");
        assertThat(include.statusCode()).isEqualTo(200);
        assertThat(include.body()).startsWith("before|")
                // Servlet 6.0 §8.3：include 内 getRequestURI() 保持调用方 URI（/inc），目标 URI 见 include.request_uri 属性。
                .contains("frag[inc.uri=/frag;dispatcher=INCLUDE;uri=/inc]")
                .endsWith("|after|after.uri=/inc");
    }

    // ==================================================================
    // 10. AsyncContext：complete / dispatch / timeout
    // ==================================================================

    @Test
    void asyncCompleteFromOtherThread() throws Exception {
        start(ctx -> {
            var reg = ctx.addServlet("async", AsyncServlet.class);
            reg.setAsyncSupported(true);
            reg.addMapping("/async");
        });
        HttpResponse<String> res = get("/async");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("async-done");
    }

    @Test
    void asyncDispatchTargetsAnotherServlet() throws Exception {
        start(ctx -> {
            var ad = ctx.addServlet("asyncDispatch", AsyncDispatchServlet.class);
            ad.setAsyncSupported(true);
            ad.addMapping("/async-dispatch");
            var at = ctx.addServlet("asyncTarget", AsyncTargetServlet.class);
            at.setAsyncSupported(true);
            at.addMapping("/async-target");
        });
        HttpResponse<String> res = get("/async-dispatch");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("async-target;dispatcher=ASYNC");
    }

    @Test
    void asyncTimeoutListenerCanCompleteResponse() throws Exception {
        start(ctx -> {
            var reg = ctx.addServlet("asyncTimeout", AsyncTimeoutServlet.class);
            reg.setAsyncSupported(true);
            reg.addMapping("/async-timeout");
        });
        HttpResponse<String> res = get("/async-timeout");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("timed-out");
    }

    // ==================================================================
    // 11. 欢迎文件 + load-on-startup 生命周期
    // ==================================================================

    @Test
    void welcomeFileAndLoadOnStartupOrder() throws Exception {
        LifecycleRecorder.order.clear();
        start("",
                context -> context.addWelcomeFile("index"),
                ctx -> {
                    var index = ctx.addServlet("index", IndexServlet.class);
                    index.addMapping("/index");
                    index.setLoadOnStartup(2);
                    var first = ctx.addServlet("first", FirstServlet.class);
                    first.addMapping("/first");
                    first.setLoadOnStartup(1);
                });

        assertThat(LifecycleRecorder.order).containsExactly("first:init", "index:init");

        HttpResponse<String> welcome = get("/");
        assertThat(welcome.statusCode()).isEqualTo(200);
        assertThat(welcome.body()).isEqualTo("index-servlet");

        server.stop();
        assertThat(LifecycleRecorder.order).contains("first:destroy", "index:destroy");
    }

    // ==================================================================
    // 12. Context 路径（/app）
    // ==================================================================

    @Test
    void contextPathRoutingAndSessionCookiePath() throws Exception {
        start("/app", null, ctx -> {
            ctx.addServlet("hello", HelloServlet.class).addMapping("/hello");
            ctx.addServlet("ctx", ContextPathServlet.class).addMapping("/ctx");
            ctx.addServlet("session", SessionServlet.class).addMapping("/session");
        });

        HttpResponse<String> inContext = get("/app/hello");
        assertThat(inContext.statusCode()).isEqualTo(200);
        assertThat(inContext.body()).isEqualTo("Hello, OWC");

        HttpResponse<String> ctxInfo = get("/app/ctx");
        assertThat(ctxInfo.body()).contains("contextPath=/app").contains("servletPath=/ctx");

        HttpResponse<String> outside = get("/hello");
        assertThat(outside.statusCode()).isEqualTo(404);

        HttpResponse<String> session = get("/app/session");
        String setCookie = session.headers().allValues("set-cookie").stream()
                .filter(v -> v.startsWith("JSESSIONID=")).findFirst().orElseThrow();
        assertThat(setCookie).contains("Path=/app");
    }

    // ==================================================================
    // 测试用 Servlet / Filter / Listener
    // ==================================================================

    public static class HelloServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("Hello, OWC");
        }
    }

    public static class MappingServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            var mapping = req.getHttpServletMapping();
            PrintWriter w = resp.getWriter();
            w.print("servlet=" + getServletName());
            w.print(";sp=" + req.getServletPath());
            w.print(";pi=" + req.getPathInfo());
            w.print(";uri=" + req.getRequestURI());
            w.print(";ctx=" + req.getContextPath());
            w.print(";match=" + mapping.getMappingMatch());
            w.print(";pattern=" + mapping.getPattern());
            w.print(";name=" + mapping.getServletName());
        }
    }

    public static class ParamsServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("x=" + req.getParameter("x"));
            w.print(";xs=" + java.util.Arrays.toString(req.getParameterValues("x")));
            w.print(";y=" + req.getParameter("y"));
            w.print(";z=" + req.getParameter("z"));
            w.print(";k=" + req.getParameter("k"));
            w.print(";ks=" + java.util.Arrays.toString(req.getParameterValues("k")));
            w.print(";cn=" + req.getParameter("cn"));
            w.print(";keys=" + Collections.list(req.getParameterNames()));
        }
    }

    public static class BodyServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            byte[] bytes = req.getInputStream().readAllBytes();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("len=" + bytes.length + ";body=" + new String(bytes, StandardCharsets.UTF_8));
        }
    }

    public static class ReaderServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            BufferedReader reader = req.getReader();
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[256];
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("reader:" + sb);
        }
    }

    public static class MetaServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setStatus(201);
            resp.setHeader("X-Custom", "v1");
            resp.addHeader("X-Multi", "a");
            resp.addHeader("X-Multi", "b");
            Cookie cookie = new Cookie("c1", "v1");
            cookie.setPath("/");
            cookie.setHttpOnly(true);
            resp.addCookie(cookie);
            resp.setContentType("text/plain;charset=UTF-8");
            String cookieText = "none";
            if (req.getCookies() != null && req.getCookies().length > 0) {
                cookieText = req.getCookies()[0].getName() + "=" + req.getCookies()[0].getValue();
            }
            resp.getWriter().write("cookie=" + cookieText);
        }
    }

    public static class TeapotServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setStatus(418);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("teapot");
        }
    }

    public static class RedirectServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.sendRedirect("/hello");
        }
    }

    public static class BoomServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            throw new IllegalStateException("boom!");
        }
    }

    public static class ErrorPageServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("error-page:" + req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE));
            w.print(";uri=" + req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI));
            Object ex = req.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
            if (ex != null) {
                w.print(";exception=" + ex.getClass().getName());
            }
            w.print(";dispatcher=" + req.getDispatcherType());
        }
    }

    public static class FilterA implements Filter {
        protected String tag = "A";

        @Override
        public void init(FilterConfig filterConfig) {
            String t = filterConfig.getInitParameter("tag");
            if (t != null) {
                tag = t;
            }
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            response.getWriter().write("[" + tag + "-in]");
            chain.doFilter(request, response);
            response.getWriter().write("[" + tag + "-out]");
        }
    }

    public static class FilterB extends FilterA {
        @Override
        public void init(FilterConfig filterConfig) {
            String t = filterConfig.getInitParameter("tag");
            this.tag = t == null ? "B" : t;
        }
    }

    public static class TagFilter implements Filter {
        private String tag = "TAG";

        @Override
        public void init(FilterConfig filterConfig) {
            String t = filterConfig.getInitParameter("tag");
            if (t != null) {
                tag = t;
            }
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            response.getWriter().write("[" + tag + "]");
            chain.doFilter(request, response);
        }
    }

    public static class FromServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            req.getRequestDispatcher("/to?z=9").forward(req, resp);
        }
    }

    public static class ToServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("to;dispatcher=" + req.getDispatcherType());
            w.print(";fwd.uri=" + req.getAttribute(RequestDispatcher.FORWARD_REQUEST_URI));
            w.print(";fwd.sp=" + req.getAttribute(RequestDispatcher.FORWARD_SERVLET_PATH));
            w.print(";sp=" + req.getServletPath());
            w.print(";q=" + req.getQueryString());
            w.print(";z=" + req.getParameter("z"));
        }
    }

    public static class IncludeServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("before|");
            req.getRequestDispatcher("/frag").include(req, resp);
            w.print("|after|after.uri=" + req.getRequestURI());
        }
    }

    public static class FragmentServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().print("frag[inc.uri=" + req.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI)
                    + ";dispatcher=" + req.getDispatcherType() + ";uri=" + req.getRequestURI() + "]");
        }
    }

    public static class SessionServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpSession session = req.getSession();
            Integer count = (Integer) session.getAttribute("count");
            count = count == null ? 1 : count + 1;
            session.setAttribute("count", count);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("count=" + count + ";new=" + session.isNew() + ";id=" + session.getId());
        }
    }

    public static class LogoutServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpSession session = req.getSession(false);
            if (session != null) {
                session.invalidate();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("invalidated");
        }
    }

    public static class RotateSessionServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            req.getSession(true);
            String newId = req.changeSessionId();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("newId=" + newId);
        }
    }

    public static class AsyncServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ctx = req.startAsync();
            ctx.start(() -> {
                try {
                    Thread.sleep(50);
                    resp.getWriter().write("async-done");
                    ctx.complete();
                } catch (Exception e) {
                    ctx.complete();
                }
            });
        }
    }

    public static class AsyncDispatchServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ctx = req.startAsync();
            ctx.start(() -> {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                ctx.dispatch("/async-target");
            });
        }
    }

    public static class AsyncTargetServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("async-target;dispatcher=" + req.getDispatcherType());
        }
    }

    public static class AsyncTimeoutServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ctx = req.startAsync();
            ctx.setTimeout(200);
            ctx.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                }

                @Override
                public void onTimeout(AsyncEvent event) throws IOException {
                    event.getSuppliedResponse().getWriter().write("timed-out");
                    event.getAsyncContext().complete();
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

    public static class IndexServlet extends HttpServlet {
        @Override
        public void init() {
            LifecycleRecorder.order.add(getServletName() + ":init");
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("index-servlet");
        }

        @Override
        public void destroy() {
            LifecycleRecorder.order.add(getServletName() + ":destroy");
        }
    }

    public static class FirstServlet extends HttpServlet {
        @Override
        public void init() {
            LifecycleRecorder.order.add(getServletName() + ":init");
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("first-servlet");
        }

        @Override
        public void destroy() {
            LifecycleRecorder.order.add(getServletName() + ":destroy");
        }
    }

    public static class ContextPathServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("contextPath=" + req.getContextPath() + ";servletPath=" + req.getServletPath()
                    + ";requestURI=" + req.getRequestURI());
        }
    }

    public static class AttrServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            req.setAttribute("k", "v1");
            req.setAttribute("k", "v2");
            req.removeAttribute("k");
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok");
        }
    }

    public static class AttrListenerRecorder implements ServletRequestAttributeListener {
        static final List<String> recorded = new CopyOnWriteArrayList<>();

        @Override
        public void attributeAdded(ServletRequestAttributeEvent event) {
            recorded.add("added:" + event.getName());
        }

        @Override
        public void attributeRemoved(ServletRequestAttributeEvent event) {
            recorded.add("removed:" + event.getName());
        }

        @Override
        public void attributeReplaced(ServletRequestAttributeEvent event) {
            recorded.add("replaced:" + event.getName());
        }
    }

    public static class CountingContextListener implements ServletContextListener {
        static final AtomicInteger initialized = new AtomicInteger();
        static final AtomicInteger destroyed = new AtomicInteger();

        static void reset() {
            initialized.set(0);
            destroyed.set(0);
        }

        @Override
        public void contextInitialized(ServletContextEvent event) {
            initialized.incrementAndGet();
            event.getServletContext().setAttribute("ctx.attr", "set-by-listener");
        }

        @Override
        public void contextDestroyed(ServletContextEvent event) {
            destroyed.incrementAndGet();
        }
    }

    public static class CountingRequestListener implements ServletRequestListener {
        static final AtomicInteger initialized = new AtomicInteger();
        static final AtomicInteger destroyed = new AtomicInteger();

        static void reset() {
            initialized.set(0);
            destroyed.set(0);
        }

        @Override
        public void requestInitialized(ServletRequestEvent event) {
            initialized.incrementAndGet();
            event.getServletRequest().setAttribute("req.attr", "set-by-listener");
        }

        @Override
        public void requestDestroyed(ServletRequestEvent event) {
            destroyed.incrementAndGet();
        }
    }

    public static class SessionEventsRecorder implements HttpSessionListener, HttpSessionAttributeListener {
        static final AtomicInteger created = new AtomicInteger();
        static final AtomicInteger destroyed = new AtomicInteger();
        static final List<String> attributeEvents = new CopyOnWriteArrayList<>();

        static void reset() {
            created.set(0);
            destroyed.set(0);
            attributeEvents.clear();
        }

        @Override
        public void sessionCreated(HttpSessionEvent event) {
            created.incrementAndGet();
        }

        @Override
        public void sessionDestroyed(HttpSessionEvent event) {
            destroyed.incrementAndGet();
        }

        @Override
        public void attributeAdded(HttpSessionBindingEvent event) {
            attributeEvents.add("added:" + event.getName());
        }

        @Override
        public void attributeRemoved(HttpSessionBindingEvent event) {
            attributeEvents.add("removed:" + event.getName());
        }

        @Override
        public void attributeReplaced(HttpSessionBindingEvent event) {
            attributeEvents.add("replaced:" + event.getName());
        }
    }

    static final class LifecycleRecorder {
        static final List<String> order = new CopyOnWriteArrayList<>();
    }
}
