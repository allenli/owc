package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.RequestFacade;
import com.openweb.owc.servlet.ResponseFacade;

/**
 * R6 严格审查修复回归（r6-fix-servlet）——异步：S-07 / S-08。
 *
 * <ul>
 *   <li><b>S-08</b>：AsyncContext.dispatch 保留 startAsync(req,res) 传入的 request/response 包装器
 *       （目标 getHeader("X-Wrapped") 与包装后的响应头均生效）；无参 startAsync 的 getRequest/getResponse
 *       返回 facade 且 hasOriginalRequestAndResponse() 为 true。</li>
 *   <li><b>S-07</b>：owc-async-timer 只调度；onTimeout 回调/慢 dispatch 目标在 AsyncExecutor 执行。
 *       A 的超时回调 dispatch 到 1.5s 慢目标时，B 的 250ms 超时仍按时返回；A 的 dispatch 正常完成。</li>
 * </ul>
 */
class R6FixServletAsyncTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    /** 每次测试重置（servlet 可能复用同一 JVM/类）。 */
    static volatile CountDownLatch A_TIMEOUT_ENTERED = new CountDownLatch(1);

    @BeforeEach
    void resetLatches() {
        A_TIMEOUT_ENTERED = new CountDownLatch(1);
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

    private void start(java.util.function.Consumer<ApplicationContextImpl> app,
                       java.util.function.Consumer<com.openweb.owc.container.StandardContext> std) throws Exception {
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

    // ==================================================================
    // S-08: wrapper propagation across AsyncContext.dispatch
    // ==================================================================

    public static class WrapFilter implements Filter {
        @Override
        public void init(FilterConfig filterConfig) {
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            HttpServletRequestWrapper reqWrap = new HttpServletRequestWrapper((HttpServletRequest) request) {
                @Override
                public String getHeader(String name) {
                    if ("X-Wrapped".equalsIgnoreCase(name)) {
                        return "yes-from-wrapper";
                    }
                    return super.getHeader(name);
                }
            };
            HttpServletResponseWrapper respWrap = new HttpServletResponseWrapper((HttpServletResponse) response) {
                @Override
                public void setHeader(String name, String value) {
                    if ("X-Target-Marker".equalsIgnoreCase(name)) {
                        super.setHeader(name, "wrapped-" + value);
                        return;
                    }
                    super.setHeader(name, value);
                }
            };
            chain.doFilter(reqWrap, respWrap);
        }

        @Override
        public void destroy() {
        }
    }

    public static class AsyncStartServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            AsyncContext ac = req.startAsync(req, resp);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("getReqWrappedHeader=["
                    + ((HttpServletRequest) ac.getRequest()).getHeader("X-Wrapped") + "];");
            ac.start(() -> {
                try {
                    ac.dispatch("/async-target");
                } catch (RuntimeException e) {
                    try {
                        resp.getWriter().print("dispatchErr=" + e);
                        ac.complete();
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }

    public static class AsyncTargetServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setHeader("X-Target-Marker", "ok");
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("TARGET wrappedHeader=[" + req.getHeader("X-Wrapped") + "]"
                    + " dispatcher=" + req.getDispatcherType());
        }
    }

    public static class NoArgAsyncServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            AsyncContext ac = req.startAsync();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("hasOriginal=" + ac.hasOriginalRequestAndResponse()
                    + " sameObject=" + (ac.getRequest() == req)
                    + " sameResponse=" + (ac.getResponse() == resp)
                    + " reqFacade=" + (ac.getRequest() instanceof RequestFacade)
                    + " respFacade=" + (ac.getResponse() instanceof ResponseFacade));
            ac.complete();
        }
    }

    @Test
    void asyncDispatchPreservesRequestAndResponseWrappers() throws Exception {
        start(app -> {
            // 2026-12-26 R6 M9：asyncSupported 默认 false 严格执行 → 异步测试夹具显式声明 true。
            FilterRegistration.Dynamic wrap = app.addFilter("wrap", WrapFilter.class);
            wrap.setAsyncSupported(true);
            wrap.addMappingForUrlPatterns(null, false, "/astart");
            ServletRegistration.Dynamic astart = app.addServlet("astart", AsyncStartServlet.class);
            astart.setAsyncSupported(true);
            astart.addMapping("/astart");
            ServletRegistration.Dynamic atarget = app.addServlet("atarget", AsyncTargetServlet.class);
            atarget.setAsyncSupported(true);
            atarget.addMapping("/async-target");
            ServletRegistration.Dynamic noarg = app.addServlet("noarg", NoArgAsyncServlet.class);
            noarg.setAsyncSupported(true);
            noarg.addMapping("/noarg");
        }, null);

        HttpResponse<String> r = get("/astart");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).as("S-08: request wrapper must reach async dispatch target")
                .contains("getReqWrappedHeader=[yes-from-wrapper]")
                .contains("TARGET wrappedHeader=[yes-from-wrapper]")
                .contains("dispatcher=ASYNC");
        assertThat(r.headers().firstValue("X-Target-Marker").orElse(""))
                .as("S-08: response wrapper must be preserved across async dispatch")
                .isEqualTo("wrapped-ok");

        // 无参 startAsync：getRequest/getResponse 返回 facade（S-14a 顺带），hasOriginalRequestAndResponse 语义一致
        HttpResponse<String> noarg = get("/noarg");
        assertThat(noarg.statusCode()).isEqualTo(200);
        assertThat(noarg.body())
                .contains("hasOriginal=true")
                .contains("sameObject=true")
                .contains("sameResponse=true")
                .contains("reqFacade=true")
                .contains("respFacade=true");
    }

    // ==================================================================
    // S-07: onTimeout dispatch must not block single owc-async-timer thread
    // ==================================================================

    public static class SlowTimeoutServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ac = req.startAsync();
            ac.setTimeout(80);
            ac.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    A_TIMEOUT_ENTERED.countDown();
                    try {
                        event.getAsyncContext().dispatch("/sleepy");
                    } catch (RuntimeException e) {
                        System.out.println("S-07 A-dispatch-err=" + e);
                    }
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

    public static class SleepyServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("slow-done");
        }
    }

    public static class FastTimeoutServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ac = req.startAsync();
            ac.setTimeout(250);
            ac.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    try {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().print("B-timeout");
                        event.getAsyncContext().complete();
                    } catch (IOException e) {
                        // ignore
                    }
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
    void onTimeoutDispatchDoesNotStallTimerThread() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic a = app.addServlet("a", SlowTimeoutServlet.class);
            a.setAsyncSupported(true);
            a.addMapping("/a");
            ServletRegistration.Dynamic b = app.addServlet("b", FastTimeoutServlet.class);
            b.setAsyncSupported(true);
            b.addMapping("/b");
            ServletRegistration.Dynamic sleepy = app.addServlet("sleepy", SleepyServlet.class);
            sleepy.setAsyncSupported(true);
            sleepy.addMapping("/sleepy");
        }, null);

        AtomicReference<HttpResponse<String>> aResp = new AtomicReference<>();
        AtomicReference<Throwable> aErr = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                aResp.set(get("/a"));
            } catch (Throwable e) {
                aErr.set(e);
            }
        }, "r6-s07-a-client");
        t.start();
        assertThat(A_TIMEOUT_ENTERED.await(5, TimeUnit.SECONDS))
                .as("A's onTimeout should run within ~80ms").isTrue();

        // A 的 onTimeout 正在向 1.5s 慢目标 dispatch；B 的 250ms 超时必须按时触发
        long t0 = System.nanoTime();
        HttpResponse<String> b = get("/b");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertThat(b.statusCode()).isEqualTo(200);
        assertThat(b.body()).contains("B-timeout");
        assertThat(elapsedMs).as("S-07: B timeout must not be delayed by A's slow onTimeout dispatch")
                .isLessThan(900);

        // 正常 dispatch 目标仍完成并写出 body（慢目标 1.5s）
        t.join(8000);
        assertThat(t.isAlive()).isFalse();
        assertThat(aErr.get()).isNull();
        assertThat(aResp.get()).isNotNull();
        assertThat(aResp.get().statusCode()).isEqualTo(200);
        assertThat(aResp.get().body()).isEqualTo("slow-done");
    }
}
