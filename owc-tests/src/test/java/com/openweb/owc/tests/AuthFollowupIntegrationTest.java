package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * 认证后续（2026-12-25，Servlet 6.0 内）：FORM 登录（{@code <form-login-config>} / {@code j_security_check} /
 * 保存请求回跳 / 错误页 / 会话身份）、{@code @ServletSecurity}/{@code @HttpConstraint}/{@code @HttpMethodConstraint}
 * 注解、{@code <security-role-ref>} 角色映射。
 */
class AuthFollowupIntegrationTest {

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
    // 夹具
    // ------------------------------------------------------------------

    private static String formWebXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>probe</servlet-name>
                    <servlet-class>owctest.web.AuthFollowupProbeServlet</servlet-class>
                  </servlet>
                  <servlet>
                    <servlet-name>refprobe</servlet-name>
                    <servlet-class>owctest.web.AuthFollowupProbeServlet</servlet-class>
                    <security-role-ref><role-name>manager</role-name><role-link>admin</role-link></security-role-ref>
                  </servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/probe/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/secure/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/user/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>refprobe</servlet-name><url-pattern>/ref/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>secure</web-resource-name>
                      <url-pattern>/secure/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>user</web-resource-name>
                      <url-pattern>/user/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>user</role-name></auth-constraint>
                  </security-constraint>
                  <login-config>
                    <auth-method>FORM</auth-method>
                    <realm-name>OWC-Form</realm-name>
                    <form-login-config>
                      <form-login-page>/login.html</form-login-page>
                      <form-error-page>/error.html</form-error-page>
                    </form-login-config>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """;
    }

    private Path writeApp(Path baseDir, String appName, String webXml, boolean formPages) throws Exception {
        Path app = baseDir.resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
        if (formPages) {
            Files.writeString(app.resolve("login.html"), "<html><body>FORM-LOGIN-PAGE</body></html>", StandardCharsets.UTF_8);
            Files.writeString(app.resolve("error.html"), "<html><body>FORM-ERROR-PAGE</body></html>", StandardCharsets.UTF_8);
        }
        return app;
    }

    private void writeRealm(Path baseDir, String content) throws Exception {
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"), content, StandardCharsets.UTF_8);
    }

    private void startDeploy(Path baseDir) throws Exception {
        server = OwcServerBuilder.create().baseDir(baseDir).port(0)
                .deploy(baseDir.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(String method, String path, String cookie, String[] headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** 提交 {@code j_security_check} 表单（application/x-www-form-urlencoded）。 */
    private HttpResponse<String> postForm(String path, String cookie, String form) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8));
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String cookie(HttpResponse<String> r, String previous) {
        for (String sc : r.headers().allValues("set-cookie")) {
            Matcher m = Pattern.compile("(JSESSIONID=[^;]+)").matcher(sc);
            if (m.find()) {
                return m.group(1);
            }
        }
        return previous;
    }

    private static String location(HttpResponse<String> r) {
        return r.headers().firstValue("location").orElse("");
    }

    /** FORM 登录/错误/回跳的 302 Location 按 Servlet 6.0 §5.5 必须为绝对 URL（TCK secform 客户端用 new URL(location)）。 */
    private String absolute(String path) {
        return "http://127.0.0.1:" + server.port() + path;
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

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private Path startFormApp(String name) throws Exception {
        Path base = tempDir.resolve("base-" + name);
        writeApp(base, name, formWebXml(), true);
        writeRealm(base, "alice=secret,admin\nbob=bobpw,user\ncarol=carolpw\n");
        startDeploy(base);
        awaitDeployed("/" + name + "/public/ok");
        return base;
    }

    // ------------------------------------------------------------------
    // 1) FORM：未认证 → 登录页 → j_security_check → 回跳保存请求
    // ------------------------------------------------------------------

    @Test
    void formLoginRedirectsToLoginPageAndReturnsToSavedRequest() throws Exception {
        startFormApp("secform");
        String ct = "/secform";

        // 未受约束路径：匿名可访问
        assertThat(get(ct + "/public/ok").statusCode()).isEqualTo(200);

        // 未认证访问受保护资源 → 302 到 form-login-page，并建立会话
        HttpResponse<String> r1 = get(ct + "/secure/info?x=1");
        assertThat(r1.statusCode()).isEqualTo(302);
        assertThat(location(r1)).isEqualTo(absolute(ct + "/login.html"));
        String ck = cookie(r1, null);
        assertThat(ck).as("FORM 拦截应建立会话（Set-Cookie JSESSIONID）").isNotNull();

        // 登录页（静态）可匿名访问
        HttpResponse<String> lp = get(ct + "/login.html", "Cookie", ck);
        assertThat(lp.statusCode()).isEqualTo(200);
        assertThat(lp.body()).contains("FORM-LOGIN-PAGE");

        // 错误口令 → 302 到 form-error-page；仍未认证（再访受保护资源仍回登录页）
        HttpResponse<String> bad = postForm(ct + "/j_security_check", ck, "j_username=alice&j_password=wrong");
        assertThat(bad.statusCode()).isEqualTo(302);
        assertThat(location(bad)).isEqualTo(absolute(ct + "/error.html"));
        ck = cookie(bad, ck);
        HttpResponse<String> retry = get(ct + "/secure/info?x=1", "Cookie", ck);
        assertThat(retry.statusCode()).isEqualTo(302);
        assertThat(location(retry)).isEqualTo(absolute(ct + "/login.html"));
        ck = cookie(retry, ck);

        // 正确口令 → 302 回跳保存的原始请求（含 query）
        HttpResponse<String> ok = postForm(ct + "/j_security_check", ck, "j_username=alice&j_password=secret");
        assertThat(ok.statusCode()).isEqualTo(302);
        assertThat(location(ok)).isEqualTo(absolute(ct + "/secure/info?x=1"));
        ck = cookie(ok, ck);

        // 回跳后身份建立：authType=FORM / remoteUser=alice / principal=alice / admin 角色
        HttpResponse<String> info = get(ct + "/secure/info?x=1", "Cookie", ck);
        assertThat(info.statusCode()).isEqualTo(200);
        assertThat(info.body())
                .contains("authType=FORM").contains("remoteUser=alice").contains("principal=alice")
                .contains("isAdmin=true").contains("isUser=false");

        // 会话身份跨请求保持（无需再次登录）
        assertThat(get(ct + "/secure/info", "Cookie", ck).statusCode()).isEqualTo(200);

        // GET /j_security_check（非 POST）→ 302 回登录页
        assertThat(location(get(ct + "/j_security_check", "Cookie", ck))).isEqualTo(absolute(ct + "/login.html"));
    }

    // ------------------------------------------------------------------
    // 1b) FORM：session fixation 防护（2026-12-26）—— 登录成功更换会话 ID
    // ------------------------------------------------------------------

    @Test
    void formLoginRotatesSessionIdToPreventFixation() throws Exception {
        startFormApp("secform");
        String ct = "/secform";

        // 未认证访问受保护资源 → 302 登录页 + 建立会话（旧 JSESSIONID）
        HttpResponse<String> r1 = get(ct + "/secure/info?x=1");
        assertThat(r1.statusCode()).isEqualTo(302);
        assertThat(location(r1)).isEqualTo(absolute(ct + "/login.html"));
        String oldCk = cookie(r1, null);
        assertThat(oldCk).as("FORM 拦截应建立会话").isNotNull();

        // 登录成功 → Set-Cookie 新 JSESSIONID（≠ 旧 ID），仍 302 回跳保存请求
        HttpResponse<String> ok = postForm(ct + "/j_security_check", oldCk, "j_username=alice&j_password=secret");
        assertThat(ok.statusCode()).isEqualTo(302);
        assertThat(location(ok)).isEqualTo(absolute(ct + "/secure/info?x=1"));
        String newCk = cookie(ok, oldCk);
        assertThat(newCk).as("登录成功后应轮换会话 ID（Set-Cookie 新 JSESSIONID）").isNotEqualTo(oldCk);

        // 新 cookie 已认证（回跳页面 200；会话身份/属性保留）
        HttpResponse<String> info = get(ct + "/secure/info?x=1", "Cookie", newCk);
        assertThat(info.statusCode()).isEqualTo(200);
        assertThat(info.body()).contains("remoteUser=alice").contains("isAdmin=true");

        // 旧 ID 失效：再带旧 cookie 访问受保护资源 → 未认证（302 回登录页），而不是 200
        HttpResponse<String> stale = get(ct + "/secure/info?x=1", "Cookie", oldCk);
        assertThat(stale.statusCode()).isEqualTo(302);
        assertThat(location(stale)).isEqualTo(absolute(ct + "/login.html"));

        // 已认证（会话身份已恢复）再次 POST j_security_check → 幂等，不再轮换 ID
        HttpResponse<String> again = postForm(ct + "/j_security_check", newCk, "j_username=alice&j_password=secret");
        assertThat(again.statusCode()).isEqualTo(302);
        assertThat(cookie(again, newCk)).isEqualTo(newCk);
        assertThat(get(ct + "/secure/info", "Cookie", newCk).statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 2) FORM：角色不足 403；programmatic logout 清除会话身份
    // ------------------------------------------------------------------

    @Test
    void formLoginRoleForbiddenAndLogoutClearsSessionIdentity() throws Exception {
        startFormApp("secform");
        String ct = "/secform";

        // bob（user 角色）登录 → 可访问 /user/*，访问 /secure/*（admin）→ 403
        HttpResponse<String> r = get(ct + "/user/info");
        assertThat(r.statusCode()).isEqualTo(302);
        String ck = cookie(r, null);
        HttpResponse<String> login = postForm(ct + "/j_security_check", ck, "j_username=bob&j_password=bobpw");
        assertThat(login.statusCode()).isEqualTo(302);
        assertThat(location(login)).isEqualTo(absolute(ct + "/user/info"));
        ck = cookie(login, ck);

        HttpResponse<String> ui = get(ct + "/user/info", "Cookie", ck);
        assertThat(ui.statusCode()).isEqualTo(200);
        assertThat(ui.body()).contains("authType=FORM").contains("remoteUser=bob")
                .contains("isUser=true").contains("isAdmin=false");
        assertThat(get(ct + "/secure/info", "Cookie", ck).statusCode()).isEqualTo(403);

        // 已登录用户也可访问未约束的 /probe/*；logout 后会话身份清除
        HttpResponse<String> who = get(ct + "/probe/who", "Cookie", ck);
        assertThat(who.statusCode()).isEqualTo(200);
        assertThat(who.body()).contains("remoteUser=bob").contains("authType=FORM");
        HttpResponse<String> lo = get(ct + "/probe/who?action=logout", "Cookie", ck);
        assertThat(lo.statusCode()).isEqualTo(200);
        assertThat(lo.body()).contains("authType=null").contains("remoteUser=null");
        HttpResponse<String> after = get(ct + "/user/info", "Cookie", ck);
        assertThat(after.statusCode()).isEqualTo(302);
        assertThat(location(after)).isEqualTo(absolute(ct + "/login.html"));
    }

    // ------------------------------------------------------------------
    // 3) FORM：request.authenticate 重定向 + 已登录返回 true；request.login 会话保持
    // ------------------------------------------------------------------

    @Test
    void formAuthenticateRedirectsAndLoginPersistsInSession() throws Exception {
        startFormApp("secform");
        String ct = "/secform";

        // authenticate（未认证）→ 保存请求并 302 到登录页
        HttpResponse<String> a1 = get(ct + "/probe/who?action=authenticate");
        assertThat(a1.statusCode()).isEqualTo(302);
        assertThat(location(a1)).isEqualTo(absolute(ct + "/login.html"));
        String ck = cookie(a1, null);
        HttpResponse<String> login = postForm(ct + "/j_security_check", ck, "j_username=alice&j_password=secret");
        assertThat(login.statusCode()).isEqualTo(302);
        assertThat(location(login)).isEqualTo(absolute(ct + "/probe/who?action=authenticate"));
        ck = cookie(login, ck);
        // 已登录时 authenticate 返回 true → servlet 继续写出状态
        HttpResponse<String> a2 = get(ct + "/probe/who?action=authenticate", "Cookie", ck);
        assertThat(a2.statusCode()).isEqualTo(200);
        assertThat(a2.body()).contains("authType=FORM").contains("remoteUser=alice");

        // 全新会话：程序化 request.login 成功 → 身份写入会话 → 后续受保护请求 200
        HttpResponse<String> lr = get(ct + "/probe/who?action=login&u=alice&p=secret");
        assertThat(lr.statusCode()).isEqualTo(200);
        assertThat(lr.body()).contains("authType=FORM").contains("remoteUser=alice").contains("isAdmin=true");
        String ck2 = cookie(lr, null);
        assertThat(ck2).isNotNull();
        assertThat(get(ct + "/secure/info", "Cookie", ck2).statusCode()).isEqualTo(200);

        // 程序化 login 失败 → 401
        HttpResponse<String> bad = get(ct + "/probe/who?action=login&u=alice&p=bad");
        assertThat(bad.statusCode()).isEqualTo(401);
        assertThat(bad.body()).contains("login-failed");
    }

    // ------------------------------------------------------------------
    // 4) @ServletSecurity / @HttpConstraint / @HttpMethodConstraint（ASM 注解扫描）
    // ------------------------------------------------------------------

    private Path buildAnnotatedApp() throws Exception {
        Path base = tempDir.resolve("base-ann");
        Path app = base.resolve("apps").resolve("secann");
        Path classes = app.resolve("WEB-INF").resolve("classes");
        Files.createDirectories(classes);
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("realm.properties"),
                "alice=secret,admin\nbob=bobpw,operator\ncarol=carolpw\n", StandardCharsets.UTF_8);
        Path srcDir = tempDir.resolve("ann-src");
        Files.createDirectories(srcDir.resolve("demo"));
        Files.writeString(srcDir.resolve("demo").resolve("AnnSecServlet.java"), """
                package demo;
                import java.io.IOException;
                import jakarta.servlet.annotation.*;
                import jakarta.servlet.http.*;
                @WebServlet("/ann/*")
                @ServletSecurity(
                    value = @HttpConstraint(rolesAllowed = {"admin"}),
                    httpMethodConstraints = {
                        @HttpMethodConstraint(value = "POST", rolesAllowed = {"operator"}),
                        @HttpMethodConstraint(value = "DELETE", rolesAllowed = {"admin"},
                            transportGuarantee = ServletSecurity.TransportGuarantee.CONFIDENTIAL)
                    })
                public class AnnSecServlet extends HttpServlet {
                    private static final long serialVersionUID = 1L;
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException { echo(req, resp); }
                    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException { echo(req, resp); }
                    protected void doDelete(HttpServletRequest req, HttpServletResponse resp) throws IOException { echo(req, resp); }
                    private void echo(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("authType=" + req.getAuthType() + " user=" + req.getRemoteUser()
                            + " isAdmin=" + req.isUserInRole("admin") + " method=" + req.getMethod() + "\\n");
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(srcDir.resolve("demo").resolve("AnnOpenServlet.java"), """
                package demo;
                import java.io.IOException;
                import jakarta.servlet.annotation.*;
                import jakarta.servlet.http.*;
                @WebServlet("/ann-open/*")
                @ServletSecurity(@HttpConstraint(value = ServletSecurity.EmptyRoleSemantic.PERMIT))
                public class AnnOpenServlet extends HttpServlet {
                    private static final long serialVersionUID = 1L;
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("open user=" + req.getRemoteUser() + "\\n");
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(srcDir.resolve("demo").resolve("AnnDenyServlet.java"), """
                package demo;
                import java.io.IOException;
                import jakarta.servlet.annotation.*;
                import jakarta.servlet.http.*;
                @WebServlet("/ann-deny/*")
                @ServletSecurity(@HttpConstraint(ServletSecurity.EmptyRoleSemantic.DENY))
                public class AnnDenyServlet extends HttpServlet {
                    private static final long serialVersionUID = 1L;
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("deny-should-not-reach user=" + req.getRemoteUser() + "\\n");
                    }
                }
                """, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        java.io.ByteArrayOutputStream javacErr = new java.io.ByteArrayOutputStream();
        int rc = compiler.run(null, null, javacErr, "-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path"),
                srcDir.resolve("demo").resolve("AnnSecServlet.java").toString(),
                srcDir.resolve("demo").resolve("AnnOpenServlet.java").toString(),
                srcDir.resolve("demo").resolve("AnnDenyServlet.java").toString());
        assertThat(rc).as("compile annotated servlets: " + javacErr.toString(StandardCharsets.UTF_8)).isZero();
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-Ann</realm-name>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>operator</role-name></security-role>
                </web-app>
                """, StandardCharsets.UTF_8);
        return base;
    }

