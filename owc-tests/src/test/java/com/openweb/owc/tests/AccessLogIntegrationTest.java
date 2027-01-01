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
import java.util.List;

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
 * Phase 6：访问日志（CLF / combined / pattern）集成测试。
 */
class AccessLogIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    public static class AccessHelloServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("Hello, access log!");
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

    private OwcServer start(Path configFile) throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .webapp(ctx -> ctx.addServlet("hello", AccessHelloServlet.class).addMapping("/hello"));
        if (configFile != null) {
            builder.configFile(configFile);
        }
        server = builder.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        return server;
    }

    private HttpResponse<String> get(String path, String userAgent, String referer) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET();
        if (userAgent != null) {
            b.header("User-Agent", userAgent);
        }
        if (referer != null) {
            b.header("Referer", referer);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Path accessLog() {
        return tempDir.resolve("logs").resolve("access.log");
    }

    @Test
    void combinedFormatIsLoggedByDefault() throws Exception {
        start(null);
        HttpResponse<String> res = get("/hello?x=1", "access-test-agent", "http://example.test/ref");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("Hello, access log!");

        server.stop();

        List<String> lines = Files.readAllLines(accessLog(), StandardCharsets.UTF_8);
        assertThat(lines).hasSize(1);
        String line = lines.get(0);
        assertThat(line).contains(" - - [");
        assertThat(line).contains("\"GET /hello?x=1 HTTP/1.1\"");
        assertThat(line).contains(" 200 18 ");
        assertThat(line).contains("\"http://example.test/ref\"");
        assertThat(line).endsWith("\"access-test-agent\"");
    }

    @Test
    void clfPatternFromConfigOmitsRefererAndUserAgent() throws Exception {
        Path config = tempDir.resolve("clf-server.json");
        Files.writeString(config, """
                { "accessLog": { "enabled": true, "pattern": "clf", "dir": "logs" } }
                """, StandardCharsets.UTF_8);
        start(config);

        get("/hello", "clf-agent", "http://ref.test/");
        server.stop();

        List<String> lines = Files.readAllLines(accessLog(), StandardCharsets.UTF_8);
        assertThat(lines).hasSize(1);
        String line = lines.get(0);
        assertThat(line).contains("\"GET /hello HTTP/1.1\"").contains(" 200 18");
        assertThat(line).doesNotContain("clf-agent").doesNotContain("ref.test");
    }

    @Test
    void customPatternSupportsTokens() throws Exception {
        Path config = tempDir.resolve("custom-server.json");
        Files.writeString(config, """
                { "accessLog": { "enabled": true, "pattern": "%m %U %>s %D %{User-Agent}i" } }
                """, StandardCharsets.UTF_8);
        start(config);

        get("/hello", "custom-agent", null);
        server.stop();

        List<String> lines = Files.readAllLines(accessLog(), StandardCharsets.UTF_8);
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).startsWith("GET /hello 200 ").endsWith(" custom-agent");
        String[] parts = lines.get(0).split(" ");
        assertThat(parts).hasSizeGreaterThanOrEqualTo(4);
        Long.parseLong(parts[3]); // duration micros
    }

    @Test
    void accessLogCanBeDisabled() throws Exception {
        Path config = tempDir.resolve("off-server.json");
        Files.writeString(config, """
                { "accessLog": { "enabled": false } }
                """, StandardCharsets.UTF_8);
        start(config);

        assertThat(get("/hello", "off-agent", null).statusCode()).isEqualTo(200);
        server.stop();

        assertThat(accessLog()).doesNotExist();
    }
}
