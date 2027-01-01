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
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;

/**
 * 第三轮 J：{@code @DeclareRoles} 扫描 + 部署期角色引用校验（Tomcat {@code validateSecurityRoles} 口径）。
 *
 * <p>覆盖：</p>
 * <ul>
 *   <li>{@code @DeclareRoles({"admin","operator"})} → {@code WebXml} 安全角色 → {@code StandardContext.addSecurityRole}
 *       （{@code securityRoles()} 含声明角色）；与 {@code @RolesAllowed} 协同；未声明角色仍按原语义
 *       （Realm 用户角色判定）工作；</li>
 *   <li>{@code metadata-complete="true"}：不扫描 {@code @DeclareRoles}（也不扫描 {@code @WebServlet}）；
 *       web.xml 中声明该类的 servlet 仍可用；</li>
 *   <li>部署期角色引用校验：{@code <auth-constraint><role-name>} / {@code <run-as><role-name>} /
 *       {@code <security-role-ref><role-link>} 指向未声明角色 → WARN（{@code DeploymentStatus.warnings()}）+
 *       自动补声明，部署仍 RUNNING；有效引用 / 无 role-link（同名）/ {@code *} 不告警；</li>
 *   <li>{@code @DeclareRoles} 声明的角色可满足 {@code <auth-constraint>} 等引用（不告警）。</li>
 * </ul>
 */
class DeclareRolesIntegrationTest {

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
    // 夹具 / 辅助
    // ------------------------------------------------------------------

    /** alice=admin,user；bob=user；dave=operator,admin。 */
    private static final String REALM = "alice=secret,admin,user\nbob=bobpw,user\ndave=davepw,operator,admin\n";

    private static final String DECLARED_SERVLET_SRC = """
            package roles;
            import java.io.IOException;
            import jakarta.annotation.security.DeclareRoles;
            import jakarta.annotation.security.RolesAllowed;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            @WebServlet("/declare/*")
            @DeclareRoles({"admin", "operator"})
            public class DeclaredServlet extends HttpServlet {
                @Override
                @RolesAllowed("admin")
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("admin=" + req.isUserInRole("admin")
                            + ";operator=" + req.isUserInRole("operator")
                            + ";user=" + req.isUserInRole("user")
                            + ";star=" + req.isUserInRole("*")
                            + ";doublestar=" + req.isUserInRole("**")
                            + ";manager=" + req.isUserInRole("manager"));
                }
            }
            """;

    private static final String META_COMPLETE_SERVLET_SRC = """
            package roles;
            import java.io.IOException;
            import jakarta.annotation.security.DeclareRoles;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            @WebServlet("/anno-only")
            @DeclareRoles({"admin", "operator"})
            public class MetaCompleteServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("admin=" + req.isUserInRole("admin")
                            + ";operator=" + req.isUserInRole("operator"));
                }
            }
            """;

    private static final String PROBE_SERVLET_SRC = """
            package roles;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class ProbeServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("probe-ok");
                }
            }
            """;

    private static final String SERVLET_SECURITY_SRC = """
            package roles;
            import java.io.IOException;
            import jakarta.servlet.annotation.HttpConstraint;
            import jakarta.servlet.annotation.ServletSecurity;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            @WebServlet("/ss/*")
            @ServletSecurity(@HttpConstraint(rolesAllowed = {"operator"}))
            public class ServletSecurityServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("ss-ok:" + req.isUserInRole("operator"));
                }
            }
            """;

