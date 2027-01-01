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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * 2026-12-26 P2 审查 B-1 回归：JSR-250 方法注解**不被覆写继承**。
 *
 * <p>子类 override 了 {@code doGet} 但无注解时，必须按子类类级注解判定（不得沿用父类同名方法的
 * {@code @PermitAll}/{@code @RolesAllowed}/{@code @DenyAll}）；仅当子类未声明 {@code doGet}
 * （真正继承父类方法）时才使用父类方法注解。</p>
 */
class RolesAllowedInheritanceIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    private static final String REALM = "alice=secret,admin,user\nbob=bobpw,user\n";

    private static String webXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>inherit</servlet-name><servlet-class>owctest.web.RolesInheritChildServlet</servlet-class></servlet>
                  <servlet><servlet-name>deny</servlet-name><servlet-class>owctest.web.RolesInheritDenyChildServlet</servlet-class></servlet>
                  <servlet><servlet-name>nooverride</servlet-name><servlet-class>owctest.web.RolesInheritNoOverrideChildServlet</servlet-class></servlet>
                  <servlet><servlet-name>adminonly</servlet-name><servlet-class>owctest.web.RolesInheritAdminChildServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>inherit</servlet-name><url-pattern>/inherit/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>deny</servlet-name><url-pattern>/deny/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>nooverride</servlet-name><url-pattern>/nooverride/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>adminonly</servlet-name><url-pattern>/adminonly/*</url-pattern></servlet-mapping>
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-RolesInherit</realm-name>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """;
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

    private void start() throws Exception {
        Path base = tempDir.resolve("base");
        Path app = base.resolve("apps").resolve("roles-inh");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml(), StandardCharsets.UTF_8);
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("realm.properties"), REALM, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get("/roles-inh/inherit/x").statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time");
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

    @Test
    void overriddenMethodWithoutAnnotationUsesChildClassLevelRolesNotParentMethodAnnotation() throws Exception {
        start();
        // 父类 doGet=@PermitAll，子类类级 @RolesAllowed("admin")，override doGet 无注解 → 必须 admin
        assertThat(get("/roles-inh/inherit/x").statusCode()).as("匿名不得因父类 @PermitAll 放行").isEqualTo(401);
        assertThat(get("/roles-inh/inherit/x", "Authorization", basic("bob", "bobpw")).statusCode())
                .as("bob(user) 不满足子类类级 admin").isEqualTo(403);
        HttpResponse<String> alice = get("/roles-inh/inherit/x", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("child-admin-override");
    }

    @Test
    void childClassLevelDenyAllIsNotBypassedByParentMethodRolesAllowed() throws Exception {
        start();
        // 父类 doGet=@RolesAllowed("admin")，子类类级 @DenyAll，override doGet 无注解 → 拒绝所有
        assertThat(get("/roles-inh/deny/x").statusCode()).as("匿名 @DenyAll → 403（拒绝所有，无挑战）").isEqualTo(403);
        assertThat(get("/roles-inh/deny/x", "Authorization", basic("alice", "secret")).statusCode())
                .as("admin 也不得绕过子类 @DenyAll").isEqualTo(403);
        assertThat(get("/roles-inh/deny/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
    }

    @Test
    void inheritedMethodAnnotationAppliesWhenChildDoesNotOverride() throws Exception {
        start();
        // 子类未声明 doGet → 真正继承父类方法 → 沿用父类 doGet 的 @RolesAllowed("admin")
        assertThat(get("/roles-inh/nooverride/x").statusCode()).isEqualTo(401);
        assertThat(get("/roles-inh/nooverride/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> alice = get("/roles-inh/nooverride/x", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("base-admin");
    }

    @Test
    void childClassLevelAdminOverridesParentMethodUserRole() throws Exception {
        start();
        // 父类 doGet=@RolesAllowed("user")，子类类级 @RolesAllowed("admin")，override doGet 无注解 → 仅 admin
        assertThat(get("/roles-inh/adminonly/x").statusCode()).isEqualTo(401);
        assertThat(get("/roles-inh/adminonly/x", "Authorization", basic("bob", "bobpw")).statusCode())
                .as("bob(user) 不得因父类方法 @RolesAllowed(user) 放行").isEqualTo(403);
        HttpResponse<String> alice = get("/roles-inh/adminonly/x", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("child-admin-only");
    }
}
