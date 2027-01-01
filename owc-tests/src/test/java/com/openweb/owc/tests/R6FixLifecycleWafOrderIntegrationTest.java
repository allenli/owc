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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * R6 修复回归（M10）：WAF 在认证/登录端点之前生效（j_security_check、401 挑战、FORM 302 均过 WAF）。
 */
class R6FixLifecycleWafOrderIntegrationTest {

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

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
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
    void wafRunsBeforeFormLoginAndPreAuthRejection() throws Exception {
        Path base = tempDir.resolve("waf-base");
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("server.json"),
                "{ \"waf\": { \"enabled\": true, \"mode\": \"block\" } }", StandardCharsets.UTF_8);
        Files.writeString(base.resolve("conf").resolve("realm.properties"), "alice=secret,admin\n",
                StandardCharsets.UTF_8);
        Path app = base.resolve("apps").resolve("wafapp");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>p</servlet-name><servlet-class>owctest.web.SecurityProbeServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>p</servlet-name><url-pattern>/echo</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>p</servlet-name><url-pattern>/secure/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>s</web-resource-name><url-pattern>/secure/*</url-pattern></web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>FORM</auth-method><realm-name>OWC-Test</realm-name>
                    <form-login-config><form-login-page>/login.html</form-login-page><form-error-page>/error.html</form-error-page></form-login-config>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                </web-app>
                """, StandardCharsets.UTF_8);
        Files.writeString(app.resolve("login.html"), "<html>login</html>", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("error.html"), "<html>error</html>", StandardCharsets.UTF_8);

        server = OwcServerBuilder.create().baseDir(base).configFile(base.resolve("conf").resolve("server.json"))
                .port(0).deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build()).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/wafapp/echo");
        assertThat(server.wafManager().active()).isTrue();

        String sqli = "1%27%20OR%20%271%27%3D%271";
        // 控制：普通端点 WAF 拦截
        HttpResponse<String> control = get("/wafapp/echo?id=" + sqli);
        assertThat(control.statusCode()).isEqualTo(403);
        assertThat(control.headers().firstValue("X-OWC-WAF")).contains("blocked");

        // FORM 登录端点：先经 WAF → 403（登录不成功、无会话 Cookie）
        HttpResponse<String> login = post("/wafapp/j_security_check?id=" + sqli,
                "j_username=alice&j_password=secret&x=" + sqli);
        assertThat(login.statusCode()).as("WAF must block SQLi on /j_security_check before FORM login")
                .isEqualTo(403);
        assertThat(login.headers().firstValue("X-OWC-WAF")).contains("blocked");
        assertThat(login.headers().allValues("set-cookie")).noneMatch(c -> c.contains("JSESSIONID"));
        assertThat(login.headers().firstValue("location")).isEmpty();

        // 受保护 URL 匿名：WAF 先于认证挑战/FORM 302
        HttpResponse<String> preAuth = get("/wafapp/secure/info?id=" + sqli);
        assertThat(preAuth.statusCode()).as("WAF must see unauthenticated requests before auth challenge")
                .isEqualTo(403);
        assertThat(preAuth.headers().firstValue("X-OWC-WAF")).contains("blocked");

        // 访问日志仍记录被 WAF 拦截的 j_security_check 请求（M11/M10 联动）
        Thread.sleep(200);
        Path accessLog = base.resolve("logs").resolve("access.log");
        assertThat(Files.isRegularFile(accessLog)).isTrue();
        String access = Files.readString(accessLog, StandardCharsets.UTF_8);
        assertThat(access).contains("j_security_check").contains(" 403 ");
        // 敏感查询值不得明文进入访问日志（M12 联动）
        assertThat(access).doesNotContain("j_password=secret");
    }
}
