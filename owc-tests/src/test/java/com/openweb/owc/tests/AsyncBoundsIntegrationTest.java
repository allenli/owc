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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.AsyncContext;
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
 * {@code owc-async-N} 有界线程池（2026-12-26）。
 *
 * <p>语义：{@code AsyncContext.start(Runnable)} 使用固定上界线程池（{@code owc.async.maxThreads}，默认 64）
 * + 有界等待队列（{@code owc.async.queueSize}，默认 256）；饱和时不再无界创建线程，而是立即拒绝并抛
 * {@code AsyncExecutionRejectedException} → 容器规范化为 503 Service Unavailable + Retry-After: 1。
 * 线程名保持 {@code owc-async-N}；定时器线程 {@code owc-async-timer} 保持不变。</p>
 *
 * <p>测试用系统属性把上界缩小为 maxThreads=2 / queueSize=1（不改 server.json 顶层键），
 * 6 个并发阻塞 async 任务 → 恰好 2 运行 + 1 排队成功、3 个 503 拒绝；stop 时在途 async 任务在 grace 内被等待。</p>
 */
class AsyncBoundsIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private String savedMaxThreads;
    private String savedQueueSize;

    @BeforeEach
    void configureSmallAsyncPool() {
        savedMaxThreads = System.getProperty(AsyncExecutor.MAX_THREADS_PROPERTY);
        savedQueueSize = System.getProperty(AsyncExecutor.QUEUE_SIZE_PROPERTY);
        System.setProperty(AsyncExecutor.MAX_THREADS_PROPERTY, "2");
        System.setProperty(AsyncExecutor.QUEUE_SIZE_PROPERTY, "1");
        // 丢弃此前测试遗留的执行器；下一任务按新属性惰性创建
        AsyncExecutor.shutdown(0);
        resetServlets();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            BlockingAsyncServlet.release.countDown();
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
            restoreProperty(AsyncExecutor.MAX_THREADS_PROPERTY, savedMaxThreads);
            restoreProperty(AsyncExecutor.QUEUE_SIZE_PROPERTY, savedQueueSize);
        }
    }

    private static void restoreProperty(String key, String saved) {
        if (saved == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, saved);
        }
    }

    private static void resetServlets() {
        BlockingAsyncServlet.release = new CountDownLatch(1);
        BlockingAsyncServlet.started = new CountDownLatch(2);
        BlockingAsyncServlet.arrived.set(0);
        BlockingAsyncServlet.threadNames.clear();

        AsyncHelloServlet.threadNames.clear();

        AsyncSlowServlet.started = new CountDownLatch(1);
    }

    // ------------------------------------------------------------------
    // Servlet 夹具
    // ------------------------------------------------------------------

    /** 阻塞型 async 任务：2 个运行 + 1 个排队；其余 start() 饱和被拒绝。 */
    public static class BlockingAsyncServlet extends HttpServlet {
        static volatile CountDownLatch started = new CountDownLatch(2);
        static volatile CountDownLatch release = new CountDownLatch(1);
        static final AtomicInteger arrived = new AtomicInteger();
        static final List<String> threadNames = new CopyOnWriteArrayList<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            arrived.incrementAndGet();
            AsyncContext ctx = req.startAsync();
            ctx.start(() -> {
                threadNames.add(Thread.currentThread().getName());
                started.countDown();
                try {
                    release.await(8, TimeUnit.SECONDS);
                    resp.getWriter().write("done");
                } catch (Exception e) {
                    // 测试结束/中断：忽略
                } finally {
                    ctx.complete();
                }
            });
        }
    }

    /** 普通 async 任务：验证有界池正常完成 & 线程名语义。 */
    public static class AsyncHelloServlet extends HttpServlet {
        static final List<String> threadNames = new CopyOnWriteArrayList<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ctx = req.startAsync();
            ctx.start(() -> {
                threadNames.add(Thread.currentThread().getName());
                try {
                    Thread.sleep(20);
                    resp.getWriter().write("async-ok");
                } catch (Exception e) {
                    // 忽略
                } finally {
                    ctx.complete();
                }
            });
        }
    }

    /** 慢 async 任务：用于验证 stop 的 drain 会等待异步任务（在 grace 内完成）。 */
    public static class AsyncSlowServlet extends HttpServlet {
        static volatile CountDownLatch started = new CountDownLatch(1);

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ctx = req.startAsync();
            ctx.start(() -> {
                started.countDown();
                try {
                    Thread.sleep(700);
                    resp.getWriter().write("async-slow-ok");
                } catch (Exception e) {
                    // 忽略
                } finally {
                    ctx.complete();
                }
            });
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private OwcServer startServer(int graceSec) throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"),
                "{\"server\":{\"shutdownGracePeriodSec\":" + graceSec + "}}", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    var block = ctx.addServlet("block", BlockingAsyncServlet.class);
                    block.setAsyncSupported(true);
                    block.addMapping("/block");
                    var hello = ctx.addServlet("hello", AsyncHelloServlet.class);
                    hello.setAsyncSupported(true);
                    hello.addMapping("/async-hello");
                    var slow = ctx.addServlet("slow", AsyncSlowServlet.class);
                    slow.setAsyncSupported(true);
                    slow.addMapping("/async-slow");
                })
                .start();
        return server;
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private static void waitUntil(String what, long timeoutMs, java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static List<String> liveAsyncWorkerThreads() {
        List<String> names = new ArrayList<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            String name = t.getName();
            if (name.startsWith("owc-async-") && !name.equals("owc-async-timer")) {
                names.add(name);
            }
        }
        return names;
    }

    // ------------------------------------------------------------------
    // 1. 饱和：并发 async 任务 > 上界 → 立即 503 拒绝（不无界建线程、不无界排队）
    // ------------------------------------------------------------------

    @Test
    void saturatedAsyncPoolRejectsWith503AndNeverExceedsThreadBound() throws Exception {
        startServer(2);
        HttpClient http = client();
        long rejectedBefore = AsyncExecutor.rejectedCount();
        List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>();
        try {
            // 6 个并发 async 请求；maxThreads=2 + queue=1 → 2 运行 + 1 排队成功，3 个饱和拒绝
            for (int i = 0; i < 6; i++) {
                futures.add(http.sendAsync(HttpRequest.newBuilder(URI.create(url("/block")))
                        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString()));
            }
            waitUntil("2 async tasks running", 5000, () -> BlockingAsyncServlet.started.getCount() == 0);
            waitUntil("all 6 requests reached servlet", 5000, () -> BlockingAsyncServlet.arrived.get() >= 6);
            // 给被拒绝的 503 响应一小段时间写回
            Thread.sleep(250);

            // 关键上界断言：运行中的 owc-async 工作线程 ≤ maxThreads=2（不再是无界缓存线程池）
            assertThat(AsyncExecutor.maxThreads()).isEqualTo(2);
            assertThat(AsyncExecutor.queueSize()).isEqualTo(1);
            assertThat(BlockingAsyncServlet.threadNames).hasSize(2);
            assertThat(liveAsyncWorkerThreads()).as("live owc-async-N threads while saturated")
                    .hasSizeLessThanOrEqualTo(2);
            assertThat(BlockingAsyncServlet.threadNames)
                    .allSatisfy(n -> assertThat(n).matches("owc-async-\\d+"));

            BlockingAsyncServlet.release.countDown();

            int ok = 0;
            int rejected = 0;
            for (CompletableFuture<HttpResponse<String>> future : futures) {
                HttpResponse<String> r = future.get(10, TimeUnit.SECONDS);
                if (r.statusCode() == 200) {
                    ok++;
                    assertThat(r.body()).isEqualTo("done");
                } else if (r.statusCode() == 503) {
                    rejected++;
                    assertThat(r.body()).as("503 body").contains("503 Service Unavailable");
                    assertThat(r.headers().firstValue("retry-after")).as("Retry-After header").contains("1");
                } else {
                    throw new AssertionError("Unexpected status " + r.statusCode() + " body=" + r.body());
                }
            }
            // 2 个立即运行 + 1 个排队 = 3 个被接受并完成；其余 3 个明确 503
            assertThat(ok).as("accepted async tasks (2 threads + 1 queued)").isEqualTo(3);
            assertThat(rejected).as("rejected async starts -> 503").isEqualTo(3);
            assertThat(AsyncExecutor.rejectedCount() - rejectedBefore).isGreaterThanOrEqualTo(3L);
            // 2026-12-26：async 线程池指标（与 /api/v1/metrics 同一 registry）
            var metrics = server.metricsRegistry().snapshot();
            assertThat(metrics.get("owc.async.rejected")).isNotNull();
            assertThat(metrics.get("owc.async.rejected")).isGreaterThanOrEqualTo((double) (rejectedBefore + 3));
            assertThat(metrics.get("owc.async.maxThreads")).isEqualTo(2.0);
            assertThat(metrics.get("owc.async.queueSize")).isEqualTo(1.0);
            assertThat(metrics.get("owc.async.active")).isNotNull();
            assertThat(metrics.get("owc.async.queued")).isNotNull();
            assertThat(BlockingAsyncServlet.threadNames).hasSize(3);
            assertThat(BlockingAsyncServlet.threadNames.stream().distinct().count())
                    .as("3 tasks are served by at most 2 owc-async threads").isLessThanOrEqualTo(2L);

            // 过载解除后恢复：普通 async 任务正常完成，线程名仍为 owc-async-N
            HttpResponse<String> hello = http.send(HttpRequest.newBuilder(URI.create(url("/async-hello")))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(hello.statusCode()).as("body=" + hello.body()).isEqualTo(200);
            assertThat(hello.body()).isEqualTo("async-ok");
            assertThat(AsyncHelloServlet.threadNames).hasSize(1);
            assertThat(AsyncHelloServlet.threadNames.get(0)).matches("owc-async-\\d+");
        } finally {
            BlockingAsyncServlet.release.countDown();
        }
    }

    // ------------------------------------------------------------------
    // 2. 正常 async 任务（非饱和）：行为零回归，线程名 owc-async-N
    // ------------------------------------------------------------------

    @Test
    void normalAsyncTaskCompletesOnBoundedWorker() throws Exception {
        startServer(2);
        HttpClient http = client();
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url("/async-hello")))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("body=" + res.body()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("async-ok");
        assertThat(AsyncHelloServlet.threadNames).hasSize(1);
        assertThat(AsyncHelloServlet.threadNames.get(0)).matches("owc-async-\\d+");
        assertThat(liveAsyncWorkerThreads()).hasSizeLessThanOrEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 3. stop 的 drain 等待在途 async 任务（grace 内完成 → 200）
    // ------------------------------------------------------------------

    @Test
    void stopWaitsForInFlightAsyncTaskWithinGrace() throws Exception {
        startServer(2);
        HttpClient http = client();
        CompletableFuture<HttpResponse<String>> slow = http.sendAsync(HttpRequest.newBuilder(
                        URI.create(url("/async-slow")))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(AsyncSlowServlet.started.await(5, TimeUnit.SECONDS)).isTrue();

        long t0 = System.nanoTime();
        server.stop();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        HttpResponse<String> res = slow.get(5, TimeUnit.SECONDS);
        assertThat(res.statusCode()).as("body=" + res.body()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("async-slow-ok");
        // stop 必须等 async 任务（≈700ms）完成，但不应空等到 grace=2s 上限
        assertThat(elapsedMs).as("stop waits for in-flight async task").isGreaterThanOrEqualTo(550L);
        assertThat(elapsedMs).as("drain ends as soon as async in-flight reaches 0 (grace=2s)")
                .isLessThan(1900L);
        assertThat(server.getState()).isEqualTo(LifecycleState.STOPPED);
    }
}
