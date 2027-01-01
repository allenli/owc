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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.ServletContainer;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.core.scheduler.DefaultScheduler;

/**
 * R7-CROSS-02：Context drain 期间新请求 503 + Retry-After（而非 404）；STOPPED 后仍 404；
 * M4 在途请求 200、destroy 晚于 service 仍成立。
 * 以及 m1：ServletContainer / StandardHost 上下文表在热部署并发下的线程安全（无 AIOOBE）。
 * 2026-12-26。
 */
class R7FixDrainAndMapTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    public static class SlowServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        static volatile CountDownLatch ENTERED = new CountDownLatch(1);
        static volatile long returnedAt;
        static volatile long destroyedAt;

        static void reset() {
            ENTERED = new CountDownLatch(1);
            returnedAt = 0L;
            destroyedAt = 0L;
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ENTERED.countDown();
            try {
                Thread.sleep(1200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            returnedAt = System.nanoTime();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("slow-ok");
        }

        @Override
        public void destroy() {
            destroyedAt = System.nanoTime();
        }
    }

    public static class PingServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("pong");
        }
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

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void newRequestDuringDrainGets503WithRetryAfterAndStoppedGets404() throws Exception {
        SlowServlet.reset();
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("drain")).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("slow", SlowServlet.class).addMapping("/slow");
                    ctx.addServlet("ping", PingServlet.class).addMapping("/ping");
                }).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        // 确认部署可服务
        assertThat(get("/ping").statusCode()).isEqualTo(200);

        CompletableFuture<HttpResponse<String>> inFlight = http.sendAsync(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/slow"))
                        .timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(SlowServlet.ENTERED.await(5, TimeUnit.SECONDS)).isTrue();

        StandardContext ctx = server.servletContainer().context("");
        AtomicReference<Throwable> stopError = new AtomicReference<>();
        Thread stopper = new Thread(() -> {
            try {
                ctx.stop();
            } catch (Throwable t) {
                stopError.set(t);
            }
        }, "r7-drain-stop");
        long t0 = System.nanoTime();
        stopper.start();

        // 等待进入 drain 窗口（state=STOPPING / draining=true）
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline
                && !(ctx.isDraining() || ctx.getState() == LifecycleState.STOPPING)) {
            Thread.sleep(5);
        }
        assertThat(ctx.isDraining() || ctx.getState() == LifecycleState.STOPPING)
                .as("context should be draining while /slow is in flight; state=" + ctx.getState()).isTrue();

        // R7-CROSS-02：drain 期间新请求 → 503 + Retry-After: 1（不是 404）
        HttpResponse<String> duringSlow = get("/slow");
        assertThat(duringSlow.statusCode()).as("new /slow during drain; body=" + duringSlow.body()).isEqualTo(503);
        assertThat(duringSlow.headers().firstValue("retry-after")).contains("1");
        assertThat(duringSlow.body()).contains("503 Service Unavailable");
        HttpResponse<String> duringPing = get("/ping");
        assertThat(duringPing.statusCode()).as("new /ping during drain").isEqualTo(503);
        assertThat(duringPing.headers().firstValue("retry-after")).contains("1");

        // M4 语义保持：在途 /slow 正常 200，destroy 不早于 service 返回
        HttpResponse<String> r = inFlight.get(10, TimeUnit.SECONDS);
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("slow-ok");
        stopper.join(10_000);
        assertThat(stopper.isAlive()).isFalse();
        assertThat(stopError.get()).isNull();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0))
                .as("stop must wait for in-flight service (~1.2s)").isGreaterThanOrEqualTo(1000L);
        assertThat(SlowServlet.destroyedAt).isGreaterThanOrEqualTo(SlowServlet.returnedAt);

        // stop 完成后：404（不可达，非 503）
        HttpResponse<String> after = get("/slow");
        assertThat(after.statusCode()).as("stopped context must 404; body=" + after.body()).isEqualTo(404);
        assertThat(after.body()).contains("404 Not Found");
        assertThat(after.headers().firstValue("retry-after")).isEmpty();
        assertThat(get("/ping").statusCode()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // m1：热部署并发 add/remove/contexts/context 不抛 AIOOBE / CME
    // ------------------------------------------------------------------

    @Test
    void concurrentContextMapMutationAndSnapshotsNeverThrow() throws Exception {
        DefaultScheduler scheduler = new DefaultScheduler(1);
        ServletContainer container = new ServletContainer("", "localhost", scheduler);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch readersStarted = new CountDownLatch(3);
        List<Thread> threads = new ArrayList<>();

        for (int m = 0; m < 2; m++) {
            final int id = m;
            Thread mutator = new Thread(() -> {
                for (int i = 0; i < 250 && error.get() == null; i++) {
                    String path = "/m" + id + "-" + i;
                    try {
                        container.addContext(path);
                        container.setContextAttribute("attr-" + path, "v");
                        container.contexts();
                        container.context(path);
                        container.removeContext(path);
                    } catch (Throwable t) {
                        error.compareAndSet(null, t);
                    }
                }
            }, "r7-map-mutator-" + id);
            threads.add(mutator);
            mutator.start();
        }
        for (int r = 0; r < 3; r++) {
            Thread reader = new Thread(() -> {
                readersStarted.countDown();
                while (!stop.get() && error.get() == null) {
                    try {
                        container.contexts();
                        container.context();
                        container.context("");
                        container.host().contexts();
                        container.host().defaultContext();
                        container.setSessionStoreFactory(null);
                    } catch (Throwable t) {
                        error.compareAndSet(null, t);
                    }
                }
            }, "r7-map-reader-" + r);
            threads.add(reader);
            reader.start();
        }
        readersStarted.await(5, TimeUnit.SECONDS);
        // 等 mutator 完成（前 2 个线程）
        threads.get(0).join(20_000);
        threads.get(1).join(20_000);
        stop.set(true);
        for (Thread t : threads) {
            t.join(10_000);
        }
        scheduler.shutdown();
        assertThat(error.get()).as("concurrent contexts()/addContext/removeContext must not throw")
                .isNull();
        assertThat(container.context("")).isNotNull();
    }
}
