package com.openweb.owc.websocket.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.StandardConstants;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.websocket.WsUpgradeProtocol;

/**
 * R7 SR-2: the wss client must send SNI (RFC 6066) for DNS host names. The socket is created via
 * {@code SSLSocketFactory.createSocket()} without a peer host, so the JDK would otherwise send an
 * empty server_name extension and SNI-only virtual hosts would reject/return the wrong certificate.
 */
class WsClientTlsSniTest {

    @TempDir
    Path tempDir;

    @Test
    void wssClientSendsServerNameIndicationForHostnameTarget() throws Exception {
        String password = "changeit";
        Path keystore = tempDir.resolve("server.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        ProcessBuilder pb = new ProcessBuilder(keytool, "-genkeypair", "-alias", "owc", "-keyalg", "RSA",
                "-keysize", "2048", "-validity", "2", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost",
                "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", password, "-keypass", password, "-noprompt");
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String keytoolOutput = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("keytool: " + keytoolOutput).isZero();
        assertThat(Files.exists(keystore)).isTrue();

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(keystore.toFile())) {
            ks.load(in, password.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, password.toCharArray());
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(kmf.getKeyManagers(), null, null);

        SSLServerSocket server = (SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SSLParameters serverParams = server.getSSLParameters();
        // 要求 SNI 必须为 localhost：未发送 SNI 的握手会被服务端以 unrecognized_name 拒绝。
        serverParams.setSNIMatchers(List.of(new SNIMatcher(StandardConstants.SNI_HOST_NAME) {
            @Override
            public boolean matches(SNIServerName serverName) {
                return serverName instanceof SNIHostName host && "localhost".equals(host.getAsciiName());
            }
        }));
        server.setSSLParameters(serverParams);

        List<String> sniSeen = new ArrayList<>();
        AtomicReference<Throwable> serverError = new AtomicReference<>();
        Thread fakeServer = new Thread(() -> {
            try (SSLSocket socket = (SSLSocket) server.accept()) {
                socket.startHandshake();
                if (socket.getSession() instanceof javax.net.ssl.ExtendedSSLSession ext) {
                    ext.getRequestedServerNames().forEach(n -> sniSeen.add(n.toString()));
                }
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                String line;
                String key = null;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    if (line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, 18)) {
                        key = line.substring(18).trim();
                    }
                }
                String response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                        + "Connection: Upgrade\r\nSec-WebSocket-Accept: "
                        + WsUpgradeProtocol.acceptKey(key) + "\r\n\r\n";
                OutputStream out = socket.getOutputStream();
                out.write(response.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                Thread.sleep(300);
            } catch (Throwable t) {
                serverError.set(t);
            }
        }, "sr2-sni-server");
        fakeServer.setDaemon(true);
        fakeServer.start();

        SSLContext trustAll = SSLContext.getInstance("TLS");
        trustAll.init(null, new TrustManager[] {new X509TrustManager() {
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
        }}, new SecureRandom());

        CountDownLatch opened = new CountDownLatch(1);
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                opened.countDown();
            }
        };
        ClientEndpointConfig config = ClientEndpointConfig.Builder.create()
                .sslContext(trustAll).build();
        Session session = null;
        try {
            session = new WsClientContainer().connectToServer(endpoint, config,
                    new URI("wss://localhost:" + server.getLocalPort() + "/sni"));
            assertThat(opened.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(session.isSecure()).isTrue();
        } finally {
            if (session != null) {
                try {
                    session.close();
                } catch (Exception ignored) {
                    // peer closes after the short sleep
                }
            }
            fakeServer.join(5000);
            server.close();
        }
        assertThat(serverError.get()).isNull();
        assertThat(sniSeen).anyMatch(name -> name.contains("localhost"));
    }
}
