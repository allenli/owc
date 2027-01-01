package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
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
import java.util.Arrays;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import jakarta.servlet.ServletConnection;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * HTTP/2 端到端测试（OWC-DESIGN-013）：h2c prior knowledge、h2c Upgrade、TLS ALPN "h2"、
 * 多路复用、请求体/响应体流控、HTTP/1.1 回退。
 */
class Http2IntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    // ------------------------------------------------------------------
    // 测试 servlet
    // ------------------------------------------------------------------

    public static class H2InfoServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            handle(req, resp);
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            handle(req, resp);
        }

        private void handle(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            byte[] body = req.getInputStream().readAllBytes();
            String paramA = req.getParameter("a");
            ServletConnection sc = req.getServletConnection();
            StringBuilder sb = new StringBuilder();
            sb.append("protocol=").append(req.getProtocol()).append('\n');
            sb.append("scheme=").append(req.getScheme()).append('\n');
            sb.append("secure=").append(req.isSecure()).append('\n');
            sb.append("method=").append(req.getMethod()).append('\n');
            sb.append("uri=").append(req.getRequestURI()).append('\n');
            sb.append("query=").append(req.getQueryString()).append('\n');
            sb.append("x-test=").append(req.getHeader("x-test")).append('\n');
            sb.append("host=").append(req.getHeader("Host")).append('\n');
            sb.append("bodyLen=").append(body.length).append('\n');
            sb.append("body=").append(new String(body, StandardCharsets.UTF_8)).append('\n');
            sb.append("paramA=").append(paramA).append('\n');
            sb.append("connProtocol=").append(sc.getProtocol()).append('\n');
            sb.append("connId=").append(sc.getConnectionId()).append('\n');
            sb.append("secureConn=").append(sc.isSecure()).append('\n');
            resp.getWriter().write(sb.toString());
        }
    }

    public static class H2BigServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            int n = 200_000;
            String ns = req.getParameter("n");
            if (ns != null) {
                n = Integer.parseInt(ns);
            }
            byte[] data = new byte[n];
            for (int i = 0; i < n; i++) {
                data[i] = (byte) ('a' + (i % 26));
            }
            resp.setContentType("application/octet-stream");
            resp.setContentLengthLong(n);
            resp.getOutputStream().write(data);
        }
    }

    public static class H2SlowServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String id = req.getParameter("id");
            long sleepMs = 150L;
            String ms = req.getParameter("ms");
            if (ms != null) {
                try {
                    sleepMs = Long.parseLong(ms);
                } catch (NumberFormatException ignored) {
                    // 非法 ms → 默认 150ms
                }
            }
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("id=" + id + ";protocol=" + req.getProtocol()
                    + ";connId=" + req.getServletConnection().getConnectionId()
                    + ";uri=" + req.getRequestURI());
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
    // 启动
    // ------------------------------------------------------------------

    private void startPlain() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("h2info", H2InfoServlet.class).addMapping("/h2/info");
                    ctx.addServlet("h2big", H2BigServlet.class).addMapping("/h2/big");
                    ctx.addServlet("h2slow", H2SlowServlet.class).addMapping("/h2/slow");
                })
                .start();
    }

    /** 通过 server.json 配置 HTTP/2 空闲超时（connectors[0].http2.idleTimeoutMs）与较短的清扫周期。 */
    private void startPlainWithIdleTimeout(int idleTimeoutMs) throws Exception {
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "http", "port": 0, "bind": "127.0.0.1",
                      "http2": { "idleTimeoutMs": %d } }
                  ],
                  "limits": { "sweepIntervalMs": 40 }
                }
                """.formatted(idleTimeoutMs), StandardCharsets.UTF_8);
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> {
                    ctx.addServlet("h2info", H2InfoServlet.class).addMapping("/h2/info");
                    ctx.addServlet("h2slow", H2SlowServlet.class).addMapping("/h2/slow");
                })
                .start();
    }

    private void startStaticDeploy(Path appBase) throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
    }

    /** 轮询等待部署完成（部署路径自动注册 DefaultServlet 后才可服务静态文件）。 */
    private void awaitStaticReady(String path) throws Exception {
        HttpClient probe = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> r = probe.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                                .timeout(Duration.ofSeconds(2)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() != 404) {
                    return;
                }
            } catch (IOException ignored) {
                // 启动/部署中
            }
            Thread.sleep(100);
        }
        throw new AssertionError("static app not deployed in time: " + path);
    }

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

    private void startHttps(String password) throws Exception {
        generateKeyStore(password);
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1", "protocol": "HTTP/1.1",
                      "tls": { "keyStore": "conf/keystore.p12", "keyStoreType": "PKCS12",
                               "keyStorePassword": "%s",
                               "protocols": ["TLSv1.2", "TLSv1.3"] } }
                  ]
                }
                """.formatted(password), StandardCharsets.UTF_8);
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> {
                    ctx.addServlet("h2info", H2InfoServlet.class).addMapping("/h2/info");
                })
                .start();
    }

    private HttpClient trustAllClient(HttpClient.Version version) throws Exception {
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
        return HttpClient.newBuilder().version(version).sslContext(sslContext)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    // ------------------------------------------------------------------
    // h2c prior knowledge（raw socket 客户端）
    // ------------------------------------------------------------------

    @Test
    void h2cPriorKnowledgeServesGetWithPseudoHeadersConverted() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/info?a=1&b=2", java.util.Map.of("x-test", "hello"));
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText())
                    .contains("protocol=HTTP/2.0")
                    .contains("scheme=http")
                    .contains("secure=false")
                    .contains("method=GET")
                    .contains("uri=/h2/info")
                    .contains("query=a=1&b=2")
                    .contains("x-test=hello")
                    .contains("host=127.0.0.1")
                    .contains("connProtocol=HTTP/2.0")
                    .contains("secureConn=false");
            assertThat(r.header("content-type")).isEqualTo("text/plain;charset=UTF-8");
            assertThat(r.header("content-length")).isEqualTo(Integer.toString(r.body.size()));
            assertThat(r.header("date")).isNotBlank();
        }
    }

    @Test
    void h2cPriorKnowledgePostBodyAndFormParameters() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendPost(1, "/h2/info", "application/x-www-form-urlencoded",
                    "a=1&b=2".getBytes(StandardCharsets.UTF_8));
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText())
                    .contains("protocol=HTTP/2.0")
                    .contains("method=POST")
                    .contains("bodyLen=7")
                    .contains("body=a=1&b=2")
                    .contains("paramA=1");
        }
    }

    @Test
    void h2cPriorKnowledgeMultiplexesConcurrentStreamsOnOneConnection() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.nanoTime();
            client.sendGet(1, "/h2/slow?id=1&ms=300");
            client.sendGet(3, "/h2/slow?id=2&ms=300");
            client.sendGet(5, "/h2/slow?id=3&ms=300");
            H2TestClient.Response r1 = client.await(1);
            H2TestClient.Response r3 = client.await(3);
            H2TestClient.Response r5 = client.await(5);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(r1.status).isEqualTo(200);
            assertThat(r1.bodyText()).contains("id=1;protocol=HTTP/2.0");
            assertThat(r3.bodyText()).contains("id=2;protocol=HTTP/2.0");
            assertThat(r5.bodyText()).contains("id=3;protocol=HTTP/2.0");
            // 同一连接（connId 相同）上并行 3 个流：每流 sleep 300ms，串行需 ~900ms，多路复用应 ~300ms 完成
            String id1 = connId(r1.bodyText());
            assertThat(connId(r3.bodyText())).isEqualTo(id1);
            assertThat(connId(r5.bodyText())).isEqualTo(id1);
            assertThat(elapsedMs).as("3 个 300ms 流应并行完成（多路复用；串行 ~900ms）").isLessThan(700L);
        }
    }

    private static String connId(String body) {
        for (String line : body.split("\n")) {
            if (line.startsWith("connId=")) {
                return line.substring("connId=".length());
            }
        }
        return "";
    }

    @Test
    void h2cPriorKnowledgeLargeResponseRespectsFlowControl() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/big");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.body.size()).isEqualTo(200_000);
            byte[] body = r.body.toByteArray();
            boolean ok = true;
            for (int i = 0; i < body.length; i++) {
                if (body[i] != (byte) ('a' + (i % 26))) {
                    ok = false;
                    break;
                }
            }
            assertThat(ok).as("200KB 响应体完整且顺序正确（跨多 DATA 帧 + 流控 WINDOW_UPDATE）").isTrue();
            assertThat(r.header("content-length")).isEqualTo("200000");
        }
    }

    // ------------------------------------------------------------------
    // h2c Upgrade（HTTP/1.1 → 101 → HTTP/2）与 TLS ALPN
    // ------------------------------------------------------------------

    @Test
    void h2cUpgradeFromHttp11NegotiatesHttp2() throws Exception {
        startPlain();
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/h2/info?a=1&b=2"))
                        .timeout(Duration.ofSeconds(15)).header("x-test", "upgrade").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.version()).isEqualTo(HttpClient.Version.HTTP_2);
        assertThat(res.body())
                .contains("protocol=HTTP/2.0")
                .contains("scheme=http")
                .contains("secure=false")
                .contains("x-test=upgrade")
                .contains("query=a=1&b=2");
    }

    @Test
    void tlsAlpnNegotiatesHttp2AndFallsBackToHttp11() throws Exception {
        startHttps("S3cure-Passw0rd!");
        String url = "https://127.0.0.1:" + server.port() + "/h2/info";

        HttpClient h2 = trustAllClient(HttpClient.Version.HTTP_2);
        HttpResponse<String> r2 = h2.send(HttpRequest.newBuilder(URI.create(url)).
                timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r2.statusCode()).isEqualTo(200);
        assertThat(r2.version()).isEqualTo(HttpClient.Version.HTTP_2);
        assertThat(r2.body())
                .contains("protocol=HTTP/2.0")
                .contains("scheme=https")
                .contains("secure=true")
                .contains("connProtocol=HTTP/2.0")
                .contains("secureConn=true");

        HttpClient h1 = trustAllClient(HttpClient.Version.HTTP_1_1);
        HttpResponse<String> r1 = h1.send(HttpRequest.newBuilder(URI.create(url)).
                timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r1.statusCode()).isEqualTo(200);
        assertThat(r1.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
        assertThat(r1.body()).contains("protocol=HTTP/1.1").contains("secure=true").contains("secureConn=true");
    }

    @Test
    void http11PlaintextFallbackStillWorks() throws Exception {
        startPlain();
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/h2/info"))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
        assertThat(res.body()).contains("protocol=HTTP/1.1").contains("scheme=http");
    }

    // ------------------------------------------------------------------
    // HTTP/2 连接空闲超时（2026-12-26；connectors[0].http2.idleTimeoutMs）
    // ------------------------------------------------------------------

    @Test
    void h2IdleConnectionSendsGoawayNoErrorAndCloses() throws Exception {
        startPlainWithIdleTimeout(300);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/info");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            // 响应完成后无活跃流：空闲 ≥ 300ms → GOAWAY(last=1, NO_ERROR) 冲刷后关闭连接
            assertThat(client.awaitGoaways(5_000)).containsExactly("last=1,error=0");
            assertThat(client.awaitEof(2_000)).as("GOAWAY 之后服务端关闭连接").isTrue();
        }
    }

    @Test
    void h2ActiveStreamIsNotKilledByIdleTimeout() throws Exception {
        startPlainWithIdleTimeout(350);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // worker 处理 900ms（> 350ms 空闲阈值）期间连接无读写，但流仍活跃 → 不得被空闲回收误杀
            client.sendGet(1, "/h2/slow?id=1&ms=900");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText()).contains("id=1;protocol=HTTP/2.0");
            // 响应完成、流结束后才开始空闲计时 → 最终 GOAWAY(NO_ERROR) 回收
            assertThat(client.awaitGoaways(5_000)).containsExactly("last=1,error=0");
        }
    }

    @Test
    void h2InboundActivityResetsIdleTimeout() throws Exception {
        startPlainWithIdleTimeout(400);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // 每 200ms 一次 PING（< 400ms 阈值），累计 800ms 远超阈值：入站字节重置空闲计时
            for (int i = 0; i < 4; i++) {
                Thread.sleep(200);
                client.sendPing();
                assertThat(client.awaitPingAck(2_000)).as("PING #" + i + " ACK").isTrue();
            }
            client.sendGet(1, "/h2/info");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText()).contains("protocol=HTTP/2.0");
            // 停止活动后：空闲超时回收
            assertThat(client.awaitGoaways(5_000)).containsExactly("last=1,error=0");
        }
    }

    // ------------------------------------------------------------------
    // HTTP/2 文件体（2026-12-26）：大静态文件按流控分块读文件发 DATA，不整包入内存
    // ------------------------------------------------------------------

    @Test
    void h2LargeStaticFileIsServedFromFileBodyInFlowControlledChunks() throws Exception {
        Path appBase = tempDir.resolve("deploy-apps");
        Path app = appBase.resolve("bigapp");
        Files.createDirectories(app);
        byte[] content = new byte[300_000];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        Files.write(app.resolve("big.bin"), content);
        startStaticDeploy(appBase);
        awaitStaticReady("/bigapp/big.bin");

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/bigapp/big.bin");
            H2TestClient.Response full = client.await(1);
            assertThat(full.status).isEqualTo(200);
            assertThat(full.header("content-length")).isEqualTo("300000");
            assertThat(full.header("accept-ranges")).isEqualTo("bytes");
            assertThat(full.body.size()).isEqualTo(content.length);
            assertThat(full.body.toByteArray()).isEqualTo(content);

            // 单段 Range：文件体按 [offset, offset+length) 读取（覆盖 pendingFileOffset）
            client.sendGet(3, "/bigapp/big.bin", Map.of("range", "bytes=100000-199999"));
            H2TestClient.Response part = client.await(3);
            assertThat(part.status).isEqualTo(206);
            assertThat(part.header("content-range")).isEqualTo("bytes 100000-199999/300000");
            assertThat(part.body.size()).isEqualTo(100_000);
            assertThat(part.body.toByteArray()).isEqualTo(Arrays.copyOfRange(content, 100_000, 200_000));
        }
    }

    @Test
    void tlsAlpnHttp2LargeStaticFileStreamsFromFileBody() throws Exception {
        Path appBase = tempDir.resolve("deploy-apps-tls");
        Path app = appBase.resolve("tlsbig");
        Files.createDirectories(app);
        byte[] content = new byte[120_000];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 17 + 3) & 0xff);
        }
        Files.write(app.resolve("tls.bin"), content);
        generateKeyStore("S3cure-Passw0rd!");
        Path config = tempDir.resolve("server-tls.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1",
                      "tls": { "keyStore": "conf/keystore.p12", "keyStoreType": "PKCS12",
                               "keyStorePassword": "S3cure-Passw0rd!",
                               "protocols": ["TLSv1.2", "TLSv1.3"] } }
                  ],
                  "limits": { "sweepIntervalMs": 100 }
                }
                """, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();

        HttpClient h2 = trustAllClient(HttpClient.Version.HTTP_2);
        String url = "https://127.0.0.1:" + server.port() + "/tlsbig/tls.bin";
        HttpResponse<byte[]> res = null;
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            res = h2.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 404) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(res).isNotNull();
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.version()).isEqualTo(HttpClient.Version.HTTP_2);
        assertThat(res.body()).isEqualTo(content);
    }
}
