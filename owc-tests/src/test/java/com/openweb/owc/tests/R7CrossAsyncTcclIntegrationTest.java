package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.AsyncExecutor;

/**
 * SR-7 横切（TCCL / 线程池）：{@code AsyncContext.start(Runnable)}、{@code AsyncListener} 回调
 * （onTimeout/onComplete）必须运行在 webapp 的 ClassLoader 下；同时容器自己共享的 {@code owc-async}
 * / {@code owc-timeout} / {@code owc-async-timer} 线程不得继承/钉住某个 webapp 的 ClassLoader。
 *
 * <p>夹具：给嵌入 Context 注入一个独立的 {@link MarkerClassLoader}（{@code ApplicationContextImpl.setClassLoader}），
 * 并在启动前从测试线程（TCCL = surefire 类加载器，≠ MARKER）预热全局 async / timeout 线程池——
 * 模拟生产里「另一个应用或服务器启动线程先创建了线程池」的场景。此时 app 回调若不是显式切到 webapp CL，
 * 就会观察到测试线程的 CL（而非 MARKER）。</p>
 */
class R7CrossAsyncTcclIntegrationTest {

    @TempDir
    Path tempDir;

    private static final ClassLoader MARKER = new MarkerClassLoader(R7CrossAsyncTcclIntegrationTest.class.getClassLoader());

    private static volatile ClassLoader startObserved;
    private static volatile ClassLoader startCompleteObserved;
    private static volatile ClassLoader timeoutObserved;
    private static volatile ClassLoader timeoutCompleteObserved;
    private static volatile CountDownLatch startLatch;
    private static volatile CountDownLatch startCompleteLatch;
    private static volatile CountDownLatch timeoutLatch;
    private static volatile CountDownLatch timeoutCompleteLatch;

    private OwcServer server;
    private HttpClient http;
    private String savedMaxThreads;
    private String savedTimeoutThreads;

    static final class MarkerClassLoader extends ClassLoader {
        MarkerClassLoader(ClassLoader parent) {
            super(parent);
        }
    }

    @BeforeEach
    void prewarmSharedPoolsFromNonWebappThread() throws Exception {
        savedMaxThreads = System.getProperty(AsyncExecutor.MAX_THREADS_PROPERTY);
        savedTimeoutThreads = System.getProperty(AsyncExecutor.TIMEOUT_THREADS_PROPERTY);
        // 单线程池：让预热出来的那个 worker 必须被后续请求复用（corePoolSize=64 时 ThreadPoolExecutor
        // 会给每个新任务新建 worker，TCCL 恰好从请求线程继承而不暴露问题）。
        System.setProperty(AsyncExecutor.MAX_THREADS_PROPERTY, "1");
        System.setProperty(AsyncExecutor.TIMEOUT_THREADS_PROPERTY, "1");
        startObserved = null;
        startCompleteObserved = null;
        timeoutObserved = null;
        timeoutCompleteObserved = null;
        startLatch = new CountDownLatch(1);
        startCompleteLatch = new CountDownLatch(1);
        timeoutLatch = new CountDownLatch(1);
        timeoutCompleteLatch = new CountDownLatch(1);
        AsyncExecutor.shutdown(0);
        // 从测试线程（TCCL = surefire 加载器，不是 MARKER）预热线程池：
        // 修复前，池线程会一直带着这个 TCCL 执行 app 回调（且 timer 线程永久钉住第一个 webapp 的 CL）。
        CountDownLatch warm = new CountDownLatch(2);
        AsyncExecutor.execute(warm::countDown);
        AsyncExecutor.executeTimeout(warm::countDown);
        assertThat(warm.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(Thread.currentThread().getContextClassLoader()).isNotSameAs(MARKER);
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
            AsyncExecutor.shutdown(0);
            restore(AsyncExecutor.MAX_THREADS_PROPERTY, savedMaxThreads);
            restore(AsyncExecutor.TIMEOUT_THREADS_PROPERTY, savedTimeoutThreads);
        }
    }

