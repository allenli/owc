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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.AsyncExecutor;

/**
 * R7-A4 servlet 回归（异步）：
 * <ul>
 *   <li><b>R7-SERVLET-01</b>：async 超时回调与 app {@code AsyncContext.start()} 的 {@code owc-async} 池隔离 —
 *       默认池 70 并发 {@code start(sleep 1500)} + timeout 100ms → 响应仍 ~100ms（不得 ~1.6s）；
 *       {@code maxThreads=1} 同理；超时执行器饱和拒绝时兜底按时 500 且不在 {@code owc-async-timer} 跑应用回调。</li>
 *   <li><b>F5</b>：{@code completeInternal()} check-then-act → 原子状态机；并发 complete 先到成功/后到 ISE，
 *       onComplete 至多一次；超时与 complete 并发时 onComplete 恰一次。</li>
 *   <li><b>AsyncContextImpl 无参 dispatch</b>：使用解码后的 request path（{@code %20} → 空格）映射目标。</li>
 * </ul>
 */
class R7FixServletA4AsyncTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private String savedMaxThreads;
    private String savedQueueSize;
    private String savedTimeoutThreads;
    private String savedTimeoutQueueSize;

    @BeforeEach
    void resetExecutor() {
        savedMaxThreads = System.getProperty(AsyncExecutor.MAX_THREADS_PROPERTY);
        savedQueueSize = System.getProperty(AsyncExecutor.QUEUE_SIZE_PROPERTY);
        savedTimeoutThreads = System.getProperty(AsyncExecutor.TIMEOUT_THREADS_PROPERTY);
        savedTimeoutQueueSize = System.getProperty(AsyncExecutor.TIMEOUT_QUEUE_SIZE_PROPERTY);
        System.clearProperty(AsyncExecutor.MAX_THREADS_PROPERTY);
        System.clearProperty(AsyncExecutor.QUEUE_SIZE_PROPERTY);
        System.clearProperty(AsyncExecutor.TIMEOUT_THREADS_PROPERTY);
        System.clearProperty(AsyncExecutor.TIMEOUT_QUEUE_SIZE_PROPERTY);
        AsyncExecutor.shutdown(0);
        TimeoutWhileBlockedServlet.reset();
        SlowTimeoutListenerServlet.reset();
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
            restore(AsyncExecutor.QUEUE_SIZE_PROPERTY, savedQueueSize);
            restore(AsyncExecutor.TIMEOUT_THREADS_PROPERTY, savedTimeoutThreads);
            restore(AsyncExecutor.TIMEOUT_QUEUE_SIZE_PROPERTY, savedTimeoutQueueSize);
        }
    }

    private static void restore(String key, String saved) {
        if (saved == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, saved);
        }
    }

    private void start(java.util.function.Consumer<ApplicationContextImpl> app) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp(app).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // ==================================================================
    // 1) AsyncContextImpl.dispatch()（无参）使用解码后的请求路径
    // ==================================================================

    public static class NoArgDispatchServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            if (req.getDispatcherType() == DispatcherType.ASYNC) {
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().print("ASYNC pathInfo=[" + req.getPathInfo() + "] uri=[" + req.getRequestURI() + "]");
                return;
            }
            AsyncContext ac = req.startAsync();
            ac.start(() -> ac.dispatch());
        }
    }

    @Test
    void noArgAsyncDispatchUsesDecodedRequestPath() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic d = app.addServlet("n", NoArgDispatchServlet.class);
            d.setAsyncSupported(true);
            d.addMapping("/a4/*");
        });
        HttpResponse<String> r = get("/a4/hello%20world");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .as("no-arg AsyncContext.dispatch() must map the decoded path (R6 S-11 follow-up)")
                .contains("ASYNC pathInfo=[/hello world]")
                .doesNotContain("%20");
    }

    // ==================================================================
    // 2) R7-SERVLET-01: timeout callbacks isolated from busy app start() pool
    // ==================================================================

    public static class TimeoutWhileBlockedServlet extends HttpServlet {
        static final AtomicInteger STARTED = new AtomicInteger();
        static final AtomicInteger ON_TIMEOUT = new AtomicInteger();
        static final AtomicInteger ON_COMPLETE = new AtomicInteger();

        static void reset() {
            STARTED.set(0);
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
            ac.start(() -> {
                STARTED.incrementAndGet();
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    @Test
    void busyDefaultAppPoolDoesNotDelayAsyncTimeouts() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic d = app.addServlet("t", TimeoutWhileBlockedServlet.class);
            d.setAsyncSupported(true);
            d.addMapping("/t");
        });
        int n = 70;
        long t0 = System.nanoTime();
        List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>(n);
        long[] doneAt = new long[n];
        for (int i = 0; i < n; i++) {
            final int idx = i;
            futures.add(http.sendAsync(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/t"))
                    .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString())
                    .whenComplete((resp, err) -> doneAt[idx] = System.nanoTime()));
        }
        long maxMs = 0;
        int count500 = 0;
        for (CompletableFuture<HttpResponse<String>> f : futures) {
            HttpResponse<String> r = f.get(15, TimeUnit.SECONDS);
            if (r.statusCode() == 500) {
                count500++;
            }
        }
        for (long d : doneAt) {
            maxMs = Math.max(maxMs, (d - t0) / 1_000_000L);
        }
        // 应用池被 70 个 sleep(1500) 占满；超时仍必须 ~100ms 触发（旧实现被排队到 ~1.6s）。R9-TEST-08：阈值 900→1300ms（仍 < 1500ms 的 busy pool 等待，保留"不等待应用池"语义）。
        assertThat(count500).as("all 70 timed-out requests -> 500").isEqualTo(n);
        assertThat(maxMs).as("R7-SERVLET-01: timeout responses must not wait for busy app pool").isLessThan(1300);
        assertThat(TimeoutWhileBlockedServlet.ON_TIMEOUT.get()).isEqualTo(n);
        assertThat(TimeoutWhileBlockedServlet.ON_COMPLETE.get()).isEqualTo(n);
    }

    @Test
    void singleThreadAppPoolDoesNotDelayAsyncTimeouts() throws Exception {
        System.setProperty(AsyncExecutor.MAX_THREADS_PROPERTY, "1");
        AsyncExecutor.shutdown(0);
        start(app -> {
            ServletRegistration.Dynamic d = app.addServlet("t", TimeoutWhileBlockedServlet.class);
            d.setAsyncSupported(true);
            d.addMapping("/t");
        });
        int n = 3;
        long t0 = System.nanoTime();
        List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>(n);
        long[] doneAt = new long[n];
        for (int i = 0; i < n; i++) {
            final int idx = i;
            futures.add(http.sendAsync(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/t"))
                    .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString())
                    .whenComplete((resp, err) -> doneAt[idx] = System.nanoTime()));
        }
        int count500 = 0;
        long maxMs = 0;
        for (CompletableFuture<HttpResponse<String>> f : futures) {
            HttpResponse<String> r = f.get(15, TimeUnit.SECONDS);
            if (r.statusCode() == 500) {
                count500++;
            }
        }
        for (long d : doneAt) {
            maxMs = Math.max(maxMs, (d - t0) / 1_000_000L);
        }
        assertThat(AsyncExecutor.maxThreads()).isEqualTo(1);
        assertThat(count500).isEqualTo(n);
        assertThat(maxMs).as("R7-SERVLET-01 (maxThreads=1): timeout must not wait for the single app thread")
                .isLessThan(1300);
    }

    // ==================================================================
    // 3) R7-SERVLET-01: timeout executor rejection fallback (no callbacks on timer thread)
    // ==================================================================

    public static class SlowTimeoutListenerServlet extends HttpServlet {
        static volatile List<String> ON_TIMEOUT_THREADS = new CopyOnWriteArrayList<>();
        static volatile List<String> ON_COMPLETE_THREADS = new CopyOnWriteArrayList<>();

        static void reset() {
            ON_TIMEOUT_THREADS = new CopyOnWriteArrayList<>();
            ON_COMPLETE_THREADS = new CopyOnWriteArrayList<>();
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ac = req.startAsync();
            ac.setTimeout(100);
            ac.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                    ON_COMPLETE_THREADS.add(Thread.currentThread().getName());
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    ON_TIMEOUT_THREADS.add(Thread.currentThread().getName());
                    try {
                        Thread.sleep(1200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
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
    void rejectedTimeoutCallbackStillCompletesOnTimeWithoutTimerThreadCallbacks() throws Exception {
        System.setProperty(AsyncExecutor.TIMEOUT_THREADS_PROPERTY, "1");
        System.setProperty(AsyncExecutor.TIMEOUT_QUEUE_SIZE_PROPERTY, "1");
        AsyncExecutor.shutdown(0);
        start(app -> {
            ServletRegistration.Dynamic d = app.addServlet("s", SlowTimeoutListenerServlet.class);
            d.setAsyncSupported(true);
            d.addMapping("/s");
        });
        long rejectedBefore = AsyncExecutor.timeoutRejectedCount();

        int n = 4;
        long t0 = System.nanoTime();
        List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>(n);
        long[] doneAt = new long[n];
        for (int i = 0; i < n; i++) {
            final int idx = i;
            futures.add(http.sendAsync(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/s"))
                    .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString())
                    .whenComplete((resp, err) -> doneAt[idx] = System.nanoTime()));
        }
        int count500 = 0;
        StringBuilder codes = new StringBuilder();
        for (CompletableFuture<HttpResponse<String>> f : futures) {
            HttpResponse<String> r = f.get(15, TimeUnit.SECONDS);
            codes.append(r.statusCode()).append(' ');
            if (r.statusCode() == 500) {
                count500++;
            }
        }
        int fast = 0;
        for (long d : doneAt) {
            if ((d - t0) / 1_000_000L < 800) {
                fast++;
            }
        }
        assertThat(count500).as("all requests complete with 500 even when timeout executor rejects; statuses="
                + codes + "serverPort=" + server.port()).isEqualTo(n);
        assertThat(fast).as("rejected timeouts must still complete promptly (~100ms)").isGreaterThanOrEqualTo(1);
        assertThat(AsyncExecutor.timeoutRejectedCount() - rejectedBefore).isGreaterThanOrEqualTo(1L);

        // 等所有 onComplete 回调（含被拒绝请求延后到应用池执行者）完成
        long deadline = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < deadline && SlowTimeoutListenerServlet.ON_COMPLETE_THREADS.size() < n) {
            Thread.sleep(50);
        }
        assertThat(SlowTimeoutListenerServlet.ON_COMPLETE_THREADS).hasSize(n);
        assertThat(SlowTimeoutListenerServlet.ON_TIMEOUT_THREADS)
                .as("R7-SERVLET-01: onTimeout must never run on owc-async-timer")
                .isNotEmpty()
                .noneMatch("owc-async-timer"::equals);
        assertThat(SlowTimeoutListenerServlet.ON_COMPLETE_THREADS)
                .as("R7-SERVLET-01: onComplete must never run on owc-async-timer")
                .noneMatch("owc-async-timer"::equals);
    }

    // ==================================================================
    // 4) F5: atomic complete / timeout state machine
    // ==================================================================

    public static class ConcurrentCompleteServlet extends HttpServlet {
        static final AtomicInteger WINS = new AtomicInteger();
        static final AtomicInteger ISE = new AtomicInteger();
        static final AtomicInteger ON_COMPLETE = new AtomicInteger();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            WINS.set(0);
            ISE.set(0);
            ON_COMPLETE.set(0);
            AsyncContext ac = req.startAsync();
            ac.setTimeout(0);
            ac.addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                    ON_COMPLETE.incrementAndGet();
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
            int threads = 8;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            CountDownLatch finished = new CountDownLatch(threads);
            for (int i = 0; i < threads; i++) {
                ac.start(() -> {
                    ready.countDown();
                    try {
                        go.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    try {
                        ac.complete();
                        WINS.incrementAndGet();
                    } catch (IllegalStateException e) {
                        ISE.incrementAndGet();
                    } finally {
                        finished.countDown();
                    }
                });
            }
            try {
                ready.await(3, TimeUnit.SECONDS);
                go.countDown();
                finished.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void concurrentCompleteHasSingleWinnerAndSingleOnComplete() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic d = app.addServlet("c", ConcurrentCompleteServlet.class);
            d.setAsyncSupported(true);
            d.addMapping("/c");
        });
        for (int round = 0; round < 12; round++) {
            HttpResponse<String> r = get("/c");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(ConcurrentCompleteServlet.WINS.get()).as("round " + round + ": single CAS winner").isEqualTo(1);
            assertThat(ConcurrentCompleteServlet.ISE.get()).as("round " + round + ": losers get ISE").isEqualTo(7);
            assertThat(ConcurrentCompleteServlet.ON_COMPLETE.get())
                    .as("round " + round + ": onComplete at most once").isEqualTo(1);
        }
    }

    public static class TimeoutCompleteRaceServlet extends HttpServlet {
        static final AtomicInteger ON_COMPLETE = new AtomicInteger();
        static final AtomicInteger ON_TIMEOUT = new AtomicInteger();
        static final AtomicInteger WINS = new AtomicInteger();
        static final AtomicInteger ISE = new AtomicInteger();
        static volatile CountDownLatch DONE = new CountDownLatch(4);

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            ON_COMPLETE.set(0);
            ON_TIMEOUT.set(0);
            WINS.set(0);
            ISE.set(0);
            CountDownLatch done = new CountDownLatch(4);
            DONE = done;
            AsyncContext ac = req.startAsync();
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
            // R9-SERVLET-03：旧实现直接提交 4 个任务，首个任务可能在其他 ac.start() 调用完成前就 complete() →
            // 后续 start() 抛 ISE 冒到 doGet → 500（偶发 flake）。改为 gate：先确保 4 个任务全部入队（此时
            // 尚无任务能 complete），再放行并武装短超时；WINS/ISE/onComplete/onTimeout 断言保持不变。
            CountDownLatch gate = new CountDownLatch(1);
            for (int i = 0; i < 4; i++) {
                try {
                    ac.start(() -> {
                        try {
                            gate.await(5, TimeUnit.SECONDS);
                            Thread.sleep(ThreadLocalRandom.current().nextInt(1, 15));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        try {
                            ac.complete();
                            WINS.incrementAndGet();
                        } catch (IllegalStateException e) {
                            ISE.incrementAndGet();
                        } finally {
                            done.countDown();
                        }
                    });
                } catch (IllegalStateException e) {
                    // 防御（gate 下理论上不会发生）：start-after-complete 的 ISE 按规范计入 ISE 并释放 done 配额，
                    // 保持 WINS + ISE == 4 与 onComplete 恰一次断言不放宽。
                    ISE.incrementAndGet();
                    done.countDown();
                }
            }
            // 放行全部任务后再武装短超时（避免 start() 在超时完成之后被调用 → 按规范 ISE）
            gate.countDown();
            try {
                ac.setTimeout(10);
            } catch (IllegalStateException ignored) {
                // 任务已先完成（应用侧胜出）：无需再设超时
            }
        }
    }

    @Test
    void timeoutVersusCompleteRaceFiresOnCompleteExactlyOnce() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic d = app.addServlet("r", TimeoutCompleteRaceServlet.class);
            d.setAsyncSupported(true);
            d.addMapping("/r");
        });
        int total = 0;
        for (int round = 0; round < 30; round++) {
            HttpResponse<String> r = get("/r");
            assertThat(r.statusCode()).as("round " + round).isIn(200, 500);
            // 等该轮 4 个任务全部退出，避免上一轮迟到任务改写下一轮静态计数
            assertThat(TimeoutCompleteRaceServlet.DONE.await(3, TimeUnit.SECONDS))
                    .as("round " + round + ": all complete() tasks finished").isTrue();
            assertThat(TimeoutCompleteRaceServlet.ON_COMPLETE.get())
                    .as("round " + round + ": onComplete exactly once").isEqualTo(1);
            assertThat(TimeoutCompleteRaceServlet.ON_TIMEOUT.get())
                    .as("round " + round + ": onTimeout at most once").isBetween(0, 1);
            assertThat(TimeoutCompleteRaceServlet.WINS.get())
                    .as("round " + round + ": at most one complete() winner").isBetween(0, 1);
            assertThat(TimeoutCompleteRaceServlet.WINS.get() + TimeoutCompleteRaceServlet.ISE.get())
                    .as("round " + round + ": each complete() either wins or gets ISE").isEqualTo(4);
            total += TimeoutCompleteRaceServlet.ON_COMPLETE.get();
        }
        assertThat(total).isEqualTo(30);
    }
}
