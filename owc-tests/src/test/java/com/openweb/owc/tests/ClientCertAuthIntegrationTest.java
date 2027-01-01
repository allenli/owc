package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.ServletRegistration;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * 业务面 CLIENT-CERT 认证 + {@code <run-as>}（2026-12-26）。
 *
 * <p>端到端：connector TLS（{@code connectors[0].tls.trustStore + clientAuth=want|need}）+ CLIENT-CERT 登录 +
 * {@code <security-constraint>} / {@code @ServletSecurity} / {@code <security-role-ref>} / {@code transport-guarantee}
 * + {@code jakarta.servlet.request.X509Certificate} 请求属性 + run-as 身份切换（仅目标 Servlet 的 service() 期间）。</p>
 */
class ClientCertAuthIntegrationTest {

    private static final String PASS = "S3cure-Passw0rd!";
    private static final String CERT_X509_ATTR = "jakarta.servlet.request.X509Certificate";

    private static Path keysDir;
    private static Path serverKs;
    private static Path serverTrust;
    private static Path clientTrust;
    private static Path clientAdminKs;
    private static Path clientBobKs;
    private static Path clientCarolKs;
    private static Path clientNobodyKs;
    private static Path clientUntrustedKs;

    @TempDir
    Path tempDir;

    private OwcServer server;

    @BeforeAll
    static void generateKeys() throws Exception {
        keysDir = Files.createTempDirectory("owc-clientcert-keys");
        serverKs = keysDir.resolve("server.p12");
        clientAdminKs = keysDir.resolve("client-admin.p12");
        clientBobKs = keysDir.resolve("client-bob.p12");
        clientCarolKs = keysDir.resolve("client-carol.p12");
        clientNobodyKs = keysDir.resolve("client-nobody.p12");
        clientUntrustedKs = keysDir.resolve("client-untrusted.p12");
        serverTrust = keysDir.resolve("server-trust.p12");
        clientTrust = keysDir.resolve("client-trust.p12");

        // 服务器证书：CN=localhost + SAN dns:localhost,ip:127.0.0.1（HttpClient 以 https://127.0.0.1 访问）
        genKey(serverKs, "server", "localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1");
        genKey(clientAdminKs, "client", "admin");
        genKey(clientBobKs, "client", "bob");
        genKey(clientCarolKs, "client", "carol");
        genKey(clientNobodyKs, "client", "nobody");
        genKey(clientUntrustedKs, "client", "admin"); // 同名 CN、但签发者不在服务器 trustStore → 不受信

        // 服务器 trustStore：受信客户端证书（admin/bob/carol/nobody；不含 untrusted）
        Map<String, X509Certificate> serverTrusted = new LinkedHashMap<>();
        serverTrusted.put("client-admin", certOf(clientAdminKs, "client"));
        serverTrusted.put("client-bob", certOf(clientBobKs, "client"));
        serverTrusted.put("client-carol", certOf(clientCarolKs, "client"));
        serverTrusted.put("client-nobody", certOf(clientNobodyKs, "client"));
        writeTrustStore(serverTrust, serverTrusted);
        // 客户端 trustStore：受信服务器证书
        Map<String, X509Certificate> clientTrusted = new LinkedHashMap<>();
        clientTrusted.put("server", certOf(serverKs, "server"));
        writeTrustStore(clientTrust, clientTrusted);
    }

    @AfterEach
    void tearDown() throws Exception {
        stopServer();
    }

    // ------------------------------------------------------------------
    // keytool / keystore 辅助（与 ManagementMtlsIntegrationTest 同一做法）
    // ------------------------------------------------------------------