    private static void restore(String key, String saved) {
        if (saved == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, saved);
        }
    }

    /** 记录 TCCL 的异步 Servlet：mode=start 走 start(Runnable)；mode=timeout 走超时监听器。 */
    public static class TcclAsyncServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String mode = req.getParameter("mode");
            AsyncContext ac = req.startAsync();
            if ("timeout".equals(mode)) {
                ac.setTimeout(120);
                ac.addListener(new AsyncListener() {
                    @Override
                    public void onComplete(AsyncEvent event) {
                        timeoutCompleteObserved = Thread.currentThread().getContextClassLoader();
                        timeoutCompleteLatch.countDown();
                    }

                    @Override
                    public void onTimeout(AsyncEvent event) {
                        timeoutObserved = Thread.currentThread().getContextClassLoader();
                        timeoutLatch.countDown();
                        try {
                            ac.complete();
                        } catch (IllegalStateException ignored) {
                            // 容器已接管（超时 500 路径）——观测值已记录
                        }
                    }

                    @Override
                    public void onError(AsyncEvent event) {
                    }

                    @Override
                    public void onStartAsync(AsyncEvent event) {
                    }
                });
                return;
            }
            ac.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                    startCompleteObserved = Thread.currentThread().getContextClassLoader();
                    startCompleteLatch.countDown();
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                }

                @Override
                public void onError(AsyncEvent event) {
                }

                @Override
                public void onStartAsync(AsyncEvent event) {
                }
            });
            ac.start(() -> {
                startObserved = Thread.currentThread().getContextClassLoader();
                startLatch.countDown();
                ac.complete();
            });
        }
    }

    private void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(app -> {
                    app.setClassLoader(MARKER);
                    ServletRegistration.Dynamic d = app.addServlet("tccl", TcclAsyncServlet.class);
                    d.setAsyncSupported(true);
                    d.addMapping("/tccl");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void asyncContextStartRunnableAndOnCompleteRunWithWebappClassLoader() throws Exception {
        start();
        HttpResponse<String> r = get("/tccl?mode=start");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(startLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(startCompleteLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(startObserved)
                .as("AsyncContext.start(Runnable) must run with the webapp ClassLoader as TCCL; observed=" + startObserved)
                .isSameAs(MARKER);
        assertThat(startCompleteObserved)
                .as("AsyncListener.onComplete must run with the webapp ClassLoader as TCCL; observed=" + startCompleteObserved)
                .isSameAs(MARKER);
    }

    @Test
    void asyncTimeoutCallbacksRunWithWebappClassLoader() throws Exception {
        start();
        HttpResponse<String> r = get("/tccl?mode=timeout");
        assertThat(r.statusCode()).isIn(200, 500);
        assertThat(timeoutLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(timeoutObserved)
                .as("AsyncListener.onTimeout must run with the webapp ClassLoader as TCCL; observed=" + timeoutObserved)
                .isSameAs(MARKER);
        assertThat(timeoutCompleteLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(timeoutCompleteObserved)
                .as("AsyncListener.onComplete (timeout path) must run with the webapp ClassLoader as TCCL; observed=" + timeoutCompleteObserved)
                .isSameAs(MARKER);
    }

    /**
     * 共享池 / 常驻 timer 线程不得继承调用者（可能是某个 webapp 的 WebappClassLoader）的 TCCL：
     * 否则空闲不回收的线程会钉住该 ClassLoader → 卸载/重部署后 classloader 泄漏，并把旧 CL 传给后续 app 回调。
     */
    @Test
    void sharedExecutorAndTimerThreadsDoNotInheritCallerClassLoader() throws Exception {
        AsyncExecutor.shutdown(0);
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(MARKER);
        try {
            CountDownLatch warm = new CountDownLatch(2);
            AsyncExecutor.execute(warm::countDown);
            AsyncExecutor.executeTimeout(warm::countDown);
            assertThat(warm.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
        List<Thread> poolThreads = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("owc-async-") || t.getName().startsWith("owc-timeout-"))
                .toList();
        assertThat(poolThreads).as("prewarmed owc async/timeout pool threads").isNotEmpty();
        for (Thread t : poolThreads) {
            assertThat(t.getContextClassLoader())
                    .as("shared pool thread %s must not pin the caller webapp ClassLoader", t.getName())
                    .isNotSameAs(MARKER);
        }
    }
}
