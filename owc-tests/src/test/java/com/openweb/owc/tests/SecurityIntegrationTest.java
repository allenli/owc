package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.servlet.security.MemoryRealm;

import owctest.web.ProgrammaticAuthServlet;

/**
 * 容器管理认证（BASIC / DIGEST + &lt;security-constraint&gt;，OWC-DESIGN-014）端到端测试。
 */
class SecurityIntegrationTest {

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

    private static String basicWebXml(String method, String realm) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>probe</servlet-name>
                    <servlet-class>owctest.web.SecurityProbeServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/admin/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>admin-area</web-resource-name>
                      <url-pattern>/admin/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config>
                    <auth-method>%s</auth-method>
                    <realm-name>%s</realm-name>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """.formatted(method, realm);
    }

    private Path writeApp(Path baseDir, String appName, String webXml) throws Exception {
        Path app = baseDir.resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
        return app;
    }

    private void writeRealm(Path baseDir, String content) throws Exception {
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"), content, StandardCharsets.UTF_8);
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
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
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

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // BASIC
    // ------------------------------------------------------------------

    @Test
    void basicAuthProtectsConstrainedPathsAndChecksRoles() throws Exception {
        Path base = tempDir.resolve("base-basic");
        writeApp(base, "secbasic", basicWebXml("BASIC", "OWC-Test"));
        writeRealm(base, "alice=secret,admin\nbob=bobpw,user\ncarol=carolpw\n");
        startDeploy(base);
        awaitDeployed("/secbasic/public/info");

        // 未受约束路径：匿名可访问
        HttpResponse<String> pub = get("/secbasic/public/info");
        assertThat(pub.statusCode()).isEqualTo(200);
        assertThat(pub.body()).contains("authType=null").contains("remoteUser=null").contains("isAdmin=false");

        // 无凭据 → 401 + Basic challenge
        HttpResponse<String> noAuth = get("/secbasic/admin/info");
        assertThat(noAuth.statusCode()).isEqualTo(401);
        assertThat(noAuth.headers().firstValue("www-authenticate").orElse(""))
                .isEqualTo("Basic realm=\"OWC-Test\"");

        // 错误密码 / 非 Basic 方案 / 未知用户 → 401
        assertThat(get("/secbasic/admin/info", "Authorization", basic("alice", "wrong")).statusCode()).isEqualTo(401);
        assertThat(get("/secbasic/admin/info", "Authorization", "Bearer xyz").statusCode()).isEqualTo(401);
        assertThat(get("/secbasic/admin/info", "Authorization", basic("nobody", "x")).statusCode()).isEqualTo(401);

        // 正确凭据 + 角色 → 200
        HttpResponse<String> alice = get("/secbasic/admin/info", "Authorization", basic("alice", "secret"));
        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(alice.body())
                .contains("authType=BASIC").contains("remoteUser=alice").contains("principal=alice")
                .contains("isAdmin=true").contains("isUser=false")
                .contains("isStar=false").contains("isDoubleStar=true");

        // 已认证但角色不足 → 403
        HttpResponse<String> bob = get("/secbasic/admin/info", "Authorization", basic("bob", "bobpw"));
        assertThat(bob.statusCode()).isEqualTo(403);
        assertThat(bob.body()).doesNotContain("authType=BASIC");
        assertThat(get("/secbasic/admin/info", "Authorization", basic("carol", "carolpw")).statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // DIGEST
    // ------------------------------------------------------------------

    @Test
    void digestAuthChallengesAndVerifies() throws Exception {
        Path base = tempDir.resolve("base-digest");
        writeApp(base, "secdigest", basicWebXml("DIGEST", "OWC-Digest"));
        writeRealm(base, "alice=secret,admin\nbob=bobpw,user\n");
        startDeploy(base);
        awaitDeployed("/secdigest/public/info");

        HttpResponse<String> challenge = get("/secdigest/admin/info");
        assertThat(challenge.statusCode()).isEqualTo(401);
        String h = challenge.headers().firstValue("www-authenticate").orElse("");
        assertThat(h).startsWith("Digest ");
        Map<String, String> p = parseAuthParams(h.substring("Digest ".length()));
        assertThat(p.get("realm")).isEqualTo("OWC-Digest");
        // 2026-12-26：挑战宣告 SHA-256 + auth/auth-int（旧 MD5 客户端仍按显式/缺省 algorithm 兼容）
        assertThat(p.get("qop")).isEqualTo("auth,auth-int");
        assertThat(p.get("algorithm")).isEqualToIgnoringCase("SHA-256");
        assertThat(p.get("nonce")).isNotBlank();
        assertThat(p.get("opaque")).isNotBlank();

        String uri = "/secdigest/admin/info";
        HttpResponse<String> ok = get(uri, "Authorization", digestAuth("alice", "secret", p, "GET", uri));
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("authType=DIGEST").contains("remoteUser=alice").contains("principal=alice")
                .contains("isAdmin=true").contains("isDoubleStar=true");

        // 错误口令 → 401
        assertThat(get(uri, "Authorization", digestAuth("alice", "wrong", p, "GET", uri)).statusCode()).isEqualTo(401);

        // 篡改 nonce → 401
        Map<String, String> tampered = new LinkedHashMap<>(p);
        tampered.put("nonce", p.get("nonce") + "x");
        assertThat(get(uri, "Authorization", digestAuth("alice", "secret", tampered, "GET", uri)).statusCode())
                .isEqualTo(401);

        // uri 与请求不一致 → 401
        assertThat(get(uri, "Authorization", digestAuth("alice", "secret", p, "GET", "/secdigest/public/info"))
                .statusCode()).isEqualTo(401);

        // 角色不足 → 403
        assertThat(get(uri, "Authorization", digestAuth("bob", "bobpw", p, "GET", uri)).statusCode()).isEqualTo(403);

        // BASIC 凭据对 DIGEST 端点无效 → 401
        assertThat(get(uri, "Authorization", basic("alice", "secret")).statusCode()).isEqualTo(401);

        // 未受约束路径仍匿名可访问
        assertThat(get("/secdigest/public/info").statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 程序化 API：login / logout / authenticate
    // ------------------------------------------------------------------

    @Test
    void programmaticLoginLogoutAndAuthenticate() throws Exception {
        MemoryRealm realm = MemoryRealm.builder()
                .user("alice", "secret", "admin", "user")
                .user("bob", "bobpw", "user")
                .build();
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> ctx.addServlet("probe", ProgrammaticAuthServlet.class).addMapping("/probe"))
                .context(ctx -> ctx.setRealm(realm))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        HttpResponse<String> who = get("/probe?action=whoami");
        assertThat(who.statusCode()).isEqualTo(200);
        assertThat(who.body()).contains("authType=null").contains("remoteUser=null").contains("isAdmin=false");

        HttpResponse<String> login = get("/probe?action=login&u=alice&p=secret");
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.body()).contains("login=ok").contains("authType=BASIC").contains("remoteUser=alice")
                .contains("principal=alice").contains("isAdmin=true").contains("isUser=true");

        HttpResponse<String> bad = get("/probe?action=login&u=alice&p=wrong");
        assertThat(bad.body()).contains("login=ServletException:Authentication failed").contains("authType=null");

        HttpResponse<String> twice = get("/probe?action=login2&u=alice&p=secret");
        assertThat(twice.body()).contains("login1=ok")
                .contains("login2=ServletException:The request is already authenticated");

        HttpResponse<String> logout = get("/probe?action=logout");
        assertThat(logout.body()).contains("logout=ok").contains("remoteUser=null").contains("authType=null");

        // authenticate()：无凭据 → 401 + Basic 挑战（默认 realm "OWC"）
        HttpResponse<String> authNo = get("/probe?action=auth");
        assertThat(authNo.statusCode()).isEqualTo(401);
        assertThat(authNo.headers().firstValue("www-authenticate").orElse("")).isEqualTo("Basic realm=\"OWC\"");

        // authenticate()：带凭据 → true 并建立身份
        HttpResponse<String> authOk = get("/probe?action=auth", "Authorization", basic("alice", "secret"));
        assertThat(authOk.statusCode()).isEqualTo(200);
        assertThat(authOk.body()).contains("authenticate=true").contains("authType=BASIC")
                .contains("remoteUser=alice").contains("isAdmin=true");

        // 未受约束路径 + Authorization 头 → 预认证（getRemoteUser 可用）
        HttpResponse<String> headerOnPublic = get("/probe?action=whoami", "Authorization", basic("bob", "bobpw"));
        assertThat(headerOnPublic.statusCode()).isEqualTo(200);
        assertThat(headerOnPublic.body()).contains("authType=BASIC").contains("remoteUser=bob")
                .contains("isAdmin=false").contains("isUser=true");
    }

    @Test
    void logoutClearsJaspicSessionAttributeWithoutProvider() throws Exception {
        // P2-7：JASPIC 会话属性清理只保留 RequestImpl.logout → JaspicSessionStore.clear 一处；
        // 未配置 JASPIC provider 的旧路径（容器管理认证 / 无认证）也必须清除该会话属性。
        MemoryRealm realm = MemoryRealm.builder()
                .user("alice", "secret", "admin", "user")
                .build();
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> ctx.addServlet("probe", ProgrammaticAuthServlet.class).addMapping("/probe"))
                .context(ctx -> ctx.setRealm(realm))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        HttpResponse<String> seeded = get("/probe?action=seedJaspicSession");
        assertThat(seeded.statusCode()).isEqualTo(200);
        assertThat(seeded.body()).contains("jaspicSeeded=true");
        String setCookie = seeded.headers().firstValue("set-cookie").orElse("");
        assertThat(setCookie).contains("JSESSIONID=");
        String cookie = setCookie.split(";", 2)[0];

        HttpResponse<String> logout = get("/probe?action=logout", "Cookie", cookie);
        assertThat(logout.statusCode()).isEqualTo(200);
        assertThat(logout.body()).contains("logout=ok", "jaspicRemoved=true");
    }

    // ------------------------------------------------------------------
    // 方法约束 / http-method-omission / 通配角色 / deny-all / transport-guarantee
    // ------------------------------------------------------------------

    @Test
    void methodTransportWildcardAndDenyAllConstraints() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>probe</servlet-name>
                    <servlet-class>owctest.web.SecurityProbeServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/method/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/omit/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/any/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/closed/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/secure/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection>
                      <url-pattern>/method/*</url-pattern>
                      <http-method>GET</http-method>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection>
                      <url-pattern>/omit/*</url-pattern>
                      <http-method-omission>GET</http-method-omission>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection><url-pattern>/any/*</url-pattern></web-resource-collection>
                    <auth-constraint><role-name>*</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection><url-pattern>/closed/*</url-pattern></web-resource-collection>
                    <auth-constraint/>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection><url-pattern>/secure/*</url-pattern></web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                    <user-data-constraint><transport-guarantee>CONFIDENTIAL</transport-guarantee></user-data-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-Mix</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """;
        Path base = tempDir.resolve("base-mix");
        writeApp(base, "secmix", xml);
        writeRealm(base, "alice=secret,admin\nbob=bobpw,user\n");
        startDeploy(base);
        awaitDeployed("/secmix/method/info");

