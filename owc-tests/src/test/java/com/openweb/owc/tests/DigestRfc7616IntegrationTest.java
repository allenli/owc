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
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * DIGEST RFC 7616 增强（2026-12-26，P2-8）：{@code algorithm=SHA-256}（MD5 兼容）、{@code qop=auth-int}
 * （请求实体体 hash，body 不可得 → 拒绝）与 {@code nc} 重放防护（同 nonce 严格递增、线程安全）。
 */
class DigestRfc7616IntegrationTest {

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

    private static String digestWebXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.SecurityProbeServlet</servlet-class></servlet>
                  <servlet><servlet-name>bodyprobe</servlet-name><servlet-class>owctest.web.DigestBodyProbeServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/admin/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/user/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>bodyprobe</servlet-name><url-pattern>/protected/*</url-pattern></servlet-mapping>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>admin-area</web-resource-name>
                      <url-pattern>/admin/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>user-area</web-resource-name>
                      <url-pattern>/user/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>user</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>protected-body</web-resource-name>
                      <url-pattern>/protected/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config>
                    <auth-method>DIGEST</auth-method>
                    <realm-name>OWC-Digest</realm-name>
                  </login-config>
                  <security-role><role-name>admin</role-name></security-role>
                  <security-role><role-name>user</role-name></security-role>
                </web-app>
                """;
    }

    private static String basicWebXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.SecurityProbeServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/admin/*</url-pattern></servlet-mapping>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-Basic</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                </web-app>
                """;
    }

    private Path writeApp(Path baseDir, String appName, String webXml) throws Exception {
        Path app = baseDir.resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
        return app;
    }

    private void writeRealm(Path baseDir) throws Exception {
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"),
                "alice=secret,admin\nbob=bobpw,user\ncarol=carolpw\n", StandardCharsets.UTF_8);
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
        return send("GET", path, null, headers);
    }

    private HttpResponse<String> send(String method, String path, byte[] body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20));
        if (body != null) {
            b.header("Content-Type", "text/plain;charset=UTF-8");
            b.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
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

    private Path startDigestApp() throws Exception {
        Path base = tempDir.resolve("base-digest7616");
        writeApp(base, "digest7616", digestWebXml());
        writeRealm(base);
        startDeploy(base);
        awaitDeployed("/digest7616/public/info");
        return base;
    }

    /** 取一次 401 挑战并解析 WWW-Authenticate 参数（非 null；断言为 Digest）。 */
    private Map<String, String> challenge(String path) throws Exception {
        HttpResponse<String> r = get(path);
        assertThat(r.statusCode()).isEqualTo(401);
        String h = r.headers().firstValue("www-authenticate").orElse("");
        assertThat(h).startsWith("Digest ");
        return parseAuthParams(h.substring("Digest ".length()));
    }

    // ------------------------------------------------------------------
    // 1) 挑战宣告 SHA-256 + auth/auth-int
    // ------------------------------------------------------------------

    @Test
    void challengeAdvertisesSha256AndAuthInt() throws Exception {
        startDigestApp();
        Map<String, String> ch = challenge("/digest7616/admin/info");
        assertThat(ch.get("realm")).isEqualTo("OWC-Digest");
        assertThat(ch.get("algorithm")).isEqualToIgnoringCase("SHA-256");
        assertThat(ch.get("qop")).isEqualTo("auth,auth-int");
        assertThat(ch.get("nonce")).isNotBlank();
        assertThat(ch.get("opaque")).isNotBlank();
    }

    // ------------------------------------------------------------------
    // 1b) 2026-12-26 P2 审查 M-2 回归：uri 与原始 request-target 比较（%xx / dot-segment / query 可认证）
    // ------------------------------------------------------------------

    @Test
    void digestUriMatchesRawRequestTargetWithPercentEncodingAndQuery() throws Exception {
        startDigestApp();
        String uri = "/digest7616/admin/a%20b?x=1";
        Map<String, String> ch = challenge(uri);
        String auth = digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "00000001",
                "cnonce-raw", null, true);
        HttpResponse<String> ok = get(uri, "Authorization", auth);
        assertThat(ok.statusCode()).as("DIGEST uri 用原 request-target（含 %20 与 query）→ 200").isEqualTo(200);
        assertThat(ok.body()).contains("remoteUser=alice").contains("isAdmin=true");

