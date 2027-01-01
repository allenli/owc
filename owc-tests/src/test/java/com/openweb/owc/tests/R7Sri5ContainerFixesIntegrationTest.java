package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * R7 SR-5（Servlet/Container/Deployer 严格审查）确认项回归：
 *
 * <ol>
 *   <li><b>include 响应隔离（Servlet 6.0 §8.3）</b>：被 include 的资源不得修改响应头/状态/Cookie/重定向/错误，
 *       也不得 reset 调用方响应（对齐 Tomcat {@code Response} 的 {@code included} 判定）。此前
 *       {@code ResponseImpl.beginInclude()} 只拦截 setContentType/setContentLength(L)/setLocale；
 *       setHeader/addHeader/addCookie/setStatus/setCharacterEncoding/sendError/sendRedirect/reset 均会
 *       改写调用方响应。</li>
 *   <li><b>web.xml 遗留 URL 模式 × {@code @ServletSecurity} DD 覆盖（Servlet 6.0 §13.4.1）</b>：主/片段
 *       web.xml 中不带前导 {@code /} 的 {@code <url-pattern>admin/*</url-pattern>} 在部署期按兼容规则归一化
 *       为 {@code /admin/*} 参与匹配；DD 与注解的「相同 url-pattern」覆盖比较必须使用同一归一化结果，否则
 *       DD 约束（admin）与注解约束（user）同时生效 → 角色并集放宽，仅 user 角色可访问 DD 只允许 admin 的资源。</li>
 * </ol>
 */
class R7Sri5ContainerFixesIntegrationTest {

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

    private void startWebapp(java.util.function.Consumer<com.openweb.owc.servlet.ApplicationContextImpl> cfg)
            throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base-inc"))
                .port(0)
                .webapp(cfg)
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------------
    // 1) include 响应隔离
    // ------------------------------------------------------------------

    @Test
    void includeTargetCannotModifyHeadersStatusCookieRedirectOrError() throws Exception {
        startWebapp(ctx -> {
            ctx.addServlet("incCaller", new IncludeCallerServlet()).addMapping("/inc");
            ctx.addServlet("incTarget", new IncludeHeaderTargetServlet()).addMapping("/target");
            ctx.addServlet("resetCaller", new ResetCallerServlet()).addMapping("/reset-inc");
            ctx.addServlet("resetTarget", new ResetTargetServlet()).addMapping("/reset-target");
        });

        HttpResponse<String> r = get("/inc");
        assertThat(r.statusCode()).as("include 目标的 setStatus/sendError 必须被忽略").isEqualTo(200);
        assertThat(r.body()).as("被 include 资源只能写响应体").isEqualTo("ATB");
        assertThat(r.headers().firstValue("X-Target")).as("include 目标 setHeader/addHeader 必须被忽略").isEmpty();
        assertThat(r.headers().allValues("Set-Cookie")).as("include 目标 addCookie 必须被忽略").isEmpty();
        assertThat(r.headers().firstValue("Location")).as("include 目标 sendRedirect 必须被忽略").isEmpty();
        assertThat(r.headers().firstValue("Content-Type")).as("include 目标 setCharacterEncoding 不得改写 Content-Type")
                .isPresent().get().asString().containsIgnoringCase("UTF-8");

        HttpResponse<String> reset = get("/reset-inc");
        assertThat(reset.statusCode()).isEqualTo(200);
        assertThat(reset.body()).as("include 目标 reset() 不得清空调用方缓冲").isEqualTo("ATB");
        assertThat(reset.headers().firstValue("Content-Type")).isPresent();
    }

    public static class IncludeCallerServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("A");
            req.getRequestDispatcher("/target").include(req, resp);
            w.print("B");
            w.flush();
        }
    }

    /**
     * 在 include 中尝试所有「影响响应头/状态」的调用 + 一次 sendError/sendRedirect；随后仍写 "T"。
     * 修复后：除写体外的调用全部被忽略，调用方正常得到 200 "ATB"。
     */
    public static class IncludeHeaderTargetServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setHeader("X-Target", "1");
            resp.addHeader("X-Target", "2");
            resp.addCookie(new Cookie("evil", "1"));
            resp.setStatus(418);
            resp.setCharacterEncoding("UTF-16");
            resp.sendError(404, "nope");
            resp.sendRedirect("/elsewhere");
            resp.getWriter().print("T");
        }
    }

    public static class ResetCallerServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("A");
            req.getRequestDispatcher("/reset-target").include(req, resp);
            w.print("B");
            w.flush();
        }
    }

    /** include 目标调用 reset()：必须被忽略（不得清空调用方已写缓冲/头）。 */
    public static class ResetTargetServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.reset();
            resp.getWriter().print("T");
        }
    }

    // ------------------------------------------------------------------
    // 2) web.xml legacy 无前导 '/' 模式 × @ServletSecurity 覆盖
    // ------------------------------------------------------------------

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>legacyLeadingSlash</web-resource-name>
                  <url-pattern>admin/*</url-pattern>
                </web-resource-collection>
                <auth-constraint><role-name>admin</role-name></auth-constraint>
              </security-constraint>
              <login-config>
                <auth-method>BASIC</auth-method>
                <realm-name>R7-SR5</realm-name>
              </login-config>
              <security-role><role-name>admin</role-name></security-role>
              <security-role><role-name>user</role-name></security-role>
            </web-app>
            """;

    private static final String LEGACY_PATTERN_SERVLET = """
            package owctest.r7;

            import java.io.IOException;

            import jakarta.servlet.annotation.HttpConstraint;
            import jakarta.servlet.annotation.ServletSecurity;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;

            @ServletSecurity(@HttpConstraint(rolesAllowed = { "user" }))
            @WebServlet(name = "LegacyPatternServlet", urlPatterns = { "/admin/*" })
            public class LegacyPatternServlet extends HttpServlet {
                private static final long serialVersionUID = 1L;

                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    response.setContentType("text/plain;charset=UTF-8");
                    response.getWriter().write("legacy user=" + request.getUserPrincipal().getName());
                }
            }
            """;

    private Path buildLegacyApp() throws Exception {
        Path base = tempDir.resolve("base-dd");
        Path app = base.resolve("apps").resolve("legacyapp");
        Path classes = app.resolve("WEB-INF").resolve("classes");
        Files.createDirectories(classes);
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), WEB_XML, StandardCharsets.UTF_8);

        Path srcDir = tempDir.resolve("r7-sr5-src");
        Path pkg = srcDir.resolve("owctest").resolve("r7");
        Files.createDirectories(pkg);
        Path servlet = pkg.resolve("LegacyPatternServlet.java");
        Files.writeString(servlet, LEGACY_PATTERN_SERVLET, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        java.io.ByteArrayOutputStream javacErr = new java.io.ByteArrayOutputStream();
        int rc = compiler.run(null, null, javacErr, "-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path"), servlet.toString());
        assertThat(rc).as("compile annotated servlet: " + javacErr.toString(StandardCharsets.UTF_8)).isZero();

        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"),
                "admin1=secret,admin\nuser1=secret,user\n", StandardCharsets.UTF_8);
        return base;
    }

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get(path).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    @Test
    void descriptorLegacyPatternOverridesServletSecurityAnnotation() throws Exception {
        Path base = buildLegacyApp();
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/legacyapp/admin/x");

        // web.xml 的 admin/* 约束（归一化后 /admin/*）必须压制同 pattern 的 @ServletSecurity(user)。
        HttpResponse<String> anon = get("/legacyapp/admin/x");
        assertThat(anon.statusCode()).as("匿名访问受约束资源必须 401").isEqualTo(401);

        HttpResponse<String> adminUser = get("/legacyapp/admin/x", "Authorization", basic("admin1", "secret"));
        assertThat(adminUser.statusCode()).as("DD 允许的 admin 角色应可访问").isEqualTo(200);
        assertThat(adminUser.body()).contains("legacy user=admin1");

        HttpResponse<String> onlyUser = get("/legacyapp/admin/x", "Authorization", basic("user1", "secret"));
        assertThat(onlyUser.statusCode())
                .as("DD 的 admin/* 约束必须压制 @ServletSecurity(user)：仅 user 角色不得访问（Servlet 6.0 §13.4.1）")
                .isEqualTo(403);
    }
}
