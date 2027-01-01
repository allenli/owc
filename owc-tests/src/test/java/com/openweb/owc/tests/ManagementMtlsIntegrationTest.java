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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.security.Pbkdf2PasswordHash;

/**
 * 管理面 mTLS（2026-12-25）：{@code management.tls.trustStore/clientAuth=want|need} + 客户端证书主体
 * （CN）→ {@code mgmt-users} 用户（角色沿用该用户）；与 Bearer token 并存（token 优先，无 token 时证书回退）。
 */
class ManagementMtlsIntegrationTest {

    private static final String PASS = "S3cure-Passw0rd!";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path keysDir;
    private static Path serverKs;
    private static Path serverTrust;
    private static Path clientAdminKs;
    private static Path clientNobodyKs;
    private static Path clientTrust;

    @TempDir
    Path tempDir;

    private Path baseDir;
    private OwcServer server;

    @BeforeAll
    static void generateKeys() throws Exception {
        keysDir = Files.createTempDirectory("owc-mtls-keys");
        serverKs = keysDir.resolve("server.p12");
        clientAdminKs = keysDir.resolve("client-admin.p12");
        clientNobodyKs = keysDir.resolve("client-nobody.p12");
        serverTrust = keysDir.resolve("server-trust.p12");
        clientTrust = keysDir.resolve("client-trust.p12");

        genKey(serverKs, "server", "localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1");
        genKey(clientAdminKs, "client", "admin");
        genKey(clientNobodyKs, "client", "nobody");

        // 服务器信任库：受信客户端证书（admin + nobody）
        Map<String, X509Certificate> serverTrusted = new LinkedHashMap<>();
        serverTrusted.put("client-admin", certOf(clientAdminKs, "client"));
        serverTrusted.put("client-nobody", certOf(clientNobodyKs, "client"));
        writeTrustStore(serverTrust, serverTrusted);
        // 客户端信任库：受信服务器证书
        Map<String, X509Certificate> clientTrusted = new LinkedHashMap<>();
        clientTrusted.put("server", certOf(serverKs, "server"));
        writeTrustStore(clientTrust, clientTrusted);
    }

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
    // keytool / keystore 辅助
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

    private static SSLContext sslContext(Path clientKeyStore, Path trustStore) throws Exception {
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
        try (InputStream in = Files.newInputStream(trustStore)) {
            ts.load(in, PASS.toCharArray());
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(keyManagers, tmf.getTrustManagers(), new SecureRandom());
        return ctx;
    }

    // ------------------------------------------------------------------
    // 服务器夹具
    // ------------------------------------------------------------------

    private void prepareUsers() throws Exception {
        baseDir = tempDir.resolve("base");
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        String content = "admin:admin:" + hasher.hash("admin-token") + "\n"
                + "operator:operator:" + hasher.hash("operator-token") + "\n"
                + "viewer:viewer:" + hasher.hash("viewer-token") + "\n";
        Files.writeString(conf.resolve("mgmt-users"), content, StandardCharsets.UTF_8);
    }

    private String serverJson(boolean withTrustStore, String clientAuth) {
        StringBuilder tls = new StringBuilder();
        tls.append("\"keyStore\":\"").append(jsonEsc(serverKs.toString())).append("\",");
        tls.append("\"keyStoreType\":\"PKCS12\",");
        tls.append("\"keyStorePassword\":\"").append(PASS).append("\",");
        if (withTrustStore) {
            tls.append("\"trustStore\":\"").append(jsonEsc(serverTrust.toString())).append("\",");
            tls.append("\"trustStoreType\":\"PKCS12\",");
            tls.append("\"trustStorePassword\":\"").append(PASS).append("\",");
        }
        tls.append("\"clientAuth\":\"").append(clientAuth).append("\"");
        return "{\"management\":{\"rateLimitPerSec\":200,\"tls\":{" + tls + "}}}";
    }

    private static String jsonEsc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void writeServerJson(boolean withTrustStore, String clientAuth) throws Exception {
        Files.writeString(baseDir.resolve("conf").resolve("server.json"),
                serverJson(withTrustStore, clientAuth), StandardCharsets.UTF_8);
    }

    private void start(boolean withTrustStore, String clientAuth) throws Exception {
        prepareUsers();
        writeServerJson(withTrustStore, clientAuth);
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).management(0).start();
    }

