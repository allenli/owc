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
 * R7-A4（R6 F-m2）回归：{@code ServletContext.getVirtualServerName()} 返回配置的 {@code host.name}；
 * 未配置时仍为 {@code localhost}；部署目录（动态 addContext）的应用同样生效。
 */
class R7FixServletA4HostNameTest {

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

    public static class VirtualHostServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("vsn=" + req.getServletContext().getVirtualServerName());
        }
    }

    private Path writeConfig(String json) throws IOException {
        Path cfg = tempDir.resolve("server.json");
        Files.writeString(cfg, json, StandardCharsets.UTF_8);
        return cfg;
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url(path)))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void virtualServerNameFollowsConfiguredHostName() throws Exception {
        Path cfg = writeConfig("""
                {
                  "host": { "name": "app.local" },
                  "engine": { "defaultHost": "app.local" }
                }
                """);
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(cfg).port(0).managementDisabled()
                .webapp(app -> app.addServlet("v", VirtualHostServlet.class).addMapping("/v"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        assertThat(server.servletContainer().servletContext().getVirtualServerName())
                .as("F-m2: ServletContext.getVirtualServerName() must return host.name").isEqualTo("app.local");
        HttpResponse<String> r = get("/v");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("vsn=app.local");
    }

    @Test
    void virtualServerNameDefaultsToLocalhost() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).managementDisabled()
                .webapp(app -> app.addServlet("v", VirtualHostServlet.class).addMapping("/v"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        assertThat(server.servletContainer().servletContext().getVirtualServerName()).isEqualTo("localhost");
        assertThat(get("/v").body()).isEqualTo("vsn=localhost");
    }

    @Test
    void deployedApplicationAlsoSeesConfiguredHostName() throws Exception {
        Path base = tempDir.resolve("deploy-base");
        Path app = base.resolve("apps").resolve("vsnapp");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>v</servlet-name>
                    <servlet-class>com.openweb.owc.tests.R7FixServletA4HostNameTest$VirtualHostServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>v</servlet-name><url-pattern>/v</url-pattern></servlet-mapping>
                </web-app>
                """, StandardCharsets.UTF_8);
        Path cfg = base.resolve("server.json");
        Files.writeString(cfg, """
                {
                  "host": { "name": "app.local" },
                  "engine": { "defaultHost": "app.local" }
                }
                """, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).configFile(cfg).port(0).managementDisabled()
                .deploy(base.resolve("apps"))
                .deployerConfig(com.openweb.owc.deployer.DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        long deadline = System.currentTimeMillis() + 15_000;
        HttpResponse<String> r = null;
        while (System.currentTimeMillis() < deadline) {
            r = get("/vsnapp/v");
            if (r.statusCode() != 404) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(r).isNotNull();
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).as("F-m2: deployed context (addContext after init) must also see host.name")
                .isEqualTo("vsn=app.local");
    }
}
