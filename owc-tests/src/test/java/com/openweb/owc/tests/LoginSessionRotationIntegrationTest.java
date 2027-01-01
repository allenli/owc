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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * P1′C（2026-12-26）：程序化 {@code request.login()} 在 FORM 认证 + 已有会话时的 session fixation 防护
 * —— 轮换 JSESSIONID（≠ 旧 ID）、旧 ID 失效、新 ID 已认证（getRemoteUser/isUserInRole）、会话属性保留。
 */
class LoginSessionRotationIntegrationTest {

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

    private static String webXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.LoginRotationProbeServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/probe/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/secure/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/user/*</url-pattern></servlet-mapping>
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
                    <realm-name>OWC-LoginRotate</realm-name>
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

    private void startApp() throws Exception {
        Path base = tempDir.resolve("base-login-rotate");
        Path app = base.resolve("apps").resolve("rotate");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml(), StandardCharsets.UTF_8);
        Files.writeString(app.resolve("login.html"), "<html><body>ROTATE-LOGIN</body></html>", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("error.html"), "<html><body>ROTATE-ERROR</body></html>", StandardCharsets.UTF_8);
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"), "alice=secret,admin\nbob=bobpw,user\n", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get("/rotate/probe/who").statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time");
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

    @Test
    void programmaticLoginRotatesExistingSessionIdAndKeepsAttributes() throws Exception {
        startApp();
        String ct = "/rotate";

        // ① 先访问受保护资源拿旧 JSESSIONID（匿名 → 302 登录页 + 会话）
        HttpResponse<String> protectedAnon = get(ct + "/secure/info");
        assertThat(protectedAnon.statusCode()).isEqualTo(302);
        assertThat(location(protectedAnon)).isEqualTo(absolute(ct + "/login.html"));
        String oldCk = cookie(protectedAnon, null);
        assertThat(oldCk).as("访问受保护资源应建立会话").isNotNull();

        // ② 用旧 cookie 请求开放 servlet：写一个会话属性（确认已有会话）
        HttpResponse<String> mark = get(ct + "/probe/who?action=mark", "Cookie", oldCk);
        assertThat(mark.statusCode()).isEqualTo(200);
        assertThat(mark.body()).contains("authType=null").contains("remoteUser=null").contains("marker=keep")
                .contains("sessionId=" + oldCk.substring("JSESSIONID=".length()));

        // ③ 带旧 cookie 调 request.login("alice","secret")（开放 servlet，FORM 认证）→ 轮换会话 ID
        HttpResponse<String> login = get(ct + "/probe/who?action=login&u=alice&p=secret", "Cookie", oldCk);
        assertThat(login.statusCode()).isEqualTo(200);
        String newCk = cookie(login, oldCk);
        assertThat(newCk).as("request.login() 成功应 Set-Cookie 新的 JSESSIONID").isNotEqualTo(oldCk);
        String newId = newCk.substring("JSESSIONID=".length());
        // 响应内已反映新身份与新会话 ID；会话属性保留
        assertThat(login.body()).contains("authType=FORM").contains("remoteUser=alice").contains("isAdmin=true")
                .contains("isUser=false").contains("sessionId=" + newId).contains("marker=keep");

        // ④ 旧 ID 失效：带旧 cookie 访问受保护资源 → 302 登录页（未认证），而不是 200
        HttpResponse<String> stale = get(ct + "/secure/info", "Cookie", oldCk);
        assertThat(stale.statusCode()).isEqualTo(302);
        assertThat(location(stale)).isEqualTo(absolute(ct + "/login.html"));
        // 旧 ID 访问开放 servlet 也看不到原会话属性（新会话）
        HttpResponse<String> staleWho = get(ct + "/probe/who", "Cookie", oldCk);
        assertThat(staleWho.statusCode()).isEqualTo(200);
        assertThat(staleWho.body()).contains("authType=null").contains("remoteUser=null")
                .doesNotContain("marker=keep").doesNotContain("sessionId=" + oldCk.substring("JSESSIONID=".length()));

        // ⑤ 新 ID 已认证且属性保留：受保护 /secure/* 200；/user/*（bob 的角色）403；开放 servlet 仍有 marker 与身份
        HttpResponse<String> secure = get(ct + "/secure/info", "Cookie", newCk);
        assertThat(secure.statusCode()).isEqualTo(200);
        assertThat(secure.body()).contains("authType=FORM").contains("remoteUser=alice").contains("isAdmin=true");
        assertThat(get(ct + "/user/info", "Cookie", newCk).statusCode()).isEqualTo(403);
        HttpResponse<String> who = get(ct + "/probe/who", "Cookie", newCk);
        assertThat(who.statusCode()).isEqualTo(200);
        assertThat(who.body()).contains("authType=FORM").contains("remoteUser=alice").contains("isAdmin=true")
                .contains("sessionId=" + newId).contains("marker=keep");

        // ⑥ 已认证后再次 request.login → ServletException（401 login-failed），不轮换 ID
        HttpResponse<String> again = get(ct + "/probe/who?action=login&u=alice&p=secret", "Cookie", newCk);
        assertThat(again.statusCode()).isEqualTo(401);
        assertThat(again.body()).contains("login-failed").contains("already authenticated");
        assertThat(cookie(again, newCk)).isEqualTo(newCk);
        assertThat(get(ct + "/probe/who", "Cookie", newCk).body()).contains("sessionId=" + newId);
    }

    @Test
    void programmaticLoginWithoutExistingSessionCreatesSessionAndWorks() throws Exception {
        startApp();
        String ct = "/rotate";

        // 无 cookie（开放 servlet 不建会话）→ request.login 新建会话并认证（无需轮换）
        HttpResponse<String> login = get(ct + "/probe/who?action=login&u=bob&p=bobpw");
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.body()).contains("authType=FORM").contains("remoteUser=bob").contains("isUser=true")
                .contains("isAdmin=false");
        String ck = cookie(login, null);
        assertThat(ck).isNotNull();
        assertThat(login.body()).contains("sessionId=" + ck.substring("JSESSIONID=".length()));

        // 新会话已认证：/user/* 200、/secure/* 403
        assertThat(get(ct + "/user/info", "Cookie", ck).statusCode()).isEqualTo(200);
        assertThat(get(ct + "/secure/info", "Cookie", ck).statusCode()).isEqualTo(403);

        // 口令错误 → 401（不建立认证身份）
        HttpResponse<String> bad = get(ct + "/probe/who?action=login&u=alice&p=bad");
        assertThat(bad.statusCode()).isEqualTo(401);
        assertThat(bad.body()).contains("login-failed");
    }
}
