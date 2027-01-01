package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * Phase 6：HTTPS（SSLEngine over NIO）端到端测试。
 */
class HttpsIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    public static class tlsInfoServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("secure=" + req.isSecure() + ";scheme=" + req.getScheme()
                    + ";hello-over-tls");
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            int len = req.getInputStream().readAllBytes().length;
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("secure=" + req.isSecure() + ";bodyLen=" + len);
        }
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
    // 夹具
    // ------------------------------------------------------------------

    private Path generateKeyStore(String password) throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Path keystore = conf.resolve("keystore.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        ProcessBuilder pb = new ProcessBuilder(
                keytool, "-genkeypair", "-alias", "owc", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "365", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", password, "-keypass", password, "-noprompt");
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes());
        int rc = process.waitFor();
        assertThat(rc).as("keytool: " + output).isZero();
        return keystore;
    }

    private HttpClient trustAllClient() throws Exception {
        TrustManager[] trustAll = new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }};
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, trustAll, new SecureRandom());
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .sslContext(sslContext).connectTimeout(Duration.ofSeconds(5)).build();
    }

    private OwcServer startHttps(String password) throws Exception {
        generateKeyStore(password);
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1", "protocol": "HTTP/1.1",
                      "tls": { "keyStore": "conf/keystore.p12", "keyStoreType": "PKCS12",
                               "keyStorePassword": "%s",
                               "protocols": ["TLSv1.2", "TLSv1.3"], "hsts": true } }
                  ]
                }
                """.formatted(password), StandardCharsets.UTF_8);
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> ctx.addServlet("tls", tlsInfoServlet.class).addMapping("/tls"))
                .start();
        return server;
    }

    private URI uri(String path) {
        return URI.create("https://127.0.0.1:" + server.port() + path);
    }

    // ------------------------------------------------------------------

    @Test
    void httpsEndToEndWithSslEngine() throws Exception {
        startHttps("S3cure-Passw0rd!");
        assertThat(server.connector().config().tlsEnabled()).isTrue();

        HttpClient client = trustAllClient();
        HttpResponse<String> res = client.send(HttpRequest.newBuilder(uri("/tls"))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("secure=true;scheme=https;hello-over-tls");
        // 安全响应头默认输出 + HSTS（tls.hsts=true）
        assertThat(res.headers().firstValue("x-content-type-options").orElse("")).isEqualTo("nosniff");
        assertThat(res.headers().firstValue("x-frame-options").orElse("")).isEqualTo("DENY");
        assertThat(res.headers().firstValue("referrer-policy").orElse("")).isEqualTo("no-referrer");
        assertThat(res.headers().firstValue("strict-transport-security").orElse(""))
                .contains("max-age=31536000");
    }

    @Test
    void httpsSupportsKeepAliveAndMultipleRequests() throws Exception {
        startHttps("S3cure-Passw0rd!");
        HttpClient client = trustAllClient();
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> res = client.send(HttpRequest.newBuilder(uri("/tls"))
                    .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(res.body()).contains("secure=true");
        }
    }

    @Test
    void httpsServesPostBodyOverTls() throws Exception {
        startHttps("S3cure-Passw0rd!");
        HttpClient client = trustAllClient();

        // 大一些的请求体（跨 TLS record 与读缓冲）
        String body = "x".repeat(5000);
        HttpResponse<String> res = client.send(HttpRequest.newBuilder(uri("/tls"))
                .header("Content-Type", "text/plain")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("secure=true;bodyLen=5000");
    }

    @Test
    void plaintextRequestToHttpsPortIsRejected() throws Exception {
        startHttps("S3cure-Passw0rd!");
        // 明文 HTTP 打到 TLS 端口：不会得到 200 响应（TLS 握手失败 → 连接关闭）
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write("GET /tls HTTP/1.1\r\nHost: localhost\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            byte[] buf = new byte[256];
            int n;
            try {
                n = socket.getInputStream().read(buf);
            } catch (IOException e) {
                n = -1; // 连接被关闭（TLS 握手失败）
            }
            String received = n > 0 ? new String(buf, 0, n, StandardCharsets.ISO_8859_1) : "";
            assertThat(received).doesNotContain("200 OK");
        }
    }

    @Test
    void plainHttpGetsDefaultSecurityHeadersWithoutHsts() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> ctx.addServlet("tls", tlsInfoServlet.class).addMapping("/tls"))
                .start();
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/tls"))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("secure=false");
        assertThat(res.headers().firstValue("x-content-type-options").orElse("")).isEqualTo("nosniff");
        assertThat(res.headers().firstValue("x-frame-options").orElse("")).isEqualTo("DENY");
        assertThat(res.headers().firstValue("strict-transport-security")).isEmpty();
    }
}
