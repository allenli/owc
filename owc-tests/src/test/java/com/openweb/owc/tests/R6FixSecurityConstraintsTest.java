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
 * R6 审查回归：M2（URL 约束角色通配符语义：{@code **}=任意已认证，{@code *}=已声明角色并集）与
 * M3（{@code <deny-uncovered-http-methods/>} 生效）。2026-12-26。
 */
class R6FixSecurityConstraintsTest {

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

    private void writeRealm(Path base, String content) throws Exception {
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"), content, StandardCharsets.UTF_8);
    }

    private void writeApp(Path base, String name, String webXml) throws Exception {
        Path app = base.resolve("apps").resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
    }

    private void startDeploy(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> send(String path, String method, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        return send(path, "GET", headers);
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> r = get(path);
            if (r.statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    // ------------------------------------------------------------------
    // M2: role wildcards
    // ------------------------------------------------------------------

    @Test
    void roleWildcardsFollowServletSpec() throws Exception {
        Path base = tempDir.resolve("wild-base");
        writeApp(base, "wild", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.SecurityProbeServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/star/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/dstar/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/mix/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>star</web-resource-name>
                      <url-pattern>/star/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>*</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>dstar</web-resource-name>
                      <url-pattern>/dstar/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>**</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>mix</web-resource-name>
                      <url-pattern>/mix/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>user</role-name><role-name>**</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-Wild</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """);
        // carol 无任何应用角色；dave 仅有未声明角色 ghost；alice=admin；bob=user
        writeRealm(base, "alice=secret,admin\nbob=bobpw,user\ncarol=carolpw\ndave=davepw,ghost\n");
        startDeploy(base);
        awaitDeployed("/wild/star/info");

        // '*' = 部署描述符声明的全部角色名并集（用户须至少持有其中一个声明角色）
        assertThat(get("/wild/star/info").statusCode()).isEqualTo(401);
        assertThat(get("/wild/star/info", "Authorization", basic("carol", "carolpw")).statusCode())
                .as("'*' must not admit an authenticated user with no declared role").isEqualTo(403);
        assertThat(get("/wild/star/info", "Authorization", basic("dave", "davepw")).statusCode())
                .as("'*' must not admit a role that is not declared in the app").isEqualTo(403);
        assertThat(get("/wild/star/info", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(200);
        assertThat(get("/wild/star/info", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(200);

        // '**' = 任意已认证用户（与角色无关，无角色用户也通过）
        assertThat(get("/wild/dstar/info").statusCode()).isEqualTo(401);
        assertThat(get("/wild/dstar/info", "Authorization", basic("carol", "carolpw")).statusCode()).isEqualTo(200);
        assertThat(get("/wild/dstar/info", "Authorization", basic("dave", "davepw")).statusCode()).isEqualTo(200);
        assertThat(get("/wild/dstar/info", "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(200);
        assertThat(get("/wild/dstar/info", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(200);

        // '**' 与其它角色并集 → 任意已认证
        assertThat(get("/wild/mix/info").statusCode()).isEqualTo(401);
        assertThat(get("/wild/mix/info", "Authorization", basic("carol", "carolpw")).statusCode()).isEqualTo(200);
    }

    @Test
    void starRoleWithNoDeclaredRolesAdmitsNobody() throws Exception {
        Path base = tempDir.resolve("wildempty-base");
        writeApp(base, "wildempty", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.SecurityProbeServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/star/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>star</web-resource-name>
                      <url-pattern>/star/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>*</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-WildEmpty</realm-name></login-config>
                </web-app>
                """);
        writeRealm(base, "alice=secret,admin\n");
        startDeploy(base);
        awaitDeployed("/wildempty/star/info");

        assertThat(get("/wildempty/star/info").statusCode()).isEqualTo(401);
        assertThat(get("/wildempty/star/info", "Authorization", basic("alice", "secret")).statusCode())
                .as("'*' with no declared roles must deny everyone").isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // M3: <deny-uncovered-http-methods/>
    // ------------------------------------------------------------------

    @Test
    void denyUncoveredHttpMethodsRejectsUncoveredMethods() throws Exception {
        Path base = tempDir.resolve("dun-base");
        writeApp(base, "dun", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>m</servlet-name><servlet-class>owctest.web.R6FixSecurityMethodServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>m</servlet-name><url-pattern>/method/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>m</servlet-name><url-pattern>/open/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>m</web-resource-name>
                      <url-pattern>/method/*</url-pattern>
                      <http-method>GET</http-method>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-DUN</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <deny-uncovered-http-methods/>
                </web-app>
                """);
        writeRealm(base, "alice=secret,admin\nbob=bobpw,user\n");
        startDeploy(base);
        awaitDeployed("/dun/method/x");

        // 覆盖的 GET：anon 401，admin 200
        assertThat(get("/dun/method/x").statusCode()).isEqualTo(401);
        HttpResponse<String> adminGet = get("/dun/method/x", "Authorization", basic("alice", "secret"));
        assertThat(adminGet.statusCode()).isEqualTo(200);
        assertThat(adminGet.body()).contains("METHOD=GET");

        // 未覆盖方法（即使带 admin 凭据）→ 403
        for (String m : new String[] {"DELETE", "PUT", "PATCH", "POST"}) {
            assertThat(send("/dun/method/x", m).statusCode())
                    .as(m + " uncovered anonymous must be 403").isEqualTo(403);
            assertThat(send("/dun/method/x", m, "Authorization", basic("alice", "secret")).statusCode())
                    .as(m + " uncovered authenticated must be 403").isEqualTo(403);
        }

        // 未被任何约束覆盖的 URL：不受影响（保持可访问）
        HttpResponse<String> openDelete = send("/dun/open/x", "DELETE");
        assertThat(openDelete.statusCode()).isEqualTo(200);
        assertThat(openDelete.body()).contains("METHOD=DELETE");
    }

    @Test
    void withoutDenyFlagUncoveredMethodsKeepPreviousBehaviour() throws Exception {
        Path base = tempDir.resolve("nodun-base");
        writeApp(base, "nodun", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>m</servlet-name><servlet-class>owctest.web.R6FixSecurityMethodServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>m</servlet-name><url-pattern>/method/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>m</web-resource-name>
                      <url-pattern>/method/*</url-pattern>
                      <http-method>GET</http-method>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-NoDUN</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                </web-app>
                """);
        writeRealm(base, "alice=secret,admin\n");
        startDeploy(base);
        awaitDeployed("/nodun/method/x");

        assertThat(get("/nodun/method/x").statusCode()).isEqualTo(401);
        HttpResponse<String> del = send("/nodun/method/x", "DELETE");
        assertThat(del.statusCode()).as("no deny flag → uncovered method unchanged").isEqualTo(200);
        assertThat(del.body()).contains("METHOD=DELETE");
        assertThat(send("/nodun/method/x", "PUT", "Authorization", basic("alice", "secret")).statusCode())
                .isEqualTo(200);
    }

    @Test
    void denyUncoveredHttpMethodsHandlesOmissionsAndExplicitMethods() throws Exception {
        Path base = tempDir.resolve("dunmix-base");
        writeApp(base, "dunomit", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>m</servlet-name><servlet-class>owctest.web.R6FixSecurityMethodServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>m</servlet-name><url-pattern>/omit/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>omit</web-resource-name>
                      <url-pattern>/omit/*</url-pattern>
                      <http-method-omission>GET</http-method-omission>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-DUNOmit</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <deny-uncovered-http-methods/>
                </web-app>
                """);
        writeApp(base, "dunpost", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>m</servlet-name><servlet-class>owctest.web.R6FixSecurityMethodServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>m</servlet-name><url-pattern>/method/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>m</web-resource-name>
                      <url-pattern>/method/*</url-pattern>
                      <http-method>GET</http-method>
                      <http-method>POST</http-method>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-DUNPost</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <deny-uncovered-http-methods/>
                </web-app>
                """);
        writeRealm(base, "alice=secret,admin\n");
        startDeploy(base);
        awaitDeployed("/dunomit/omit/x");

        // omission GET：GET 被排除在约束之外 → 在 deny-uncovered 下属于「未覆盖方法」→ 403；
        // 其余方法被该约束覆盖 → 需 admin（匿名 401、admin 200）
        assertThat(get("/dunomit/omit/x").statusCode())
                .as("GET excluded by http-method-omission is uncovered → 403 with deny-uncovered-http-methods")
                .isEqualTo(403);
        assertThat(get("/dunomit/omit/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);
        assertThat(send("/dunomit/omit/x", "DELETE").statusCode()).isEqualTo(401);
        assertThat(send("/dunomit/omit/x", "POST").statusCode()).isEqualTo(401);
        assertThat(send("/dunomit/omit/x", "DELETE", "Authorization", basic("alice", "secret")).statusCode())
                .isEqualTo(200);
        assertThat(send("/dunomit/omit/x", "POST", "Authorization", basic("alice", "secret")).statusCode())
                .isEqualTo(200);

        // GET + POST 已列：POST 不被误拒；DELETE 未覆盖 → 403
        assertThat(send("/dunpost/method/x", "GET").statusCode()).isEqualTo(401);
        assertThat(send("/dunpost/method/x", "POST").statusCode()).isEqualTo(401);
        assertThat(send("/dunpost/method/x", "POST", "Authorization", basic("alice", "secret")).statusCode())
                .isEqualTo(200);
        assertThat(send("/dunpost/method/x", "DELETE", "Authorization", basic("alice", "secret")).statusCode())
                .isEqualTo(403);
        assertThat(send("/dunpost/method/x", "DELETE").statusCode()).isEqualTo(403);
    }

    @Test
    void denyUncoveredHttpMethodsUsesBestMatchingUrlPattern() throws Exception {
        Path base = tempDir.resolve("dunbest-base");
        writeApp(base, "dunbest", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>m</servlet-name><servlet-class>owctest.web.R6FixSecurityMethodServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>m</servlet-name><url-pattern>/method/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>m</servlet-name><url-pattern>/open/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>method</web-resource-name>
                      <url-pattern>/method/*</url-pattern>
                      <http-method>GET</http-method>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>all</web-resource-name>
                      <url-pattern>/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-DUNBest</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <deny-uncovered-http-methods/>
                </web-app>
                """);
        writeRealm(base, "alice=secret,admin\n");
        startDeploy(base);
        awaitDeployed("/dunbest/method/x");

        // 最佳匹配 /method/* 只覆盖 GET → GET 走约束（401/200），DELETE 在该 pattern 上未覆盖 → 403
        assertThat(get("/dunbest/method/x").statusCode()).isEqualTo(401);
        assertThat(get("/dunbest/method/x", "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(200);
        assertThat(send("/dunbest/method/x", "DELETE", "Authorization", basic("alice", "secret")).statusCode())
                .as("DELETE uncovered at best-matching pattern /method/* even though /* covers all").isEqualTo(403);
        assertThat(send("/dunbest/method/x", "DELETE").statusCode()).isEqualTo(403);

        // /open/x 的最佳匹配是 /*（覆盖全部方法）→ DELETE 正常需认证
        assertThat(send("/dunbest/open/x", "DELETE").statusCode()).isEqualTo(401);
        assertThat(send("/dunbest/open/x", "DELETE", "Authorization", basic("alice", "secret")).statusCode())
                .isEqualTo(200);
    }
}