        // 客户端 uri 与原始 target 不一致（拿规范化后的路径算）→ 401
        Map<String, String> ch2 = challenge(uri);
        String wrong = digestHeader("alice", "secret", ch2, "GET", "/digest7616/admin/a b?x=1", "SHA-256",
                "auth", "00000001", "cnonce-norm", null, true);
        assertThat(get(uri, "Authorization", wrong).statusCode()).isEqualTo(401);
    }

    // ------------------------------------------------------------------
    // 2) SHA-256 成功；MD5 显式 / 缺省 algorithm 兼容；算法不匹配拒绝
    // ------------------------------------------------------------------

    @Test
    void sha256AuthWorksAndLegacyMd5ClientsRemainCompatible() throws Exception {
        startDigestApp();
        String uri = "/digest7616/admin/info";

        // SHA-256 + qop=auth → 200
        Map<String, String> ch = challenge(uri);
        String sha = digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-sha", null, true);
        HttpResponse<String> ok = get(uri, "Authorization", sha);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("authType=DIGEST").contains("remoteUser=alice").contains("principal=alice")
                .contains("isAdmin=true");

        // 显式 algorithm=MD5（旧客户端）→ 200
        Map<String, String> chMd5 = challenge(uri);
        String md5 = digestHeader("alice", "secret", chMd5, "GET", uri, "MD5", "auth", "00000001", "cnonce-md5", null, true);
        assertThat(get(uri, "Authorization", md5).statusCode()).isEqualTo(200);

        // 缺省 algorithm（未带该参数）→ 默认 MD5 兼容 → 200
        Map<String, String> chDefault = challenge(uri);
        String md5Default = digestHeader("alice", "secret", chDefault, "GET", uri, "MD5", "auth", "00000001", "cnonce-def", null, false);
        assertThat(md5Default).doesNotContain("algorithm=");
        assertThat(get(uri, "Authorization", md5Default).statusCode()).isEqualTo(200);

        // 声明 SHA-256 却用 MD5 计算 response → 401
        Map<String, String> chMismatch = challenge(uri);
        String md5LabeledSha = digestHeader("alice", "secret", chMismatch, "GET", uri, "MD5", "auth", "00000001", "cnonce-mis", null, false)
                + ", algorithm=SHA-256";
        assertThat(get(uri, "Authorization", md5LabeledSha).statusCode()).isEqualTo(401);

        // 未实现算法（SHA-256-sess）→ 401
        Map<String, String> chSess = challenge(uri);
        String sess = digestHeader("alice", "secret", chSess, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-sess", null, true)
                .replace("algorithm=SHA-256", "algorithm=SHA-256-sess");
        assertThat(get(uri, "Authorization", sess).statusCode()).isEqualTo(401);

        // 错误口令（SHA-256）→ 401
        Map<String, String> chBad = challenge(uri);
        assertThat(get(uri, "Authorization",
                digestHeader("alice", "wrong", chBad, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-bad", null, true))
                .statusCode()).isEqualTo(401);

        // 角色不足（bob=user 访问 admin 区，SHA-256 认证成功）→ 403
        Map<String, String> chBob = challenge(uri);
        assertThat(get(uri, "Authorization",
                digestHeader("bob", "bobpw", chBob, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-bob", null, true))
                .statusCode()).isEqualTo(403);

        // 未受约束路径匿名 200
        assertThat(get("/digest7616/public/info").statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 3) qop=auth-int：entity-body hash；篡改 body 拒绝；空 body / MD5 也支持；Servlet 仍可读 body
    // ------------------------------------------------------------------

    @Test
    void authIntHashesEntityBodyAndRejectsTampering() throws Exception {
        startDigestApp();
        String uri = "/digest7616/admin/info";
        byte[] bodyA = "auth-int-body-A".getBytes(StandardCharsets.UTF_8);
        byte[] bodyB = "auth-int-body-B".getBytes(StandardCharsets.UTF_8);

        // SHA-256 + auth-int，bodyA → 200
        Map<String, String> ch = challenge(uri);
        String h1 = digestHeader("alice", "secret", ch, "POST", uri, "SHA-256", "auth-int", "00000001", "cnonce-ai1", bodyA, true);
        HttpResponse<String> ok = send("POST", uri, bodyA, "Authorization", h1);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("authType=DIGEST").contains("remoteUser=alice");

        // nc=2 但用 bodyA 计算的 response 发送 bodyB（篡改实体体）→ 401（hash 不匹配，非重放）
        String hTamper = digestHeader("alice", "secret", ch, "POST", uri, "SHA-256", "auth-int", "00000002", "cnonce-ai2", bodyA, true);
        assertThat(send("POST", uri, bodyB, "Authorization", hTamper).statusCode()).isEqualTo(401);

        // 同一 nc=2 用 bodyB 正确计算（说明失败校验未消耗 nc）→ 200
        String h2 = digestHeader("alice", "secret", ch, "POST", uri, "SHA-256", "auth-int", "00000002", "cnonce-ai2", bodyB, true);
        assertThat(send("POST", uri, bodyB, "Authorization", h2).statusCode()).isEqualTo(200);

        // 空实体体（GET）auth-int：H("") 合法 → 200
        Map<String, String> chEmpty = challenge(uri);
        String hEmpty = digestHeader("alice", "secret", chEmpty, "GET", uri, "SHA-256", "auth-int", "00000001", "cnonce-empty", new byte[0], true);
        assertThat(get(uri, "Authorization", hEmpty).statusCode()).isEqualTo(200);

        // MD5 + auth-int 兼容 → 200
        Map<String, String> chMd5 = challenge(uri);
        String hMd5 = digestHeader("alice", "secret", chMd5, "POST", uri, "MD5", "auth-int", "00000001", "cnonce-md5ai", bodyA, true);
        assertThat(send("POST", uri, bodyA, "Authorization", hMd5).statusCode()).isEqualTo(200);

        // auth-int 校验不消费请求体：受保护 Servlet 仍能读到完整 entity-body
        String bodyUri = "/digest7616/protected/echo";
        byte[] echoBody = "hello=world&msg=auth-int".getBytes(StandardCharsets.UTF_8);
        Map<String, String> chEcho = challenge(bodyUri);
        String hEcho = digestHeader("alice", "secret", chEcho, "POST", bodyUri, "SHA-256", "auth-int", "00000001", "cnonce-echo", echoBody, true);
        HttpResponse<String> echoed = send("POST", bodyUri, echoBody, "Authorization", hEcho);
        assertThat(echoed.statusCode()).isEqualTo(200);
        assertThat(echoed.body()).contains("bodyLength=" + echoBody.length).contains("body=hello=world&msg=auth-int")
                .contains("authType=DIGEST").contains("remoteUser=alice").contains("isAdmin=true");

        // 流式请求体（HTTP/1.1 multipart/form-data + Content-Length → 不预先物化整包）下 auth-int 不可得 → 明确 401 拒绝
        // （qop=auth 不依赖 body，不受影响）
        Map<String, String> chStream = challenge("/digest7616/protected/echo");
        byte[] multipart = ("--bnd\r\nContent-Disposition: form-data; name=\"f\"; filename=\"a.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\nstreamed-auth-int\r\n--bnd--\r\n").getBytes(StandardCharsets.UTF_8);
        String hStream = digestHeader("alice", "secret", chStream, "POST", "/digest7616/protected/echo",
                "SHA-256", "auth-int", "00000001", "cnonce-stream", multipart, true);
        HttpResponse<String> streamed = http.send(HttpRequest.newBuilder(uri("/digest7616/protected/echo"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "multipart/form-data; boundary=bnd")
                .header("Authorization", hStream)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(streamed.statusCode()).isEqualTo(401);
    }

    // ------------------------------------------------------------------
    // 4) nc 重放防护：严格递增、重复/回退拒绝、nonce 隔离、并发安全
    // ------------------------------------------------------------------

    @Test
    void ncReplayProtectionRejectsReusedAndNonIncreasingCounts() throws Exception {
        startDigestApp();
        String uri = "/digest7616/admin/info";
        Map<String, String> ch = challenge(uri);

        // nc 格式非法 / 缺失：均 401，且不消耗 nc
        assertThat(get(uri, "Authorization", digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "1", "cnonce-x", null, true))
                .statusCode()).isEqualTo(401);
        assertThat(get(uri, "Authorization", digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "zzzzzzzz", "cnonce-x", null, true))
                .statusCode()).isEqualTo(401);
        String noNc = digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-x", null, true)
                .replace(", nc=00000001", "");
        assertThat(get(uri, "Authorization", noNc).statusCode()).isEqualTo(401);

        // nc=00000001 → 200
        String h1 = digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-1", null, true);
        assertThat(get(uri, "Authorization", h1).statusCode()).isEqualTo(200);

        // 完全重放同一 Authorization（nc=1）→ 401
        assertThat(get(uri, "Authorization", h1).statusCode()).isEqualTo(401);

        // 同 nc=1、换 cnonce 重新计算 → 仍 401（nc 已用）
        String h1b = digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-other", null, true);
        assertThat(get(uri, "Authorization", h1b).statusCode()).isEqualTo(401);

        // nc=5 → 200；回退到 nc=3 → 401；nc=6 → 200
        assertThat(get(uri, "Authorization",
                digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "00000005", "cnonce-5", null, true))
                .statusCode()).isEqualTo(200);
        assertThat(get(uri, "Authorization",
                digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "00000003", "cnonce-3", null, true))
                .statusCode()).isEqualTo(401);
        assertThat(get(uri, "Authorization",
                digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth", "00000006", "cnonce-6", null, true))
                .statusCode()).isEqualTo(200);

        // 另一个 nonce 独立计数：新挑战 nc=1 → 200
        Map<String, String> ch2 = challenge(uri);
        assertThat(get(uri, "Authorization",
                digestHeader("alice", "secret", ch2, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-n2", null, true))
                .statusCode()).isEqualTo(200);
        // 同一 nonce 再次用 nc=1 → 401
        assertThat(get(uri, "Authorization",
                digestHeader("alice", "secret", ch2, "GET", uri, "SHA-256", "auth", "00000001", "cnonce-n2b", null, true))
                .statusCode()).isEqualTo(401);

        // auth-int 同样受 nc 防护：nc=1 → 200；重放 → 401；nc=2 → 200
        String aiUri = "/digest7616/admin/info";
        byte[] body = "replay-body".getBytes(StandardCharsets.UTF_8);
        Map<String, String> chAi = challenge(aiUri);
        String ai1 = digestHeader("alice", "secret", chAi, "POST", aiUri, "SHA-256", "auth-int", "00000001", "cnonce-ai", body, true);
        assertThat(send("POST", aiUri, body, "Authorization", ai1).statusCode()).isEqualTo(200);
        assertThat(send("POST", aiUri, body, "Authorization", ai1).statusCode()).isEqualTo(401);
        assertThat(send("POST", aiUri, body, "Authorization",
                digestHeader("alice", "secret", chAi, "POST", aiUri, "SHA-256", "auth-int", "00000002", "cnonce-ai", body, true)).statusCode())
                .isEqualTo(200);

        // 无 qop 的 RFC 2069 兼容形式（无 nc）：同一 nonce 仅允许成功使用一次 → 重放 401
        Map<String, String> chNoQop = challenge(uri);
        String noQop = digestHeader("alice", "secret", chNoQop, "GET", uri, "SHA-256", null, null, null, null, true);
        assertThat(get(uri, "Authorization", noQop).statusCode()).isEqualTo(200);
        assertThat(get(uri, "Authorization", noQop).statusCode()).isEqualTo(401);
    }

    // ------------------------------------------------------------------
    // DIGEST 客户端辅助（独立按 RFC 7616 计算 response）
    // ------------------------------------------------------------------

    /**
     * 按 RFC 7616 构造 Authorization 头。{@code algorithm} 为计算所用算法（MD5 / SHA-256）；
     * {@code includeAlgorithm=false} 时不带 {@code algorithm} 参数（测试缺省 MD5 兼容）。
     */
    private static String digestHeader(String user, String pass, Map<String, String> ch, String method, String uri,
                                       String algorithm, String qop, String nc, String cnonce, byte[] body,
                                       boolean includeAlgorithm) {
        String realm = ch.get("realm");
        String nonce = ch.get("nonce");
        String opaque = ch.getOrDefault("opaque", "");
        String ha1 = hashHex(algorithm, user + ":" + realm + ":" + pass);
        String ha2;
        if ("auth-int".equals(qop)) {
            String entityHash = hashHex(algorithm, body == null ? new byte[0] : body);
            ha2 = hashHex(algorithm, method + ":" + uri + ":" + entityHash);
        } else {
            ha2 = hashHex(algorithm, method + ":" + uri);
        }
        String response;
        if (qop == null) {
            response = hashHex(algorithm, ha1 + ":" + nonce + ":" + ha2);
        } else {
            response = hashHex(algorithm, ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2);
        }
        StringBuilder sb = new StringBuilder("Digest username=\"").append(user)
                .append("\", realm=\"").append(realm).append("\", nonce=\"").append(nonce)
                .append("\", uri=\"").append(uri).append('"');
        if (qop != null) {
            sb.append(", qop=").append(qop).append(", nc=").append(nc).append(", cnonce=\"").append(cnonce).append('"');
        }
        sb.append(", response=\"").append(response).append("\", opaque=\"").append(opaque).append('"');
        if (includeAlgorithm) {
            sb.append(", algorithm=").append(algorithm);
        }
        return sb.toString();
    }

    private static String hashHex(String algorithm, String s) {
        return hashHex(algorithm, s.getBytes("SHA-256".equals(algorithm) ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1));
    }

    private static String hashHex(String algorithm, byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance(algorithm);
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n) {
                    char c = s.charAt(i);
                    if (c == '\\' && i + 1 < n) {
                        sb.append(s.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    if (c == '"') {
                        i++;
                        break;
                    }
                    sb.append(c);
                    i++;
                }
                value = sb.toString();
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
}