    private HttpClient client(Path clientKeyStore) throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .sslContext(sslContext(clientKeyStore, clientTrust))
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(HttpClient http, String path, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(
                        URI.create("https://127.0.0.1:" + server.management().port() + path))
                .timeout(Duration.ofSeconds(15));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return MAPPER.readTree(response.body());
    }

    // ------------------------------------------------------------------
    // 测试
    // ------------------------------------------------------------------

    @Test
    void clientCertificateCnMapsToManagementUserWithoutToken() throws Exception {
        start(true, "need");
        HttpClient adminClient = client(clientAdminKs);

        // 证书 CN=admin → mgmt-users 用户 admin（admin 角色）；无需 Bearer token
        HttpResponse<String> status = get(adminClient, "/api/v1/status", null);
        assertThat(status.statusCode()).as(status.body()).isEqualTo(200);
        JsonNode sj = json(status);
        assertThat(sj.get("roles").toString()).contains("admin");

        // 无客户端证书 → need 模式 TLS 握手失败（拿不到 HTTP 响应）
        HttpClient noCert = client(null);
        assertThatThrownBy(() -> get(noCert, "/api/v1/status", "admin-token")).isInstanceOf(Exception.class);

        // 证书映射的用户仍受 RBAC 约束：admin 证书可读 admin-only 的 audit
        assertThat(get(adminClient, "/api/v1/audit?limit=5", null).statusCode()).isEqualTo(200);
    }

    @Test
    void unmappedCertificateIsRejectedButTokenStillWorks() throws Exception {
        start(true, "need");
        HttpClient nobody = client(clientNobodyKs);

        // CN=nobody 不在 mgmt-users → 401（未认证）；token 仍优先：带 admin-token → 200
        HttpResponse<String> noToken = get(nobody, "/api/v1/status", null);
        assertThat(noToken.statusCode()).as(noToken.body()).isEqualTo(401);
        assertThat(noToken.body()).contains("unauthorized");
        HttpResponse<String> withToken = get(nobody, "/api/v1/status", "admin-token");
        assertThat(withToken.statusCode()).as(withToken.body()).isEqualTo(200);
        assertThat(json(withToken).get("roles").toString()).contains("admin");
    }

    @Test
    void wantModeAllowsTokenWithoutCertAndCertificateWithoutToken() throws Exception {
        start(true, "want");
        HttpClient noCert = client(null);

        // want：无证书 + 有效 token → 200；无证书 + 无 token → 401
        assertThat(get(noCert, "/api/v1/status", "admin-token").statusCode()).isEqualTo(200);
        HttpResponse<String> anon = get(noCert, "/api/v1/status", null);
        assertThat(anon.statusCode()).isEqualTo(401);

        // want：证书 CN=admin 无 token → 200；证书 + viewer token → token 优先（viewer 角色）
        HttpClient adminClient = client(clientAdminKs);
        assertThat(get(adminClient, "/api/v1/status", null).statusCode()).isEqualTo(200);
        HttpResponse<String> viewer = get(adminClient, "/api/v1/status", "viewer-token");
        assertThat(viewer.statusCode()).isEqualTo(200);
        assertThat(json(viewer).get("roles").toString()).contains("viewer");
    }

    @Test
    void clientAuthNeedWithoutTrustStoreFailsStartup() throws Exception {
        prepareUsers();
        writeServerJson(false, "need");
        assertThatThrownBy(() -> OwcServerBuilder.create().baseDir(baseDir).port(0).management(0).start())
                .isInstanceOf(Exception.class)
                .hasMessageContaining("trustStore");
    }
}
