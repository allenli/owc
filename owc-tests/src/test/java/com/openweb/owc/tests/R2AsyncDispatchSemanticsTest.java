package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.GenericServlet;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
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
 * R2 async 回归（TCK Servlet 6.0 async-dispatch-sync / async-wrapper / async-state 三簇）：
 * <ul>
 *   <li>AsyncContext.dispatch() 只调度、不调用线程内同步执行目标：service 的 "dispatch return" 先于目标输出，
 *       目标运行在容器 async 线程（owc-async-*）而非 service 线程；容器等待目标完成后才提交响应；</li>
 *   <li>dispatch() 后同一 AsyncContext 再次 dispatch() / 同一 service 线程再次 startAsync() 抛 ISE；</li>
 *   <li>ASYNC 派发目标内可见 isAsyncStarted=false / DispatcherType=ASYNC，且允许重新 startAsync + dispatch
 *       （TCK startAsyncAgainTest*）；</li>
 *   <li>同线程 complete() 后、service 返回容器前 isAsyncStarted() 仍为 true（TCK asyncStartedTest3）；</li>
 *   <li>泛型 ServletRequestWrapper 的 startAsync/dispatch 与 forward（TCK servletrequestwrapper30）。</li>
 * </ul>
 */
class R2AsyncDispatchSemanticsTest {

    @TempDir
    java.nio.file.Path tempDir;

    private OwcServer server;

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

    private void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(app -> {
                    ServletRegistration.Dynamic order = app.addServlet("order", OrderServlet.class);
                    order.setAsyncSupported(true);
                    order.addMapping("/order", "/order-target");
                    ServletRegistration.Dynamic restart = app.addServlet("restart", RestartServlet.class);
                    restart.setAsyncSupported(true);
                    restart.addMapping("/restart", "/restart-t1", "/restart-t2");
                    ServletRegistration.Dynamic wrapper = app.addServlet("wrapper", WrapperAsyncServlet.class);
                    wrapper.setAsyncSupported(true);
                    wrapper.addMapping("/wrapper", "/wrapper-target");
                    ServletRegistration.Dynamic wf = app.addServlet("wf", WrapperForwardServlet.class);
                    wf.setAsyncSupported(true);
                    wf.addMapping("/wf", "/wf-target");
                    ServletRegistration.Dynamic complete = app.addServlet("complete", CompleteStateServlet.class);
                    complete.setAsyncSupported(true);
                    complete.addMapping("/complete");
                    ServletRegistration.Dynamic src = app.addServlet("src", ForwardSourceServlet.class);
                    src.setAsyncSupported(true);
                    src.addMapping("/src", "/dst");
                    app.addFilter("noasync", NoAsyncFilter.class)
                            .addMappingForUrlPatterns(null, false, "/src");
                })
                .start();
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    // ---------------- 1) dispatch runs after service returns, on async thread ----------------

    public static class OrderServlet extends HttpServlet {
        static final AtomicReference<String> SERVICE_THREAD = new AtomicReference<>();
        static final AtomicReference<String> TARGET_THREAD = new AtomicReference<>();
        static final AtomicReference<String> TARGET_RETURN = new AtomicReference<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            if (req.getDispatcherType() == DispatcherType.ASYNC) {
                TARGET_THREAD.set(Thread.currentThread().getName());
                resp.getWriter().print("target:started=" + req.isAsyncStarted()
                        + ";disp=" + req.getDispatcherType() + ";");
                return;
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("before;");
            SERVICE_THREAD.set(Thread.currentThread().getName());
            AsyncContext ac = req.startAsync();
            resp.getWriter().print("isStartedAfterStart=" + req.isAsyncStarted() + ";");
            ac.dispatch();
            resp.getWriter().print("return;");
            try {
                ac.dispatch();
                resp.getWriter().print("secondDispatch=allowed;");
            } catch (IllegalStateException expected) {
                resp.getWriter().print("secondDispatch=ISE;");
            }
            try {
                req.startAsync();
                resp.getWriter().print("restartInService=allowed;");
            } catch (IllegalStateException expected) {
                resp.getWriter().print("restartInService=ISE;");
            }
            TARGET_RETURN.set(resp.getWriter().toString());
        }
    }

