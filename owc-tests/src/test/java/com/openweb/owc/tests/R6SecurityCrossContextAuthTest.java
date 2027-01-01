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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * R6-B 安全复评（独立）：跨 Context 派发 × 目标 Context 安全约束。
 *
 * <p>背景：R2/R3 起 {@code ServletContext.getContext()} 跨 Context 默认允许，跨 Context forward/include
 * 走目标 Context 的 {@code DispatchSupport}（{@code StandardContext.dispatch}）。R6 修复了派发目标的
 * <b>JSR-250</b> 注解重算（{@code SecurityEnforcer.enforceDispatchTarget}），但明确<b>不重算</b> URL 约束
 * （{@code <security-constraint>} / {@code @ServletSecurity}）。本测试验证：</p>
 * <ul>
 *   <li>（通过）直接访问目标 Context 的 {@code /secret} 仍按 web.xml 约束要求 BASIC 认证 + admin 角色；</li>
 *   <li>（通过）跨 Context forward 到 {@code @RolesAllowed("admin")} 目标时，R6 M-1 的 JSR-250 派发重算仍拒绝匿名/无角色；</li>
 *   <li>（<b>R6B-CC-01，已重新分级为 P2 边界 / Tomcat parity</b>）跨 Context forward/include 到目标 Context
 *       的 web.xml URL 约束资源时，目标 Context 的 {@code <security-constraint>} 不重算。lead 的
 *       Tomcat 10.1.63 探针（/tmp/r6-tomcat-probe/result.txt）结果完全一致：匿名跨 Context forward/include
 *       同样 200；即这是 Servlet「按原始请求 URI 做 URL 约束」的语义，不是 OWC 回归。下方 {@code @Disabled}
 *       用例仅作为 <b>hardening expectation（非 TCK / 非 Tomcat 要求）</b> 的记录：若将来决定做比 Tomcat
 *       更严的跨 Context 加固，去掉 @Disabled 即为期望（匿名 401、非 admin 403）。本轮不硬改。</li>
 * </ul>
 *
 * <p>夹具：{@code owctest.web.R6CrossDispatchServlet} / {@code R6CrossTargetServlet} /
 * {@code R6CrossRolesAllowedServlet}。仅 loopback + 随机端口。</p>
 */
class R6SecurityCrossContextAuthTest {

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

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private static void writeApp(Path base, String name, String webXml) throws Exception {
        Path app = base.resolve("apps").resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void start() throws Exception {
        Path base = tempDir.resolve("base-cc-sec");
        Files.createDirectories(base.resolve("conf"));
        // alice=admin；bob 仅为普通用户（无 admin）
        Files.writeString(base.resolve("conf").resolve("realm.properties"), "alice=secret,admin\nbob=bobpw,user\n");
        writeApp(base, "pub", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>fwd</servlet-name><servlet-class>owctest.web.R6CrossDispatchServlet</servlet-class>
                    <init-param><param-name>target</param-name><param-value>/sec</param-value></init-param>
                    <init-param><param-name>path</param-name><param-value>/secret</param-value></init-param>
                    <init-param><param-name>mode</param-name><param-value>forward</param-value></init-param>
                  </servlet>
                  <servlet><servlet-name>inc</servlet-name><servlet-class>owctest.web.R6CrossDispatchServlet</servlet-class>
                    <init-param><param-name>target</param-name><param-value>/sec</param-value></init-param>
                    <init-param><param-name>path</param-name><param-value>/secret</param-value></init-param>
                    <init-param><param-name>mode</param-name><param-value>include</param-value></init-param>
                  </servlet>
                  <servlet><servlet-name>fwd250</servlet-name><servlet-class>owctest.web.R6CrossDispatchServlet</servlet-class>
                    <init-param><param-name>target</param-name><param-value>/sec</param-value></init-param>
                    <init-param><param-name>path</param-name><param-value>/jsr250</param-value></init-param>
                    <init-param><param-name>mode</param-name><param-value>forward</param-value></init-param>
                  </servlet>
                  <servlet-mapping><servlet-name>fwd</servlet-name><url-pattern>/fwd</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>inc</servlet-name><url-pattern>/inc</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>fwd250</servlet-name><url-pattern>/fwd250</url-pattern></servlet-mapping>
                </web-app>
                """);
        writeApp(base, "sec", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>secret</servlet-name><servlet-class>owctest.web.R6CrossTargetServlet</servlet-class></servlet>
                  <servlet><servlet-name>jsr250</servlet-name><servlet-class>owctest.web.R6CrossRolesAllowedServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>secret</servlet-name><url-pattern>/secret</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>jsr250</servlet-name><url-pattern>/jsr250</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>secret</web-resource-name>
                      <url-pattern>/secret</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>R6B</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """);
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline && get("/pub/fwd").statusCode() == 404) {
            Thread.sleep(100);
        }
    }