    private static void keytool(String... args) throws Exception {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(keytool);
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = process.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("keytool failed (exit " + rc + "): " + output);
        }
    }

    private static void genKey(Path keystore, String alias, String cn, String... extra) throws Exception {
        List<String> args = new ArrayList<>(List.of(
                "-genkeypair", "-alias", alias, "-keyalg", "RSA", "-keysize", "2048", "-validity", "365",
                "-dname", "CN=" + cn, "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", PASS, "-keypass", PASS, "-noprompt"));
        args.addAll(Arrays.asList(extra));
        keytool(args.toArray(new String[0]));
    }

    private static X509Certificate certOf(Path keystore, String alias) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            ks.load(in, PASS.toCharArray());
        }
        return (X509Certificate) ks.getCertificate(alias);
    }

    private static void writeTrustStore(Path file, Map<String, X509Certificate> certs) throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        for (Map.Entry<String, X509Certificate> e : certs.entrySet()) {
            ts.setCertificateEntry(e.getKey(), e.getValue());
        }
        try (OutputStream out = Files.newOutputStream(file)) {
            ts.store(out, PASS.toCharArray());
        }
    }

    /** 客户端 SSLContext：clientKeyStore 为 null → 不提供客户端证书；trustStore 校验服务器证书。 */
    private static SSLContext sslContext(Path clientKeyStore) throws Exception {
        KeyManager[] keyManagers = null;
        if (clientKeyStore != null) {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(clientKeyStore)) {
                ks.load(in, PASS.toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, PASS.toCharArray());
            keyManagers = kmf.getKeyManagers();
        }
        KeyStore ts = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(clientTrust)) {
            ts.load(in, PASS.toCharArray());
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(keyManagers, tmf.getTrustManagers(), new SecureRandom());
        return ctx;
    }

    private static HttpClient clientWithCert(Path clientKeyStore) throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .sslContext(sslContext(clientKeyStore))
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static HttpClient clientNoCert() throws Exception {
        return clientWithCert(null);
    }

    private static HttpClient plainClient() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    // ------------------------------------------------------------------
    // web.xml 夹具
    // ------------------------------------------------------------------

    private static final String CERT_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet>
                <servlet-name>certprobe</servlet-name>
                <servlet-class>owctest.web.ClientCertProbeServlet</servlet-class>
              </servlet>
              <servlet>
                <servlet-name>runasprobe</servlet-name>
                <servlet-class>owctest.web.ClientCertProbeServlet</servlet-class>
                <run-as><role-name>admin</role-name></run-as>
              </servlet>
              <servlet>
                <servlet-name>runasrefprobe</servlet-name>
                <servlet-class>owctest.web.ClientCertProbeServlet</servlet-class>
                <run-as><role-name>admin</role-name></run-as>
                <security-role-ref><role-name>manager</role-name><role-link>admin</role-link></security-role-ref>
              </servlet>
              <servlet>
                <servlet-name>refprobe</servlet-name>
                <servlet-class>owctest.web.ClientCertProbeServlet</servlet-class>
                <security-role-ref><role-name>manager</role-name><role-link>admin</role-link></security-role-ref>
              </servlet>
              <servlet-mapping><servlet-name>certprobe</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>certprobe</servlet-name><url-pattern>/secure/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>certprobe</servlet-name><url-pattern>/user/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>certprobe</servlet-name><url-pattern>/tls-only/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>refprobe</servlet-name><url-pattern>/ref/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>runasprobe</servlet-name><url-pattern>/runas/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>runasprobe</servlet-name><url-pattern>/runas-open/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>runasprobe</servlet-name><url-pattern>/runas-forward/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>runasrefprobe</servlet-name><url-pattern>/runas-ref/*</url-pattern></servlet-mapping>
              <filter>
                <filter-name>certfilter</filter-name>
                <filter-class>owctest.web.ClientCertProbeFilter</filter-class>
              </filter>
              <filter-mapping>
                <filter-name>certfilter</filter-name>
                <url-pattern>/runas/*</url-pattern>
                <url-pattern>/runas-open/*</url-pattern>
                <url-pattern>/runas-ref/*</url-pattern>
                <url-pattern>/runas-forward/*</url-pattern>
              </filter-mapping>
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
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>runas</web-resource-name>
                  <url-pattern>/runas/*</url-pattern>
                </web-resource-collection>
                <auth-constraint><role-name>user</role-name></auth-constraint>
              </security-constraint>
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>runas-ref</web-resource-name>
                  <url-pattern>/runas-ref/*</url-pattern>
                </web-resource-collection>
                <auth-constraint><role-name>user</role-name></auth-constraint>
              </security-constraint>
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>runas-forward</web-resource-name>
                  <url-pattern>/runas-forward/*</url-pattern>
                </web-resource-collection>
                <auth-constraint><role-name>user</role-name></auth-constraint>
              </security-constraint>
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>tls-only</web-resource-name>
                  <url-pattern>/tls-only/*</url-pattern>
                </web-resource-collection>
                <auth-constraint><role-name>admin</role-name></auth-constraint>
                <user-data-constraint>
                  <transport-guarantee>CONFIDENTIAL</transport-guarantee>
                </user-data-constraint>
              </security-constraint>
              <login-config>
                <auth-method>CLIENT-CERT</auth-method>
                <realm-name>OWC-Cert</realm-name>
              </login-config>
              <security-role><role-name>admin</role-name></security-role>
              <security-role><role-name>user</role-name></security-role>
              <error-page>
                <error-code>401</error-code>
                <location>/public/unauthorized</location>
              </error-page>
            </web-app>
            """;

    private static final String BASIC_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet>
                <servlet-name>basicprobe</servlet-name>
                <servlet-class>owctest.web.ClientCertProbeServlet</servlet-class>
              </servlet>
              <servlet-mapping><servlet-name>basicprobe</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>basicprobe</servlet-name><url-pattern>/admin/*</url-pattern></servlet-mapping>
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>admin</web-resource-name>
                  <url-pattern>/admin/*</url-pattern>
                </web-resource-collection>
                <auth-constraint><role-name>admin</role-name></auth-constraint>
              </security-constraint>
              <login-config>
                <auth-method>BASIC</auth-method>
                <realm-name>OWC-Basic</realm-name>
              </login-config>
              <security-role><role-name>admin</role-name></security-role>
            </web-app>
            """;

    /**
     * 构造 baseDir：apps/certapp（CLIENT-CERT 主夹具）+ apps/basicapp（BASIC 对照）+ conf/realm.properties。
     * withAnnotated=true 时额外把 @WebServlet + @ServletSecurity 的 Servlet 编译进 certapp/WEB-INF/classes。
     */
    private Path buildBase(String name, boolean withAnnotated) throws Exception {
        Path base = tempDir.resolve("base-" + name);
        Path certApp = base.resolve("apps").resolve("certapp");
        Files.createDirectories(certApp.resolve("WEB-INF"));
        Files.writeString(certApp.resolve("WEB-INF").resolve("web.xml"), CERT_WEB_XML, StandardCharsets.UTF_8);
        Path basicApp = base.resolve("apps").resolve("basicapp");
        Files.createDirectories(basicApp.resolve("WEB-INF"));
        Files.writeString(basicApp.resolve("WEB-INF").resolve("web.xml"), BASIC_WEB_XML, StandardCharsets.UTF_8);
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        // Realm：admin(admin 角色，口令供 BASIC 对照)；bob(user)；carol(无角色)。nobody 不在 Realm。
        Files.writeString(conf.resolve("realm.properties"),
                "admin=adminpw,admin\nbob=bobpw,user\ncarol=carolpw\n", StandardCharsets.UTF_8);
        if (withAnnotated) {
            compileAnnotated(certApp.resolve("WEB-INF").resolve("classes"), base);
        }
        return base;
    }

    /** 编译 @WebServlet("/ann/*") + @ServletSecurity(@HttpConstraint(rolesAllowed={"admin"})) 的 Servlet 到 WEB-INF/classes。 */
    private void compileAnnotated(Path classes, Path scratch) throws Exception {
        Files.createDirectories(classes);
        Path srcDir = scratch.resolve("ann-src");
        Files.createDirectories(srcDir.resolve("certdemo"));
        Path src = srcDir.resolve("certdemo").resolve("AnnCertServlet.java");
        Files.writeString(src, """
                package certdemo;
                import java.io.IOException;
                import jakarta.servlet.annotation.*;
                import jakarta.servlet.http.*;
                @WebServlet("/ann/*")
                @ServletSecurity(@HttpConstraint(rolesAllowed = {"admin"}))
                public class AnnCertServlet extends HttpServlet {
                    private static final long serialVersionUID = 1L;
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("authType=" + req.getAuthType() + " remoteUser=" + req.getRemoteUser()
                            + " principal=" + (req.getUserPrincipal() == null ? "<null>" : req.getUserPrincipal().getName())
                            + " isAdmin=" + req.isUserInRole("admin") + "\\n");
                    }
                }
                """, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        java.io.ByteArrayOutputStream javacErr = new java.io.ByteArrayOutputStream();
        int rc = compiler.run(null, null, javacErr, "-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path"), src.toString());
        assertThat(rc).as("compile annotated CLIENT-CERT servlet: " + javacErr.toString(StandardCharsets.UTF_8)).isZero();
    }

    // ------------------------------------------------------------------
    // 服务器启动 / 请求辅助
    // ------------------------------------------------------------------

    private static String jsonEsc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String serverJson(String clientAuth) {
        return """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1", "protocol": "HTTP/1.1",
                      "tls": { "keyStore": "%s", "keyStoreType": "PKCS12",
                               "keyStorePassword": "%s",
                               "trustStore": "%s", "trustStoreType": "PKCS12",
                               "trustStorePassword": "%s",
                               "clientAuth": "%s" } }
                  ]
                }
                """.formatted(jsonEsc(serverKs.toString()), PASS, jsonEsc(serverTrust.toString()), PASS, clientAuth);
    }

    /** 启动 TLS 业务连接器（clientAuth=want|need，trustStore 校验客户端证书）+ 部署两个应用。 */
    private void startHttps(Path base, String clientAuth) throws Exception {
        Files.writeString(base.resolve("conf").resolve("server.json"), serverJson(clientAuth), StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        awaitDeployed("/certapp/public/who", clientWithCert(clientAdminKs));
    }

    /** 启动普通 HTTP 连接器（无 TLS）部署同一批应用（用于 transport-guarantee / 明文边界）。 */
    private void startHttp(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        awaitDeployed("/certapp/public/who", plainClient());
    }

    private void stopServer() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
            server = null;
        }
    }

    private URI uri(String path) {
        String scheme = server.connector().config().tlsEnabled() ? "https" : "http";
        return URI.create(scheme + "://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(HttpClient client, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void awaitDeployed(String path, HttpClient client) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (get(client, path).statusCode() != 404) {
                    return;
                }
            } catch (Exception ignored) {
                // 服务器尚未开始监听 / TLS 尚未就绪 → 重试
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 1) CLIENT-CERT：受信证书 CN=admin → Realm 用户 admin（角色沿用）
    // ------------------------------------------------------------------

    @Test
    void clientCertAuthenticatesAdminAndExposesIdentity() throws Exception {
        startHttps(buildBase("admin", false), "want");
        HttpClient admin = clientWithCert(clientAdminKs);

        HttpResponse<String> r = get(admin, "/certapp/secure/info");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.headers().firstValue("www-authenticate")).as("CLIENT-CERT 成功时不应有挑战头").isEmpty();
        assertThat(r.body())
                .contains("authType=CLIENT_CERT\n")
                .contains("remoteUser=admin\n")
                .contains("principal=admin\n")
                .contains("isAdmin=true\n")
                .contains("isUser=false\n")
                .contains("isManager=false\n")
                .contains("isStar=false\n")
                .contains("isDoubleStar=true\n")
                .contains("certAttr=present\n")
                .contains("certCount=1\n")
                .contains("certCn=admin\n");

        // bob（Realm user 角色）→ /user/* 200；访问 admin 约束 /secure/* → 403（已认证但角色不足）
        HttpClient bob = clientWithCert(clientBobKs);
        HttpResponse<String> user = get(bob, "/certapp/user/info");
        assertThat(user.statusCode()).as(user.body()).isEqualTo(200);
        assertThat(user.body()).contains("authType=CLIENT_CERT\n").contains("remoteUser=bob\n")
                .contains("isUser=true\n").contains("isAdmin=false\n");
        assertThat(get(bob, "/certapp/secure/info").statusCode()).isEqualTo(403);

        // 未约束路径也会用受信证书预认证（与 BASIC Authorization 头在未约束路径预认证一致）
        HttpResponse<String> pub = get(bob, "/certapp/public/who");
        assertThat(pub.statusCode()).isEqualTo(200);
        assertThat(pub.body()).contains("authType=CLIENT_CERT\n").contains("remoteUser=bob\n").contains("certCn=bob\n");

        // <security-role-ref> 在 CLIENT-CERT 下沿用：refprobe 的 manager→admin；admin 证书 isManager=true
        HttpResponse<String> ref = get(admin, "/certapp/ref/who");
        assertThat(ref.statusCode()).as(ref.body()).isEqualTo(200);
        assertThat(ref.body()).contains("remoteUser=admin\n").contains("isManager=true\n").contains("isAdmin=true\n");
    }

    // ------------------------------------------------------------------
    // 2) 映射规则：证书 CN 不在 Realm → 仍认证为该 CN、无角色（角色约束 → 403）；每请求隔离
    // ------------------------------------------------------------------

    @Test
    void unmappedCertificateAuthenticatesAsCnWithoutRolesAndIsPerRequest() throws Exception {
        startHttps(buildBase("unmapped", false), "want");
        HttpClient nobody = clientWithCert(clientNobodyKs);

        // CN=nobody 不在 realm.properties → 仍认证（authType=CLIENT_CERT、principal=nobody），但无任何角色
        HttpResponse<String> pub = get(nobody, "/certapp/public/who");
        assertThat(pub.statusCode()).as(pub.body()).isEqualTo(200);
        assertThat(pub.body())
                .contains("authType=CLIENT_CERT\n")
                .contains("remoteUser=nobody\n")
                .contains("principal=nobody\n")
                .contains("isAdmin=false\n")
                .contains("isUser=false\n")
                .contains("isStar=false\n")
                .contains("isDoubleStar=true\n")
                .contains("certAttr=present\n")
                .contains("certCn=nobody\n");
        // 已认证但无所需角色 → 403（不是 401）
        assertThat(get(nobody, "/certapp/secure/info").statusCode()).isEqualTo(403);
        assertThat(get(nobody, "/certapp/user/info").statusCode()).isEqualTo(403);

        // carol 在 Realm 但无角色：能认证、无角色
        HttpClient carol = clientWithCert(clientCarolKs);
        HttpResponse<String> carolPub = get(carol, "/certapp/public/who");
        assertThat(carolPub.statusCode()).isEqualTo(200);
        assertThat(carolPub.body()).contains("authType=CLIENT_CERT\n").contains("remoteUser=carol\n")
                .contains("isAdmin=false\n").contains("isUser=false\n");
        assertThat(get(carol, "/certapp/secure/info").statusCode()).isEqualTo(403);

        // 并发/每请求隔离：交错 admin / nobody 并发请求，各自身份不串号
        HttpClient admin = clientWithCert(clientAdminKs);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final boolean isAdmin = i % 2 == 0;
                final HttpClient c = isAdmin ? admin : nobody;
                futures.add(pool.submit(() -> get(c, "/certapp/public/who").body()));
            }
            for (int i = 0; i < futures.size(); i++) {
                String body = futures.get(i).get(30, TimeUnit.SECONDS);
                String expected = i % 2 == 0 ? "admin" : "nobody";
                String unexpected = i % 2 == 0 ? "nobody" : "admin";
                assertThat(body).as("并发请求 #" + i)
                        .contains("remoteUser=" + expected + "\n")
                        .contains("principal=" + expected + "\n")
                        .contains("certCn=" + expected + "\n")
                        .doesNotContain("remoteUser=" + unexpected + "\n")
                        .doesNotContain("certCn=" + unexpected + "\n");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 3) 无证书（want 模式）→ 401 无挑战；401 error-page 生效；不受信证书被 TLS 拒绝
    // ------------------------------------------------------------------

    @Test
    void missingCertificateReturns401WithoutChallengeAndHonorsErrorPage() throws Exception {
        startHttps(buildBase("nocert", false), "want");
        HttpClient noCert = clientNoCert();

        HttpResponse<String> secure = get(noCert, "/certapp/secure/info");
        assertThat(secure.statusCode()).isEqualTo(401);
        assertThat(secure.headers().firstValue("www-authenticate")).as("CLIENT-CERT 401 无 WWW-Authenticate").isEmpty();
        // 应用配置的 401 error-page（/public/unauthorized）生效；error 派发不重复做认证拦截
        assertThat(secure.body())
                .contains("errorStatus=401\n")
                .contains("authType=null\n")
                .contains("remoteUser=null\n")
                .contains("uri=/certapp/public/unauthorized\n");
        assertThat(get(noCert, "/certapp/user/info").statusCode()).isEqualTo(401);
        assertThat(get(noCert, "/certapp/runas/info").statusCode()).isEqualTo(401);
        assertThat(get(noCert, "/certapp/tls-only/info").statusCode()).isEqualTo(401);

        // 未约束路径匿名可访问；无客户端证书 → X509 属性不存在
        HttpResponse<String> pub = get(noCert, "/certapp/public/who");
        assertThat(pub.statusCode()).isEqualTo(200);
        assertThat(pub.body())
                .contains("authType=null\n")
                .contains("remoteUser=null\n")
                .contains("principal=<null>\n")
                .contains("certAttr=absent\n")
                .contains("certCount=0\n")
                .contains("certCn=<none>\n");

        // 不受服务器 trustStore 信任的客户端证书（CN=admin 也不被接受）→ want 模式也在 TLS 握手阶段失败
        HttpClient untrusted = clientWithCert(clientUntrustedKs);
        assertThatThrownBy(() -> get(untrusted, "/certapp/public/who")).isInstanceOf(Exception.class);
    }

    // ------------------------------------------------------------------
    // 4) need 模式：无证书 → TLS 握手失败；有受信证书 → 正常认证
    // ------------------------------------------------------------------

    @Test
    void needModeRejectsMissingCertificateAtTlsHandshake() throws Exception {
        startHttps(buildBase("need", false), "need");

        HttpClient noCert = clientNoCert();
        assertThatThrownBy(() -> get(noCert, "/certapp/public/who"))
                .as("clientAuth=need：无客户端证书应在 TLS 握手阶段失败")
                .isInstanceOf(Exception.class);

        HttpClient admin = clientWithCert(clientAdminKs);
        HttpResponse<String> r = get(admin, "/certapp/secure/info");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("authType=CLIENT_CERT\n").contains("remoteUser=admin\n").contains("certCn=admin\n");
    }

    // ------------------------------------------------------------------
    // 5) X509Certificate 请求属性与认证方式解耦：BASIC 应用也能读；证书不会让 BASIC 自动认证
    // ------------------------------------------------------------------

    @Test
    void x509AttributeIsPopulatedForNonClientCertAuthWithoutAuthenticating() throws Exception {
        startHttps(buildBase("basic", false), "want");
        HttpClient admin = clientWithCert(clientAdminKs);

        // BASIC 应用 + 未约束路径：仅 TLS 客户端证书 → 属性可读，但不自动认证（authType/remoteUser 仍 null）
        HttpResponse<String> pub = get(admin, "/basicapp/public/who");
        assertThat(pub.statusCode()).as(pub.body()).isEqualTo(200);
        assertThat(pub.body())
                .contains("authType=null\n")
                .contains("remoteUser=null\n")
                .contains("principal=<null>\n")
                .contains("certAttr=present\n")
                .contains("certCount=1\n")
                .contains("certCn=admin\n");

        // BASIC 约束路径：仅证书不认证 → 401 + Basic 挑战（证书不会绕过/替代 BASIC）
        HttpResponse<String> certOnly = get(admin, "/basicapp/admin/info");
        assertThat(certOnly.statusCode()).isEqualTo(401);
        assertThat(certOnly.headers().firstValue("www-authenticate").orElse(""))
                .isEqualTo("Basic realm=\"OWC-Basic\"");

        // 证书 + BASIC 凭据 → 正常 BASIC 认证；X509 属性仍可读
        HttpResponse<String> withBasic = get(admin, "/basicapp/admin/info", "Authorization", basic("admin", "adminpw"));
        assertThat(withBasic.statusCode()).as(withBasic.body()).isEqualTo(200);
        assertThat(withBasic.body())
                .contains("authType=BASIC\n")
                .contains("remoteUser=admin\n")
                .contains("isAdmin=true\n")
                .contains("certAttr=present\n")
                .contains("certCn=admin\n");

        // 同一连接器上 CLIENT-CERT 应用不受影响：证书直接认证
        HttpResponse<String> certApp = get(admin, "/certapp/secure/info");
        assertThat(certApp.statusCode()).isEqualTo(200);
        assertThat(certApp.body()).contains("authType=CLIENT_CERT\n").contains("remoteUser=admin\n");
    }

    // ------------------------------------------------------------------
    // 6) run-as：仅目标 Servlet 的 service() 期间切换身份；约束仍按原始身份判定
    // ------------------------------------------------------------------

    @Test
    void runAsSwitchesIdentityOnlyForTargetServletAndKeepsRoleRefMapping() throws Exception {
        startHttps(buildBase("runas", false), "want");
        HttpClient bob = clientWithCert(clientBobKs);
        HttpClient admin = clientWithCert(clientAdminKs);
        HttpClient noCert = clientNoCert();

        // bob（user 角色）访问 /runas/*（约束 user）→ 200；Servlet 内以 admin 身份运行；Filter 仍见 bob
        HttpResponse<String> runas = get(bob, "/certapp/runas/info");
        assertThat(runas.statusCode()).as(runas.body()).isEqualTo(200);
        assertThat(runas.body())
                .contains("authType=CLIENT_CERT\n") // run-as 不改 authType（保留原认证方式）
                .contains("remoteUser=admin\n")
                .contains("principal=admin\n")
                .contains("isAdmin=true\n")
                .contains("isUser=false\n")
                .contains("isManager=false\n")
                .contains("isStar=false\n")
                .contains("isDoubleStar=true\n")
                .contains("certCn=bob\n"); // 证书属性仍是原对端证书
        assertThat(runas.headers().firstValue("x-filter-remote-user").orElse("")).isEqualTo("bob");
        assertThat(runas.headers().firstValue("x-filter-is-admin").orElse("")).isEqualTo("false");

        // 约束判定在 run-as 之前、按原始身份：admin 证书（无 user 角色）访问 /runas/* → 403；匿名 → 401
        assertThat(get(admin, "/certapp/runas/info").statusCode()).isEqualTo(403);
        assertThat(get(noCert, "/certapp/runas/info").statusCode()).isEqualTo(401);

        // 未约束的 /runas-open/*：匿名也可进入；Servlet 仍以 run-as admin 运行（authType 保持 null）
        HttpResponse<String> open = get(noCert, "/certapp/runas-open/info");
        assertThat(open.statusCode()).as(open.body()).isEqualTo(200);
        assertThat(open.body())
                .contains("authType=null\n")
                .contains("remoteUser=admin\n")
                .contains("principal=admin\n")
                .contains("isAdmin=true\n")
                .contains("isUser=false\n")
                .contains("isStar=false\n");
        assertThat(open.headers().firstValue("x-filter-remote-user").orElse("")).isEqualTo("null");
        assertThat(open.headers().firstValue("x-filter-is-admin").orElse("")).isEqualTo("false");

        // run-as + <security-role-ref>：runasrefprobe 的 manager→admin；run-as admin → isManager=true / isAdmin=true
        HttpResponse<String> ref = get(bob, "/certapp/runas-ref/info");
        assertThat(ref.statusCode()).as(ref.body()).isEqualTo(200);
        assertThat(ref.body())
                .contains("remoteUser=admin\n")
                .contains("isAdmin=true\n")
                .contains("isManager=true\n")
                .contains("isUser=false\n");

        // 嵌套 forward：外层 run-as Servlet 看到 admin（写入 outer* 属性）；转发目标 /public/who（无 run-as）恢复原始 bob
        HttpResponse<String> fwd = get(bob, "/certapp/runas-forward/info?action=forward");
        assertThat(fwd.statusCode()).as(fwd.body()).isEqualTo(200);
        assertThat(fwd.body())
                .contains("outerRemoteUser=admin\n")
                .contains("outerIsAdmin=true\n")
                .contains("authType=CLIENT_CERT\n")
                .contains("remoteUser=bob\n")
                .contains("principal=bob\n")
                .contains("isAdmin=false\n")
                .contains("isUser=true\n")
                .contains("uri=/certapp/public/who\n");
    }

    // ------------------------------------------------------------------
    // 7) @ServletSecurity 与 transport-guarantee 协同（TLS + 明文）
    // ------------------------------------------------------------------

    @Test
    void servletSecurityAnnotationAndTransportGuaranteeWorkWithClientCert() throws Exception {
        startHttps(buildBase("annotated", true), "want");
        HttpClient admin = clientWithCert(clientAdminKs);
        HttpClient bob = clientWithCert(clientBobKs);
        HttpClient noCert = clientNoCert();

        // @WebServlet("/ann/*") + @ServletSecurity(@HttpConstraint(rolesAllowed={"admin"})) + CLIENT-CERT
        HttpResponse<String> annAdmin = get(admin, "/certapp/ann/info");
        assertThat(annAdmin.statusCode()).as(annAdmin.body()).isEqualTo(200);
        assertThat(annAdmin.body()).contains("authType=CLIENT_CERT").contains("remoteUser=admin")
                .contains("principal=admin").contains("isAdmin=true");
        assertThat(get(bob, "/certapp/ann/info").statusCode()).isEqualTo(403);
        HttpResponse<String> annNoCert = get(noCert, "/certapp/ann/info");
        assertThat(annNoCert.statusCode()).isEqualTo(401);
        assertThat(annNoCert.headers().firstValue("www-authenticate")).isEmpty();

        // transport-guarantee=CONFIDENTIAL + role=admin：TLS 下满足传输保证 → 角色判定
        assertThat(get(admin, "/certapp/tls-only/info").statusCode()).isEqualTo(200);
        assertThat(get(bob, "/certapp/tls-only/info").statusCode()).isEqualTo(403);
        assertThat(get(noCert, "/certapp/tls-only/info").statusCode()).isEqualTo(401);

        // 明文 HTTP 服务器（同一批应用）：
        stopServer();
        startHttp(buildBase("plain", false));
        HttpClient plain = plainClient();

        // CONFIDENTIAL 约束在明文下先于认证 → 403（即使无证书；不做 HTTPS 重定向）
        HttpResponse<String> tlsOnly = get(plain, "/certapp/tls-only/info");
        assertThat(tlsOnly.statusCode()).as(tlsOnly.body()).isEqualTo(403);
        // 仅认证约束：明文无 TLS 客户端证书 → 未认证 401（无 WWW-Authenticate）
        HttpResponse<String> secure = get(plain, "/certapp/secure/info");
        assertThat(secure.statusCode()).isEqualTo(401);
        assertThat(secure.headers().firstValue("www-authenticate")).isEmpty();
        // 未约束路径：匿名 200，无证书属性
        HttpResponse<String> pub = get(plain, "/certapp/public/who");
        assertThat(pub.statusCode()).isEqualTo(200);
        assertThat(pub.body()).contains("authType=null\n").contains("certAttr=absent\n").contains("certCount=0\n");
    }

    // ------------------------------------------------------------------
    // 8) 程序化 run-as：ServletRegistration.Dynamic.setRunAsRole（与 web.xml <run-as> 同一运行时路径）
    // ------------------------------------------------------------------

    @Test
    void programmaticRunAsRoleAppliesToRegisteredServlet() throws Exception {
        Path base = tempDir.resolve("base-prog");
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("server.json"), serverJson("want"), StandardCharsets.UTF_8);
        Files.writeString(base.resolve("conf").resolve("realm.properties"), "admin=adminpw,admin\n", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .configFile(base.resolve("conf").resolve("server.json"))
                .webapp(ctx -> {
                    ServletRegistration.Dynamic reg =
                            ctx.addServlet("runasprog", owctest.web.ClientCertProbeServlet.class);
                    reg.setRunAsRole("admin");
                    reg.addMapping("/runas-prog/*");
                })
                .start();
        awaitDeployed("/runas-prog/who", clientNoCert());

        // 未约束路径 + 匿名（无证书）：run-as 仍生效（authType 保持 null）
        HttpResponse<String> r = get(clientNoCert(), "/runas-prog/who");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("authType=null\n").contains("remoteUser=admin\n")
                .contains("principal=admin\n").contains("isAdmin=true\n");

        // 受信证书访问：该 webapp 无 <login-config> → 缺省 BASIC，证书不自动认证（authType=null）；
        // run-as admin 仍生效、X509 属性仍可读（属性与认证方式解耦）
        HttpResponse<String> withCert = get(clientWithCert(clientAdminKs), "/runas-prog/who");
        assertThat(withCert.statusCode()).as(withCert.body()).isEqualTo(200);
        assertThat(withCert.body()).contains("authType=null\n").contains("remoteUser=admin\n")
                .contains("isAdmin=true\n").contains("certAttr=present\n").contains("certCn=admin\n");
    }
}
