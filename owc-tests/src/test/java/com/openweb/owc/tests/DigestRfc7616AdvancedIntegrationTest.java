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
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * 2026-12-26 第三轮 G（DIGEST 完整，RFC 7616 剩余项）端到端测试：
 * <ul>
 *   <li>{@code algorithm=MD5-sess} / {@code SHA-256-sess}（A1 = H(H(user:realm:pass):nonce:cnonce)；
 *       缺 cnonce → 401；算法名大小写/空白容错；-sess + auth-int）；</li>
 *   <li>{@code userhash=true}（username = H(user:realm)；按 realm 用户表 hash 查找；错 hash / 明文 / 缺标记 → 401；
 *       与 MD5 / SHA-256 / SHA-256-sess 组合）；challenge 宣告 userhash=true；</li>
 *   <li>{@code Authentication-Info} 响应头（nextnonce / qop / rspauth / cnonce / nc 独立计算校验；
 *       auth / auth-int / MD5 / -sess；nextnonce 与旧 nonce 续用都可用；401 不含该头；不泄漏口令）。</li>
 * </ul>
 */
class DigestRfc7616AdvancedIntegrationTest {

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

    private static final String REALM_NAME = "OWC-DigestAdv";

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet><servlet-name>probe</servlet-name><servlet-class>owctest.web.SecurityProbeServlet</servlet-class></servlet>
              <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/admin/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/user/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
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
              <login-config>
                <auth-method>DIGEST</auth-method>
                <realm-name>OWC-DigestAdv</realm-name>
              </login-config>
              <security-role><role-name>admin</role-name></security-role>
              <security-role><role-name>user</role-name></security-role>
            </web-app>
            """;

    private void startDigestApp() throws Exception {
        Path base = tempDir.resolve("base-digest-adv");
        Path app = base.resolve("apps").resolve("digestadv");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), WEB_XML, StandardCharsets.UTF_8);
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("realm.properties"),
                "alice=secret,admin\nbob=bobpw,user\ncarol=carolpw\n", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 12_000;
        while (System.currentTimeMillis() < deadline) {
            if (get("/digestadv/public/info").statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("digest app not deployed in time");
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

    /** 取一次 401 挑战并解析 WWW-Authenticate 参数。 */
    private Map<String, String> challenge(String path) throws Exception {
        HttpResponse<String> r = get(path);
        assertThat(r.statusCode()).isEqualTo(401);
        String h = r.headers().firstValue("www-authenticate").orElse("");
        assertThat(h).startsWith("Digest ");
        return parseAuthParams(h.substring("Digest ".length()));
    }

    // ------------------------------------------------------------------
    // 1) -sess 算法 + 大小写/空白 + 缺 cnonce + 错算法 + -sess auth-int
    // ------------------------------------------------------------------

    @Test
    void sessionAlgorithmsWorkAndMissingCnonceOrUnknownAlgorithmRejected() throws Exception {
        startDigestApp();
        String uri = "/digestadv/admin/info";

        // challenge：仍宣告 SHA-256 + qop auth,auth-int，并宣告 userhash=true（RFC 7616 §3.4.4）
        Map<String, String> ch0 = challenge(uri);
        assertThat(ch0.get("algorithm")).isEqualToIgnoringCase("SHA-256");
        assertThat(ch0.get("qop")).isEqualTo("auth,auth-int");
        assertThat(ch0.get("userhash")).isEqualTo("true");

        // SHA-256-sess + qop=auth → 200
        String s256 = digestHeader("alice", "secret", ch0, "GET", uri, "SHA-256-sess", "auth",
                "00000001", "cnonce-s256sess", null, true, false);
        HttpResponse<String> okSess = get(uri, "Authorization", s256);
        assertThat(okSess.statusCode()).isEqualTo(200);
        assertThat(okSess.body()).contains("authType=DIGEST").contains("remoteUser=alice").contains("isAdmin=true");

        // MD5-sess + qop=auth → 200
        Map<String, String> ch1 = challenge(uri);
        assertThat(get(uri, "Authorization", digestHeader("alice", "secret", ch1, "GET", uri, "MD5-sess", "auth",
                "00000001", "cnonce-md5sess", null, true, false)).statusCode()).isEqualTo(200);

        // 算法名大小写 / 空白容错：SHA-256-SESS（大写）与 algorithm="  sha-256-sess  "（带空白）
        Map<String, String> ch2 = challenge(uri);
        assertThat(get(uri, "Authorization", digestHeader("alice", "secret", ch2, "GET", uri, "SHA-256-SESS", "auth",
                "00000001", "cnonce-upper", null, true, false)).statusCode()).isEqualTo(200);
        Map<String, String> ch3 = challenge(uri);
        String ws = digestHeader("alice", "secret", ch3, "GET", uri, "SHA-256-sess", "auth",
                "00000001", "cnonce-ws", null, true, false)
                .replace("algorithm=SHA-256-sess", "algorithm=\"  sha-256-sess  \"");
        assertThat(ws).contains("algorithm=\"  sha-256-sess  \"");
        assertThat(get(uri, "Authorization", ws).statusCode()).isEqualTo(200);

        // -sess 缺 cnonce → 401（response 本身按 cnonce 计算，但请求删掉了 cnonce 参数）
        Map<String, String> ch4 = challenge(uri);
        String withCnonce = digestHeader("alice", "secret", ch4, "GET", uri, "SHA-256-sess", "auth",
                "00000001", "cnonce-missing", null, true, false);
        String noCnonce = withCnonce.replace(", cnonce=\"cnonce-missing\"", "");
        assertThat(noCnonce).doesNotContain("cnonce=");
        assertThat(get(uri, "Authorization", noCnonce).statusCode()).isEqualTo(401);

        // 错算法：用 SHA-256 计算却声明 SHA-256-sess → 401；不支持算法 SHA-512-256 → 401
        Map<String, String> ch5 = challenge(uri);
        String mislabeled = digestHeader("alice", "secret", ch5, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-mis", null, true, false)
                .replace("algorithm=SHA-256", "algorithm=SHA-256-sess");
        assertThat(get(uri, "Authorization", mislabeled).statusCode()).isEqualTo(401);
        Map<String, String> ch6 = challenge(uri);
        String unknown = digestHeader("alice", "secret", ch6, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-unk", null, true, false)
                .replace("algorithm=SHA-256", "algorithm=SHA-512-256");
        assertThat(get(uri, "Authorization", unknown).statusCode()).isEqualTo(401);

        // -sess + auth-int（SHA-256-sess）：body hash + HA1-sess → 200；篡改 body → 401
        byte[] body = "sess-auth-int-body".getBytes(StandardCharsets.UTF_8);
        String aiUri = "/digestadv/admin/info";
        Map<String, String> ch7 = challenge(aiUri);
        String ai = digestHeader("alice", "secret", ch7, "POST", aiUri, "SHA-256-sess", "auth-int",
                "00000001", "cnonce-sess-ai", body, true, false);
        HttpResponse<String> okAi = send("POST", aiUri, body, "Authorization", ai);
        assertThat(okAi.statusCode()).isEqualTo(200);
        assertThat(okAi.body()).contains("remoteUser=alice").contains("isAdmin=true");
        Map<String, String> ch8 = challenge(aiUri);
        String tamper = digestHeader("alice", "secret", ch8, "POST", aiUri, "SHA-256-sess", "auth-int",
                "00000001", "cnonce-sess-ai2", body, true, false);
        assertThat(send("POST", aiUri, "tampered-body".getBytes(StandardCharsets.UTF_8), "Authorization", tamper)
                .statusCode()).isEqualTo(401);

        // 角色不足（bob=user 访问 admin 区，SHA-256-sess 认证成功）→ 403
        Map<String, String> ch9 = challenge(uri);
        assertThat(get(uri, "Authorization", digestHeader("bob", "bobpw", ch9, "GET", uri, "SHA-256-sess", "auth",
                "00000001", "cnonce-bob", null, true, false)).statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // 2) userhash=true：username = H(user:realm)，按 realm 用户表 hash 查找
    // ------------------------------------------------------------------

    @Test
    void userhashTrueResolvesUserByRealmHashAndRejectsMisuse() throws Exception {
        startDigestApp();
        String uri = "/digestadv/admin/info";

        // SHA-256 userhash：username = SHA-256("alice:OWC-DigestAdv")；A1 仍用真实用户名 → 200
        Map<String, String> ch0 = challenge(uri);
        String shaHash = digestHeader("alice", "secret", ch0, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-uh-sha", null, true, true);
        assertThat(shaHash).contains("username=\"" + hashHex("SHA-256", "alice:" + REALM_NAME) + "\"")
                .contains("userhash=true");
        HttpResponse<String> ok = get(uri, "Authorization", shaHash);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("authType=DIGEST").contains("remoteUser=alice").contains("isAdmin=true");

        // MD5 userhash
        Map<String, String> ch1 = challenge(uri);
        assertThat(get(uri, "Authorization", digestHeader("alice", "secret", ch1, "GET", uri, "MD5", "auth",
                "00000001", "cnonce-uh-md5", null, true, true)).statusCode()).isEqualTo(200);

        // SHA-256-sess + userhash：username hash 用 SHA-256（基础算法），A1 用 HA1-sess
        Map<String, String> ch2 = challenge(uri);
        assertThat(get(uri, "Authorization", digestHeader("alice", "secret", ch2, "GET", uri, "SHA-256-sess", "auth",
                "00000001", "cnonce-uh-sess", null, true, true)).statusCode()).isEqualTo(200);

        // 错 hash：把 username 换成 bob 的 hash 但 response 仍按 alice 计算 → 401
        Map<String, String> ch3 = challenge(uri);
        String wrongHash = digestHeader("alice", "secret", ch3, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-uh-bad", null, true, false)
                .replace("username=\"alice\"", "username=\"" + hashHex("SHA-256", "bob:" + REALM_NAME)
                        + "\", userhash=true");
        assertThat(get(uri, "Authorization", wrongHash).statusCode()).isEqualTo(401);

        // userhash=true 但 username 为明文 → 401
        Map<String, String> ch4 = challenge(uri);
        String plainWithFlag = digestHeader("alice", "secret", ch4, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-uh-plain", null, true, false)
                .replace("algorithm=SHA-256", "algorithm=SHA-256, userhash=true");
        assertThat(get(uri, "Authorization", plainWithFlag).statusCode()).isEqualTo(401);

        // username 为 hash 但未带 userhash=true → 401（不自动按 hash 解析）
        Map<String, String> ch5 = challenge(uri);
        String hashNoFlag = digestHeader("alice", "secret", ch5, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-uh-noflag", null, true, false)
                .replace("username=\"alice\"", "username=\"" + hashHex("SHA-256", "alice:" + REALM_NAME) + "\"");
        assertThat(get(uri, "Authorization", hashNoFlag).statusCode()).isEqualTo(401);

        // userhash 错误 hash（随意 hex）→ 401
        Map<String, String> ch6 = challenge(uri);
        String bogus = digestHeader("alice", "secret", ch6, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-uh-bogus", null, true, false)
                .replace("username=\"alice\"", "username=\"deadbeef\", userhash=true");
        assertThat(get(uri, "Authorization", bogus).statusCode()).isEqualTo(401);

        // 普通明文 username（不带 userhash 参数）仍 200（兼容既有客户端）
        Map<String, String> ch7 = challenge(uri);
        assertThat(get(uri, "Authorization", digestHeader("alice", "secret", ch7, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-uh-plainok", null, true, false)).statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 3) Authentication-Info 响应头（RFC 7616 §3.5）
    // ------------------------------------------------------------------

    @Test
    void authenticationInfoHeaderIsCorrectForAuthAuthIntMd5AndSess() throws Exception {
        startDigestApp();
        String uri = "/digestadv/admin/info";

        // --- SHA-256 + qop=auth
        Map<String, String> ch = challenge(uri);
        String nonce = ch.get("nonce");
        String h = digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-info", null, true, false);
        HttpResponse<String> r = get(uri, "Authorization", h);
        assertThat(r.statusCode()).isEqualTo(200);
        String info = r.headers().firstValue("authentication-info").orElse("");
        assertThat(info).isNotBlank();
        Map<String, String> ip = parseAuthParams(info);
        assertThat(ip.get("qop")).isEqualTo("auth");
        assertThat(ip.get("nc")).isEqualTo("00000001");
        assertThat(ip.get("cnonce")).isEqualTo("cnonce-info");
        assertThat(ip.get("nextnonce")).isNotBlank();
        assertThat(ip.get("rspauth")).isEqualTo(expectedRspauth("SHA-256", false, "alice", "secret",
                REALM_NAME, nonce, "00000001", "cnonce-info", "auth", uri, null));
        // 不泄漏口令 / 原始口令不出现在头部
        assertThat(info).doesNotContain("secret");

        // nextnonce 是新的合法 nonce：客户端以 nc=00000001 重新计数可用
        String nextNonce = ip.get("nextnonce");
        Map<String, String> nextCh = new LinkedHashMap<>(ch);
        nextCh.put("nonce", nextNonce);
        String hNext = digestHeader("alice", "secret", nextCh, "GET", uri, "SHA-256", "auth",
                "00000001", "cnonce-next", null, true, false);
        assertThat(get(uri, "Authorization", hNext).statusCode()).isEqualTo(200);
        // 忽略 nextnonce、旧 nonce 继续递增 nc=2 也可用
        String hOld2 = digestHeader("alice", "secret", ch, "GET", uri, "SHA-256", "auth",
                "00000002", "cnonce-old2", null, true, false);
        assertThat(get(uri, "Authorization", hOld2).statusCode()).isEqualTo(200);
        // 旧 nonce 的 nc=1 重放仍 401
        assertThat(get(uri, "Authorization", h).statusCode()).isEqualTo(401);

        // --- SHA-256 + qop=auth-int（rspauth 的 A2 = ":" uri ":" H(entity-body)）
        byte[] body = "info-auth-int-body".getBytes(StandardCharsets.UTF_8);
        Map<String, String> chAi = challenge(uri);
        String hAi = digestHeader("alice", "secret", chAi, "POST", uri, "SHA-256", "auth-int",
                "00000001", "cnonce-info-ai", body, true, false);
        HttpResponse<String> rAi = send("POST", uri, body, "Authorization", hAi);
        assertThat(rAi.statusCode()).isEqualTo(200);
        Map<String, String> ipAi = parseAuthParams(rAi.headers().firstValue("authentication-info").orElse(""));
        assertThat(ipAi.get("qop")).isEqualTo("auth-int");
        assertThat(ipAi.get("nc")).isEqualTo("00000001");
        assertThat(ipAi.get("cnonce")).isEqualTo("cnonce-info-ai");
        assertThat(ipAi.get("rspauth")).isEqualTo(expectedRspauth("SHA-256", false, "alice", "secret",
                REALM_NAME, chAi.get("nonce"), "00000001", "cnonce-info-ai", "auth-int", uri, body));

        // --- MD5 + qop=auth（MD5 的 rspauth）
        Map<String, String> chMd5 = challenge(uri);
        String hMd5 = digestHeader("alice", "secret", chMd5, "GET", uri, "MD5", "auth",
                "00000001", "cnonce-info-md5", null, true, false);
        HttpResponse<String> rMd5 = get(uri, "Authorization", hMd5);
        assertThat(rMd5.statusCode()).isEqualTo(200);
        Map<String, String> ipMd5 = parseAuthParams(rMd5.headers().firstValue("authentication-info").orElse(""));
        assertThat(ipMd5.get("qop")).isEqualTo("auth");
        assertThat(ipMd5.get("rspauth")).isEqualTo(expectedRspauth("MD5", false, "alice", "secret",
                REALM_NAME, chMd5.get("nonce"), "00000001", "cnonce-info-md5", "auth", uri, null));

        // --- SHA-256-sess + qop=auth（HA1 = H(HA1:nonce:cnonce)）
        Map<String, String> chSess = challenge(uri);
        String hSess = digestHeader("alice", "secret", chSess, "GET", uri, "SHA-256-sess", "auth",
                "00000001", "cnonce-info-sess", null, true, false);
        HttpResponse<String> rSess = get(uri, "Authorization", hSess);
        assertThat(rSess.statusCode()).isEqualTo(200);
        Map<String, String> ipSess = parseAuthParams(rSess.headers().firstValue("authentication-info").orElse(""));
        assertThat(ipSess.get("rspauth")).isEqualTo(expectedRspauth("SHA-256", true, "alice", "secret",
                REALM_NAME, chSess.get("nonce"), "00000001", "cnonce-info-sess", "auth", uri, null));

        // --- 401 挑战响应 / 失败认证不包含 Authentication-Info
        HttpResponse<String> anon = get(uri);
        assertThat(anon.statusCode()).isEqualTo(401);
        assertThat(anon.headers().firstValue("authentication-info")).isEmpty();
        Map<String, String> chBad = challenge(uri);
        HttpResponse<String> bad = get(uri, "Authorization", digestHeader("alice", "wrong", chBad, "GET", uri,
                "SHA-256", "auth", "00000001", "cnonce-bad", null, true, false));
        assertThat(bad.statusCode()).isEqualTo(401);
        assertThat(bad.headers().firstValue("authentication-info")).isEmpty();

        // --- 未受约束路径（无 WWW-Authenticate 挑战）带正确 DIGEST 凭据仍会认证并返回 Authentication-Info
        //     （tryHeaderAuth 在每次请求上尝试；认证成功 → 写该头）
        Map<String, String> chPub = challenge("/digestadv/admin/info");
        String pubUri = "/digestadv/public/info";
        String hPub = digestHeader("alice", "secret", chPub, "GET", pubUri, "SHA-256", "auth",
                "00000001", "cnonce-pub", null, true, false);
        HttpResponse<String> pub = get(pubUri, "Authorization", hPub);
        assertThat(pub.statusCode()).isEqualTo(200);
        assertThat(pub.headers().firstValue("authentication-info")).isPresent();
    }

    // ------------------------------------------------------------------
    // DIGEST 客户端辅助（独立按 RFC 7616 计算）
    // ------------------------------------------------------------------

    /**
     * 按 RFC 7616 构造 Authorization 头。{@code algorithmLabel} 是写入 Authorization 的算法值
     * （如 SHA-256 / MD5 / SHA-256-sess / MD5-sess；大小写变体用于容错测试）；{@code userhash=true}
     * 时 username 用 H(user:realm)（基础 hash 算法）并附 userhash=true。
     */
    private static String digestHeader(String user, String pass, Map<String, String> ch, String method, String uri,
                                       String algorithmLabel, String qop, String nc, String cnonce, byte[] body,
                                       boolean includeAlgorithm, boolean userhash) {
        String lower = algorithmLabel.toLowerCase(Locale.ROOT);
        boolean sess = lower.endsWith("-sess");
        String base = lower.startsWith("sha-256") ? "SHA-256" : "MD5";
        String realm = ch.get("realm");
        String nonce = ch.get("nonce");
        String opaque = ch.getOrDefault("opaque", "");
        String ha1 = hashHex(base, user + ":" + realm + ":" + pass);
        if (sess) {
            ha1 = hashHex(base, ha1 + ":" + nonce + ":" + cnonce);
        }
        String ha2;
        if ("auth-int".equals(qop)) {
            ha2 = hashHex(base, method + ":" + uri + ":" + hashHex(base, body == null ? new byte[0] : body));
        } else {
            ha2 = hashHex(base, method + ":" + uri);
        }
        String response;
        if (qop == null) {
            response = hashHex(base, ha1 + ":" + nonce + ":" + ha2);
        } else {
            response = hashHex(base, ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2);
        }
        String headerUser = userhash ? hashHex(base, user + ":" + realm) : user;
        StringBuilder sb = new StringBuilder("Digest username=\"").append(headerUser)
                .append("\", realm=\"").append(realm).append("\", nonce=\"").append(nonce)
                .append("\", uri=\"").append(uri).append('"');
        if (qop != null) {
            sb.append(", qop=").append(qop).append(", nc=").append(nc)
                    .append(", cnonce=\"").append(cnonce).append('"');
        }
        sb.append(", response=\"").append(response).append("\", opaque=\"").append(opaque).append('"');
        if (includeAlgorithm) {
            sb.append(", algorithm=").append(algorithmLabel);
        }
        if (userhash) {
            sb.append(", userhash=true");
        }
        return sb.toString();
    }

    /** 独立计算 Authentication-Info 的 rspauth（RFC 7616 §3.5：A2 的方法为空）。 */
    private static String expectedRspauth(String baseAlg, boolean sess, String user, String pass, String realm,
                                          String nonce, String nc, String cnonce, String qop, String uri,
                                          byte[] body) {
        String ha1 = hashHex(baseAlg, user + ":" + realm + ":" + pass);
        if (sess) {
            ha1 = hashHex(baseAlg, ha1 + ":" + nonce + ":" + cnonce);
        }
        String ha2;
        if ("auth-int".equals(qop)) {
            ha2 = hashHex(baseAlg, ":" + uri + ":" + hashHex(baseAlg, body == null ? new byte[0] : body));
        } else {
            ha2 = hashHex(baseAlg, ":" + uri);
        }
        return hashHex(baseAlg, ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2);
    }

    private static String hashHex(String algorithm, String s) {
        return hashHex(algorithm, s.getBytes("SHA-256".equals(algorithm)
                ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1));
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
            String key = s.substring(i, eq).trim().toLowerCase(Locale.ROOT);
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
