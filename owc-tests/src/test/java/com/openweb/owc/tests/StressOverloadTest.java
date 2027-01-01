package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
 * Phase 7：压力/过载语义测试——
 * (a) Worker 池满载（maxThreads=2, queue=1）→ 第 4 个请求 503 + 断连，排队请求最终成功；
 * (b) 连接上限（maxConnections=8）→ 第 9 条连接被立即关闭，释放后恢复。
 */
class StressOverloadTest {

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

    public static class SlowServlet extends HttpServlet {
        static final AtomicInteger ENTERED = new AtomicInteger();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ENTERED.incrementAndGet();
            long delay = 1200;
            String ms = req.getParameter("ms");
            if (ms != null) {
                try {
                    delay = Long.parseLong(ms);
                } catch (NumberFormatException ignored) {
                    // 默认延迟
                }
            }
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("slow-ok");
        }
    }

    private OwcServer start(String configJson, boolean withSlow) throws Exception {
        Path base = tempDir.resolve("base-" + System.nanoTime());
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Path cfg = conf.resolve("server.json");
        Files.writeString(cfg, configJson, StandardCharsets.UTF_8);
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(base).configFile(cfg).port(0);
        if (withSlow) {
            builder.webapp(ctx -> ctx.addServlet("slow", SlowServlet.class).addMapping("/slow"));
        }
        server = builder.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        return server;
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private static String rawExchange(int port, String request) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[2048];
            try {
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    buf.write(chunk, 0, n);
                }
            } catch (SocketTimeoutException ignored) {
                // 读到超时视为结束（连接未关闭）
            }
            return buf.toString(StandardCharsets.ISO_8859_1);
        }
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
            Thread.sleep(20);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    // ------------------------------------------------------------------
    // (a) Worker 池满载 → 503 + 断连
    // ------------------------------------------------------------------

    @Test
    void workerPoolSaturationRejectsWith503AndRecovers() throws Exception {
        SlowServlet.ENTERED.set(0);
        start("""
                {"limits": {"maxThreads": 2, "maxQueueSize": 1,
                            "connectionTimeoutMs": 5000, "keepAliveTimeoutMs": 5000,
                            "headerTimeoutMs": 5000}}
                """, true);

        // 2 个慢请求占满 2 个 Worker
        CompletableFuture<HttpResponse<String>> f1 = http.sendAsync(
                HttpRequest.newBuilder(URI.create(url("/slow?ms=2000"))).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        CompletableFuture<HttpResponse<String>> f2 = http.sendAsync(
                HttpRequest.newBuilder(URI.create(url("/slow?ms=2000"))).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        waitUntil("2 workers entered servlet", 3000, () -> SlowServlet.ENTERED.get() >= 2);
        assertThat(SlowServlet.ENTERED.get()).isEqualTo(2);

        // 第 3 个请求进入容量为 1 的队列
        CompletableFuture<HttpResponse<String>> f3 = http.sendAsync(
                HttpRequest.newBuilder(URI.create(url("/slow?ms=2000"))).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        waitUntil("queue holds 1 task", 3000, () -> {
            Double queued = server.metricsRegistry().snapshot().get("owc.http.workers.queued");
            return queued != null && queued >= 1.0;
        });

        // 第 4 个请求：Worker 池拒绝 → 503 + Connection: close
        long t0 = System.currentTimeMillis();
        String raw503 = rawExchange(server.port(),
                "GET /slow?ms=50 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        long elapsed503 = System.currentTimeMillis() - t0;
        assertThat(statusOf(raw503)).as("raw=" + raw503).isEqualTo(503);
        assertThat(raw503).contains("503 Service Unavailable");
        assertThat(raw503.toLowerCase(java.util.Locale.ROOT)).contains("connection: close");
        assertThat(raw503.toLowerCase(java.util.Locale.ROOT)).contains("retry-after: 1");
        assertThat(elapsed503).as("rejection should be immediate, not queued (queued would wait ~2000ms)").isLessThan(1200); // R9-TEST-08：1000→1200ms，排队请求 sleep 1200→2000ms 保持区分度
        Double rejected = server.metricsRegistry().snapshot().get("owc.http.rejected");
        assertThat(rejected).as("owc.http.rejected counter").isNotNull().isGreaterThanOrEqualTo(1.0);

        // 已接收的 3 个请求最终全部成功
        for (CompletableFuture<HttpResponse<String>> future : List.of(f1, f2, f3)) {
            HttpResponse<String> r = future.get(15, TimeUnit.SECONDS);
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).isEqualTo("slow-ok");
        }

        // 过载解除后恢复健康
        HttpResponse<String> ok = http.send(
                HttpRequest.newBuilder(URI.create(url("/slow?ms=0"))).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).isEqualTo("slow-ok");
    }

    // ------------------------------------------------------------------
    // (b) 连接上限 → 立即关闭；释放后恢复
    // ------------------------------------------------------------------

    static final class HeldConnection implements AutoCloseable {
        final Socket socket;
        final BufferedInputStream in;

        HeldConnection(int port) throws IOException {
            socket = new Socket();
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            socket.setSoTimeout(3000);
            in = new BufferedInputStream(socket.getInputStream());
        }

        void send(String request) throws IOException {
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }

        String readResponse() throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int b = in.read();
                if (b < 0) {
                    return null;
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
            String h = head.toString(StandardCharsets.ISO_8859_1);
            int contentLength = 0;
            for (String line : h.split("\r\n")) {
                if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                    contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
                }
            }
            byte[] body = in.readNBytes(contentLength);
            return h + new String(body, StandardCharsets.ISO_8859_1);
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // best-effort
            }
        }
    }

    @Test
    void connectionLimitRejectsExcessConnectionsAndRecovers() throws Exception {
        start("""
                {"limits": {"maxConnections": 8, "keepAliveTimeoutMs": 30000, "sweepIntervalMs": 200}}
                """, false);

        List<HeldConnection> held = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                HeldConnection c = new HeldConnection(server.port());
                c.send("GET / HTTP/1.1\r\nHost: x\r\n\r\n");
                String response = c.readResponse();
                assertThat(statusOf(response)).as("held connection #" + i).isEqualTo(200);
                held.add(c);
            }
            waitUntil("8 active connections", 3000, () -> {
                Double active = server.metricsRegistry().snapshot().get("owc.connections.active");
                return active != null && active >= 8.0;
            });

            // 第 9 条连接：accept 后因超过 maxConnections 被立即关闭（无 HTTP 响应）
            try (Socket extra = new Socket()) {
                extra.connect(new InetSocketAddress("127.0.0.1", server.port()), 2000);
                extra.setSoTimeout(2500);
                boolean closedWithoutResponse;
                try {
                    extra.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n"
                            .getBytes(StandardCharsets.ISO_8859_1));
                    extra.getOutputStream().flush();
                    int b = extra.getInputStream().read();
                    closedWithoutResponse = b < 0;
                } catch (IOException e) {
                    closedWithoutResponse = true; // reset / broken pipe 也算被拒绝
                }
                assertThat(closedWithoutResponse).as("9th connection should be rejected immediately").isTrue();
            }

            // 释放一条 → 新连接恢复可用
            held.remove(0).close();
            waitUntil("active connections below 8", 3000, () -> {
                Double active = server.metricsRegistry().snapshot().get("owc.connections.active");
                return active != null && active < 8.0;
            });

            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                try (HeldConnection c = new HeldConnection(server.port())) {
                    c.send("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
                    String response = c.readResponse();
                    if (statusOf(response) == 200) {
                        assertThat(response).contains("200 OK");
                        return; // 恢复成功
                    }
                } catch (IOException ignored) {
                    Thread.sleep(50);
                }
            }
            throw new AssertionError("new connection did not recover after releasing one slot");
        } finally {
            for (HeldConnection c : held) {
                c.close();
            }
        }
    }
}
