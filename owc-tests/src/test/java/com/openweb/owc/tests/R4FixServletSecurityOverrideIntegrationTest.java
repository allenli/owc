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
 * Servlet 6.0 §13.4.1（@ServletSecurity 与 portable deployment descriptor 的合并/覆盖）：
 * 当 web.xml 的 {@code <security-constraint>} 含有一个与 {@code @ServletSecurity} servlet 的映射
 * url-pattern 完全相同（exact match）的 url-pattern 时，该 pattern 上的注解约束（类级 @HttpConstraint
 * 与全部 @HttpMethodConstraint）必须完全无效，由部署描述符的约束独自决定；未被部署描述符覆盖的
 * 其他 pattern 仍按注解生效。
 *
 * <p>对应 TCK 6.0.2 {@code spec/security/secform#test10/test14/test14_anno} 的 SampleTestServlet
 * （{@code @ServletSecurity(@HttpConstraint(DENY))} + web.xml {@code /SampleTest} → Administrator）
 * 与 annotated DD-override 用例（TCK {@code spec/security/annotations#test2/test6}）。</p>
 */
class R4FixServletSecurityOverrideIntegrationTest {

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

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet>
                <servlet-name>SampleTestServletLogicalName</servlet-name>
                <servlet-class>owctest.sec.SampleTestServlet</servlet-class>
              </servlet>
              <servlet>
                <servlet-name>GuestPageTestLogicalName</servlet-name>
                <servlet-class>owctest.sec.GuestPageTestServlet</servlet-class>
              </servlet>
              <servlet>
                <servlet-name>AnnoOnlyLogicalName</servlet-name>
                <servlet-class>owctest.sec.AnnoOnlyServlet</servlet-class>
              </servlet>
              <servlet-mapping>
                <servlet-name>SampleTestServletLogicalName</servlet-name>
                <url-pattern>/SampleTest</url-pattern>
              </servlet-mapping>
              <servlet-mapping>
                <servlet-name>GuestPageTestLogicalName</servlet-name>
                <url-pattern>/GuestPageTest</url-pattern>
              </servlet-mapping>
              <servlet-mapping>
                <servlet-name>AnnoOnlyLogicalName</servlet-name>
                <url-pattern>/AnnoOnly</url-pattern>
              </servlet-mapping>
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>SampleTestDD</web-resource-name>
                  <url-pattern>/SampleTest</url-pattern>
                </web-resource-collection>
                <auth-constraint><role-name>Administrator</role-name></auth-constraint>
              </security-constraint>
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>GuestPageDD</web-resource-name>
                  <url-pattern>/GuestPageTest</url-pattern>
                  <http-method>GET</http-method>
                  <http-method>POST</http-method>
                </web-resource-collection>
                <auth-constraint><role-name>Manager</role-name></auth-constraint>
              </security-constraint>
              <login-config>
                <auth-method>FORM</auth-method>
                <realm-name>OWC-R4-DD-Override</realm-name>
                <form-login-config>
                  <form-login-page>/login.html</form-login-page>
                  <form-error-page>/error.html</form-error-page>
                </form-login-config>
              </login-config>
              <security-role><role-name>Administrator</role-name></security-role>
              <security-role><role-name>Manager</role-name></security-role>
              <security-role><role-name>Employee</role-name></security-role>
            </web-app>
            """;

    // @ServletSecurity 的类级 @HttpConstraint(DENY) 映射到 /SampleTest 与 /SampleTestExtra；
    // 但 web.xml 只对 /SampleTest 有 exact-match 约束 → 仅 /SampleTestExtra 仍受注解 DENY 约束。
    private static final String SAMPLE_TEST_SERVLET = """
            package owctest.sec;

            import java.io.IOException;

            import jakarta.servlet.annotation.HttpConstraint;
            import jakarta.servlet.annotation.ServletSecurity;
            import jakarta.servlet.annotation.ServletSecurity.EmptyRoleSemantic;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;

            @ServletSecurity(@HttpConstraint(EmptyRoleSemantic.DENY))
            @WebServlet(name = "SampleTestServletLogicalName", urlPatterns = { "/SampleTest", "/SampleTestExtra" })
            public class SampleTestServlet extends HttpServlet {
                private static final long serialVersionUID = 1L;

                @Override
                protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    response.setContentType("text/plain;charset=UTF-8");
                    response.getWriter().write("sample user=" + request.getUserPrincipal().getName()
                            + " isAdmin=" + request.isUserInRole("Administrator")
                            + " method=" + request.getMethod() + "\\n");
                }
            }
            """;

    // DD: /GuestPageTest (GET,POST) → Manager；注解: base DENY + GET → Administrator。
    // 由于 exact-match 覆盖，GET 仅由 DD 决定（Manager）；POST 也不能被注解 base DENY 拒绝。
    private static final String GUEST_SERVLET = """
            package owctest.sec;

            import java.io.IOException;

            import jakarta.servlet.annotation.HttpConstraint;
            import jakarta.servlet.annotation.HttpMethodConstraint;
            import jakarta.servlet.annotation.ServletSecurity;
            import jakarta.servlet.annotation.ServletSecurity.EmptyRoleSemantic;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;

            @ServletSecurity(value = @HttpConstraint(EmptyRoleSemantic.DENY), httpMethodConstraints = {
                @HttpMethodConstraint(value = "GET", rolesAllowed = "Administrator") })
            @WebServlet(name = "GuestPageTestLogicalName", urlPatterns = { "/GuestPageTest" })
            public class GuestPageTestServlet extends HttpServlet {
                private static final long serialVersionUID = 1L;

                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    response.setContentType("text/plain;charset=UTF-8");
                    response.getWriter().write("guest user=" + request.getUserPrincipal().getName()
                            + " method=GET\\n");
                }

                @Override
                protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    response.setContentType("text/plain;charset=UTF-8");
                    response.getWriter().write("guest user=" + request.getUserPrincipal().getName()
                            + " method=POST\\n");
                }
            }
            """;

    // 无对应 DD 约束的 @ServletSecurity：注解仍必须生效（角色 Administrator）。
    private static final String ANNO_ONLY_SERVLET = """
            package owctest.sec;

            import java.io.IOException;

            import jakarta.servlet.annotation.HttpConstraint;
            import jakarta.servlet.annotation.ServletSecurity;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;

            @ServletSecurity(@HttpConstraint(rolesAllowed = { "Administrator" }))
            @WebServlet(name = "AnnoOnlyLogicalName", urlPatterns = { "/AnnoOnly" })
            public class AnnoOnlyServlet extends HttpServlet {
                private static final long serialVersionUID = 1L;

                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    response.setContentType("text/plain;charset=UTF-8");
                    response.getWriter().write("annoonly user=" + request.getUserPrincipal().getName() + "\\n");
                }
            }
            """;

    private Path buildApp() throws Exception {
        Path base = tempDir.resolve("base-r4-override");
        Path app = base.resolve("apps").resolve("secann");
        Path classes = app.resolve("WEB-INF").resolve("classes");
        Files.createDirectories(classes);
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), WEB_XML, StandardCharsets.UTF_8);
        Files.writeString(app.resolve("login.html"), "<html><body>FORM-LOGIN-PAGE</body></html>", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("error.html"), "<html><body>FORM-ERROR-PAGE</body></html>", StandardCharsets.UTF_8);

        Path srcDir = tempDir.resolve("r4-override-src");
        Path pkg = srcDir.resolve("owctest").resolve("sec");
        Files.createDirectories(pkg);
        Path sample = pkg.resolve("SampleTestServlet.java");
        Path guest = pkg.resolve("GuestPageTestServlet.java");
        Path anno = pkg.resolve("AnnoOnlyServlet.java");
        Files.writeString(sample, SAMPLE_TEST_SERVLET, StandardCharsets.UTF_8);
        Files.writeString(guest, GUEST_SERVLET, StandardCharsets.UTF_8);
        Files.writeString(anno, ANNO_ONLY_SERVLET, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        java.io.ByteArrayOutputStream javacErr = new java.io.ByteArrayOutputStream();
        int rc = compiler.run(null, null, javacErr, "-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path"),
                sample.toString(), guest.toString(), anno.toString());
        assertThat(rc).as("compile annotated servlets: " + javacErr.toString(StandardCharsets.UTF_8)).isZero();

        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        // TCK 6.0.2 Servlet realm（TCK 验证记录）：j2ee=Administrator,Employee；javajoe=Manager,Employee。
        Files.writeString(conf.resolve("realm.properties"),
                "j2ee=j2ee,Administrator,Employee\njavajoe=javajoe,Manager,Employee\n", StandardCharsets.UTF_8);
        return base;
    }

    private void startDeploy(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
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

    /** FORM 登录：先访问受保护资源拿会话 + 登录页 302，再提交 j_security_check，返回携带会话身份的 Cookie。 */
    private String login(String ct, String user, String pass) throws Exception {
        HttpResponse<String> challenge = get(ct + "/SampleTest");
        assertThat(challenge.statusCode()).isEqualTo(302);
        assertThat(location(challenge)).isEqualTo(absolute(ct + "/login.html"));
        String ck = cookie(challenge, null);
        assertThat(ck).isNotNull();
        HttpResponse<String> ok = postForm(ct + "/j_security_check", ck,
                "j_username=" + user + "&j_password=" + pass);
        assertThat(ok.statusCode()).isEqualTo(302);
        return cookie(ok, ck);
    }

    @Test
    void webXmlExactUrlPatternOverridesServletSecurityPerPattern() throws Exception {
        Path base = buildApp();
        startDeploy(base);
        String ct = "/secann";
        awaitDeployed(ct + "/SampleTest");

        // ---- /SampleTest：web.xml exact-match 约束（Administrator）权威，注解 DENY 无效 ----
        // 匿名 → FORM 挑战 302 到登录页（若注解 DENY 生效则不会按 DD 角色登录；且此前 OWC 是 403）
        HttpResponse<String> anon = get(ct + "/SampleTest");
        assertThat(anon.statusCode()).isEqualTo(302);
        assertThat(location(anon)).isEqualTo(absolute(ct + "/login.html"));

        // 已认证的 Administrator（j2ee）：DD 允许 → 200；旧合并语义下注解 DENY 会使其 403。
        String admin = login(ct, "j2ee", "j2ee");
        HttpResponse<String> adminSample = get(ct + "/SampleTest", "Cookie", admin);
        assertThat(adminSample.statusCode()).isEqualTo(200);
        assertThat(adminSample.body()).contains("sample user=j2ee").contains("isAdmin=true");

        // 已认证但非 Administrator（javajoe 仅 Manager/Employee）：DD 拒绝 → 403。
        String manager = login(ct, "javajoe", "javajoe");
        assertThat(get(ct + "/SampleTest", "Cookie", manager).statusCode()).isEqualTo(403);

        // ---- /SampleTestExtra：无 DD 约束 → @ServletSecurity(DENY) 仍生效 ----
        // 空 @HttpConstraint(DENY)（no roles）= 拒绝所有：匿名 403、已认证的 Administrator/Manager 均 403。
        assertThat(get(ct + "/SampleTestExtra").statusCode()).isEqualTo(403);
        assertThat(get(ct + "/SampleTestExtra", "Cookie", admin).statusCode()).isEqualTo(403);
        assertThat(get(ct + "/SampleTestExtra", "Cookie", manager).statusCode()).isEqualTo(403);

        // ---- /GuestPageTest：DD（GET/POST → Manager）权威；注解 base DENY 与 GET→Administrator 均无效 ----
        // Administrator GET：注解原本允许，但 DD 只允许 Manager → 403。
        assertThat(get(ct + "/GuestPageTest", "Cookie", admin).statusCode()).isEqualTo(403);
        // Manager GET：DD 允许 → 200。
        HttpResponse<String> managerGet = get(ct + "/GuestPageTest", "Cookie", manager);
        assertThat(managerGet.statusCode()).isEqualTo(200);
        assertThat(managerGet.body()).contains("guest user=javajoe").contains("method=GET");
        // Manager POST：DD 明确允许 POST → 200；旧合并语义下注解 base DENY 会 403。
        HttpResponse<String> managerPost = send("POST", ct + "/GuestPageTest", manager, new String[0]);
        assertThat(managerPost.statusCode()).isEqualTo(200);
        assertThat(managerPost.body()).contains("guest user=javajoe").contains("method=POST");
        // 匿名 → 挑战（DD 要求认证）。
        assertThat(get(ct + "/GuestPageTest").statusCode()).isEqualTo(302);

        // ---- /AnnoOnly：无 DD 约束，@ServletSecurity(rolesAllowed=Administrator) 正常生效 ----
        assertThat(get(ct + "/AnnoOnly").statusCode()).isEqualTo(302);
        assertThat(get(ct + "/AnnoOnly", "Cookie", admin).statusCode()).isEqualTo(200);
        assertThat(get(ct + "/AnnoOnly", "Cookie", manager).statusCode()).isEqualTo(403);
    }
}
