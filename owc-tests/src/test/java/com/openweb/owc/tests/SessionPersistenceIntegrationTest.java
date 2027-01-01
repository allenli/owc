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
import java.util.stream.Stream;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * Phase 6：会话持久化跨重启集成测试（session.persistence=file）。
 */
class SessionPersistenceIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    public static class CounterServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpSession session = req.getSession();
            Integer count = (Integer) session.getAttribute("count");
            count = count == null ? 1 : count + 1;
            session.setAttribute("count", count);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("count=" + count + ";new=" + session.isNew() + ";id=" + session.getId());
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

    private OwcServer startWithPersistence() throws Exception {
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, """
                { "session": { "persistence": "file", "storeDir": "work/sessions" } }
                """, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> ctx.addServlet("sess", CounterServlet.class).addMapping("/sess"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        return server;
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET();
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void sessionSurvivesServerRestartWhenFilePersistenceEnabled() throws Exception {
        startWithPersistence();
        HttpResponse<String> first = get("/sess", null);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).contains("count=1").contains("new=true");
        String setCookie = first.headers().allValues("set-cookie").stream()
                .filter(v -> v.startsWith("JSESSIONID=")).findFirst().orElseThrow();
        String cookiePair = setCookie.split(";", 2)[0];

        server.stop();
        server.destroy();
        server = null;

        // 文件存储已写入 work/sessions/*.session
        Path storeDir = tempDir.resolve("work").resolve("sessions");
        assertThat(storeDir).isDirectory();
        try (Stream<Path> files = Files.list(storeDir)) {
            assertThat(files.filter(p -> p.getFileName().toString().endsWith(".session")).count())
                    .isGreaterThanOrEqualTo(1);
        }

        // 重启（同一 baseDir / 同一 config）
        startWithPersistence();
        HttpResponse<String> second = get("/sess", cookiePair);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).contains("count=2").contains("new=false");
        assertThat(second.body()).contains("id=" + cookiePair.substring("JSESSIONID=".length()));
    }
}
