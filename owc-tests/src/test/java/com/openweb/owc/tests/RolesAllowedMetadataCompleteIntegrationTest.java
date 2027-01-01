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
 * 2026-12-26 第三轮 M-3：{@code metadata-complete="true"} 时忽略 JSR-250 注解层
 * （{@code @RolesAllowed} / {@code @DenyAll} / {@code @PermitAll}），但
 * {@code <security-constraint>} / {@code @ServletSecurity} 的 URL 约束仍按原逻辑执行。
 *
 * <p>验证三种 web.xml：{@code metadata-complete="true"}（注解被忽略；URL 约束照常：匿名 401 / 角色不足 403 /
 * admin 200；forward 到 @RolesAllowed 目标也不重算）、{@code metadata-complete="false"}（注解仍生效，且
 * {@code @ServletSecurity} + {@code @RolesAllowed} 取交集）、缺省（注解仍生效）。</p>
 */
class RolesAllowedMetadataCompleteIntegrationTest {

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

    private static final String REALM =
            "alice=secret,admin,user\nbob=bobpw,user\ncarol=carolpw\ndave=davepw,admin\n";

    private static String webXml(String metadataCompleteAttr) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0"%s>
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.RolesAllowedProbeServlet</servlet-class></servlet>
                  <servlet><servlet-name>dispatch</servlet-name><servlet-class>owctest.web.SecurityDispatchProbeServlet</servlet-class><async-supported>true</async-supported></servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/probe/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/constrained/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>dispatch</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>constrained</web-resource-name>
                      <url-pattern>/constrained/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-Meta</realm-name>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """.formatted(metadataCompleteAttr);
    }

    private Path writeBase(String appName, String metadataCompleteAttr) throws Exception {
        Path base = tempDir.resolve("base-" + appName);
        Path app = base.resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml(metadataCompleteAttr),
                StandardCharsets.UTF_8);
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("realm.properties"), REALM, StandardCharsets.UTF_8);
        return base;
    }

    private void start(Path base, String awaitPath) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 12_000;
        while (System.currentTimeMillis() < deadline) {
            if (get(awaitPath).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + awaitPath);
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

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 1) metadata-complete="true"：忽略 JSR-250，但 <security-constraint> 照常
    // ------------------------------------------------------------------

    @Test
    void metadataCompleteTrueIgnoresJsr250ButKeepsUrlConstraints() throws Exception {
        Path base = writeBase("metatrue", " metadata-complete=\"true\"");
        start(base, "/metatrue/public/plain");
        String app = "/metatrue";

        // @RolesAllowed("admin") 被忽略：匿名 GET 200，且身份为 null
        HttpResponse<String> anon = get(app + "/probe/x");
        assertThat(anon.statusCode()).isEqualTo(200);
        assertThat(anon.body()).contains("tag=admin-class").contains("authType=null").contains("remoteUser=null");
        assertThat(get(app + "/probe/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(200);

        // <security-constraint>（/constrained/* 需 admin）仍按原逻辑执行：匿名 401 / bob 403 / alice 200
        HttpResponse<String> anonConstrained = get(app + "/constrained/x");
        assertThat(anonConstrained.statusCode()).isEqualTo(401);
        assertThat(anonConstrained.headers().firstValue("www-authenticate").orElse(""))
                .isEqualTo("Basic realm=\"OWC-Meta\"");
        assertThat(get(app + "/constrained/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> aliceConstrained = get(app + "/constrained/x", "Authorization", basic("alice", "secret"));
        assertThat(aliceConstrained.statusCode()).isEqualTo(200);
        assertThat(aliceConstrained.body()).contains("tag=admin-class").contains("remoteUser=alice");

        // 派发目标同样忽略 JSR-250：匿名 forward 到 @RolesAllowed 的 /probe/x → 200
        HttpResponse<String> fwd = get(app + "/public/dispatch?mode=forward&to=/probe/x");
        assertThat(fwd.statusCode()).isEqualTo(200);
        assertThat(fwd.body()).contains("tag=admin-class").contains("authType=null");

        // /* 匿名访问：被忽略的注解不会挑战；无 URL 约束 → 200
        assertThat(get(app + "/probe/x").statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 2) metadata-complete="false" 与缺省：JSR-250 注解仍生效
    // ------------------------------------------------------------------

    @Test
    void metadataCompleteFalseAndDefaultKeepJsr250Active() throws Exception {
        Path baseFalse = writeBase("metafalse", " metadata-complete=\"false\"");
        start(baseFalse, "/metafalse/public/plain");
        assertJsrf250Active("/metafalse");
        tearDown();
        server = null;

        Path baseDefault = writeBase("metadefault", "");
        start(baseDefault, "/metadefault/public/plain");
        assertJsrf250Active("/metadefault");
    }

    private void assertJsrf250Active(String app) throws Exception {
        // 直接 REQUEST 到 @RolesAllowed("admin")：匿名 401 / bob 403 / alice 200
        HttpResponse<String> anon = get(app + "/probe/x");
        assertThat(anon.statusCode()).isEqualTo(401);
        assertThat(anon.headers().firstValue("www-authenticate").orElse("")).isEqualTo("Basic realm=\"OWC-Meta\"");
        assertThat(get(app + "/probe/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get(app + "/probe/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(200);

        // 派发目标也重算：匿名 forward → 401；alice → 200
        String fwd = app + "/public/dispatch?mode=forward&to=/probe/x";
        assertThat(get(fwd).statusCode()).isEqualTo(401);
        assertThat(get(fwd, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get(fwd, "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(200);

        // <security-constraint> 与 JSR-250 交集仍成立：/constrained/* 需 admin + 类级 @RolesAllowed("admin")
        assertThat(get(app + "/constrained/x").statusCode()).isEqualTo(401);
        assertThat(get(app + "/constrained/x", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get(app + "/constrained/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 3) metadata-complete="false" 时 @ServletSecurity（URL 约束）与 @RolesAllowed 取交集
    // ------------------------------------------------------------------

    @Test
    void metadataCompleteFalseStillAppliesServletSecurityWithJsr250() throws Exception {
        Path base = writeBase("metafalseboth", " metadata-complete=\"false\"");
        Path app = base.resolve("apps").resolve("metafalseboth");
        Path classes = app.resolve("WEB-INF").resolve("classes");
        Files.createDirectories(classes);
        Path srcDir = tempDir.resolve("meta-both-src");
        Files.createDirectories(srcDir.resolve("demo"));
        Files.writeString(srcDir.resolve("demo").resolve("BothRolesServlet.java"), """
                package demo;
                import java.io.IOException;
                import jakarta.annotation.security.RolesAllowed;
                import jakarta.servlet.annotation.*;
                import jakarta.servlet.http.*;
                @WebServlet("/both/*")
                @ServletSecurity(@HttpConstraint(rolesAllowed = {"admin"}))
                @RolesAllowed("user")
                public class BothRolesServlet extends HttpServlet {
                    private static final long serialVersionUID = 1L;
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("both user=" + req.getRemoteUser()
                            + " isAdmin=" + req.isUserInRole("admin") + " isUser=" + req.isUserInRole("user") + "\\n");
                    }
                }
                """, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream javacErr = new ByteArrayOutputStream();
        int rc = compiler.run(null, null, javacErr, "-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path"),
                srcDir.resolve("demo").resolve("BothRolesServlet.java").toString());
        assertThat(rc).as("compile @ServletSecurity + @RolesAllowed servlet: "
                + javacErr.toString(StandardCharsets.UTF_8)).isZero();

        start(base, "/metafalseboth/public/plain");
        String both = "/metafalseboth/both/x";

        // @ServletSecurity(admin) 与 @RolesAllowed(user) 都要满足：
        // alice(admin,user) → 200；bob(user only) → URL admin 失败 403；dave(admin only) → JSR-250 user 失败 403；匿名 → 401
        HttpResponse<String> alice = get(both, "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("both user=alice").contains("isAdmin=true").contains("isUser=true");
        assertThat(get(both, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get(both, "Authorization", basic("dave", "davepw")).statusCode()).isEqualTo(403);
        assertThat(get(both).statusCode()).isEqualTo(401);
    }
}
