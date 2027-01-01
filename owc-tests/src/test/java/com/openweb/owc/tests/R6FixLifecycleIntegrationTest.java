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
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.ServletContainer;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.core.scheduler.DefaultScheduler;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.session.DefaultSessionManager;

/**
 * R6 修复回归（M9/M4/M6/M8/M5）。
 */
class R6FixLifecycleIntegrationTest {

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

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    public static class AsyncServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try {
                AsyncContext ac = req.startAsync();
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().write("ASYNC_ALLOWED");
                ac.complete();
            } catch (IllegalStateException e) {
                resp.sendError(500, "ASYNC_REJECTED: " + e.getMessage());
            }
        }
    }

    public static class NoopFilter implements Filter {
        @Override
        public void init(FilterConfig filterConfig) {
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            chain.doFilter(request, response);
        }

        @Override
        public void destroy() {
        }
    }

    public static class SlowServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        static volatile CountDownLatch ENTERED = new CountDownLatch(1);
        static volatile boolean DESTROYED;
        static volatile long serviceReturnedAt;
        static volatile long destroyAt;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ENTERED.countDown();
            try {
                Thread.sleep(1200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            serviceReturnedAt = System.nanoTime();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("destroyedBeforeServiceReturned=" + DESTROYED);
        }

        @Override
        public void destroy() {
            destroyAt = System.nanoTime();
            DESTROYED = true;
        }
    }

    // ---- M6/M8 listener/TCCL 夹具 ----

    static final List<String> EVENTS = Collections.synchronizedList(new ArrayList<>());

    static String tccl() {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        return cl == null ? "null" : cl.getClass().getSimpleName();
    }

    public abstract static class NamedListener
            implements ServletContextListener, HttpSessionListener, ServletRequestListener {
        abstract String tag();

        private void rec(String ev) {
            EVENTS.add(tag() + "." + ev + ".tccl=" + tccl());
        }

        @Override
        public void contextInitialized(ServletContextEvent sce) {
            rec("ctxInit");
        }

        @Override
        public void contextDestroyed(ServletContextEvent sce) {
            rec("ctxDestroy");
        }

        @Override
        public void sessionCreated(HttpSessionEvent se) {
            rec("sessCreated");
        }

        @Override
        public void sessionDestroyed(HttpSessionEvent se) {
            rec("sessDestroy");
        }

        @Override
        public void requestInitialized(ServletRequestEvent sre) {
            rec("reqInit");
        }

        @Override
        public void requestDestroyed(ServletRequestEvent sre) {
            rec("reqDestroy");
        }
    }

    public static class ListenerA extends NamedListener {
        @Override
        String tag() {
            return "A";
        }
    }

    public static class ListenerB extends NamedListener {
        @Override
        String tag() {
            return "B";
        }
    }

    public static class TcclServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            req.getSession(true).setAttribute("k", "v");
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("tccl=" + tccl());
        }

        @Override
        public void destroy() {
            EVENTS.add("servlet.destroy.tccl=" + tccl());
        }
    }

    // ---- 工具 ----

    private HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url(path)))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private void writeApp(Path base, String name, String webXml) throws Exception {
        Path app = base.resolve("apps").resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
    }

    private void startDeploy(Path base) throws Exception {
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("realm.properties"), "alice=secret,admin\n",
                StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0).deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build()).start();
        http = client();
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get(path).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    private static int indexOf(List<String> events, String key) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).startsWith(key + ".")) {
                return i;
            }
        }
        return -1;
    }

    private static String findTccl(List<String> events, String key) {
        for (String e : events) {
            if (e.startsWith(key + ".") && e.contains(".tccl=")) {
                return e.substring(e.indexOf(".tccl=") + 6);
            }
        }
        return null;
    }

    // ==================================================================
    // M9：asyncSupported 默认 false → startAsync 抛 ISE（500）；显式 true 才允许
    // ==================================================================
    @Test
    void asyncSupportedDefaultFalseRejectsStartAsync() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("m9")).port(0)
                .webapp(ctx -> {
                    // 默认 false（不调 setAsyncSupported）
                    ctx.addServlet("asyncDefault", AsyncServlet.class).addMapping("/async-default");
                    var trueServlet = ctx.addServlet("asyncTrue", AsyncServlet.class);
                    trueServlet.setAsyncSupported(true);
                    trueServlet.addMapping("/async-true");
                    // 默认 false 的 Filter → 目标 Servlet 即使 true 也不支持 async
                    ctx.addFilter("af", NoopFilter.class)
                            .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/filtered-false");
                    var filteredTarget = ctx.addServlet("filteredTarget", AsyncServlet.class);
                    filteredTarget.setAsyncSupported(true);
                    filteredTarget.addMapping("/filtered-false");
                    // 显式 true 的 Filter → 允许
                    var trueFilter = ctx.addFilter("af-true", NoopFilter.class);
                    trueFilter.setAsyncSupported(true);
                    trueFilter.addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/filtered-true");
                    var filteredTarget2 = ctx.addServlet("filteredTarget2", AsyncServlet.class);
                    filteredTarget2.setAsyncSupported(true);
                    filteredTarget2.addMapping("/filtered-true");
                }).start();
        http = client();

        assertThat(get("/async-default").statusCode()).as("默认 async-supported=false 必须抛 ISE").isEqualTo(500);
        HttpResponse<String> ok = get("/async-true");
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).isEqualTo("ASYNC_ALLOWED");
        assertThat(get("/filtered-false").statusCode()).as("默认 false 的 Filter 使整条链不支持 async").isEqualTo(500);
        assertThat(get("/filtered-true").statusCode()).isEqualTo(200);
    }

    // ==================================================================
    // M4：stop 等待在途 service() 完成再 destroy，响应完整
    // ==================================================================
    @Test
    void stopWaitsForInFlightServiceBeforeDestroy() throws Exception {
        SlowServlet.ENTERED = new CountDownLatch(1);
        SlowServlet.DESTROYED = false;
        SlowServlet.serviceReturnedAt = 0L;
        SlowServlet.destroyAt = 0L;
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("m4")).port(0)
                .webapp(ctx -> ctx.addServlet("slow", SlowServlet.class).addMapping("/slow")).start();
        http = client();

        CompletableFuture<HttpResponse<String>> fut = http.sendAsync(
                HttpRequest.newBuilder(URI.create(url("/slow"))).timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(SlowServlet.ENTERED.await(5, TimeUnit.SECONDS)).isTrue();

        long t0 = System.nanoTime();
        server.servletContainer().context("").stop();
        long stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        HttpResponse<String> r = fut.get(10, TimeUnit.SECONDS);

        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body()).contains("destroyedBeforeServiceReturned=false");
        assertThat(SlowServlet.DESTROYED).as("service 返回后应调用 destroy()").isTrue();
        assertThat(SlowServlet.destroyAt - SlowServlet.serviceReturnedAt)
                .as("destroy() 不得早于 service() 返回").isGreaterThanOrEqualTo(0L);
        assertThat(stopMs).as("stop 必须等待 ~1.2s 在途 service").isGreaterThanOrEqualTo(1000L);
    }

    // ==================================================================
    // M6/M8：销毁回调逆序 + sessionDestroyed 先于 contextDestroyed + TCCL=WebappClassLoader
    // ==================================================================
    @Test
    void shutdownOrderAndTcclForCallbacks() throws Exception {
        EVENTS.clear();
        Path base = tempDir.resolve("order");
        writeApp(base, "order", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <listener><listener-class>com.openweb.owc.tests.R6FixLifecycleIntegrationTest$ListenerA</listener-class></listener>
                  <listener><listener-class>com.openweb.owc.tests.R6FixLifecycleIntegrationTest$ListenerB</listener-class></listener>
                  <servlet><servlet-name>p</servlet-name><servlet-class>com.openweb.owc.tests.R6FixLifecycleIntegrationTest$TcclServlet</servlet-class>
                    <load-on-startup>1</load-on-startup></servlet>
                  <servlet-mapping><servlet-name>p</servlet-name><url-pattern>/probe</url-pattern></servlet-mapping>
                </web-app>
                """);
        startDeploy(base);
        awaitDeployed("/order/probe");

        HttpResponse<String> r = get("/order/probe");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("tccl=WebappClassLoader");
        List<String> afterRequest = new ArrayList<>(EVENTS);
        assertThat(findTccl(afterRequest, "A.reqInit")).isEqualTo("WebappClassLoader");
        assertThat(findTccl(afterRequest, "A.reqDestroy")).isEqualTo("WebappClassLoader");
        // requestInitialized 正序；requestDestroyed 逆序
        assertThat(indexOf(afterRequest, "A.reqInit")).isLessThan(indexOf(afterRequest, "B.reqInit"));
        assertThat(indexOf(afterRequest, "B.reqDestroy")).isLessThan(indexOf(afterRequest, "A.reqDestroy"));

        server.deployer().stop("/order");
        List<String> afterStop = new ArrayList<>(EVENTS);
        // 销毁逆序且 sessionDestroyed 先于 contextDestroyed
        assertThat(indexOf(afterStop, "B.sessDestroy")).isGreaterThanOrEqualTo(0);
        assertThat(indexOf(afterStop, "B.sessDestroy")).isLessThan(indexOf(afterStop, "A.sessDestroy"));
        assertThat(indexOf(afterStop, "A.sessDestroy")).isLessThan(indexOf(afterStop, "B.ctxDestroy"));
        assertThat(indexOf(afterStop, "B.ctxDestroy")).isLessThan(indexOf(afterStop, "A.ctxDestroy"));
        assertThat(findTccl(afterStop, "A.sessDestroy")).isEqualTo("WebappClassLoader");
        assertThat(findTccl(afterStop, "A.ctxDestroy")).isEqualTo("WebappClassLoader");
        assertThat(findTccl(afterStop, "servlet.destroy")).isEqualTo("WebappClassLoader");
    }

    // ==================================================================
    // M5 L2：启动失败（listener B 抛）后 destroy 对称清理已初始化 listener + sessionManager
    // ==================================================================
    @Test
    void failedStartCleansInitializedListenersAndSessionManager() throws Exception {
        DefaultScheduler scheduler = new DefaultScheduler(1);
        ServletContainer c = new ServletContainer("", "localhost", scheduler);
        StandardContext ctx = c.context("");
        AtomicInteger aInit = new AtomicInteger();
        AtomicInteger aDestroyed = new AtomicInteger();
        AtomicInteger bDestroyed = new AtomicInteger();
        ctx.servletContext().addListener(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent sce) {
                aInit.incrementAndGet();
            }

            @Override
            public void contextDestroyed(ServletContextEvent sce) {
                aDestroyed.incrementAndGet();
            }
        });
        ctx.servletContext().addListener(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent sce) {
                throw new RuntimeException("second listener fails");
            }

            @Override
            public void contextDestroyed(ServletContextEvent sce) {
                bDestroyed.incrementAndGet();
            }
        });
        try {
            ctx.start();
            throw new AssertionError("start should fail");
        } catch (LifecycleException expected) {
            // expected
        }
        assertThat(aInit.get()).isEqualTo(1);
        // 启动失败时已初始化 listener 应收到 contextDestroyed（对称清理）；未初始化成功的 B 不应收到
        assertThat(aDestroyed.get()).as("startup failure cleanup must call contextDestroyed on A").isEqualTo(1);
        assertThat(bDestroyed.get()).isZero();
        DefaultSessionManager sm = (DefaultSessionManager) ctx.sessionManager();
        assertThat(sm.getState()).as("session manager must not be left STARTED after failed start")
                .isNotEqualTo(LifecycleState.STARTED);
        ctx.destroy();
        assertThat(aDestroyed.get()).as("destroy must not double-notify A").isEqualTo(1);
        assertThat(ctx.getState()).isEqualTo(LifecycleState.DESTROYED);
        assertThat(sm.getState()).isEqualTo(LifecycleState.DESTROYED);
        scheduler.shutdown();
    }

    // ==================================================================
    // M5 L1：兄弟 Context 启动失败回滚；destroy 不留下 STARTED 子树
    // ==================================================================
    @Test
    void siblingRollbackOnStartFailureAndDestroyTree() throws Exception {
        DefaultScheduler scheduler = new DefaultScheduler(1);
        ServletContainer c = new ServletContainer("", "localhost", scheduler);
        AtomicInteger rootDestroyed = new AtomicInteger();
        c.context("").servletContext().addListener(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent sce) {
            }

            @Override
            public void contextDestroyed(ServletContextEvent sce) {
                rootDestroyed.incrementAndGet();
            }
        });
        StandardContext b = c.addContext("/b");
        b.servletContext().addListener(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent sce) {
                throw new RuntimeException("boom");
            }
        });
        try {
            c.start();
            throw new AssertionError("start should fail");
        } catch (LifecycleException expected) {
            // expected
        }
        StandardContext root = c.context("");
        assertThat(root.getState()).as("already-started sibling must be rolled back (STOPPED)").isEqualTo(LifecycleState.STOPPED);
        assertThat(rootDestroyed.get()).as("rollback stop must notify contextDestroyed").isEqualTo(1);
        try {
            c.destroy();
        } catch (LifecycleException ignored) {
            // best effort
        }
        assertThat(root.getState()).isEqualTo(LifecycleState.DESTROYED);
        assertThat(b.getState()).isEqualTo(LifecycleState.DESTROYED);
        scheduler.shutdown();
    }
}
