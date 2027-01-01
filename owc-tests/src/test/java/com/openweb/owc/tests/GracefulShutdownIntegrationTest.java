package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.monitor.MetricNames;
import com.openweb.owc.security.Pbkdf2PasswordHash;

/**
 * 优雅关闭 drain（2026-12-26）：{@code server.shutdownGracePeriodSec} 生效。
 *
 * <p>语义：stop 时 ① 停接入（不再 accept；已有 keep-alive 连接上的新请求 → 503 + Connection: close）→
 * ② 等待在途 HTTP / 异步请求排空（至多 grace 秒）→ ③ 超时强制关闭并记录 warn →
 * ④ 停连接器 → 部署器 → Servlet 容器 → 管理面最后；drain 期间 /health/ready 返回 DOWN。</p>
 *
 * <p>覆盖：在途慢请求正常 200 完成且 stop 耗时≈请求耗时（非 grace 上限）、grace=0 立即强制、
 * keep-alive 连接新请求 503、超时强制、管理面 POST /api/v1/server/shutdown 仍 202 且 drain 生效、
 * /api/v1/health/ready 在 draining 期间 DOWN。</p>
 */
class GracefulShutdownIntegrationTest {

    @TempDir
    Path tempDir;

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
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /** 慢请求 Servlet：记录已进入（in-flight 已计数）后 sleep 指定毫秒，再写回 slow-ok。 */
    public static class SlowServlet extends HttpServlet {
        static volatile CountDownLatch started = new CountDownLatch(1);
        static volatile long delayMs = 800;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            started.countDown();
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("slow-ok");
        }
    }

    public static class PingServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("pong");
        }
    }

    private void resetSlow(long delayMs) {
        SlowServlet.started = new CountDownLatch(1);
        SlowServlet.delayMs = delayMs;
    }

    private void writeConfig(int graceSec) throws IOException {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"),
                "{\"server\":{\"shutdownGracePeriodSec\":" + graceSec + "}}", StandardCharsets.UTF_8);
    }

    private OwcServer startServer(int graceSec) throws Exception {
        writeConfig(graceSec);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("slow", SlowServlet.class).addMapping("/slow");
                    ctx.addServlet("ping", PingServlet.class).addMapping("/ping");
                })
                .start();
        return server;
    }

    private static Socket openSocket(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
        socket.setSoTimeout(8000);
        return socket;
    }

    private static void sendGet(Socket socket, String path) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** 读取一个完整 HTTP/1.1 响应（按 Content-Length；不处理 chunked/100-continue，测试夹具够用）。 */
    private static String readHttpResponse(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("EOF before end of response headers");
            }
            head.write(b);
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
            } else {
                state = b == '\r' ? 1 : 0;
            }
        }
        String headerText = head.toString(StandardCharsets.ISO_8859_1);
        int contentLength = 0;
        for (String line : headerText.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
            }
        }
        byte[] body = in.readNBytes(contentLength);
        return headerText + new String(body, StandardCharsets.UTF_8);
    }

    private static int statusOf(String raw) {
        if (raw == null || !raw.startsWith("HTTP/1.1 ")) {
            return -1;
        }
        try {
            return Integer.parseInt(raw.substring(9, 12));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void waitUntil(String what, long timeoutMs, java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    // ------------------------------------------------------------------
    // 1. 在途请求：stop 等待其完成（正常 200），且排空后立即结束（不空等 grace）
    // ------------------------------------------------------------------

    @Test
    void inFlightSlowRequestCompletesDuringDrainAndStopEndsWhenDrained() throws Exception {
        resetSlow(800);
        OwcServer s = startServer(3);
        int port = s.port();
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            Future<String> slow = pool.submit(() -> {
                try (Socket socket = openSocket(port)) {
                    sendGet(socket, "/slow");
                    return readHttpResponse(socket.getInputStream());
                }
            });
            assertThat(SlowServlet.started.await(5, TimeUnit.SECONDS)).isTrue();

            long t0 = System.nanoTime();
            s.stop();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            String raw = slow.get(5, TimeUnit.SECONDS);
            assertThat(statusOf(raw)).as("raw=" + raw).isEqualTo(200);
            assertThat(raw).contains("slow-ok");

            // 必须真的等在途请求完成（≈800ms），但不能空等到 grace 上限（3s）
            assertThat(elapsedMs).as("stop waits for in-flight request").isGreaterThanOrEqualTo(600L);
            assertThat(elapsedMs).as("drain ends as soon as in-flight reaches 0 (grace=3s)")
                    .isLessThan(2600L);
            assertThat(s.getState()).isEqualTo(LifecycleState.STOPPED);
            // 2026-12-26：drain 指标（完成计数 + 累计耗时秒；无超时）
            assertThat(s.metricsRegistry().counter(MetricNames.HTTP_DRAIN_COMPLETED).get()).isEqualTo(1L);
            assertThat(s.metricsRegistry().counter(MetricNames.HTTP_DRAIN_TIMEOUTS).get()).isZero();
            assertThat(s.metricsRegistry().snapshot().get("owc.http.drain.seconds"))
                    .as("cumulative drain seconds").isGreaterThan(0.0);
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 2. grace=0：立即强制关闭（不等待慢请求；stop 快速返回）
    // ------------------------------------------------------------------

    @Test
    void graceZeroForcesImmediateShutdown() throws Exception {
        resetSlow(3000);
        OwcServer s = startServer(0);
        int port = s.port();
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            Future<String> slow = pool.submit(() -> {
                try (Socket socket = openSocket(port)) {
                    sendGet(socket, "/slow");
                    return readHttpResponse(socket.getInputStream());
                }
            });
            assertThat(SlowServlet.started.await(5, TimeUnit.SECONDS)).isTrue();

            long t0 = System.nanoTime();
            s.stop();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertThat(elapsedMs).as("grace=0 must not wait for the 3s slow request").isLessThan(1500L);
            assertThat(s.getState()).isEqualTo(LifecycleState.STOPPED);
            // 慢请求被强制中断/连接关闭：客户端不应拿到 200 正常响应
            assertThatThrownBy(() -> slow.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 3. drain 期间已有 keep-alive 连接上的新请求 → 503 + Connection: close；在途请求仍 200
    // ------------------------------------------------------------------

    @Test
    void newRequestOnKeepAliveConnectionGets503DuringDrain() throws Exception {
        resetSlow(1200);
        OwcServer s = startServer(3);
        int port = s.port();
        ExecutorService pool = Executors.newCachedThreadPool();
        Socket keepAlive = openSocket(port);
        try {
            // 先在该连接上做一次正常请求，确认 keep-alive 复用
            sendGet(keepAlive, "/ping");
            String first = readHttpResponse(keepAlive.getInputStream());
            assertThat(statusOf(first)).as("first=" + first).isEqualTo(200);
            assertThat(first).contains("pong");

            Future<String> slow = pool.submit(() -> {
                try (Socket socket = openSocket(port)) {
                    sendGet(socket, "/slow");
                    return readHttpResponse(socket.getInputStream());
                }
            });
            assertThat(SlowServlet.started.await(5, TimeUnit.SECONDS)).isTrue();

            AtomicReference<Throwable> stopError = new AtomicReference<>();
            Future<?> stopper = pool.submit(() -> {
                try {
                    s.stop();
                } catch (Throwable t) {
                    stopError.set(t);
                }
            });
            // 等待真正进入 drain（beginDrain 已执行：监听 socket 已关闭、draining=true）
            waitUntil("endpoint draining", 3000, () -> s.connector().endpoint().isDraining());
            assertThat(s.draining()).isTrue();

            // 同一 keep-alive 连接上的新请求：不再进入业务 → 503 + Connection: close
            sendGet(keepAlive, "/ping");
            String rejected = readHttpResponse(keepAlive.getInputStream());
            assertThat(statusOf(rejected)).as("rejected=" + rejected).isEqualTo(503);
            assertThat(rejected).contains("503 Service Unavailable");
            assertThat(rejected.toLowerCase(Locale.ROOT)).contains("connection: close");
            assertThat(rejected.toLowerCase(Locale.ROOT)).contains("retry-after: 1");
            // 503 后连接应被关闭
            assertThat(keepAlive.getInputStream().read()).as("connection closed after 503").isEqualTo(-1);

            // 在途慢请求不受影响，正常 200
            String slowRaw = slow.get(5, TimeUnit.SECONDS);
            assertThat(statusOf(slowRaw)).as("slow=" + slowRaw).isEqualTo(200);
            assertThat(slowRaw).contains("slow-ok");

            stopper.get(5, TimeUnit.SECONDS);
            assertThat(stopError.get()).isNull();
            assertThat(s.getState()).isEqualTo(LifecycleState.STOPPED);
        } finally {
            try {
                keepAlive.close();
            } catch (IOException ignored) {
                // 已关闭
            }
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 4. 超时：在途请求超过 grace → 记录/强制关闭，不等待慢请求自然结束
    // ------------------------------------------------------------------

    @Test
    void drainTimeoutForcesShutdownAfterGrace() throws Exception {
        resetSlow(4000);
        OwcServer s = startServer(1);
        int port = s.port();
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            Future<String> slow = pool.submit(() -> {
                try (Socket socket = openSocket(port)) {
                    sendGet(socket, "/slow");
                    return readHttpResponse(socket.getInputStream());
                }
            });
            assertThat(SlowServlet.started.await(5, TimeUnit.SECONDS)).isTrue();

            long t0 = System.nanoTime();
            s.stop();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertThat(elapsedMs).as("drain waits ~grace(1s) before forcing").isGreaterThanOrEqualTo(850L);
            assertThat(elapsedMs).as("must not wait for the whole 4s slow request").isLessThan(3000L);
            assertThat(s.getState()).isEqualTo(LifecycleState.STOPPED);
            // 2026-12-26：drain 指标（超时计数 + 累计耗时秒；未完成计数）
            assertThat(s.metricsRegistry().counter(MetricNames.HTTP_DRAIN_TIMEOUTS).get()).isEqualTo(1L);
            assertThat(s.metricsRegistry().counter(MetricNames.HTTP_DRAIN_COMPLETED).get()).isZero();
            assertThat(s.metricsRegistry().snapshot().get("owc.http.drain.seconds"))
                    .as("cumulative drain seconds").isGreaterThanOrEqualTo(1.0);
            assertThatThrownBy(() -> slow.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 5. 管理面 shutdown：仍先返回 202；drain 期间 /health/ready → 503 DOWN；在途请求完成
    // ------------------------------------------------------------------

    @Test
    void managementShutdownDrainsAndReadinessGoesDownDuringDrain() throws Exception {
        resetSlow(2500);
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        Files.writeString(conf.resolve("mgmt-users"), "admin:admin:" + hasher.hash("admin-token") + "\n",
                StandardCharsets.UTF_8);
        Files.writeString(conf.resolve("server.json"),
                "{\"server\":{\"shutdownGracePeriodSec\":4},\"management\":{\"rateLimitPerSec\":500}}",
                StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).management(0)
                .webapp(ctx -> ctx.addServlet("slow", SlowServlet.class).addMapping("/slow"))
                .start();
        OwcServer s = server;
        int bizPort = s.port();
        int mgmtPort = s.management().port();

        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            Future<String> slow = pool.submit(() -> {
                try (Socket socket = openSocket(bizPort)) {
                    sendGet(socket, "/slow");
                    return readHttpResponse(socket.getInputStream());
                }
            });
            assertThat(SlowServlet.started.await(5, TimeUnit.SECONDS)).isTrue();

            HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(2)).build();
            HttpResponse<String> shutdown = http.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + mgmtPort + "/api/v1/server/shutdown"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer admin-token")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(shutdown.statusCode()).as("body=" + shutdown.body()).isEqualTo(202);
            assertThat(shutdown.body()).contains("shutting-down");

            // 管理面 shutdown 有 1s 延迟；slow 请求 2.5s，因此存在约 1.5s 的 draining 窗口：
            // 期间 /health/ready 必须变为 503 DOWN（管理面最后才停）。
            boolean sawDown = false;
            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline) {
                try {
                    HttpResponse<String> ready = http.send(HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + mgmtPort + "/api/v1/health/ready"))
                            .timeout(Duration.ofMillis(800)).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    if (ready.statusCode() == 503 && ready.body().contains("DOWN")) {
                        sawDown = true;
                        break;
                    }
                } catch (IOException e) {
                    // 管理面已停止（drain 结束）：轮询太晚
                    break;
                }
                Thread.sleep(30);
            }
            assertThat(sawDown).as("health/ready must report 503 DOWN while draining").isTrue();

            // /api/v1/status 在 drain 期间暴露 draining=true（ready=false）；OwcServer.draining() 同步为 true
            HttpResponse<String> statusDuringDrain = http.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + mgmtPort + "/api/v1/status"))
                    .timeout(Duration.ofSeconds(2))
                    .header("Authorization", "Bearer admin-token")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(statusDuringDrain.statusCode()).as("status body=" + statusDuringDrain.body()).isEqualTo(200);
            assertThat(statusDuringDrain.body()).contains("\"draining\":true");
            assertThat(statusDuringDrain.body()).contains("\"ready\":false");
            assertThat(s.draining()).isTrue();

            // /api/v1/metrics 在 drain 期间可读：drain.inflight gauge ≥ 1（慢请求仍在途），async 指标存在
            HttpResponse<String> metricsDuringDrain = http.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + mgmtPort + "/api/v1/metrics"))
                    .timeout(Duration.ofSeconds(2))
                    .header("Authorization", "Bearer admin-token")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(metricsDuringDrain.statusCode()).isEqualTo(200);
            assertThat(metricsDuringDrain.body()).contains("\"owc.http.drain.inflight\"");
            assertThat(metricsDuringDrain.body()).contains("\"owc.async.active\"");
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("\"owc\\.http\\.drain\\.inflight\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)")
                    .matcher(metricsDuringDrain.body());
            assertThat(matcher.find()).as("drain.inflight present in metrics body").isTrue();
            assertThat(Double.parseDouble(matcher.group(1))).as("drain.inflight while slow request active")
                    .isGreaterThanOrEqualTo(1.0);

            // 在途慢请求仍应正常完成
            String slowRaw = slow.get(8, TimeUnit.SECONDS);
            assertThat(statusOf(slowRaw)).as("slow=" + slowRaw).isEqualTo(200);
            assertThat(slowRaw).contains("slow-ok");

            long stopDeadline = System.currentTimeMillis() + 6000;
            while (System.currentTimeMillis() < stopDeadline
                    && s.getState() != LifecycleState.STOPPED && s.getState() != LifecycleState.DESTROYED) {
                Thread.sleep(30);
            }
            assertThat(s.getState()).isIn(LifecycleState.STOPPED, LifecycleState.DESTROYED);
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 6. HTTP/2（h2c）：drain 期间已有连接上的新流 → 503；在途流正常 200 完成
    // ------------------------------------------------------------------

    @Test
    void http2DrainRejectsNewStreamsWith503AndCompletesInFlightStream() throws Exception {
        resetSlow(1000);
        OwcServer s = startServer(3);
        int port = s.port();
        ExecutorService pool = Executors.newCachedThreadPool();
        try (H2TestClient client = new H2TestClient(port)) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/slow");
            assertThat(SlowServlet.started.await(5, TimeUnit.SECONDS)).isTrue();

            AtomicReference<Throwable> stopError = new AtomicReference<>();
            Future<?> stopper = pool.submit(() -> {
                try {
                    s.stop();
                } catch (Throwable t) {
                    stopError.set(t);
                }
            });
            waitUntil("endpoint draining", 3000, () -> s.connector().endpoint().isDraining());

            // 同一 h2c 连接上的新流：draining → 503
            client.sendGet(3, "/ping");
            H2TestClient.Response rejected = client.await(3);
            assertThat(rejected.status).as("HTTP/2 new stream during drain").isEqualTo(503);
            assertThat(rejected.bodyText()).contains("503 Service Unavailable");

            // 在途流（stream 1）不受影响：正常 200 + slow-ok
            H2TestClient.Response inFlight = client.await(1);
            assertThat(inFlight.status).as("HTTP/2 in-flight stream").isEqualTo(200);
            assertThat(inFlight.bodyText()).isEqualTo("slow-ok");

            stopper.get(5, TimeUnit.SECONDS);
            assertThat(stopError.get()).isNull();
            assertThat(s.getState()).isEqualTo(LifecycleState.STOPPED);
        } finally {
            pool.shutdownNow();
        }
    }
}
