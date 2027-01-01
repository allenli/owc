package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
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
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.monitor.MetricNames;

/**
 * sendfile 零拷贝（2026-12-25；OWC-DESIGN-011 §5）：大文件（≥48 KiB）明文 HTTP/1.1 identity 响应走
 * FileChannel.transferTo；小文件 / 304 / HEAD / 动态 gzip / 多段 Range / 被 Filter 包装 / 关闭或阈值之上 → 原字节路径。
 */
class SendfileIntegrationTest {

    private static final int BIG_LEN = 96 * 1024;
    private static final int SMALL_LEN = 1024;

    private static final byte[] BIG_BYTES = pattern(BIG_LEN);
    private static final byte[] SMALL_BYTES = pattern(SMALL_LEN);
    private static final byte[] BIG_TEXT = ("0123456789abcdef-openweb-sendfile-" + "\n").repeat(2600)
            .getBytes(StandardCharsets.UTF_8);

    private static byte[] pattern(int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) {
            b[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        return b;
    }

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

    private static final String EMPTY_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
            </web-app>
            """;

    private void writeApp(String appName, String webXml, Map<String, byte[]> files) throws IOException {
        Path app = tempDir.resolve("base").resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            Path f = app.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.write(f, e.getValue());
        }
    }

    private void startServer() throws Exception {
        Path baseDir = tempDir.resolve("base");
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

    private HttpResponse<byte[]> getBytes(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> sendRaw(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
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

    private long sendfileBytes() {
        return server.metricsRegistry().counter(MetricNames.HTTP_SENDFILE_BYTES).get();
    }

    private static String header(HttpResponse<?> r, String name) {
        return r.headers().firstValue(name).orElse("");
    }

    private static byte[] gunzip(byte[] gz) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            return in.readAllBytes();
        }
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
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
        Matcher m = Pattern.compile("(?im)^content-length:\\s*(\\d+)\\s*$").matcher(headers);
        return m.find() ? Long.parseLong(m.group(1)) : -1L;
    }

    // ------------------------------------------------------------------ 1) 大文件走 sendfile；小文件 / 304 / gzip 不走

    @Test
    void sendfileServesLargeIdentityFilesAndSkipsSmallOnes() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("big.bin", BIG_BYTES);
        files.put("big.txt", BIG_TEXT);
        files.put("small.bin", SMALL_BYTES);
        writeApp("sendapp", EMPTY_WEB_XML, files);
        startServer();
        awaitDeployed("/sendapp/small.bin");

        HttpResponse<byte[]> big = getBytes("/sendapp/big.bin");
        assertThat(big.statusCode()).isEqualTo(200);
        assertThat(big.body()).isEqualTo(BIG_BYTES);
        assertThat(header(big, "Content-Length")).isEqualTo(String.valueOf(BIG_BYTES.length));
        assertThat(header(big, "Content-Type")).isEqualTo("application/octet-stream");
        assertThat(header(big, "ETag")).isNotBlank();
        assertThat(header(big, "Accept-Ranges")).isEqualTo("bytes");
        assertThat(header(big, "Content-Encoding")).isEmpty();
        assertThat(sendfileRequests()).isEqualTo(1);
        assertThat(sendfileBytes()).isEqualTo(BIG_BYTES.length);
        assertThat(server.metricsRegistry().counter(MetricNames.HTTP_BYTES_SENT).get())
                .isGreaterThan(BIG_BYTES.length);

        // 第二次同样走 sendfile
        assertThat(getBytes("/sendapp/big.bin").body()).isEqualTo(BIG_BYTES);
        assertThat(sendfileRequests()).isEqualTo(2);
        assertThat(sendfileBytes()).isEqualTo(2L * BIG_BYTES.length);

        // 小文件（1 KiB < 48 KiB 阈值）→ 原字节路径；不计 sendfile
        HttpResponse<byte[]> small = getBytes("/sendapp/small.bin");
        assertThat(small.statusCode()).isEqualTo(200);
        assertThat(small.body()).isEqualTo(SMALL_BYTES);
        assertThat(header(small, "Content-Length")).isEqualTo(String.valueOf(SMALL_BYTES.length));
        assertThat(sendfileRequests()).isEqualTo(2);

        // 304 条件请求：无体、不 sendfile
        HttpResponse<byte[]> nm = getBytes("/sendapp/big.bin", "If-None-Match", header(big, "ETag"));
        assertThat(nm.statusCode()).isEqualTo(304);
        assertThat(nm.body()).isEmpty();
        assertThat(sendfileRequests()).isEqualTo(2);

        // 动态 gzip（可压缩文本 + Accept-Encoding: gzip）→ 原字节路径（不计 sendfile），内容解压一致
        HttpResponse<byte[]> gz = getBytes("/sendapp/big.txt", "Accept-Encoding", "gzip");
        assertThat(gz.statusCode()).isEqualTo(200);
        assertThat(header(gz, "Content-Encoding")).isEqualTo("gzip");
        assertThat(gunzip(gz.body())).isEqualTo(BIG_TEXT);
        assertThat(sendfileRequests()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 2) 单段 Range 走 sendfile（offset/length）；HEAD / 多段 Range 不走

    @Test
    void sendfileHandlesSingleRangeHeadAndMultipartRanges() throws Exception {
        writeApp("sendapp", EMPTY_WEB_XML, Map.of("big.bin", BIG_BYTES));
        startServer();
        awaitDeployed("/sendapp/big.bin");
        server.metricsRegistry().resetCounters(); // 部署探活 GET 已计一次 sendfile，清零后再断言

        // HEAD：只回头（Content-Length=文件长度、无体）；不 sendfile
        HttpResponse<byte[]> head = sendRaw("HEAD", "/sendapp/big.bin");
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.body()).isEmpty();
        assertThat(header(head, "Content-Length")).isEqualTo(String.valueOf(BIG_BYTES.length));
        assertThat(sendfileRequests()).isZero();

        // 单段 Range → 206；offset=100、length=900 走 transferTo
        HttpResponse<byte[]> r = getBytes("/sendapp/big.bin", "Range", "bytes=100-999");
        assertThat(r.statusCode()).isEqualTo(206);
        assertThat(header(r, "Content-Range")).isEqualTo("bytes 100-999/" + BIG_BYTES.length);
        assertThat(header(r, "Content-Length")).isEqualTo("900");
        assertThat(r.body()).isEqualTo(Arrays.copyOfRange(BIG_BYTES, 100, 1000));
        assertThat(sendfileRequests()).isEqualTo(1);
        assertThat(sendfileBytes()).isEqualTo(900);

        // 开区间 Range（到文件尾）
        HttpResponse<byte[]> tail = getBytes("/sendapp/big.bin", "Range", "bytes=90000-");
        assertThat(tail.statusCode()).isEqualTo(206);
        assertThat(header(tail, "Content-Range")).isEqualTo("bytes 90000-" + (BIG_BYTES.length - 1) + "/" + BIG_BYTES.length);
        assertThat(tail.body()).isEqualTo(Arrays.copyOfRange(BIG_BYTES, 90000, BIG_BYTES.length));
        assertThat(sendfileRequests()).isEqualTo(2);

        // 多段 Range → multipart/byteranges（原字节路径；不计 sendfile）
        HttpResponse<byte[]> multi = getBytes("/sendapp/big.bin", "Range", "bytes=0-9,20-29");
        assertThat(multi.statusCode()).isEqualTo(206);
        assertThat(header(multi, "Content-Type")).startsWith("multipart/byteranges; boundary=");
        String multiText = new String(multi.body(), StandardCharsets.ISO_8859_1);
        assertThat(multiText).contains("Content-Range: bytes 0-9/" + BIG_BYTES.length)
                .contains("Content-Range: bytes 20-29/" + BIG_BYTES.length);
        assertThat(sendfileRequests()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 3) sendfile 后 keep-alive 续传：同一连接连续两个大文件响应

    @Test
    void sendfileKeepsConnectionAliveAcrossSequentialRequests() throws Exception {
        writeApp("sendapp", EMPTY_WEB_XML, Map.of("big.bin", BIG_BYTES));
        startServer();
        awaitDeployed("/sendapp/big.bin");
        server.metricsRegistry().resetCounters();

        try (Socket sock = new Socket("127.0.0.1", server.port())) {
            sock.setSoTimeout(10_000);
            OutputStream out = sock.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            for (int i = 0; i < 2; i++) {
                out.write(("GET /sendapp/big.bin HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                String headers = readHttpHeaders(in);
                assertThat(headers).startsWith("HTTP/1.1 200 OK\r\n");
                long cl = contentLength(headers);
                assertThat(cl).isEqualTo(BIG_BYTES.length);
                byte[] body = in.readNBytes((int) cl);
                assertThat(body).isEqualTo(BIG_BYTES);
            }
        }
        assertThat(sendfileRequests()).isEqualTo(2);
        assertThat(sendfileBytes()).isEqualTo(2L * BIG_BYTES.length);
    }

    // ------------------------------------------------------------------ 4) 禁用 / 高于阈值 / 被 Filter 包装 → 回退原字节路径

    private static String manualDefaultWebXml(String initParams) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>owc-default-manual</servlet-name>
                    <servlet-class>com.openweb.owc.servlet.DefaultServlet</servlet-class>
                %s
                  </servlet>
                  <servlet-mapping>
                    <servlet-name>owc-default-manual</servlet-name>
                    <url-pattern>/</url-pattern>
                  </servlet-mapping>
                </web-app>
                """.formatted(initParams);
    }

