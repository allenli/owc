package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.Version;
import com.openweb.owc.core.lifecycle.LifecycleException;

/**
 * 2026-12-26 第四轮：配置中心「未接入」键接线测试（server.name / server.development /
 * connectors[0].name·protocol / host.name / engine.defaultHost / session.* 5 键）。
 *
 * <p>pidFile 仍属启动脚本层保留键（见 admin-console-design/configuration）；其余 11 个原「未接入」键在本轮生效。</p>
 */
class ConfigDefaultsWiringTest {

    @TempDir
    Path tempDir;

    /** 创建会话并输出 timeout / isNew。 */
    public static class SessionServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpSession session = req.getSession(true);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("timeout=" + session.getMaxInactiveInterval() + ";new=" + session.isNew());
        }
    }

    private OwcServer start(String configJson) throws Exception {
        Path cfg = tempDir.resolve("server.json");
        Files.writeString(cfg, configJson, StandardCharsets.UTF_8);
        return OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(cfg)
                .port(0)
                .managementDisabled()
                .webapp(ctx -> ctx.addServlet("s", SessionServlet.class).addMapping("/s"))
                .start();
    }

    @Test
    void serverConnectorHostAndSessionKeysAreWired() throws Exception {
        OwcServer server = start("""
                {
                  "server": { "name": "OWC-Audit", "development": true },
                  "connectors": [ { "name": "main-http", "port": 8080, "bind": "127.0.0.1", "protocol": "HTTP/1.1" } ],
                  "host": { "name": "app.local" },
                  "engine": { "defaultHost": "app.local" },
                  "session": { "cookieName": "OWCSID", "timeoutMin": 5, "httpOnly": false,
                               "sameSite": "Strict", "maxSessionsPerContext": 2 }
                }
                """);
        try {
            // server.name → /api/v1/status 的 server 字段（<name>/<version>）；默认值与 Version.serverInfo() 一致
            assertThat(server.serverInfo()).isEqualTo("OWC-Audit/" + Version.VERSION);
            // server.development=true 生效（等价 --debug）
            assertThat(server.development()).isTrue();
            // host.name / engine.defaultHost
            assertThat(server.servletContainer().host().name()).isEqualTo("app.local");
            assertThat(server.servletContainer().engine().defaultHost().name()).isEqualTo("app.local");
            // connectors[0].name / protocol
            assertThat(server.connector().config().name()).isEqualTo("main-http");
            assertThat(server.connector().config().protocol()).isEqualTo("HTTP/1.1");

            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3)).build();
            URI uri = URI.create("http://127.0.0.1:" + server.port() + "/s");

            // session.cookieName / timeoutMin / httpOnly / sameSite
            HttpResponse<String> first = client.send(HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(first.body()).isEqualTo("timeout=300;new=true");
            String setCookie = first.headers().allValues("set-cookie").stream()
                    .filter(v -> v.startsWith("OWCSID=")).findFirst().orElseThrow();
            assertThat(setCookie).contains("OWCSID=").contains("SameSite=Strict").doesNotContain("HttpOnly");

            // session.maxSessionsPerContext=2：前两个新会话成功；第三个新会话 → 上限（500）
            HttpResponse<String> second = client.send(HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(second.statusCode()).isEqualTo(200);
            assertThat(second.body()).endsWith(";new=true");
            HttpResponse<String> third = client.send(HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(third.statusCode()).as("maxSessionsPerContext=2 → 第 3 个新会话被拒").isEqualTo(500);
        } finally {
            server.stop();
        }
    }

    @Test
    void invalidConnectorProtocolFailsStartupFast() throws Exception {
        assertThatThrownBy(() -> start("""
                { "connectors": [ { "name": "http", "port": 8080, "bind": "127.0.0.1", "protocol": "AJP" } ] }
                """))
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("connectors[0].protocol");
    }

    @Test
    void mismatchedEngineDefaultHostFailsStartupFast() throws Exception {
        assertThatThrownBy(() -> start("""
                { "host": { "name": "a.local" }, "engine": { "defaultHost": "b.local" } }
                """))
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("engine.defaultHost");
    }

    @Test
    void invalidSessionValuesFailStartupFast() throws Exception {
        assertThatThrownBy(() -> start("""
                { "session": { "sameSite": "Bogus" } }
                """))
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("session.sameSite");
        assertThatThrownBy(() -> start("""
                { "session": { "cookieName": "bad;name" } }
                """))
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("session.cookieName");
    }
}
