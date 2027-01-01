package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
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
 * JSR-250 {@code @RolesAllowed} / {@code @DenyAll} / {@code @PermitAll}（2026-12-26，P2-1）端到端测试：
 * BASIC / FORM 下的认证挑战、角色判定、方法级覆盖类级、{@code <security-role-ref>} 映射、以及与
 * {@code <security-constraint>} / {@code @ServletSecurity} 的严格合并（交集）语义。
 */
class RolesAllowedIntegrationTest {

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

    /** alice=admin,user；bob=user；carol 无角色；dave=operator,admin。 */
    private static final String REALM = "alice=secret,admin,user\nbob=bobpw,user\ncarol=carolpw\ndave=davepw,operator,admin\n";

    private static String basicWebXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.RolesAllowedProbeServlet</servlet-class></servlet>
                  <servlet><servlet-name>refprobe</servlet-name><servlet-class>owctest.web.RolesAllowedRoleRefServlet</servlet-class>
                    <security-role-ref><role-name>manager</role-name><role-link>admin</role-link></security-role-ref>
                  </servlet>
                  <servlet><servlet-name>plainrefprobe</servlet-name><servlet-class>owctest.web.RolesAllowedRoleRefServlet</servlet-class></servlet>
                  <servlet><servlet-name>star</servlet-name><servlet-class>owctest.web.RolesAllowedStarServlet</servlet-class></servlet>
                  <servlet><servlet-name>doublestar</servlet-name><servlet-class>owctest.web.RolesAllowedDoubleStarServlet</servlet-class></servlet>
                  <servlet><servlet-name>empty</servlet-name><servlet-class>owctest.web.RolesAllowedEmptyServlet</servlet-class></servlet>
                  <servlet><servlet-name>deny</servlet-name><servlet-class>owctest.web.RolesAllowedDenyAllServlet</servlet-class></servlet>
                  <servlet><servlet-name>permit</servlet-name><servlet-class>owctest.web.RolesAllowedPermitAllServlet</servlet-class></servlet>
                  <servlet><servlet-name>svc</servlet-name><servlet-class>owctest.web.RolesAllowedServiceServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/probe/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/bothexplicit/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>refprobe</servlet-name><url-pattern>/ref/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>plainrefprobe</servlet-name><url-pattern>/refnomap/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>star</servlet-name><url-pattern>/star/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>doublestar</servlet-name><url-pattern>/double/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>empty</servlet-name><url-pattern>/empty/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>deny</servlet-name><url-pattern>/deny/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>permit</servlet-name><url-pattern>/permit/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>svc</servlet-name><url-pattern>/svc/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>url-user</web-resource-name>
                      <url-pattern>/bothexplicit/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>user</role-name></auth-constraint>
                  </security-constraint>
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-Roles</realm-name>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                  <security-role><role-name>operator</role-name></security-role>
                </web-app>
                """;
    }

    private static String formWebXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.RolesAllowedProbeServlet</servlet-class></servlet>
                  <servlet><servlet-name>empty</servlet-name><servlet-class>owctest.web.RolesAllowedEmptyServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/secure/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>empty</servlet-name><url-pattern>/empty/*</url-pattern></servlet-mapping>
                  <login-config>
                    <auth-method>FORM</auth-method>
                    <realm-name>OWC-RolesForm</realm-name>
                    <form-login-config>
                      <form-login-page>/login.html</form-login-page>
                      <form-error-page>/error.html</form-error-page>
                    </form-login-config>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                  <security-role><role-name>operator</role-name></security-role>
                </web-app>
                """;
    }

    private Path writeApp(Path baseDir, String appName, String webXml, boolean formPages) throws Exception {
        Path app = baseDir.resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
        if (formPages) {
            Files.writeString(app.resolve("login.html"), "<html><body>ROLES-LOGIN-PAGE</body></html>", StandardCharsets.UTF_8);
            Files.writeString(app.resolve("error.html"), "<html><body>ROLES-ERROR-PAGE</body></html>", StandardCharsets.UTF_8);
        }
        return app;
    }

    private void writeRealm(Path baseDir) throws Exception {
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"), REALM, StandardCharsets.UTF_8);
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
        return send("GET", path, null, headers);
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

    private HttpResponse<String> postForm(String path, String cookie, String form) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8));
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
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

    /** FORM 302 Location 按 Servlet 6.0 §5.5 为绝对 URL。 */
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

    private Path startBasicApp() throws Exception {
        Path base = tempDir.resolve("base-roles");
        writeApp(base, "roles", basicWebXml(), false);
        writeRealm(base);
        startDeploy(base);
        awaitDeployed("/roles/probe/x");
        return base;
    }

    // ------------------------------------------------------------------
    // 1) 类级 / 方法级 @RolesAllowed + @DenyAll + @PermitAll（BASIC）
    // ------------------------------------------------------------------

    @Test
    void rolesAllowedClassAndMethodAnnotationsWithBasicAuth() throws Exception {
        startBasicApp();

        // 类级 @RolesAllowed("admin")，未受 URL 约束：匿名 → 401 + BASIC 挑战
        HttpResponse<String> anon = get("/roles/probe/x");
        assertThat(anon.statusCode()).isEqualTo(401);
        assertThat(anon.headers().firstValue("www-authenticate").orElse("")).isEqualTo("Basic realm=\"OWC-Roles\"");

        // alice(admin,user) → 200；bob(user) → 403；carol(无角色) → 403；dave(operator,admin) → 200
        HttpResponse<String> alice = get("/roles/probe/x", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("tag=admin-class").contains("method=GET").contains("authType=BASIC")
                .contains("remoteUser=alice").contains("principal=alice").contains("isAdmin=true").contains("isUser=true");
        assertThat(get("/roles/probe/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/probe/x", "Authorization", basic("carol", "carolpw")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/probe/x", "Authorization", basic("dave", "davepw")).statusCode()).isEqualTo(200);

        // 方法级 @PermitAll 覆盖类级 @RolesAllowed("admin")：匿名 POST 也 200
        HttpResponse<String> postAnon = send("POST", "/roles/probe/x", null, new String[0]);
        assertThat(postAnon.statusCode()).isEqualTo(200);
        assertThat(postAnon.body()).contains("tag=permitall-method").contains("method=POST").contains("authType=null")
                .contains("remoteUser=null");
        assertThat(send("POST", "/roles/probe/x", null, new String[] {"Authorization", basic("bob", "bobpw")})
                .statusCode()).isEqualTo(200);

        // 方法级 @DenyAll：即使 admin 也 403；匿名同样 403（不挑战）
        HttpResponse<String> putAlice = send("PUT", "/roles/probe/x", null, new String[] {"Authorization", basic("alice", "secret")});
        assertThat(putAlice.statusCode()).isEqualTo(403);
        assertThat(send("PUT", "/roles/probe/x", null, new String[0]).statusCode()).isEqualTo(403);
        assertThat(send("PUT", "/roles/probe/x", null, new String[] {"Authorization", basic("bob", "bobpw")})
                .statusCode()).isEqualTo(403);

        // 方法级 @RolesAllowed("operator") 覆盖类级 admin：dave(operator) 200；alice(admin) 403；匿名 401
        HttpResponse<String> delDave = send("DELETE", "/roles/probe/x", null, new String[] {"Authorization", basic("dave", "davepw")});
        assertThat(delDave.statusCode()).isEqualTo(200);
        assertThat(delDave.body()).contains("tag=operator-method").contains("method=DELETE").contains("remoteUser=dave")
                .contains("isOperator=true");
        assertThat(send("DELETE", "/roles/probe/x", null, new String[] {"Authorization", basic("alice", "secret")})
                .statusCode()).isEqualTo(403);
        assertThat(send("DELETE", "/roles/probe/x", null, new String[0]).statusCode()).isEqualTo(401);

        // 类级 @DenyAll → 无论是否认证一律 403
        assertThat(get("/roles/deny/x").statusCode()).isEqualTo(403);
        assertThat(get("/roles/deny/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);

        // 类级 @PermitAll：匿名 GET 200；方法级 @RolesAllowed("admin") 覆盖类级：匿名 POST 401 / alice 200 / bob 403
        HttpResponse<String> permitAnon = get("/roles/permit/x");
        assertThat(permitAnon.statusCode()).isEqualTo(200);
        assertThat(permitAnon.body()).contains("tag=permitall-class").contains("authType=null");
        assertThat(send("POST", "/roles/permit/x", null, new String[0]).statusCode()).isEqualTo(401);
        HttpResponse<String> permitAlice = send("POST", "/roles/permit/x", null, new String[] {"Authorization", basic("alice", "secret")});
        assertThat(permitAlice.statusCode()).isEqualTo(200);
        assertThat(permitAlice.body()).contains("tag=admin-method-over-permitall-class").contains("remoteUser=alice");
        assertThat(send("POST", "/roles/permit/x", null, new String[] {"Authorization", basic("bob", "bobpw")})
                .statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // 2) service 方法上的 @RolesAllowed（覆盖类级）
    // ------------------------------------------------------------------

    @Test
    void rolesAllowedOnServiceMethodOverridesClassAnnotation() throws Exception {
        startBasicApp();
        // 类级 @RolesAllowed("admin")，覆写的 service() 标注 @RolesAllowed("operator") → 以 service 为准
        assertThat(get("/roles/svc/x").statusCode()).isEqualTo(401);
        HttpResponse<String> dave = get("/roles/svc/x", "Authorization", basic("dave", "davepw"));
        assertThat(dave.statusCode()).isEqualTo(200);
        assertThat(dave.body()).contains("tag=service-operator").contains("method=GET").contains("remoteUser=dave")
                .contains("isOperator=true");
        // alice 是 admin（类级允许）但不是 operator（方法级要求）→ 403
        assertThat(get("/roles/svc/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/svc/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // 3) 角色名边界：* 无特殊含义；** = 任意已认证；空列表 = 拒绝所有
    // ------------------------------------------------------------------

    @Test
    void starDoubleStarAndEmptyRolesFollowServletRoleSemantics() throws Exception {
        startBasicApp();

        // @RolesAllowed("*")：Servlet 规范中 "*" 在 rolesAllowed 无特殊含义，isUserInRole("*") 恒 false
        // → 匿名仍先 401 挑战（@RolesAllowed 要求认证）；任何已认证用户（含 alice/admin）→ 403
        assertThat(get("/roles/star/x").statusCode()).isEqualTo(401);
        assertThat(get("/roles/star/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/star/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);

        // @RolesAllowed("**")：任意已认证用户（含无角色的 carol）
        assertThat(get("/roles/double/x").statusCode()).isEqualTo(401);
        for (String[] u : new String[][] {{"alice", "secret"}, {"bob", "bobpw"}, {"carol", "carolpw"}}) {
            HttpResponse<String> r = get("/roles/double/x", "Authorization", basic(u[0], u[1]));
            assertThat(r.statusCode()).as("user " + u[0]).isEqualTo(200);
            assertThat(r.body()).contains("tag=doublestar").contains("remoteUser=" + u[0]);
        }

        // @RolesAllowed({})：空角色列表 → 无角色允许，等同 @DenyAll → 匿名/已认证一律 403（不挑战）
        assertThat(get("/roles/empty/x").statusCode()).isEqualTo(403);
        assertThat(get("/roles/empty/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/empty/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // 4) <security-role-ref> 映射作用于 @RolesAllowed 的角色名
    // ------------------------------------------------------------------

    @Test
    void rolesAllowedRoleNamesGoThroughSecurityRoleRefMapping() throws Exception {
        startBasicApp();
        // refprobe：manager → admin；@RolesAllowed("manager")：alice(admin) 200
        HttpResponse<String> ref = get("/roles/ref/x", "Authorization", basic("alice", "secret"));
        assertThat(ref.statusCode()).isEqualTo(200);
        assertThat(ref.body()).contains("remoteUser=alice").contains("isManager=true").contains("isAdmin=true");
        assertThat(get("/roles/ref/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/ref/x").statusCode()).isEqualTo(401);

        // 同一 Servlet 类、无 role-ref：alice 不是字面角色 "manager" → 403
        assertThat(get("/roles/refnomap/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // 5) 与 URL 约束 / @ServletSecurity 共存：两层取交集（最严格）
    // ------------------------------------------------------------------

    @Test
    void rolesAllowedCombinesStrictlyWithUrlConstraintsAndServletSecurity() throws Exception {
        Path base = tempDir.resolve("base-roles-combined");
        Path app = writeApp(base, "roles", basicWebXml(), false);
        Path classes = app.resolve("WEB-INF").resolve("classes");
        Files.createDirectories(classes);
        Path srcDir = tempDir.resolve("roles-src");
        Files.createDirectories(srcDir.resolve("demo"));
        Files.writeString(srcDir.resolve("demo").resolve("CombinedRolesServlet.java"), """
                package demo;
                import java.io.IOException;
                import jakarta.annotation.security.RolesAllowed;
                import jakarta.servlet.annotation.*;
                import jakarta.servlet.http.*;
                @WebServlet("/combined/*")
                @ServletSecurity(@HttpConstraint(rolesAllowed = {"user"}))
                @RolesAllowed("admin")
                public class CombinedRolesServlet extends HttpServlet {
                    private static final long serialVersionUID = 1L;
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("combined user=" + req.getRemoteUser()
                            + " isAdmin=" + req.isUserInRole("admin") + " isUser=" + req.isUserInRole("user") + "\\n");
                    }
                }
                """, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream javacErr = new ByteArrayOutputStream();
        int rc = compiler.run(null, null, javacErr, "-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path"),
                srcDir.resolve("demo").resolve("CombinedRolesServlet.java").toString());
        assertThat(rc).as("compile @ServletSecurity + @RolesAllowed servlet: " + javacErr.toString(StandardCharsets.UTF_8)).isZero();
        writeRealm(base);
        startDeploy(base);
        awaitDeployed("/roles/probe/x");

        // ① @ServletSecurity(rolesAllowed={"user"}) + @RolesAllowed("admin")：两层都满足才放行
        //    alice(admin,user) → 200；bob(user only) → URL 通过但 JSR-250 admin 不满足 → 403；
        //    dave(admin,operator only) → JSR-250 通过但 URL 约束 user 不满足 → 403；匿名 → URL 约束 401
        HttpResponse<String> alice = get("/roles/combined/x", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("combined user=alice").contains("isAdmin=true").contains("isUser=true");
        assertThat(get("/roles/combined/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/combined/x", "Authorization", basic("dave", "davepw")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/combined/x").statusCode()).isEqualTo(401);

        // ② web.xml <security-constraint>（/bothexplicit/* 需 user）+ 类级 @RolesAllowed("admin")：
        //    alice(admin,user) → 200；bob(user) → URL 通过、类级 admin 拒绝 → 403；
        //    dave(admin,operator) → 类级 admin 通过、URL 约束 user 拒绝 → 403；匿名 → URL 约束 401
        HttpResponse<String> bothAlice = get("/roles/bothexplicit/x", "Authorization", basic("alice", "secret"));
        assertThat(bothAlice.statusCode()).isEqualTo(200);
        assertThat(bothAlice.body()).contains("tag=admin-class").contains("remoteUser=alice");
        assertThat(get("/roles/bothexplicit/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/bothexplicit/x", "Authorization", basic("dave", "davepw")).statusCode()).isEqualTo(403);
        assertThat(get("/roles/bothexplicit/x").statusCode()).isEqualTo(401);

        // ③ @PermitAll 只覆盖类级 JSR-250 注解，不放行 URL 约束：POST /bothexplicit/*（@PermitAll 方法）
        //    bob(user) → URL 通过 + @PermitAll → 200；匿名 → URL 约束 401；dave(无 user) → URL 约束 403
        HttpResponse<String> bobPost = send("POST", "/roles/bothexplicit/x", null,
                new String[] {"Authorization", basic("bob", "bobpw")});
        assertThat(bobPost.statusCode()).isEqualTo(200);
        assertThat(bobPost.body()).contains("tag=permitall-method").contains("remoteUser=bob");
        assertThat(send("POST", "/roles/bothexplicit/x", null, new String[0]).statusCode()).isEqualTo(401);
        assertThat(send("POST", "/roles/bothexplicit/x", null,
                new String[] {"Authorization", basic("dave", "davepw")}).statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // 6) FORM 认证：@RolesAllowed 未认证 → 302 登录页；登录后按角色判定
    // ------------------------------------------------------------------

    @Test
    void rolesAllowedWithFormAuthRedirectsAndEnforcesRolesAfterLogin() throws Exception {
        Path base = tempDir.resolve("base-roles-form");
        writeApp(base, "rolesform", formWebXml(), true);
        writeRealm(base);
        startDeploy(base);
        awaitDeployed("/rolesform/empty/x");
        String ct = "/rolesform";

        // 未认证访问 @RolesAllowed("admin") 的 /secure/* → 302 form-login-page + 会话
        HttpResponse<String> r1 = get(ct + "/secure/x");
        assertThat(r1.statusCode()).isEqualTo(302);
        assertThat(location(r1)).isEqualTo(absolute(ct + "/login.html"));
        String ck = cookie(r1, null);
        assertThat(ck).isNotNull();

        // 登录页匿名可访问
        assertThat(get(ct + "/login.html", "Cookie", ck).statusCode()).isEqualTo(200);

        // alice 登录 → 302 回跳保存的 @RolesAllowed 资源 → 200，身份/角色就绪
        HttpResponse<String> login = postForm(ct + "/j_security_check", ck, "j_username=alice&j_password=secret");
        assertThat(login.statusCode()).isEqualTo(302);
        assertThat(location(login)).isEqualTo(absolute(ct + "/secure/x"));
        ck = cookie(login, ck);
        HttpResponse<String> ok = get(ct + "/secure/x", "Cookie", ck);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("tag=admin-class").contains("authType=FORM").contains("remoteUser=alice")
                .contains("isAdmin=true").contains("isUser=true");

        // bob(user) 登录 → /secure/*（@RolesAllowed("admin")）→ 403；但 @PermitAll 的 POST 方法 200
        HttpResponse<String> rb = get(ct + "/secure/y");
        assertThat(rb.statusCode()).isEqualTo(302);
        String bobCk = cookie(rb, null);
        HttpResponse<String> bobLogin = postForm(ct + "/j_security_check", bobCk, "j_username=bob&j_password=bobpw");
        assertThat(bobLogin.statusCode()).isEqualTo(302);
        assertThat(location(bobLogin)).isEqualTo(absolute(ct + "/secure/y"));
        bobCk = cookie(bobLogin, bobCk);
        assertThat(get(ct + "/secure/y", "Cookie", bobCk).statusCode()).isEqualTo(403);
        HttpResponse<String> bobPost = send("POST", ct + "/secure/y", bobCk, new String[0]);
        assertThat(bobPost.statusCode()).isEqualTo(200);
        assertThat(bobPost.body()).contains("tag=permitall-method").contains("remoteUser=bob").contains("authType=FORM");

        // 匿名 POST 到 @PermitAll 方法 → 200（@PermitAll 覆盖类级 @RolesAllowed）
        assertThat(send("POST", ct + "/secure/z", null, new String[0]).statusCode()).isEqualTo(200);

        // @DenyAll / 空角色列表在 FORM 下也是 403（不跳登录页，不挑战）
        HttpResponse<String> emptyAnon = get(ct + "/empty/x");
        assertThat(emptyAnon.statusCode()).isEqualTo(403);
        assertThat(location(emptyAnon)).isEmpty();
    }
}
