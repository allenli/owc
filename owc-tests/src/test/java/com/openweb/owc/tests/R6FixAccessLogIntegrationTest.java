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

import jakarta.servlet.AsyncContext;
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
 * R6 修复回归（M11/M12）：访问日志最终字段 + 敏感数据脱敏。
 */
class R6FixAccessLogIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    public static class AsyncStatusServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            AsyncContext ac = req.startAsync();
            new Thread(() -> {
                try {
                    Thread.sleep(400L);
                    resp.setStatus(201);
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("async-body-0123456789"); // 21 bytes
                } catch (Exception e) {
                    // ignore
                } finally {
                    ac.complete();
                }
            }, "r6fix-async-worker").start();
        }
    }

    public static class HelloServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("Hello, access log!"); // 18 bytes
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

    private Path base;

    private void start(String pattern) throws Exception {
        base = tempDir.resolve("base-" + System.nanoTime());
        Files.createDirectories(base.resolve("conf"));
        Path conf = base.resolve("conf").resolve("server.json");
        Files.writeString(conf, "{ \"accessLog\": { \"enabled\": true, \"pattern\": \"" + pattern
                + "\", \"dir\": \"logs\" } }", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).configFile(conf).port(0)
                .webapp(ctx -> {
                    var async = ctx.addServlet("async", AsyncStatusServlet.class);
                    async.setAsyncSupported(true); // M9：注册默认 false，显式声明
                    async.addMapping("/a");
                    ctx.addServlet("hello", HelloServlet.class).addMapping("/hello");
                }).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String awaitAccessLog(String mustContain) throws Exception {
        Path log = base.resolve("logs").resolve("access.log");
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (Files.isRegularFile(log)) {
                String text = Files.readString(log, StandardCharsets.UTF_8);
                if (text.contains(mustContain)) {
                    return text;
                }
            }
            Thread.sleep(20);
        }
        return Files.isRegularFile(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
    }

    /** M11：异步响应访问日志记录最终状态 201 / 21B / ~400ms（而非 200 / - / 2ms）。 */
    @Test
    void asyncAccessLogRecordsFinalStatusBytesAndDuration() throws Exception {
        start("%h \\\"%r\\\" %>s %b %D");
        HttpResponse<String> r = get("/a");
        assertThat(r.statusCode()).isEqualTo(201);
        assertThat(r.body()).isEqualTo("async-body-0123456789");
        String text = awaitAccessLog("GET /a HTTP/1.1");
        assertThat(text).contains("\"GET /a HTTP/1.1\" 201 21 ");
        String line = text.lines().filter(l -> l.contains("GET /a HTTP/1.1")).findFirst().orElse("");
        String[] parts = line.split(" ");
        assertThat(parts).hasSizeGreaterThanOrEqualTo(5);
        long micros = Long.parseLong(parts[parts.length - 1]);
        assertThat(micros).as("async duration must cover the ~400ms async work, was " + micros + "us")
                .isGreaterThanOrEqualTo(350_000L);
    }

    /** M11 同步回归：状态/字节/耗时仍正确（非异步路径不回归）。 */
    @Test
    void syncAccessLogStillRecordsStatusBytes() throws Exception {
        start("%h %l %u %t \\\"%r\\\" %>s %b");
        HttpResponse<String> r = get("/hello?x=1", "User-Agent", "agent-sync");
        assertThat(r.statusCode()).isEqualTo(200);
        String text = awaitAccessLog("GET /hello");
        assertThat(text).contains("\"GET /hello?x=1 HTTP/1.1\" 200 18");
    }

    /** M12：查询串敏感值脱敏 + Authorization 头脱敏，同时保留非敏感字段与请求行格式。 */
    @Test
    void sensitiveQueryAndAuthorizationAreMasked() throws Exception {
        start("%h \\\"%r\\\" %>s %b %q %{Authorization}i %{User-Agent}i");
        HttpResponse<String> r = get("/hello?password=SuperSecret123&token=tok_ABC&api_key=KEY999&x=1",
                "Authorization", "Bearer top-secret-token", "User-Agent", "agent-mask-test");
        assertThat(r.statusCode()).isEqualTo(200);
        String text = awaitAccessLog("GET /hello");
        assertThat(text).contains("password=***").contains("token=***").contains("api_key=***").contains("x=1");
        assertThat(text).doesNotContain("SuperSecret123").doesNotContain("tok_ABC").doesNotContain("KEY999");
        assertThat(text).doesNotContain("top-secret-token");
        assertThat(text).contains("Bearer ***");
        assertThat(text).contains("agent-mask-test");
        // %r 行格式保留（请求方法/URI/协议完整）
        assertThat(text).contains("\"GET /hello?password=***&token=***&api_key=***&x=1 HTTP/1.1\" 200");
    }
}