    @Test
    void sendfileFallsBackWhenDisabledBelowThresholdOrResponseWrapped() throws Exception {
        writeApp("nosend", manualDefaultWebXml(
                "    <init-param><param-name>useSendfile</param-name><param-value>false</param-value></init-param>\n"),
                Map.of("big.bin", BIG_BYTES));
        writeApp("highthreshold", manualDefaultWebXml(
                "    <init-param><param-name>sendfileSize</param-name><param-value>256</param-value></init-param>\n"),
                Map.of("big.bin", BIG_BYTES)); // 96 KiB < 256 KiB 阈值
        writeApp("wrapapp", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <filter>
                    <filter-name>wrap</filter-name>
                    <filter-class>owctest.web.ResponseWrappingFilter</filter-class>
                  </filter>
                  <filter-mapping>
                    <filter-name>wrap</filter-name>
                    <url-pattern>/*</url-pattern>
                  </filter-mapping>
                </web-app>
                """, Map.of("big.bin", BIG_BYTES));
        startServer();
        awaitDeployed("/nosend/big.bin");
        awaitDeployed("/highthreshold/big.bin");
        awaitDeployed("/wrapapp/big.bin");
        server.metricsRegistry().resetCounters();

        for (String app : new String[] {"nosend", "highthreshold", "wrapapp"}) {
            HttpResponse<byte[]> r = getBytes("/" + app + "/big.bin");
            assertThat(r.statusCode()).as(app).isEqualTo(200);
            assertThat(r.body()).as(app).isEqualTo(BIG_BYTES);
            assertThat(header(r, "Content-Length")).as(app).isEqualTo(String.valueOf(BIG_BYTES.length));
            assertThat(sendfileRequests()).as(app).isZero();
        }
    }
}