    @Test
    void dispatchReturnsBeforeTargetRunsOnAsyncExecutorThread() throws Exception {
        OrderServlet.SERVICE_THREAD.set(null);
        OrderServlet.TARGET_THREAD.set(null);
        start();
        HttpResponse<String> r = get("/order?x=1");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body())
                .as("'dispatch return' must precede target output; target must see ASYNC/isAsyncStarted=false")
                .contains("before;isStartedAfterStart=true;return;secondDispatch=ISE;restartInService=ISE;")
                .contains("target:started=false;disp=ASYNC;");
        assertThat(r.body().indexOf("return;")).isLessThan(r.body().indexOf("target:"));
        assertThat(OrderServlet.SERVICE_THREAD.get()).isNotNull();
        assertThat(OrderServlet.TARGET_THREAD.get())
                .as("dispatch target must run on the container async executor, not the service thread")
                .isNotNull().isNotEqualTo(OrderServlet.SERVICE_THREAD.get())
                .startsWith("owc-async-");
    }

    // ---------------- 2) restart inside ASYNC target (startAsyncAgainTest*) ----------------

    public static class RestartServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String where = (String) req.getAttribute("WHERE");
            resp.setContentType("text/plain;charset=UTF-8");
            if ("T1".equals(where)) {
                resp.getWriter().print("t1:started=" + req.isAsyncStarted()
                        + ";disp=" + req.getDispatcherType() + ";");
                AsyncContext ac2 = req.startAsync();
                req.setAttribute("WHERE", "T2");
                ac2.dispatch("/restart-t2");
                resp.getWriter().print("t1-return;");
                try {
                    req.startAsync();
                    resp.getWriter().print("t1-secondStart=allowed;");
                } catch (IllegalStateException expected) {
                    resp.getWriter().print("t1-secondStart=ISE;");
                }
            } else if ("T2".equals(where)) {
                resp.getWriter().print("t2:started=" + req.isAsyncStarted()
                        + ";disp=" + req.getDispatcherType() + ";");
            } else {
                resp.getWriter().print("root;");
                AsyncContext ac = req.startAsync();
                req.setAttribute("WHERE", "T1");
                ac.dispatch("/restart-t1");
                resp.getWriter().print("root-return;");
            }
        }
    }

    @Test
    void asyncTargetCanStartAsyncAndDispatchAgain() throws Exception {
        start();
        HttpResponse<String> r = get("/restart");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body())
                .as("second startAsync inside ASYNC target is legal; second dispatch also async/ordered")
                .isEqualTo("root;root-return;t1:started=false;disp=ASYNC;"
                        + "t1-return;t1-secondStart=ISE;t2:started=false;disp=ASYNC;");
    }

    // ---------------- 3) generic ServletRequestWrapper startAsync/dispatch + forward ----------------

    public static class WrapperAsyncServlet extends GenericServlet {
        private static final long serialVersionUID = 1L;

        @Override
        public void service(ServletRequest req, ServletResponse resp) throws IOException {
            if (req.getDispatcherType() == DispatcherType.ASYNC) {
                resp.getWriter().print("target:disp=" + req.getDispatcherType()
                        + ";started=" + req.isAsyncStarted()
                        + ";wrapped=" + (req instanceof ServletRequestWrapper) + ";");
                return;
            }
            resp.setContentType("text/plain;charset=UTF-8");
            ServletRequest wrapper = new ServletRequestWrapper(req);
            AsyncContext ac = wrapper.startAsync(wrapper, resp);
            resp.getWriter().print("before;");
            ac.dispatch("/wrapper-target");
            resp.getWriter().print("return;");
            try {
                wrapper.startAsync();
                resp.getWriter().print("secondStart=allowed;");
            } catch (IllegalStateException expected) {
                resp.getWriter().print("secondStart=ISE;");
            }
        }
    }

    public static class WrapperForwardServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try {
                ServletRequest wrapper = new ServletRequestWrapper(req);
                RequestDispatcher rd = req.getRequestDispatcher("/wf-target");
                rd.forward(wrapper, new jakarta.servlet.ServletResponseWrapper(resp));
            } catch (ServletException e) {
                throw new IOException(e);
            }
        }
    }

    public static class WrapperForwardTarget extends GenericServlet {
        private static final long serialVersionUID = 1L;

        @Override
        public void service(ServletRequest req, ServletResponse resp) throws IOException {
            resp.getWriter().print("wf-target:disp=" + req.getDispatcherType() + ";");
        }
    }

    @Test
    void genericServletRequestWrapperSupportsStartAsyncDispatchAndForward() throws Exception {
        server = null;
        start();
        HttpResponse<String> r = get("/wrapper");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body())
                .as("generic ServletRequestWrapper (not HttpServletRequestWrapper) must work for startAsync/dispatch")
                .isEqualTo("before;return;secondStart=ISE;target:disp=ASYNC;started=false;wrapped=true;");
    }

    @Test
    void genericServletResponseWrapperIsUnwrappedForForward() throws Exception {
        start();
        // 第二次启动前把 /wf-target 注册为使用 WrapperForwardTarget（同路径按 servlet 映射覆盖）
        server.stop();
        server.destroy();
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base2")).port(0)
                .webapp(app -> {
                    ServletRegistration.Dynamic wf = app.addServlet("wf", WrapperForwardServlet.class);
                    wf.setAsyncSupported(true);
                    wf.addMapping("/wf");
                    app.addServlet("wft", WrapperForwardTarget.class).addMapping("/wf-target");
                })
                .start();
        HttpResponse<String> r = get("/wf");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("wf-target:disp=FORWARD;");
    }

    // ---------------- 4) isAsyncStarted after same-thread complete() ----------------

    public static class CompleteStateServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            AsyncContext ac = req.startAsync();
            resp.getWriter().print("afterStart=" + req.isAsyncStarted() + ";");
            ac.complete();
            resp.getWriter().print("afterComplete=" + req.isAsyncStarted() + ";");
        }
    }

    @Test
    void isAsyncStartedStaysTrueAfterSameThreadCompleteUntilContainerReturns() throws Exception {
        start();
        HttpResponse<String> r = get("/complete");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .as("TCK servletrequest30#asyncStartedTest3: true before service returns to container")
                .isEqualTo("afterStart=true;afterComplete=true;");
    }

    // ---------------- 5) asyncSupported propagates across forward ----------------

    public static class NoAsyncFilter implements Filter {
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

    public static class ForwardSourceServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try {
                req.getRequestDispatcher("/dst").forward(req, resp);
            } catch (ServletException e) {
                throw new IOException(e);
            }
        }
    }

    public static class ForwardTargetServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().print("dst:supported=" + req.isAsyncSupported() + ";");
            try {
                req.startAsync();
                resp.getWriter().print("started=allowed;");
            } catch (IllegalStateException expected) {
                resp.getWriter().print("started=ISE;");
            }
        }
    }

    @Test
    void asyncSupportedFalseOnOriginalChainPropagatesAcrossForward() throws Exception {
        start();
        // 用同一 base 重新注册 /dst 目标：直接复用 ForwardSourceServlet 已映到的 /dst？本测试类 start() 未映射
        // ForwardTargetServlet，因此重启新实例追加映射。
        server.stop();
        server.destroy();
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base3")).port(0)
                .webapp(app -> {
                    ServletRegistration.Dynamic src = app.addServlet("src", ForwardSourceServlet.class);
                    src.setAsyncSupported(true);
                    src.addMapping("/src");
                    ServletRegistration.Dynamic dst = app.addServlet("dst", ForwardTargetServlet.class);
                    dst.setAsyncSupported(true);
                    dst.addMapping("/dst");
                    app.addFilter("noasync", NoAsyncFilter.class)
                            .addMappingForUrlPatterns(null, false, "/src");
                })
                .start();
        HttpResponse<String> r = get("/src");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body())
                .as("TCK spec/async#StartAsyncTest17/20: async-supported=false in original chain must propagate")
                .isEqualTo("dst:supported=false;started=ISE;");
    }
}