    private Path compile(String key, Map<String, String> sources) throws Exception {
        Path srcDir = tempDir.resolve("src").resolve(key);
        Path outDir = tempDir.resolve("classes").resolve(key);
        Files.createDirectories(outDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler not available");
        }
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(outDir.toString());
        args.add("-classpath");
        args.add(System.getProperty("java.class.path"));
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = srcDir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            args.add(file.toString());
        }
        int rc = compiler.run(null, null, null, args.toArray(new String[0]));
        assertThat(rc).as("javac exit code for " + key).isZero();
        return outDir;
    }

    /** 展开目录应用：web.xml + 运行时编译的 WEB-INF/classes。 */
    private Path writeApp(Path base, String appName, String webXml, Map<String, String> sources) throws Exception {
        Path app = base.resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
        if (sources != null && !sources.isEmpty()) {
            Path classes = compile(appName, sources);
            Path target = app.resolve("WEB-INF").resolve("classes");
            try (var stream = Files.walk(classes)) {
                for (Path file : stream.filter(Files::isRegularFile).toList()) {
                    Path dest = target.resolve(classes.relativize(file).toString());
                    Files.createDirectories(dest.getParent());
                    Files.copy(file, dest);
                }
            }
        }
        return app;
    }

    private void writeRealm(Path base) throws IOException {
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"), REALM, StandardCharsets.UTF_8);
    }

    private void startDeploy(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private DeploymentStatus awaitState(String contextPath, DeploymentState expected) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        DeploymentStatus last = null;
        while (System.currentTimeMillis() < deadline) {
            last = server.deployer().status(contextPath);
            if (last != null && last.state() == expected) {
                return last;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for " + expected + " on [" + contextPath + "], last=" + last);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 1. @DeclareRoles → 声明角色集合 + @RolesAllowed 协同 + isUserInRole
    // ------------------------------------------------------------------

    @Test
    void declareRolesAnnotationPopulatesSecurityRolesAndWorksWithRolesAllowed() throws Exception {
        Path base = tempDir.resolve("base-declare");
        String webXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>admin-area</web-resource-name>
                      <url-pattern>/declare/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-DeclareRoles</realm-name>
                  </login-config>
                </web-app>
                """;
        // 注意：web.xml 没有 <security-role>；admin/operator 仅由 @DeclareRoles 声明。
        writeApp(base, "declare-app", webXml, Map.of("roles/DeclaredServlet.java", DECLARED_SERVLET_SRC));
        writeRealm(base);
        startDeploy(base);

        DeploymentStatus status = awaitState("/declare-app", DeploymentState.RUNNING);
        // admin 由 @DeclareRoles 声明 → auth-constraint 引用合法 → 无告警。
        assertThat(status.warnings()).isEmpty();

        // @DeclareRoles 合并进 StandardContext 安全角色集合（运行时 declaredRoles 来源）。
        StandardContext ctx = server.servletContainer().context("/declare-app");
        assertThat(ctx).isNotNull();
        assertThat(ctx.securityRoles()).containsExactlyInAnyOrder("admin", "operator");

        // alice=admin,user：@RolesAllowed("admin") + auth-constraint admin → 200；isUserInRole 走 Realm 角色。
        HttpResponse<String> alice = get("/declare-app/declare/x", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).as("body=" + alice.body()).isEqualTo(200);
        assertThat(alice.body()).isEqualTo(
                "admin=true;operator=false;user=true;star=false;doublestar=true;manager=false");

        // bob=user：不满足 admin → 403（@RolesAllowed 与 auth-constraint 均拒绝）。
        assertThat(get("/declare-app/declare/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);

        // dave=operator,admin：operator 角色同样由 @DeclareRoles 声明；admin 角色放行。
        HttpResponse<String> dave = get("/declare-app/declare/x", "Authorization", basic("dave", "davepw"));
        assertThat(dave.statusCode()).as("body=" + dave.body()).isEqualTo(200);
        assertThat(dave.body()).isEqualTo(
                "admin=true;operator=true;user=false;star=false;doublestar=true;manager=false");
    }

    // ------------------------------------------------------------------
    // 2. metadata-complete="true"：不扫描 @DeclareRoles / @WebServlet
    // ------------------------------------------------------------------

    @Test
    void metadataCompleteSkipsDeclareRolesAndWebServletAnnotations() throws Exception {
        Path base = tempDir.resolve("base-meta");
        String webXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0" metadata-complete="true">
                  <servlet>
                    <servlet-name>mdc</servlet-name>
                    <servlet-class>roles.MetaCompleteServlet</servlet-class>
                    <security-role-ref><role-name>manager</role-name><role-link>admin</role-link></security-role-ref>
                  </servlet>
                  <servlet-mapping><servlet-name>mdc</servlet-name><url-pattern>/mdc/*</url-pattern></servlet-mapping>
                </web-app>
                """;
        writeApp(base, "mdc-app", webXml, Map.of("roles/MetaCompleteServlet.java", META_COMPLETE_SERVLET_SRC));
        writeRealm(base);
        startDeploy(base);

        DeploymentStatus status = awaitState("/mdc-app", DeploymentState.RUNNING);
        // web.xml 声明了该 servlet 类（是否加载不依赖注解扫描）；未认证 → isUserInRole 均为 false。
        HttpResponse<String> res = get("/mdc-app/mdc/x");
        assertThat(res.statusCode()).as("body=" + res.body()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("admin=false;operator=false");

        // 注解不扫描：@WebServlet("/anno-only") 未生效 → 404；@DeclareRoles 未合并 → operator 未声明。
        assertThat(get("/mdc-app/anno-only").statusCode()).isEqualTo(404);

        StandardContext ctx = server.servletContainer().context("/mdc-app");
        assertThat(ctx).isNotNull();
        // 仅 role-link 引用的 admin 被「自动补声明」；@DeclareRoles 的 operator 不应出现。
        assertThat(ctx.securityRoles()).contains("admin").doesNotContain("operator");

        // role-link 指向未声明角色 admin（metadata-complete 下 @DeclareRoles 不算声明）→ WARN，不失败。
        assertThat(status.warnings()).hasSize(1);
        assertThat(status.warnings().get(0)).contains("<role-link>").contains("[admin]");
        assertThat(status.warnings()).noneMatch(w -> w.contains("operator"));
    }

    // ------------------------------------------------------------------
    // 3. 部署期角色引用校验：未声明 → WARN + 自动补声明，不使部署失败
    // ------------------------------------------------------------------

    @Test
    void undeclaredRoleReferencesWarnAutoDeclareAndDoNotFailDeployment() throws Exception {
        Path base = tempDir.resolve("base-warn");
        String webXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>probe</servlet-name>
                    <servlet-class>roles.ProbeServlet</servlet-class>
                    <security-role-ref><role-name>local</role-name></security-role-ref>
                    <security-role-ref><role-name>manager</role-name><role-link>admin</role-link></security-role-ref>
                    <security-role-ref><role-name>ghostRef</role-name><role-link>ghost</role-link></security-role-ref>
                    <run-as><role-name>runner</role-name></run-as>
                  </servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/probe/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/secure/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>sec</web-resource-name>
                      <url-pattern>/secure/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint>
                      <role-name>admin</role-name>
                      <role-name>operator</role-name>
                    </auth-constraint>
                  </security-constraint>
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-RoleWarn</realm-name>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                </web-app>
                """;
        writeApp(base, "warn-app", webXml, Map.of("roles/ProbeServlet.java", PROBE_SERVLET_SRC));
        writeRealm(base);
        startDeploy(base);

        DeploymentStatus status = awaitState("/warn-app", DeploymentState.RUNNING);
        // 仍正常部署/服务（WARN 不 fail）。
        HttpResponse<String> probe = get("/warn-app/probe/x");
        assertThat(probe.statusCode()).as("body=" + probe.body()).isEqualTo(200);
        assertThat(probe.body()).isEqualTo("probe-ok");
        // 约束仍生效：匿名访问受保护路径 → 401；alice(admin) → 200。
        assertThat(get("/warn-app/secure/x").statusCode()).isEqualTo(401);
        assertThat(get("/warn-app/secure/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(200);

        // 恰好三条告警：operator(<auth-constraint>)、runner(<run-as>)、ghost(<role-link>)。
        // admin 已声明（不告警）；local 无 role-link（同名、按规范无需声明，不告警）；manager→admin 有效（不告警）。
        assertThat(status.warnings()).hasSize(3);
        assertThat(status.warnings()).anyMatch(w -> w.contains("[operator]") && w.contains("<auth-constraint>"));
        assertThat(status.warnings()).anyMatch(w -> w.contains("[runner]") && w.contains("<run-as>"));
        assertThat(status.warnings()).anyMatch(w -> w.contains("[ghost]") && w.contains("<role-link>"));
        assertThat(status.warnings()).noneMatch(w -> w.contains("[admin]"));
        assertThat(status.warnings()).noneMatch(w -> w.contains("local"));

        // Tomcat 行为：被引用但未声明的角色自动补入安全角色集合。
        StandardContext ctx = server.servletContainer().context("/warn-app");
        assertThat(ctx).isNotNull();
        assertThat(ctx.securityRoles()).containsExactlyInAnyOrder("admin", "operator", "runner", "ghost");
    }

    // ------------------------------------------------------------------
    // 4. 有效引用 + @DeclareRoles 声明：无告警（role-link 指向注解声明角色）
    // ------------------------------------------------------------------

    @Test
    void roleLinkToAnnotationDeclaredRoleIsValidAndWarnsNothing() throws Exception {
        Path base = tempDir.resolve("base-valid");
        String webXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>declared</servlet-name>
                    <servlet-class>roles.DeclaredServlet</servlet-class>
                    <security-role-ref><role-name>manager</role-name><role-link>operator</role-link></security-role-ref>
                  </servlet>
                  <servlet-mapping><servlet-name>declared</servlet-name><url-pattern>/d/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>ops</web-resource-name>
                      <url-pattern>/d/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>operator</role-name></auth-constraint>
                  </security-constraint>
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-ValidRoleLink</realm-name>
                  </login-config>
                </web-app>
                """;
        writeApp(base, "valid-app", webXml, Map.of("roles/DeclaredServlet.java", DECLARED_SERVLET_SRC));
        writeRealm(base);
        startDeploy(base);

        DeploymentStatus status = awaitState("/valid-app", DeploymentState.RUNNING);
        // operator 由 @DeclareRoles 声明 → role-link 与 auth-constraint 引用均合法 → 无告警。
        assertThat(status.warnings()).isEmpty();
        StandardContext ctx = server.servletContainer().context("/valid-app");
        assertThat(ctx).isNotNull();
        assertThat(ctx.securityRoles()).containsExactlyInAnyOrder("admin", "operator");

        // dave 有 operator 角色，但 servlet 的 @RolesAllowed("admin") + 类注解声明：admin 角色也具备 → 200。
        // 用 alice(admin, 非 operator) → URL 约束 operator 拒绝 → 403；dave(operator,admin) → 200。
        assertThat(get("/valid-app/d/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);
        assertThat(get("/valid-app/d/x", "Authorization", basic("dave", "davepw")).statusCode()).isEqualTo(200);
        // servlet 的 <security-role-ref> manager→operator 生效：dave(operator) 的 isUserInRole("manager")=true。
        assertThat(get("/valid-app/d/x", "Authorization", basic("dave", "davepw")).body())
                .contains("admin=true").contains("operator=true").contains("manager=true");
    }

    // ------------------------------------------------------------------
    // 5. @ServletSecurity 的 rolesAllowed 转为约束后参与同一角色引用校验
    // ------------------------------------------------------------------

    @Test
    void servletSecurityRolesAllowedParticipatesInRoleValidation() throws Exception {
        Path base = tempDir.resolve("base-servlet-security");
        String webXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-ServletSecurityRoles</realm-name>
                  </login-config>
                </web-app>
                """;
        // 没有 <security-role> 也没有 @DeclareRoles；@ServletSecurity(rolesAllowed={"operator"}) 经
        // AnnotationScanner 转成 security-constraint → 同一校验：WARN + 自动补声明，不 fail。
        writeApp(base, "ss-app", webXml,
                Map.of("roles/ServletSecurityServlet.java", SERVLET_SECURITY_SRC));
        writeRealm(base);
        startDeploy(base);

        DeploymentStatus status = awaitState("/ss-app", DeploymentState.RUNNING);
        assertThat(status.warnings()).hasSize(1);
        assertThat(status.warnings().get(0)).contains("[operator]").contains("<auth-constraint>");

        StandardContext ctx = server.servletContainer().context("/ss-app");
        assertThat(ctx).isNotNull();
        assertThat(ctx.securityRoles()).containsExactly("operator");

        // 约束生效：匿名 401；dave(operator,admin) 200 且 isUserInRole("operator")=true。
        assertThat(get("/ss-app/ss/x").statusCode()).isEqualTo(401);
        HttpResponse<String> dave = get("/ss-app/ss/x", "Authorization", basic("dave", "davepw"));
        assertThat(dave.statusCode()).as("body=" + dave.body()).isEqualTo(200);
        assertThat(dave.body()).isEqualTo("ss-ok:true");
    }
}
