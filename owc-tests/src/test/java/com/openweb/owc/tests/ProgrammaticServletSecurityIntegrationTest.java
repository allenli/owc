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
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import jakarta.servlet.ServletRegistration;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.HttpMethodConstraintElement;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.servlet.ApplicationContextImpl;

/**
 * 2026-12-26 R6 严格审查回归（r6-servlet S-01，Blocker）：程序化
 * {@code ServletRegistration.Dynamic.setServletSecurity(...)} 不再静默 no-op，而是转成与 {@code @ServletSecurity}
 * 等价的 SecurityConstraint 并执行（角色 / DENY / HTTP 方法约束 / CONFIDENTIAL）。
 */
class ProgrammaticServletSecurityIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();

    public static class OkServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("prog-ok");
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            doGet(req, resp);
        }
    }

    private void start(Consumer<ApplicationContextImpl> app) throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"), "alice=secret,admin\nbob=bobpw,user\n",
                StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp(app).start();
    }

    @AfterEach
    void stop() throws Exception {
        if (server != null) {
            server.stop();
        }
    }

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.US_ASCII));
    }

    private HttpResponse<String> request(String method, String path, String auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10));
        if (auth != null) {
            b.header("Authorization", auth);
        }
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.ofString("x=1");
        b.method(method, "POST".equals(method) ? body : HttpRequest.BodyPublishers.noBody());
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void setServletSecurityRolesAreEnforced() throws Exception {
        AtomicReference<Set<String>> conflicts = new AtomicReference<>();
        start(app -> {
            ServletRegistration.Dynamic reg = app.addServlet("prog", OkServlet.class);
            reg.addMapping("/prog/*");
            conflicts.set(reg.setServletSecurity(new ServletSecurityElement(
                    new HttpConstraintElement(ServletSecurity.TransportGuarantee.NONE, "admin"))));
        });
        assertThat(conflicts.get()).as("S-01：返回空冲突集（全部应用）").isEmpty();
        assertThat(request("GET", "/prog/x", null).statusCode()).as("匿名 → 401").isEqualTo(401);
        HttpResponse<String> alice = request("GET", "/prog/x", basic("alice", "secret"));
        assertThat(alice.statusCode()).as("admin 用户 → 200").isEqualTo(200);
        assertThat(alice.body()).isEqualTo("prog-ok");
        assertThat(request("GET", "/prog/x", basic("bob", "bobpw")).statusCode()).as("非 admin 已认证 → 403").isEqualTo(403);
    }

    @Test
    void setServletSecurityDenyMethodConstraintAndTransportGuaranteeAreEnforced() throws Exception {
        start(app -> {
            ServletRegistration.Dynamic deny = app.addServlet("deny", OkServlet.class);
            deny.addMapping("/deny/*");
            deny.setServletSecurity(new ServletSecurityElement(
                    new HttpConstraintElement(ServletSecurity.EmptyRoleSemantic.DENY)));

            ServletRegistration.Dynamic method = app.addServlet("method", OkServlet.class);
            method.addMapping("/method/*");
            method.setServletSecurity(new ServletSecurityElement(
                    new HttpConstraintElement(ServletSecurity.EmptyRoleSemantic.PERMIT),
                    List.of(new HttpMethodConstraintElement("POST",
                            new HttpConstraintElement(ServletSecurity.TransportGuarantee.NONE, "admin")))));

            ServletRegistration.Dynamic tls = app.addServlet("tls", OkServlet.class);
            tls.addMapping("/tls/*");
            tls.setServletSecurity(new ServletSecurityElement(
                    new HttpConstraintElement(ServletSecurity.TransportGuarantee.CONFIDENTIAL, "admin")));
        });
        assertThat(request("GET", "/deny/x", null).statusCode()).as("DENY（空 auth-constraint，与 @ServletSecurity 同语义）→ 匿名 401 挑战").isEqualTo(401);
        assertThat(request("GET", "/deny/x", basic("alice", "secret")).statusCode()).as("DENY → 已认证也 403").isEqualTo(403);

        assertThat(request("GET", "/method/x", null).statusCode()).as("base PERMIT → 匿名 GET 200").isEqualTo(200);
        assertThat(request("POST", "/method/x", null).statusCode()).as("POST 约束 admin → 匿名 401").isEqualTo(401);
        assertThat(request("POST", "/method/x", basic("bob", "bobpw")).statusCode()).as("POST 约束 → bob 403").isEqualTo(403);
        assertThat(request("POST", "/method/x", basic("alice", "secret")).statusCode()).as("POST 约束 → alice 200").isEqualTo(200);

        assertThat(request("GET", "/tls/x", basic("alice", "secret")).statusCode())
                .as("CONFIDENTIAL 在明文 HTTP 上拒绝 → 403").isEqualTo(403);
    }
}
