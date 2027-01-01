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
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.monitor.MetricNames;
import com.openweb.owc.servlet.DefaultServlet;

/**
 * 2026-12-26 第五轮（P2-4）：WAF 响应侧扫描覆盖 sendfile 文件体。
 *
 * <p>此前 {@code response.bodyBytes()} 对 sendfile 文件体为空 → 大静态文件绕过 950–956 响应规则。现
 * {@code WafManager.afterResponse} 有界读取文件前缀（文本类，≤ response.maxInspectBodyBytes=64KiB）进入同一扫描管线：
 * block 模式命中 → 403 明文拦截页（清除 fileBody）；detect 模式 → 原样 200 + {@code X-OWC-WAF: detected}；
 * 正常大文本文件仍走 sendfile 零拷贝；二进制文件不读前缀/不扫描；超出前缀的 payload 不扫描（既有上限边界）。</p>
 */
class WafSendfileResponseScanIntegrationTest {

    private static final String LEAK_HTML = "<html><head><title>Index of /secret</title></head><body>"
            + "<h1>Index of /secret</h1><a href=\"../\">Parent</a></body></html>";
    private static final String NORMAL_HTML = "<html><body><h1>Normal static page</h1><p>hello</p></body></html>";

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path docroot;

    /** 构造 > 48 KiB（sendfile 阈值）文本文件：content 后补空白/注释到指定字节数。 */
    private static byte[] pad(String prefix, int size) {
        StringBuilder sb = new StringBuilder(size);
        sb.append(prefix);
        while (sb.length() < size) {
            sb.append("<!-- padding -->\n");
        }
        return sb.substring(0, size).getBytes(StandardCharsets.UTF_8);
    }

    private void start(String wafJson) throws Exception {
        docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Path cfg = conf.resolve("server.json");
        Files.writeString(cfg, "{ \"waf\": " + wafJson + " }", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(cfg).port(0)
                .webapp(ctx -> ctx.addServlet("static", new DefaultServlet(docroot)).addMapping("/*"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    @AfterEach
    void stop() throws Exception {
        if (server != null) {
            server.stop();
        }
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private double sendfileCount() {
        Double v = server.metrics().get(MetricNames.HTTP_SENDFILE_REQUESTS);
        return v == null ? 0.0 : v;
    }

    @Test
    void sendfileLeakIsBlockedInBlockModeWhileNormalStaticFileStillUsesSendfile() throws Exception {
        docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        byte[] leak = pad(LEAK_HTML, 56 * 1024);
        byte[] normal = pad(NORMAL_HTML, 56 * 1024);
        Files.write(docroot.resolve("leak.html"), leak);
        Files.write(docroot.resolve("normal.html"), normal);
        start("""
                { "enabled": true, "mode": "block", "anomalyThreshold": 4,
                  "response": { "enabled": true, "crs": true, "phishing": false } }
                """);

        double before = sendfileCount();
        HttpResponse<byte[]> ok = get("/normal.html");
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).isEqualTo(normal);
        assertThat(ok.headers().firstValue("X-OWC-WAF")).isEmpty();
        assertThat(sendfileCount()).as("正常大静态文件仍走 sendfile 零拷贝").isGreaterThan(before);

        HttpResponse<byte[]> blocked = get("/leak.html");
        assertThat(blocked.statusCode()).isEqualTo(403);
        assertThat(blocked.headers().firstValue("X-OWC-WAF")).contains("blocked");
        assertThat(new String(blocked.body(), StandardCharsets.UTF_8))
                .contains("Request blocked by OWC WAF").doesNotContain("Index of /secret");
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":950130").contains("\"action\":\"blocked\"");
    }

    @Test
    void sendfileLeakIsDetectedInDetectModeWithoutModifyingFileResponse() throws Exception {
        docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        byte[] leak = pad(LEAK_HTML, 56 * 1024);
        Files.write(docroot.resolve("leak.html"), leak);
        start("""
                { "enabled": true, "mode": "detect", "anomalyThreshold": 4,
                  "response": { "enabled": true, "crs": true, "phishing": false } }
                """);
        HttpResponse<byte[]> r = get("/leak.html");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("X-OWC-WAF")).contains("detected");
        assertThat(r.body()).as("detect：原样返回文件体（sendfile 未受影响）").isEqualTo(leak);
        String log = Files.readString(tempDir.resolve("logs/waf.log"), StandardCharsets.UTF_8);
        assertThat(log).contains("\"ruleId\":950130").contains("\"action\":\"detected\"");
    }

    @Test
    void binarySendfileAndPayloadBeyondInspectPrefixAreNotScanned() throws Exception {
        docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        byte[] leak = pad(LEAK_HTML, 56 * 1024);
        Files.write(docroot.resolve("leak.html"), leak);
        // 二进制大文件：即使前 512B 像文本/含标记，Content-Type application/octet-stream → 不读前缀/不扫
        byte[] bin = new byte[56 * 1024];
        for (int i = 0; i < bin.length; i++) {
            bin[i] = (byte) (i * 31 + 7);
        }
        Files.write(docroot.resolve("blob.bin"), bin);
        // payload 放到 64KiB 检查前缀之后：不扫描（既有 maxInspectBodyBytes 边界）
        byte[] tail = new byte[128 * 1024];
        byte[] prefix = pad(NORMAL_HTML, 70 * 1024);
        System.arraycopy(prefix, 0, tail, 0, prefix.length);
        byte[] lk = LEAK_HTML.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(lk, 0, tail, 70 * 1024, lk.length);
        Files.write(docroot.resolve("tail.html"), tail);
        start("""
                { "enabled": true, "mode": "block", "anomalyThreshold": 4,
                  "response": { "enabled": true, "crs": true, "phishing": false } }
                """);
        HttpResponse<byte[]> b = get("/blob.bin");
        assertThat(b.statusCode()).isEqualTo(200);
        assertThat(b.headers().firstValue("X-OWC-WAF")).isEmpty();
        assertThat(b.body()).isEqualTo(bin);

        HttpResponse<byte[]> t = get("/tail.html");
        assertThat(t.statusCode()).as("payload 位于 64KiB 检查前缀之后 → 不扫描/不拦截（既有上限边界）").isEqualTo(200);
        assertThat(t.headers().firstValue("X-OWC-WAF")).isEmpty();
        assertThat(t.body()).isEqualTo(tail);
    }
}
