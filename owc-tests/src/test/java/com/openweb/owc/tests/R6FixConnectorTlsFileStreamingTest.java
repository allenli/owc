package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.monitor.MetricNames;

/**
 * R7-A1（S-05）回归：HTTPS/HTTP1.1 大静态文件不再整文件入堆（旧实现 TLS 下 sendfile 不可用 →
 * {@code readFileBodyQuietly()} 整包 byte[] → -Xmx128m / 80 MiB 即 OOM）。
 *
 * <p>覆盖：TLS 大文件（8 MiB）完整字节/Content-Length；大文件 + 低堆（单独以 {@code -DargLine=-Xmx128m}
 * 跑 {@link #tlsHugeStaticFileStreamsUnderLowHeap}，96 MiB 流式读取并校验 SHA-256，旧实现必 OOM）；
 * TLS HEAD（不读文件体）；TLS 单段 Range（206 字节正确）；TLS 404 错误响应；同 TLS 连接 keep-alive 连续两个
 * 大文件响应；TLS 文件体不计 sendfile 指标（走分块流式，非零拷贝）。</p>
 */
class R6FixConnectorTlsFileStreamingTest {

    private static final String EMPTY_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
            </web-app>
            """;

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

    // ------------------------------------------------------------------ 夹具

    private static byte[] pattern(int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) {
            b[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        return b;
    }

    /** 分块写 pattern 文件（不保留整文件 byte[]；大文件低堆场景用）。 */
    private static void writePatternFile(Path f, int size) throws IOException {
        Files.createDirectories(f.getParent());
        byte[] chunk = new byte[64 * 1024];
        try (OutputStream out = Files.newOutputStream(f)) {
            int off = 0;
            while (off < size) {
                int n = Math.min(chunk.length, size - off);
                for (int i = 0; i < n; i++) {
                    chunk[i] = (byte) (((off + i) * 31 + 7) & 0xFF);
                }
                out.write(chunk, 0, n);
                off += n;
            }
        }
    }

    /** 与 {@link #writePatternFile} 相同的字节序列的流式 SHA-256（不分配整文件）。 */
    private static String patternSha256(int size) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] chunk = new byte[64 * 1024];
        int off = 0;
        while (off < size) {
            int n = Math.min(chunk.length, size - off);
            for (int i = 0; i < n; i++) {
                chunk[i] = (byte) (((off + i) * 31 + 7) & 0xFF);
            }
            md.update(chunk, 0, n);
            off += n;
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private void writeApp(String appName, Map<String, Integer> fileSizes) throws IOException {
        Path app = tempDir.resolve("base").resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), EMPTY_WEB_XML, StandardCharsets.UTF_8);
        for (Map.Entry<String, Integer> e : fileSizes.entrySet()) {
            writePatternFile(app.resolve(e.getKey()), e.getValue());
        }
    }

    private Path generateKeyStore(Path baseDir, String password) throws Exception {
        Path conf = baseDir.resolve("conf");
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

    private OwcServer startHttps(String password) throws Exception {
        Path baseDir = tempDir.resolve("base");
        generateKeyStore(baseDir, password);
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
                .baseDir(baseDir)
                .configFile(config)
                .port(0)
                .deploy(baseDir.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .sslContext(trustAllContext()).connectTimeout(Duration.ofSeconds(5)).build();
        return server;
    }

    private URI uri(String path) {
        return URI.create("https://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<byte[]> getBytes(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(30)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String header(HttpResponse<?> r, String name) {
        return r.headers().firstValue(name).orElse("");
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (getBytes(path).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    private long sendfileRequests() {
        return server.metricsRegistry().counter(MetricNames.HTTP_SENDFILE_REQUESTS).get();
    }

    // ------------------------------------------------------------------ 1) TLS 大文件完整 200 + 走流式（非 sendfile 指标）

    @Test
    void tlsLargeStaticFileIsServedCompletelyByStreaming() throws Exception {
        final int bigSize = 8 * 1024 * 1024;
        Map<String, Integer> files = new LinkedHashMap<>();
        files.put("big.bin", bigSize);
        files.put("small.bin", 1024);
        writeApp("tlsapp", files);
        startHttps("S3cure-Passw0rd!");
        awaitDeployed("/tlsapp/small.bin");
        server.metricsRegistry().resetCounters();

        HttpResponse<byte[]> big = getBytes("/tlsapp/big.bin");
        assertThat(big.statusCode()).isEqualTo(200);
        assertThat(header(big, "Content-Length")).isEqualTo(String.valueOf(bigSize));
        assertThat(big.body().length).isEqualTo(bigSize);
        assertThat(sha256(big.body())).isEqualTo(patternSha256(bigSize));
        // TLS 文件体走分块流式（不是明文 sendfile 零拷贝）→ 不计 sendfile 指标，但计入写出字节总数
        assertThat(sendfileRequests()).isZero();
        assertThat(server.metricsRegistry().counter(MetricNames.HTTP_SENDFILE_BYTES).get()).isZero();
        assertThat(server.metricsRegistry().counter(MetricNames.HTTP_BYTES_SENT).get())
                .isGreaterThanOrEqualTo(bigSize);

        // 同一 HttpClient 再取一次（连接复用 keep-alive）仍完整
        HttpResponse<byte[]> again = getBytes("/tlsapp/big.bin");
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(sha256(again.body())).isEqualTo(patternSha256(bigSize));
        assertThat(sendfileRequests()).isZero();
    }

    // ------------------------------------------------------------------ 2) HEAD / Range / small / 404 错误响应

    @Test
    void tlsHeadRangeSmallAndErrorResponsesStillWork() throws Exception {
        final int fileSize = 1024 * 1024;
        writeApp("tlsapp", Map.of("big.bin", fileSize, "small.bin", 1024));
        startHttps("S3cure-Passw0rd!");
        awaitDeployed("/tlsapp/small.bin");
        server.metricsRegistry().resetCounters();

        // HEAD：Content-Length = 文件大小、无体；不读整文件入堆、不计 sendfile
        HttpResponse<byte[]> head = http.send(HttpRequest.newBuilder(uri("/tlsapp/big.bin"))
                .timeout(Duration.ofSeconds(20)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.body()).isEmpty();
        assertThat(header(head, "Content-Length")).isEqualTo(String.valueOf(fileSize));

        // 单段 Range（TLS 流式 + offset/length）
        HttpResponse<byte[]> range = getBytes("/tlsapp/big.bin", "Range", "bytes=100-999");
        assertThat(range.statusCode()).isEqualTo(206);
        assertThat(header(range, "Content-Range")).isEqualTo("bytes 100-999/" + fileSize);
        assertThat(header(range, "Content-Length")).isEqualTo("900");
        assertThat(range.body()).isEqualTo(Arrays.copyOfRange(pattern(fileSize), 100, 1000));

        // 小文件（原字节路径）
        HttpResponse<byte[]> small = getBytes("/tlsapp/small.bin");
        assertThat(small.statusCode()).isEqualTo(200);
        assertThat(small.body()).isEqualTo(pattern(1024));

        // TLS 404 错误路径（非文件体）
        HttpResponse<byte[]> missing = getBytes("/tlsapp/nope.bin");
        assertThat(missing.statusCode()).isEqualTo(404);

        assertThat(sendfileRequests()).isZero();
    }

    // ------------------------------------------------------------------ 3) 同一 TLS 连接 keep-alive 连续两个文件体响应

    @Test
    void tlsKeepAliveConnectionServesTwoSequentialFileBodies() throws Exception {
        final int size = 256 * 1024;
        writeApp("tlsapp", Map.of("big.bin", size));
        startHttps("S3cure-Passw0rd!");
        awaitDeployed("/tlsapp/big.bin");
        server.metricsRegistry().resetCounters();

        SSLContext ctx = trustAllContext();
        try (SSLSocket sock = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", server.port())) {
            sock.setSoTimeout(15_000);
            sock.startHandshake();
            OutputStream out = sock.getOutputStream();
            InputStream in = sock.getInputStream();
            byte[] expected = pattern(size);
            for (int round = 0; round < 2; round++) {
                out.write("GET /tlsapp/big.bin HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                String headers = readHeaders(in);
                assertThat(headers).as("round " + round).startsWith("HTTP/1.1 200");
                long cl = contentLength(headers);
                assertThat(cl).isEqualTo(size);
                byte[] body = in.readNBytes((int) cl);
                assertThat(body.length).isEqualTo(size);
                assertThat(body).as("round " + round).isEqualTo(expected);
            }
        }
        assertThat(sendfileRequests()).isZero();
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int p3 = -1;
        int p2 = -1;
        int p1 = -1;
        int c;
        while ((c = in.read()) >= 0) {
            bos.write(c);
            if (p3 == '\r' && p2 == '\n' && p1 == '\r' && c == '\n') {
                break;
            }
            p3 = p2;
            p2 = p1;
            p1 = c;
        }
        return bos.toString(StandardCharsets.ISO_8859_1);
    }

    private static long contentLength(String headers) {
        for (String line : headers.split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                return Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
            }
        }
        return -1L;
    }

    // ------------------------------------------------------------------ 4) 低堆大文件流式（单独 -Xmx128m 跑，旧实现必 OOM）

    @Test
    void tlsHugeStaticFileStreamsUnderLowHeap() throws Exception {
        final int hugeSize = 96 * 1024 * 1024;
        writeApp("tlsapp", Map.of("huge.bin", hugeSize, "small.bin", 1024));
        startHttps("S3cure-Passw0rd!");
        // 探活用小文件（不要用 96 MiB 大文件做整包 byte[] 探活，否则低堆下测试自身先 OOM）
        awaitDeployed("/tlsapp/small.bin");
        server.metricsRegistry().resetCounters();
        String expectedSha = patternSha256(hugeSize);

        // 流式读取响应体（不整包入测试堆），统计字节并算 SHA-256
        HttpRequest req = HttpRequest.newBuilder(uri("/tlsapp/huge.bin")).timeout(Duration.ofSeconds(120)).GET().build();
        HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.headers().firstValue("Content-Length")).contains(String.valueOf(hugeSize));
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long total = 0;
        byte[] buf = new byte[64 * 1024];
        try (InputStream body = resp.body()) {
            int n;
            while ((n = body.read(buf)) >= 0) {
                if (n > 0) {
                    md.update(buf, 0, n);
                    total += n;
                }
            }
        }
        assertThat(total).isEqualTo(hugeSize);
        assertThat(HexFormat.of().formatHex(md.digest())).isEqualTo(expectedSha);
        assertThat(sendfileRequests()).isZero();
    }
}
