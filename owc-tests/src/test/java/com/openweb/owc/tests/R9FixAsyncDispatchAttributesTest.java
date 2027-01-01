package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * R9-SERVLET-02 回归：超时 error-page（{@code /err500}）内调用 {@code AsyncContext.dispatch(path)} 时，
 * {@code jakarta.servlet.async.*} 必须反映 startAsync() 时的原始请求（{@code /to}/{@code orig=1}），
 * 不得取错误页的映射（{@code /err500}）；应用预置同名异步属性时，内部 boolean 仍确保其余属性写入，
 * 且全部以 startAsync() 快照为准；普通 ASYNC dispatch 语义不变。
 */
class R9FixAsyncDispatchAttributesTest {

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

    public static class ToServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        static final AtomicInteger ON_COMPLETE = new AtomicInteger();
        static final AtomicInteger ON_TIMEOUT = new AtomicInteger();

        static void reset() {
            ON_COMPLETE.set(0);
            ON_TIMEOUT.set(0);
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ac = req.startAsync();
            ac.setTimeout(120);
            ac.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                    ON_COMPLETE.incrementAndGet();
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    ON_TIMEOUT.incrementAndGet();
                    // 不处理超时：容器须做 500 error dispatch → /err500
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

    /** 500 error-page：在错误页内 AsyncContext.dispatch("/after-err?y=2")。 */
    public static class Err500DispatchServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            if (req.getDispatcherType() == DispatcherType.ERROR) {
                req.getAsyncContext().dispatch("/after-err?y=2");
            }
        }
    }

    /** 普通异步派发（在应用线程内 dispatch）——用于验证正常 dispatch 的原始路径属性不变。 */
    public static class NormalAsyncServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ac = req.startAsync();
            ac.start(() -> {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ac.dispatch("/after-err?y=4");
            });
        }
    }

    /** 应用预置 jakarta.servlet.async.request_uri：其余异步属性仍必须写入且全部来自 startAsync 快照。 */
    public static class PreSetAsyncAttributeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            req.setAttribute(AsyncContext.ASYNC_REQUEST_URI, "APP-PRESET");
            AsyncContext ac = req.startAsync();
            ac.start(() -> {
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ac.dispatch("/after-err?y=9");
            });
        }
    }

    public static class AfterErrServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpServletMapping m = (HttpServletMapping) req.getAttribute(AsyncContext.ASYNC_MAPPING);
            String fact = "disp=" + req.getDispatcherType()
                    + ";targetUri=" + req.getRequestURI()
                    + ";targetQs=" + req.getQueryString()
                    + ";asyncUri=" + req.getAttribute(AsyncContext.ASYNC_REQUEST_URI)
                    + ";asyncCtx=" + req.getAttribute(AsyncContext.ASYNC_CONTEXT_PATH)
                    + ";asyncServlet=" + req.getAttribute(AsyncContext.ASYNC_SERVLET_PATH)
                    + ";asyncPathInfo=" + req.getAttribute(AsyncContext.ASYNC_PATH_INFO)
                    + ";asyncQs=" + req.getAttribute(AsyncContext.ASYNC_QUERY_STRING)
                    + ";asyncMapping=" + (m == null ? "null"
                            : m.getPattern() + "|" + m.getMappingMatch() + "|" + m.getServletName());
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print(fact);
        }
    }

    private void start() throws Exception {
        ToServlet.reset();
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(app -> {
                    ServletRegistration.Dynamic to = app.addServlet("to", ToServlet.class);
                    to.setAsyncSupported(true);
                    to.addMapping("/to");
                    app.addServlet("err500", Err500DispatchServlet.class).addMapping("/err500");
                    ServletRegistration.Dynamic normal = app.addServlet("normal", NormalAsyncServlet.class);
                    normal.setAsyncSupported(true);
                    normal.addMapping("/normal");
                    ServletRegistration.Dynamic pre = app.addServlet("pre", PreSetAsyncAttributeServlet.class);
                    pre.setAsyncSupported(true);
                    pre.addMapping("/pre");
                    app.addServlet("after", AfterErrServlet.class).addMapping("/after-err");
                })
                .context(std -> std.addErrorPage(500, "/err500"))
                .start();
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void asyncDispatchFromTimeoutErrorPageUsesStartAsyncSnapshot() throws Exception {
        start();
        HttpResponse<String> r = get("/to?orig=1");
        assertThat(r.statusCode()).as("timeout error-page dispatch keeps 500 status (body=" + r.body() + ")")
                .isEqualTo(500);
        assertThat(r.body())
                .as("jakarta.servlet.async.* must reflect startAsync() original request (/to), not error page (/err500)")
                .isEqualTo("disp=ASYNC;targetUri=/after-err;targetQs=y=2"
                        + ";asyncUri=/to;asyncCtx=;asyncServlet=/to;asyncPathInfo=null;asyncQs=orig=1"
                        + ";asyncMapping=/to|EXACT|to");
        assertThat(ToServlet.ON_TIMEOUT.get()).isEqualTo(1);
        assertThat(ToServlet.ON_COMPLETE.get()).as("onComplete exactly once after error-page dispatch").isEqualTo(1);
    }

    @Test
    void normalAsyncDispatchStillUsesOriginalPathElements() throws Exception {
        start();
        HttpResponse<String> r = get("/normal?orig=3");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("disp=ASYNC;targetUri=/after-err;targetQs=y=4"
                + ";asyncUri=/normal;asyncCtx=;asyncServlet=/normal;asyncPathInfo=null;asyncQs=orig=3"
                + ";asyncMapping=/normal|EXACT|normal");
    }

    @Test
    void appPresetAsyncAttributeDoesNotSkipRemainingAttributes() throws Exception {
        start();
        HttpResponse<String> r = get("/pre?orig=7");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .as("internal boolean: app preset ASYNC_REQUEST_URI must not skip the other async.* attributes; "
                        + "all values come from the startAsync() snapshot")
                .isEqualTo("disp=ASYNC;targetUri=/after-err;targetQs=y=9"
                        + ";asyncUri=/pre;asyncCtx=;asyncServlet=/pre;asyncPathInfo=null;asyncQs=orig=7"
                        + ";asyncMapping=/pre|EXACT|pre");
    }
}