    /** 对照：直接访问目标 Context 的 URL 约束资源，web.xml 约束生效（匿名 401 / 非 admin 403 / admin 200）。 */
    @Test
    void targetContextUrlConstraintAppliesToDirectRequest() throws Exception {
        start();
        assertThat(get("/sec/secret").statusCode()).isEqualTo(401);
        assertThat(get("/sec/secret", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> alice = get("/sec/secret", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("TARGET-REACHED user=alice admin=true");
    }

    /** 对照：跨 Context forward 到 @RolesAllowed("admin") 目标 → R6 M-1 派发目标 JSR-250 重算仍生效。 */
    @Test
    void jsr250RolesAllowedTargetIsReEnforcedOnCrossContextForward() throws Exception {
        start();
        assertThat(get("/pub/fwd250").statusCode())
                .as("anonymous cross-context forward to @RolesAllowed(admin) must not reach target")
                .isIn(401, 403);
        assertThat(get("/pub/fwd250", "Authorization", basic("bob", "bobpw")).statusCode())
                .as("authenticated non-admin must be forbidden")
                .isEqualTo(403);
        HttpResponse<String> alice = get("/pub/fwd250", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("JSR250-REACHED");
    }

    /**
     * R6B-CC-01（P2 边界 / Tomcat 10.1.63 parity，非回归、非阻断）：跨 Context forward 到目标 Context 的
     * web.xml URL 约束资源，目标 Context 的 {@code <security-constraint>} 未在派发目标重算 → 匿名可达。
     * <b>Tomcat 10.1.63 探针结果相同</b>（匿名 /pub/fwd → 200，user=null，dispatcher=FORWARD）；这是 Servlet
     * 按原 URI 约束的语义，不建议本轮硬改（改它可能偏离 Tomcat/TCK 的 forward 语义）。
     *
     * <p><b>hardening expectation（非 TCK / 非 Tomcat 要求）</b>：仅记录「若将来决定做比 Tomcat 更严的
     * 跨 Context 加固」的期望——去掉 {@code @Disabled} 后应满足「匿名 → 401、bob → 403、alice → 200」。
     * 临时缓解（部署侧）：{@code owc.crossContext=false}（系统属性/context-param/ServletContext 属性）。</p>
     */
    @Test
    @Disabled("R6B-CC-01 = P2 / Tomcat parity（非回归）：匿名跨 Context forward 实测 200，Tomcat 10.1.63 亦 200；"
            + "此处仅保留 hardening expectation（非 TCK/Tomcat 要求），非阻断")
    void crossContextForwardMustNotBypassTargetUrlConstraints() throws Exception {
        start();
        assertThat(get("/pub/fwd").statusCode())
                .as("anonymous cross-context forward to /sec/secret must be challenged (401)")
                .isEqualTo(401);
        assertThat(get("/pub/fwd", "Authorization", basic("bob", "bobpw")).statusCode())
                .as("non-admin must be forbidden (403)")
                .isEqualTo(403);
    }

    /** R6B-CC-01 同源变体（P2 / Tomcat parity / hardening expectation）：Tomcat 10.1.63 匿名跨 Context include 同样 200。 */
    @Test
    @Disabled("R6B-CC-01 = P2 / Tomcat parity（非回归）：匿名跨 Context include 实测 200，Tomcat 10.1.63 亦 200；"
            + "仅保留 hardening expectation（非 TCK/Tomcat 要求），非阻断")
    void crossContextIncludeMustNotBypassTargetUrlConstraints() throws Exception {
        start();
        assertThat(get("/pub/inc").statusCode())
                .as("anonymous cross-context include to /sec/secret must be challenged (401)")
                .isEqualTo(401);
        assertThat(get("/pub/inc", "Authorization", basic("bob", "bobpw")).statusCode())
                .as("non-admin must be forbidden (403)")
                .isEqualTo(403);
    }
}