        String alice = basic("alice", "secret");
        String bob = basic("bob", "bobpw");

        // 仅 GET 受约束：GET 401；POST 匿名 200
        assertThat(get("/secmix/method/info").statusCode()).isEqualTo(401);
        HttpResponse<String> postMethod = post("/secmix/method/info");
        assertThat(postMethod.statusCode()).isEqualTo(200);
        assertThat(postMethod.body()).contains("method=POST").contains("authType=null");
        assertThat(get("/secmix/method/info", "Authorization", alice).statusCode()).isEqualTo(200);

        // http-method-omission=GET：GET 匿名 200；POST 401
        assertThat(get("/secmix/omit/info").statusCode()).isEqualTo(200);
        assertThat(post("/secmix/omit/info").statusCode()).isEqualTo(401);
        assertThat(post("/secmix/omit/info", "Authorization", alice).statusCode()).isEqualTo(200);

        // role-name "*"：任意已认证用户（bob 仅 user 角色）可访问；匿名 401
        assertThat(get("/secmix/any/info").statusCode()).isEqualTo(401);
        HttpResponse<String> bobAny = get("/secmix/any/info", "Authorization", bob);
        assertThat(bobAny.statusCode()).isEqualTo(200);
        assertThat(bobAny.body()).contains("remoteUser=bob").contains("isAdmin=false").contains("isUser=true");
        assertThat(get("/secmix/any/info", "Authorization", alice).statusCode()).isEqualTo(200);

