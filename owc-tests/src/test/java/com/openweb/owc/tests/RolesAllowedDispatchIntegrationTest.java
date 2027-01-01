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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * 2026-12-26 第三轮 M-1（P2 审查 M-1）：JSR-250 {@code @RolesAllowed} / {@code @DenyAll} / {@code @PermitAll}
 * 对<b>派发目标</b>（forward / include / named dispatch / error-page / {@code AsyncContext.dispatch}）重算。
 *
 * <p>入口是未加任何安全注解、未受 URL 约束的 public Servlet（{@code /public/*}）；它把请求派发到
 * {@code /protected/*}（@RolesAllowed("admin")）、{@code /deny/*}（@DenyAll）、{@code /permit/*}
 * （@PermitAll）、{@code /ref/*}（@RolesAllowed("manager") + security-role-ref manager→admin）、
 * {@code /errtarget/*}（@RolesAllowed("admin") 的 error-page 目标）。断言：匿名 → 401 挑战、已认证无角色 →
 * 403、正确角色 → 200；方法级注解（POST @PermitAll / PUT @DenyAll）在派发目标上仍生效；目标 Servlet 的
 * security-role-ref 映射生效；响应已提交 / 流式时拒绝但不调用目标；FORM 登录保存回跳为原始 request-target。</p>
 */
class RolesAllowedDispatchIntegrationTest {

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

    /** alice=admin,user；bob=user；carol 无角色。 */
    private static final String REALM = "alice=secret,admin,user\nbob=bobpw,user\ncarol=carolpw\n";

    private static String servlets() {
        return """
                  <servlet><servlet-name>dispatch</servlet-name><servlet-class>owctest.web.SecurityDispatchProbeServlet</servlet-class><async-supported>true</async-supported></servlet>
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.RolesAllowedProbeServlet</servlet-class></servlet>
                  <servlet><servlet-name>deny</servlet-name><servlet-class>owctest.web.RolesAllowedDenyAllServlet</servlet-class></servlet>
                  <servlet><servlet-name>permit</servlet-name><servlet-class>owctest.web.RolesAllowedPermitAllServlet</servlet-class></servlet>
                  <servlet><servlet-name>refprobe</servlet-name><servlet-class>owctest.web.RolesAllowedRoleRefServlet</servlet-class>
                    <security-role-ref><role-name>manager</role-name><role-link>admin</role-link></security-role-ref>
                  </servlet>
                  <servlet><servlet-name>errtarget</servlet-name><servlet-class>owctest.web.SecurityErrorTargetServlet</servlet-class></servlet>
                  <servlet><servlet-name>plain</servlet-name><servlet-class>owctest.web.PlainErrorPageServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>dispatch</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/protected/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>deny</servlet-name><url-pattern>/deny/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>permit</servlet-name><url-pattern>/permit/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>refprobe</servlet-name><url-pattern>/ref/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>errtarget</servlet-name><url-pattern>/errtarget/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>plain</servlet-name><url-pattern>/plain/*</url-pattern></servlet-mapping>
                  <error-page><error-code>404</error-code><location>/errtarget/error</location></error-page>
                  <error-page><error-code>500</error-code><location>/errtarget/error</location></error-page>
                  <error-page><error-code>405</error-code><location>/deny/error</location></error-page>
                """;
    }

    private static String basicWebXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                """ + servlets() + """
                  <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>OWC-Dispatch</realm-name>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """;
    }

    private static String formWebXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                """ + servlets() + """
                  <login-config>
                    <auth-method>FORM</auth-method>
                    <realm-name>OWC-DispatchForm</realm-name>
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

    private void startApp(String appName, String webXml, boolean formPages) throws Exception {
        Path base = tempDir.resolve("base-" + appName);
        Path app = base.resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
        if (formPages) {
            Files.writeString(app.resolve("login.html"), "<html><body>DISPATCH-LOGIN-PAGE</body></html>",
                    StandardCharsets.UTF_8);
            Files.writeString(app.resolve("error.html"), "<html><body>DISPATCH-ERROR-PAGE</body></html>",
                    StandardCharsets.UTF_8);
        }
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"), REALM, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/" + appName + (formPages ? "/login.html" : "/public/plain"));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        return send("GET", path, headers);
    }

    private HttpResponse<String> send(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(25))
                .method(method, HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postForm(String path, String cookie, String form) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(25))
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
        long deadline = System.currentTimeMillis() + 12_000;
        while (System.currentTimeMillis() < deadline) {
            if (get(path).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    // ------------------------------------------------------------------
    // 1) forward 到 @RolesAllowed / @DenyAll / @PermitAll / role-ref / 无注解目标
    // ------------------------------------------------------------------

    @Test
    void forwardTargetReevaluatesJsrf250() throws Exception {
        startApp("rolesdispatch", basicWebXml(), false);
        String base = "/rolesdispatch";
        String fwd = base + "/public/dispatch?mode=forward&to=/protected/x";

        // 匿名 forward 到 @RolesAllowed("admin")：401 + BASIC 挑战，目标 Servlet 未执行
        HttpResponse<String> anon = get(fwd);
        assertThat(anon.statusCode()).isEqualTo(401);
        assertThat(anon.headers().firstValue("www-authenticate").orElse("")).isEqualTo("Basic realm=\"OWC-Dispatch\"");
        assertThat(anon.body()).doesNotContain("tag=admin-class");

        // 已认证但角色不足 → 403；正确角色 → 200
        assertThat(get(fwd, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        assertThat(get(fwd, "Authorization", basic("carol", "carolpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> alice = get(fwd, "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("tag=admin-class").contains("remoteUser=alice").contains("isAdmin=true");

        // 方法级注解在派发目标上仍生效：POST doPost=@PermitAll → 匿名 200；PUT doPut=@DenyAll → alice 也 403
        HttpResponse<String> anonPost = send("POST", fwd);
        assertThat(anonPost.statusCode()).isEqualTo(200);
        assertThat(anonPost.body()).contains("tag=permitall-method").contains("method=POST");
        assertThat(send("PUT", fwd, "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);

        // @DenyAll 目标：匿名 / alice 均 403
        String toDeny = base + "/public/dispatch?mode=forward&to=/deny/x";
        assertThat(get(toDeny).statusCode()).isEqualTo(403);
        assertThat(get(toDeny, "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(403);

        // @PermitAll 目标：匿名 GET 200；POST（方法级 @RolesAllowed("admin")）匿名 401 / bob 403 / alice 200
        String toPermit = base + "/public/dispatch?mode=forward&to=/permit/x";
        HttpResponse<String> permitAnon = get(toPermit);
        assertThat(permitAnon.statusCode()).isEqualTo(200);
        assertThat(permitAnon.body()).contains("tag=permitall-class").contains("authType=null");
        assertThat(send("POST", toPermit).statusCode()).isEqualTo(401);
        assertThat(send("POST", toPermit, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> permitAlice = send("POST", toPermit, "Authorization", basic("alice", "secret"));
        assertThat(permitAlice.statusCode()).isEqualTo(200);
        assertThat(permitAlice.body()).contains("tag=admin-method-over-permitall-class").contains("remoteUser=alice");

        // <security-role-ref> 按目标 Servlet 映射：refprobe manager→admin，@RolesAllowed("manager")
        String toRef = base + "/public/dispatch?mode=forward&to=/ref/x";
        assertThat(get(toRef).statusCode()).isEqualTo(401);
        assertThat(get(toRef, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> roleRef = get(toRef, "Authorization", basic("alice", "secret"));
        assertThat(roleRef.statusCode()).isEqualTo(200);
        assertThat(roleRef.body()).contains("tag=role-ref-manager").contains("isManager=true");

        // forward 到无注解目标：匿名仍 200
        HttpResponse<String> plain = get(base + "/public/dispatch?mode=forward&to=/plain/x");
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.body()).contains("errorPage=plain").contains("dispatcherType=FORWARD");
    }

    // ------------------------------------------------------------------
    // 2) include 到 @RolesAllowed / @DenyAll / @PermitAll / role-ref / 已提交响应
    // ------------------------------------------------------------------

    @Test
    void includeTargetReevaluatesJsrf250() throws Exception {
        startApp("rolesdispatch", basicWebXml(), false);
        String base = "/rolesdispatch";
        String include = base + "/public/dispatch?mode=include&to=/protected/x";

        HttpResponse<String> anon = get(include);
        assertThat(anon.statusCode()).isEqualTo(401);
        assertThat(anon.headers().firstValue("www-authenticate").orElse("")).isEqualTo("Basic realm=\"OWC-Dispatch\"");
        assertThat(anon.body()).doesNotContain("tag=admin-class").doesNotContain("include=returned");

        assertThat(get(include, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> alice = get(include, "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("tag=admin-class").contains("remoteUser=alice").contains("include=returned");

        // @PermitAll / @DenyAll 目标
        HttpResponse<String> permit = get(base + "/public/dispatch?mode=include&to=/permit/x");
        assertThat(permit.statusCode()).isEqualTo(200);
        assertThat(permit.body()).contains("tag=permitall-class").contains("include=returned");
        HttpResponse<String> deny = get(base + "/public/dispatch?mode=include&to=/deny/x",
                "Authorization", basic("alice", "secret"));
        assertThat(deny.statusCode()).isEqualTo(403);
        assertThat(deny.body()).doesNotContain("include=returned");

        // role-ref 映射：目标 Servlet（refprobe）的 manager→admin
        HttpResponse<String> ref = get(base + "/public/dispatch?mode=include&to=/ref/x",
                "Authorization", basic("alice", "secret"));
        assertThat(ref.statusCode()).isEqualTo(200);
        assertThat(ref.body()).contains("tag=role-ref-manager").contains("isManager=true").contains("include=returned");

        // 响应已提交时的 include：无法写 401/403 → 只记录并拒绝，目标 Servlet 不被调用（不泄漏目标输出）
        HttpResponse<String> committed = get(base + "/public/dispatch?mode=includeCommitted&to=/protected/x");
        assertThat(committed.statusCode()).isEqualTo(200);
        assertThat(committed.body()).contains("include-committed=before").doesNotContain("tag=admin-class")
                .doesNotContain("remoteUser=");
    }

    // ------------------------------------------------------------------
    // 3) AsyncContext.dispatch 到 @RolesAllowed / @PermitAll / @DenyAll / 已提交响应
    // ------------------------------------------------------------------

    @Test
    void asyncDispatchTargetReevaluatesJsrf250() throws Exception {
        startApp("rolesdispatch", basicWebXml(), false);
        String base = "/rolesdispatch";
        String async = base + "/public/dispatch?mode=async&to=/protected/x";

        HttpResponse<String> anon = get(async);
        assertThat(anon.statusCode()).isEqualTo(401);
        assertThat(anon.headers().firstValue("www-authenticate").orElse("")).isEqualTo("Basic realm=\"OWC-Dispatch\"");
        assertThat(anon.body()).doesNotContain("tag=admin-class");

        assertThat(get(async, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> alice = get(async, "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("tag=admin-class").contains("remoteUser=alice").contains("isAdmin=true");

        // @PermitAll 目标异步派发匿名 200；@DenyAll 目标异步派发（alice）403
        HttpResponse<String> permit = get(base + "/public/dispatch?mode=async&to=/permit/x");
        assertThat(permit.statusCode()).isEqualTo(200);
        assertThat(permit.body()).contains("tag=permitall-class");
        HttpResponse<String> deny = get(base + "/public/dispatch?mode=async&to=/deny/x",
                "Authorization", basic("alice", "secret"));
        assertThat(deny.statusCode()).isEqualTo(403);
        assertThat(deny.body()).doesNotContain("tag=denyall-class");

        // 响应已提交后的 async dispatch：拒绝且不调用目标（保持已写出的部分响应，不抛异常）
        HttpResponse<String> committed = get(base + "/public/dispatch?mode=asyncCommitted&to=/protected/x");
        assertThat(committed.statusCode()).isEqualTo(200);
        assertThat(committed.body()).contains("async=committed-partial").doesNotContain("tag=admin-class")
                .doesNotContain("remoteUser=");
    }

    // ------------------------------------------------------------------
    // 4) error-page 目标是 @RolesAllowed / @DenyAll：404 / 500 / 405 上游错误
    // ------------------------------------------------------------------

    @Test
    void errorPageTargetReevaluatesJsrf250() throws Exception {
        startApp("rolesdispatch", basicWebXml(), false);
        String base = "/rolesdispatch";
        String missing = base + "/missing-resource";

        // 404 → error-page /errtarget/error（@RolesAllowed("admin")）：匿名 401、bob 403、alice 200
        HttpResponse<String> anon404 = get(missing);
        assertThat(anon404.statusCode()).isEqualTo(401);
        assertThat(anon404.headers().firstValue("www-authenticate").orElse("")).contains("Basic realm=\"OWC-Dispatch\"");
        assertThat(anon404.body()).doesNotContain("tag=error-target");
        assertThat(get(missing, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> alice404 = get(missing, "Authorization", basic("alice", "secret"));
        assertThat(alice404.statusCode()).isEqualTo(200);
        assertThat(alice404.body()).contains("tag=error-target").contains("dispatcherType=ERROR")
                .contains("remoteUser=alice").contains("errorStatus=404")
                .contains("errorURI=" + missing);

        // 500（public Servlet 抛异常）→ 同一 error-page 目标
        String boom = base + "/public/boom?mode=throw";
        assertThat(get(boom).statusCode()).isEqualTo(401);
        assertThat(get(boom, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> alice500 = get(boom, "Authorization", basic("alice", "secret"));
        assertThat(alice500.statusCode()).isEqualTo(200);
        assertThat(alice500.body()).contains("tag=error-target").contains("dispatcherType=ERROR")
                .contains("errorStatus=500").contains("remoteUser=alice");

        // 405 → error-page /deny/error（@DenyAll）：匿名 / alice 均 403
        assertThat(send("PUT", base + "/public/any").statusCode()).isEqualTo(403);
        assertThat(send("PUT", base + "/public/any", "Authorization", basic("alice", "secret")).statusCode())
                .isEqualTo(403);

        // 直接访问 @RolesAllowed 的 error 目标：初始 REQUEST 判定同样生效
        assertThat(get(base + "/errtarget/error").statusCode()).isEqualTo(401);
        HttpResponse<String> direct = get(base + "/errtarget/error", "Authorization", basic("alice", "secret"));
        assertThat(direct.statusCode()).isEqualTo(200);
        assertThat(direct.body()).contains("tag=error-target").contains("dispatcherType=REQUEST");
    }

    // ------------------------------------------------------------------
    // 5) 命名派发（getNamedDispatcher）目标重算（含目标 role-ref 映射）
    // ------------------------------------------------------------------

    @Test
    void namedDispatchTargetReevaluatesJsrf250() throws Exception {
        startApp("rolesdispatch", basicWebXml(), false);
        String base = "/rolesdispatch";
        String named = base + "/public/dispatch?mode=namedForward&to=probe";

        HttpResponse<String> anon = get(named);
        assertThat(anon.statusCode()).isEqualTo(401);
        assertThat(anon.body()).doesNotContain("tag=admin-class");
        assertThat(get(named, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> alice = get(named, "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body()).contains("tag=admin-class").contains("remoteUser=alice").contains("isAdmin=true");

        // named include：@DenyAll 403；@RolesAllowed alice 200
        assertThat(get(base + "/public/dispatch?mode=namedInclude&to=deny").statusCode()).isEqualTo(403);
        HttpResponse<String> inc = get(base + "/public/dispatch?mode=namedInclude&to=probe",
                "Authorization", basic("alice", "secret"));
        assertThat(inc.statusCode()).isEqualTo(200);
        assertThat(inc.body()).contains("tag=admin-class").contains("include=returned");

        // 命名派发到 role-ref 目标：按目标 Servlet（refprobe）的 manager→admin 映射判定
        String namedRef = base + "/public/dispatch?mode=namedForward&to=refprobe";
        assertThat(get(namedRef).statusCode()).isEqualTo(401);
        assertThat(get(namedRef, "Authorization", basic("bob", "bobpw")).statusCode()).isEqualTo(403);
        HttpResponse<String> ref = get(namedRef, "Authorization", basic("alice", "secret"));
        assertThat(ref.statusCode()).isEqualTo(200);
        assertThat(ref.body()).contains("tag=role-ref-manager");

        // 命名派发到 @PermitAll 目标：匿名 200
        assertThat(get(base + "/public/dispatch?mode=namedForward&to=permit").statusCode()).isEqualTo(200);
        // 命名派发到无注解目标：匿名 200
        HttpResponse<String> plain = get(base + "/public/dispatch?mode=namedForward&to=plain");
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.body()).contains("errorPage=plain");
    }

    // ------------------------------------------------------------------
    // 6) FORM：派发目标触发登录 → 保存的请求回跳是原始 request-target（不是被派发的目标路径）
    // ------------------------------------------------------------------

    @Test
    void formLoginRedirectDoesNotBecomeSchemeRelativeOpenRedirect() throws Exception {
        startApp("rolesdispatchform2", formWebXml(), true);
        String base = "/rolesdispatchform2";
        // 2026-12-26 第三轮审查 B-1：原始 request-target 以 `//` 开头（浏览器按 scheme-relative 外站解析）→
        // 派发目标触发 FORM 登录后，Location 不得为 `//...`（必须回退站内原始规范化路径）。
        HttpResponse<String> r1 = get("//rolesdispatchform2/missing-resource");
        assertThat(r1.statusCode()).as("`//ctx/...` 规范化后命中 context → 404 → error-page 目标触发 FORM 登录").isEqualTo(302);
        assertThat(location(r1)).isEqualTo(absolute(base + "/login.html"));
        String ck = cookie(r1, null);
        assertThat(ck).isNotNull();
        HttpResponse<String> login = postForm(base + "/j_security_check", ck,
                "j_username=alice&j_password=secret");
        assertThat(login.statusCode()).isEqualTo(302);
        String loc = location(login);
        assertThat(loc).as("登录回跳必须是绝对 URL 且路径为站内单斜杠（非 `//` scheme-relative 外站）")
                .isEqualTo(absolute(base + "/missing-resource"));
        assertThat(loc).startsWith("http://127.0.0.1:" + server.port() + base + "/")
                .doesNotContain("//rolesdispatchform2");
        ck = cookie(login, ck);
        HttpResponse<String> ok = get(base + "/missing-resource", "Cookie", ck);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("tag=error-target").contains("authType=FORM").contains("remoteUser=alice");
    }

    @Test
    void formLoginOnForwardedTargetSavesOriginalRequestTarget() throws Exception {
        startApp("rolesdispatchform", formWebXml(), true);
        String base = "/rolesdispatchform";
        String original = base + "/public/dispatch?mode=forward&to=/protected/x";

        // 匿名 forward 到 @RolesAllowed("admin") → 302 登录页 + 会话
        HttpResponse<String> r1 = get(original);
        assertThat(r1.statusCode()).isEqualTo(302);
        assertThat(location(r1)).isEqualTo(absolute(base + "/login.html"));
        String ck = cookie(r1, null);
        assertThat(ck).isNotNull();
        assertThat(get(base + "/login.html", "Cookie", ck).statusCode()).isEqualTo(200);

        // 登录成功 → 302 回跳**原始 request-target**（含 forward 的查询参数），而不是 /protected/x
        HttpResponse<String> login = postForm(base + "/j_security_check", ck, "j_username=alice&j_password=secret");
        assertThat(login.statusCode()).isEqualTo(302);
        assertThat(location(login)).isEqualTo(absolute(original));
        ck = cookie(login, ck);
        HttpResponse<String> ok = get(original, "Cookie", ck);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("tag=admin-class").contains("authType=FORM").contains("remoteUser=alice");

        // bob 登录后回跳原入口 → 派发目标按角色拒绝 403
        HttpResponse<String> rb = get(original);
        assertThat(rb.statusCode()).isEqualTo(302);
        String bobCk = cookie(rb, null);
        HttpResponse<String> bobLogin = postForm(base + "/j_security_check", bobCk,
                "j_username=bob&j_password=bobpw");
        assertThat(bobLogin.statusCode()).isEqualTo(302);
        assertThat(location(bobLogin)).isEqualTo(absolute(original));
        bobCk = cookie(bobLogin, bobCk);
        assertThat(get(original, "Cookie", bobCk).statusCode()).isEqualTo(403);

        // error-page 目标（@RolesAllowed）匿名 → FORM 302 登录页，保存原始 request-target；登录后 200
        String missing = base + "/missing-resource";
        HttpResponse<String> r404 = get(missing);
        assertThat(r404.statusCode()).isEqualTo(302);
        assertThat(location(r404)).isEqualTo(absolute(base + "/login.html"));
        String ck2 = cookie(r404, null);
        assertThat(ck2).isNotNull();
        HttpResponse<String> login2 = postForm(base + "/j_security_check", ck2,
                "j_username=alice&j_password=secret");
        assertThat(login2.statusCode()).isEqualTo(302);
        assertThat(location(login2)).isEqualTo(absolute(missing));
        ck2 = cookie(login2, ck2);
        HttpResponse<String> err200 = get(missing, "Cookie", ck2);
        assertThat(err200.statusCode()).isEqualTo(200);
        assertThat(err200.body()).contains("tag=error-target").contains("dispatcherType=ERROR")
                .contains("authType=FORM").contains("remoteUser=alice").contains("errorStatus=404");
    }
}
