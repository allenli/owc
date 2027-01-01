package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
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
 * TLS SNI 多证书端到端测试（2026-12-26）：
 * 精确主机名选择、最左通配符、精确优先、未知/无 SNI 回退默认证书、非法配置拒绝启动。
 */
class TlsSniIntegrationTest {

    private static final String PASS = "S3cure-Passw0rd!";

    @TempDir
    Path tempDir;

    private OwcServer server;

    public static class tlsEchoServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("secure=" + req.isSecure() + ";scheme=" + req.getScheme());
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

    private Path generateKeyStore(String fileName, String host) throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Path keystore = conf.resolve(fileName);
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        String san = "localhost".equals(host) ? "dns:localhost,ip:127.0.0.1" : "dns:" + host;
        ProcessBuilder pb = new ProcessBuilder(
                keytool, "-genkeypair", "-alias", "owc", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "365", "-dname", "CN=" + host, "-ext", "SAN=" + san,
                "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", PASS, "-keypass", PASS, "-noprompt");
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = process.waitFor();
        assertThat(rc).as("keytool: " + output).isZero();
        return keystore;
    }

    private Path writeConfig(boolean withSni) throws Exception {
        generateKeyStore("default.p12", "localhost");
        generateKeyStore("a.p12", "a.example");
        generateKeyStore("b.p12", "b.wild.example");
        generateKeyStore("wild.p12", "x.wild.example");
        String sni = withSni ? """
                ,
                      "sni": [
                        { "host": "a.example", "keyStore": "conf/a.p12", "keyStoreType": "PKCS12",
                          "keyStorePassword": "%s" },
                        { "host": "B.Wild.Example", "keyStore": "conf/b.p12",
                          "keyStorePassword": "%s" },
                        { "host": "*.wild.example", "keyStore": "conf/wild.p12",
                          "keyStorePassword": "%s" }
                      ]
                """.formatted(PASS, PASS, PASS) : "";
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1", "protocol": "HTTP/1.1",
                      "tls": { "keyStore": "conf/default.p12", "keyStoreType": "PKCS12",
                               "keyStorePassword": "%s",
                               "protocols": ["TLSv1.2", "TLSv1.3"], "hsts": true%s } }
                  ]
                }
                """.formatted(PASS, sni), StandardCharsets.UTF_8);
        return config;
    }

    private OwcServer start(Path config) throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> ctx.addServlet("tls", tlsEchoServlet.class).addMapping("/tls"))
                .start();
        return server;
    }

    private static SSLContext trustAllContext() throws Exception {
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
        return sslContext;
    }

    /** 可发送任意原始 SNI 字节（绕过 SNIHostName 客户端校验，用于非法 SNI 测试）。 */
    static final class RawSni extends SNIServerName {
        RawSni(String ascii) {
            super(0, ascii.getBytes(StandardCharsets.US_ASCII));
        }
    }

    private SSLSocket openSocket(SNIServerName... names) throws Exception {
        SSLSocketFactory factory = trustAllContext().getSocketFactory();
        SSLSocket socket = (SSLSocket) factory.createSocket("127.0.0.1", server.port());
        socket.setSoTimeout(8000);
        SSLParameters params = socket.getSSLParameters();
        if (names.length > 0) {
            params.setServerNames(List.of(names));
        }
        socket.setSSLParameters(params);
        return socket;
    }

    private SSLSocket connect(String sni) throws Exception {
        SSLSocket socket = sni == null ? openSocket()
                : openSocket(new SNIHostName(sni));
        socket.startHandshake();
        return socket;
    }

    /** 读取对端叶子证书的 Subject CN。 */
    private static String peerCn(SSLSocket socket) throws Exception {
        X509Certificate cert = (X509Certificate) socket.getSession().getPeerCertificates()[0];
        String dn = cert.getSubjectX500Principal().getName();
        for (String part : dn.split(",")) {
            String p = part.trim();
            if (p.toUpperCase(Locale.ROOT).startsWith("CN=")) {
                return p.substring(3).trim();
            }
        }
        return dn;
    }

    /** 在已完成握手的 socket 上发一个 HTTP/1.1 请求，校验服务器正常处理并关闭。 */
    private static String httpGetOver(SSLSocket socket, String host) throws Exception {
        socket.getOutputStream().write(("GET /tls HTTP/1.1\r\nHost: " + host
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
        String response;
        try (InputStream in = socket.getInputStream()) {
            response = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
        return response;
    }

    private String httpsWithSni(String sni) throws Exception {
        try (SSLSocket socket = connect(sni)) {
            String cn = peerCn(socket);
            assertThat(httpGetOver(socket, sni == null ? "localhost" : sni))
                    .startsWith("HTTP/1.1 200")
                    .contains("secure=true;scheme=https");
            return cn;
        }
    }

    // ------------------------------------------------------------------

    @Test
    void sniSelectsCertificatePerHostWithExactAndWildcard() throws Exception {
        start(writeConfig(true));
        assertThat(server.connector().config().tls().sni()).hasSize(3);

        assertThat(httpsWithSni("a.example")).isEqualTo("a.example");
        // 精确条目优先于通配符
        assertThat(httpsWithSni("b.wild.example")).isEqualTo("b.wild.example");
        // 最左通配符 *.wild.example 匹配一级子域
        assertThat(httpsWithSni("x.wild.example")).isEqualTo("x.wild.example");
    }

    @Test
    void unknownOrMissingSniFallsBackToDefaultCertificate() throws Exception {
        start(writeConfig(true));

        assertThat(httpsWithSni("unknown.example")).isEqualTo("localhost");
        assertThat(httpsWithSni(null)).isEqualTo("localhost");
        // 通配符不匹配 apex 域 → 回退默认证书
        assertThat(httpsWithSni("wild.example")).isEqualTo("localhost");
    }

    @Test
    void withoutSniConfigAllClientsGetDefaultCertificate() throws Exception {
        start(writeConfig(false));
        assertThat(server.connector().config().tls().sni()).isEmpty();
        assertThat(httpsWithSni("a.example")).isEqualTo("localhost");
        assertThat(httpsWithSni(null)).isEqualTo("localhost");
    }

    @Test
    void invalidWireSniRejectedAtHandshakeWhileUnknownValidFallsBack() throws Exception {
        start(writeConfig(true));

        // IP 字面量 SNI 非法（RFC 6066 §3）→ 握手失败
        try (SSLSocket bad = openSocket(new RawSni("127.0.0.1"))) {
            assertThatThrownBy(bad::startHandshake).isInstanceOf(IOException.class);
        }
        // 非 LDH 字符（空格）→ 握手失败
        try (SSLSocket bad = openSocket(new RawSni("bad host"))) {
            assertThatThrownBy(bad::startHandshake).isInstanceOf(IOException.class);
        }
        // 合法但未匹配 → 仍然回退默认证书
        try (SSLSocket ok = openSocket(new RawSni("unknown.example"))) {
            ok.startHandshake();
            assertThat(peerCn(ok)).isEqualTo("localhost");
        }
    }

    @Test
    void sniHostMatchIsCaseInsensitive() throws Exception {
        start(writeConfig(true));
        // 配置为 a.example（小写）；客户端发送大写 A.EXAMPLE → 仍命中 a.example 证书
        try (SSLSocket socket = openSocket(new RawSni("A.EXAMPLE"))) {
            socket.startHandshake();
            assertThat(peerCn(socket)).isEqualTo("a.example");
        }
    }

    @Test
    void invalidSniHostRejectedAtStartup() throws Exception {
        generateKeyStore("default.p12", "localhost");
        generateKeyStore("a.p12", "a.example");
        Path config = tempDir.resolve("bad-sni.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1", "protocol": "HTTP/1.1",
                      "tls": { "keyStore": "conf/default.p12", "keyStorePassword": "%s",
                               "sni": [ { "host": "bad_host.example", "keyStore": "conf/a.p12",
                                          "keyStorePassword": "%s" } ] } }
                  ]
                }
                """.formatted(PASS, PASS), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> start(config))
                .hasMessageContaining("sni");
    }

    @Test
    void missingSniKeyStoreRejectedAtStartup() throws Exception {
        generateKeyStore("default.p12", "localhost");
        Path config = tempDir.resolve("missing-sni-ks.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1", "protocol": "HTTP/1.1",
                      "tls": { "keyStore": "conf/default.p12", "keyStorePassword": "%s",
                               "sni": [ { "host": "a.example", "keyStore": "conf/missing.p12",
                                          "keyStorePassword": "%s" } ] } }
                  ]
                }
                """.formatted(PASS, PASS), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> start(config))
                .isInstanceOf(Exception.class);
    }
}