        // 空 <auth-constraint/>：拒绝所有；匿名 401，已认证 403
        assertThat(get("/secmix/closed/info").statusCode()).isEqualTo(401);
        assertThat(get("/secmix/closed/info", "Authorization", alice).statusCode()).isEqualTo(403);

        // transport-guarantee=CONFIDENTIAL + 明文 → 403（无论是否带凭据）
        assertThat(get("/secmix/secure/info").statusCode()).isEqualTo(403);
        assertThat(get("/secmix/secure/info", "Authorization", alice).statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // DIGEST 客户端辅助
    // ------------------------------------------------------------------

    /** 每次请求递增 nc（RFC 7616：同 nonce 的 nc 必须严格递增；服务端有 nc 重放防护）。 */
    private static final AtomicInteger DIGEST_NC = new AtomicInteger();

    private static String digestAuth(String user, String pass, Map<String, String> challenge,
                                     String method, String uri) {
        String realm = challenge.get("realm");
        String nonce = challenge.get("nonce");
        String opaque = challenge.getOrDefault("opaque", "");
        // 挑战的 qop 是 "auth,auth-int" 列表；此辅助固定选 "auth"，并显式 algorithm=MD5（验证 MD5 兼容路径）。
        String qop = "auth";
        String nc = String.format("%08x", DIGEST_NC.incrementAndGet());
        String cnonce = "0a4f113b";
        String ha1 = md5Hex(user + ":" + realm + ":" + pass);
        String ha2 = md5Hex(method + ":" + uri);
        String response = md5Hex(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2);
        return "Digest username=\"" + user + "\", realm=\"" + realm + "\", nonce=\"" + nonce
                + "\", uri=\"" + uri + "\", qop=" + qop + ", nc=" + nc + ", cnonce=\"" + cnonce
                + "\", response=\"" + response + "\", opaque=\"" + opaque + "\", algorithm=MD5";
    }

    private static Map<String, String> parseAuthParams(String s) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            while (i < n && (s.charAt(i) == ',' || Character.isWhitespace(s.charAt(i)))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            int eq = s.indexOf('=', i);
            if (eq < 0) {
                break;
            }
            String key = s.substring(i, eq).trim().toLowerCase();
            i = eq + 1;
            while (i < n && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
            String value;
            if (i < n && s.charAt(i) == '"') {
                int close = s.indexOf('"', i + 1);
                if (close < 0) {
                    close = n;
                }
                value = s.substring(i + 1, close);
                i = close + 1;
            } else {
                int comma = s.indexOf(',', i);
                if (comma < 0) {
                    comma = n;
                }
                value = s.substring(i, comma).trim();
                i = comma;
            }
            map.put(key, value);
        }
        return map;
    }

    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.ISO_8859_1));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