    @Test
    void servletSecurityAnnotationAppliesConstraintSemantics() throws Exception {
        Path base = buildAnnotatedApp();
        startDeploy(base);
        awaitDeployed("/secann/ann-open/x");

        // PERMIT（emptyRoleSemantic=PERMIT，无 roles）→ 匿名可访问
        HttpResponse<String> open = get("/secann/ann-open/x");
        assertThat(open.statusCode()).isEqualTo(200);
        assertThat(open.body()).contains("open user=null");

        // 显式 @HttpConstraint(EmptyRoleSemantic.DENY) → 匿名 401 挑战；已认证（任意角色）403
        // （Servlet 6.0：裸 @ServletSecurity 的 HttpConstraint 默认是 PERMIT；由 TCK security-annotations 验证）
        assertThat(get("/secann/ann-deny/x").statusCode()).isEqualTo(401);
        assertThat(get("/secann/ann-deny/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);

        // 类级 HttpConstraint(rolesAllowed={"admin"}) → GET 需 admin
        HttpResponse<String> noAuth = get("/secann/ann/x");
        assertThat(noAuth.statusCode()).isEqualTo(401);
        assertThat(noAuth.headers().firstValue("www-authenticate").orElse("")).isEqualTo("Basic realm=\"OWC-Ann\"");
        HttpResponse<String> aliceGet = get("/secann/ann/x", "Authorization", basic("alice", "secret"));
        assertThat(aliceGet.statusCode()).isEqualTo(200);
        assertThat(aliceGet.body()).contains("authType=BASIC").contains("user=alice").contains("isAdmin=true").contains("method=GET");
        assertThat(get("/secann/ann/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);

        // @HttpMethodConstraint(POST → operator) 覆盖类级约束：bob(operator) 200 / alice(admin) 403
        HttpResponse<String> bobPost = send("POST", "/secann/ann/x", null, new String[] {"Authorization", basic("bob", "bobpw")});
        assertThat(bobPost.statusCode()).isEqualTo(200);
        assertThat(bobPost.body()).contains("method=POST").contains("user=bob").contains("isAdmin=false");
        HttpResponse<String> alicePost = send("POST", "/secann/ann/x", null, new String[] {"Authorization", basic("alice", "secret")});
        assertThat(alicePost.statusCode()).isEqualTo(403);

        // @HttpMethodConstraint(DELETE, admin, transportGuarantee=CONFIDENTIAL)：明文 HTTP → 403（先于角色判定）
        HttpResponse<String> del = send("DELETE", "/secann/ann/x", null, new String[] {"Authorization", basic("alice", "secret")});
        assertThat(del.statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // 5) <security-role-ref>：按 servlet 的 role-name → role-link 映射
    // ------------------------------------------------------------------

    @Test
    void securityRoleRefMapsIsUserInRolePerServlet() throws Exception {
        startFormApp("secform");
        String ct = "/secform";

        HttpResponse<String> r = get(ct + "/secure/info");
        assertThat(r.statusCode()).isEqualTo(302);
        String ck = cookie(r, null);
        HttpResponse<String> login = postForm(ct + "/j_security_check", ck, "j_username=alice&j_password=secret");
        assertThat(login.statusCode()).isEqualTo(302);
        ck = cookie(login, ck);

        // refprobe（role-name=manager → role-link=admin）：isUserInRole("manager") == true（映射到 admin）
        HttpResponse<String> ref = get(ct + "/ref/who", "Cookie", ck);
        assertThat(ref.statusCode()).isEqualTo(200);
        assertThat(ref.body()).contains("remoteUser=alice").contains("isManager=true").contains("isAdmin=true");

        // probe（无 role-ref）：manager 未映射，且 alice 无 manager 角色 → false
        HttpResponse<String> plain = get(ct + "/probe/who", "Cookie", ck);
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.body()).contains("remoteUser=alice").contains("isManager=false").contains("isAdmin=true");
    }
}
