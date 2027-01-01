package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * R7-SERVLET-07 回归：多段 Range 总字节上限的 web.xml init-param 别名 {@code multiRangeMaxBytes}
 * （文档拼写）必须生效，同时主名 {@code multirangeMaxBytes} 保留优先。
 *
 * <p>文件 3000 B；{@code Range: bytes=0-999,2000-2999}（2 段、总 2000 B、不相交）：
 * 默认上限 8 MiB → multipart 206；上限 1024 B → 忽略 Range 回退 200 整文件。</p>
 */
class R8FixMultiRangeAliasTest {

    private static final int FILE_LEN = 3000;
    private static final String RANGE_2000 = "bytes=0-999,2000-2999";

    private static final byte[] DATA = new byte[FILE_LEN];

    static {
        for (int i = 0; i < DATA.length; i++) {
            DATA[i] = (byte) ('A' + (i % 26));
        }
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
            server = null;
        }
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    /** 手动在 web.xml 声明 DefaultServlet 并映射 "/"，附带任意 init-param（偶数个 name, value）。 */
    private static String webXml(String... initParams) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<web-app xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"6.0\">\n");
        sb.append("  <servlet>\n");
        sb.append("    <servlet-name>owc-default-manual</servlet-name>\n");
        sb.append("    <servlet-class>com.openweb.owc.servlet.DefaultServlet</servlet-class>\n");
        for (int i = 0; i + 1 < initParams.length; i += 2) {
            sb.append("    <init-param><param-name>").append(initParams[i])
                    .append("</param-name><param-value>").append(initParams[i + 1])
                    .append("</param-value></init-param>\n");
        }
        sb.append("  </servlet>\n");
        sb.append("  <servlet-mapping><servlet-name>owc-default-manual</servlet-name>")
                .append("<url-pattern>/</url-pattern></servlet-mapping>\n");
        sb.append("</web-app>\n");
        return sb.toString();
    }

    private Path writeApp(Path base, String appName, String... initParams) throws Exception {
        Path app = base.resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml(initParams), StandardCharsets.UTF_8);
        Files.write(app.resolve("data.bin"), DATA);
        return app;
    }

    private void startDeploy(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<byte[]> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(30)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<Void> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.discarding());
            if (r.statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    private static void assertMultipart206(HttpResponse<byte[]> r, String what) {
        assertThat(r.statusCode()).as(what + ": 2 disjoint ranges, total 2000 B <= cap → multipart 206")
                .isEqualTo(206);
        assertThat(r.headers().firstValue("Content-Type").orElse(""))
                .as(what + ": Content-Type must be multipart/byteranges").startsWith("multipart/byteranges; boundary=");
        assertThat(r.body().length).as(what + ": multipart body exceeds the 2000 raw range bytes").isGreaterThan(2000);
        assertThat(r.headers().firstValue("Content-Range")).as(what + ": multipart response has no top-level Content-Range")
                .isEmpty();
    }

    private static void assertWholeFile200(HttpResponse<byte[]> r, String what) {
        assertThat(r.statusCode()).as(what + ": total 2000 B > inter-range cap → ignore Range, 200 whole file")
                .isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse(""))
                .as(what + ": whole-file response is not multipart").doesNotContain("multipart/byteranges");
        assertThat(r.headers().firstValue("Content-Range")).isEmpty();
        assertThat(r.body()).as(what + ": full 3000 B file body").isEqualTo(DATA);
    }

    // ==================================================================
    // R7-SERVLET-07：别名生效 + 主名优先
    // ==================================================================

    @Test
    void documentedMultiRangeMaxBytesInitParamAliasIsHonoredAndMainNameKeepsPriority() throws Exception {
        Path base = tempDir.resolve("base");
        Map<String, String[]> apps = new LinkedHashMap<>();
        apps.put("multiplain", new String[0]);
        // 仅文档拼写别名（驼峰 r）：cap=1024 → 2000 B 多段 → 200 整文件
        apps.put("multialias", new String[] {"multiRangeMaxBytes", "1024"});
        // 仅主名（全小写 r）：cap=1024 → 200 整文件（主名本身仍生效）
        apps.put("multimainonly", new String[] {"multirangeMaxBytes", "1024"});
        // 主名 1 MiB + 别名 1024：主名优先（大）→ multipart 206（别名被忽略）
        apps.put("multimainwins", new String[] {"multirangeMaxBytes", "1048576", "multiRangeMaxBytes", "1024"});
        // 主名 1024 + 别名 1 MiB：主名优先（小）→ 200 整文件
        apps.put("multimainwins2", new String[] {"multirangeMaxBytes", "1024", "multiRangeMaxBytes", "1048576"});
        // 别名 cap=4096 ≥ 2000：别名解析为数值且不超限 → multipart 206
        apps.put("multialiasunder", new String[] {"multiRangeMaxBytes", "4096"});
        for (Map.Entry<String, String[]> e : apps.entrySet()) {
            writeApp(base, e.getKey(), e.getValue());
        }
        startDeploy(base);
        for (String name : apps.keySet()) {
            awaitDeployed("/" + name + "/data.bin");
        }

        // 默认上限 8 MiB（对照）：2 段共 2000 B → multipart 206
        assertMultipart206(get("/multiplain/data.bin", "Range", RANGE_2000), "default");

        // 别名 multiRangeMaxBytes=1024：2000 B > 1024 → 200 整文件
        assertWholeFile200(get("/multialias/data.bin", "Range", RANGE_2000), "alias multiRangeMaxBytes=1024");

        // 主名 multirangeMaxBytes=1024：2000 B > 1024 → 200 整文件
        assertWholeFile200(get("/multimainonly/data.bin", "Range", RANGE_2000), "main multirangeMaxBytes=1024");

        // 主名优先：main=1MiB, alias=1024 → 206 multipart（若别名覆盖主名则会误回 200）
        assertMultipart206(get("/multimainwins/data.bin", "Range", RANGE_2000),
                "main=1048576 overrides alias=1024");

        // 主名优先：main=1024, alias=1MiB → 200 整文件（若别名覆盖主名则会误回 206）
        assertWholeFile200(get("/multimainwins2/data.bin", "Range", RANGE_2000),
                "main=1024 overrides alias=1048576");

        // 别名 cap=4096 ≥ 2000：数值生效（非「只要配置就关闭多段」）→ multipart 206
        assertMultipart206(get("/multialiasunder/data.bin", "Range", RANGE_2000), "alias multiRangeMaxBytes=4096");

        // 上限只约束多段：别名 cap=1024 下，单段 1500 B 仍 206
        HttpResponse<byte[]> single = get("/multialias/data.bin", "Range", "bytes=0-1499");
        assertThat(single.statusCode()).as("single range must stay 206 under multi-range cap").isEqualTo(206);
        assertThat(single.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes 0-1499/" + FILE_LEN);
        assertThat(single.body().length).isEqualTo(1500);
    }
}
