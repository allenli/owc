package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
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
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

import owctest.web.ParameterProbeServlet;

/**
 * Tomcat 10.1 对齐加固（2026-12-25，当前版本；Jakarta EE 10 / Servlet 6.0 基线，不涉 6.1 API）：
 * <ol>
 *   <li>absolute-form 请求的 authority 必须与 Host 头一致（Tomcat 10.1 默认
 *       {@code allowHostHeaderMismatch=false}）→ 不一致 400；</li>
 *   <li>{@code maxParameterCount}：默认 10,000（可配、<0 不限），超限参数<b>忽略</b>（不抛异常；Tomcat 10.1 语义）。</li>
 * </ol>
 */
class Tomcat101AlignmentIntegrationTest {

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

    private static String webXml(String maxParameterCount, boolean attrListener) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>probe</servlet-name>
                    <servlet-class>owctest.web.ParameterProbeServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/probe</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/ok</url-pattern></servlet-mapping>
                """);
        if (maxParameterCount != null) {
            sb.append("  <context-param><param-name>owc.maxParameterCount</param-name><param-value>")
                    .append(maxParameterCount).append("</param-value></context-param>\n");
        }
        if (attrListener) {
            sb.append("  <listener><listener-class>owctest.web.ParameterLimitAttrListener</listener-class></listener>\n");
        }
        sb.append("</web-app>\n");
        return sb.toString();
    }

    private static void writeApp(Path base, String name, String webXml) throws Exception {
        Path app = base.resolve("apps").resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
    }

    private void start() throws Exception {
        Path base = tempDir.resolve("base-align");
        writeApp(base, "params", webXml("3", false));
        writeApp(base, "unlimited", webXml("-1", false));
        writeApp(base, "attr", webXml(null, true));
        writeApp(base, "defaults", webXml(null, false));
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed();
    }

    private void awaitDeployed() throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get("/params/probe").statusCode() == 200 && get("/defaults/probe").statusCode() == 200
                    && get("/unlimited/probe").statusCode() == 200 && get("/attr/probe").statusCode() == 200) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("apps not deployed in time");
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postForm(String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    /** 原始 socket 交换（absolute-form 请求需要精确控制请求行 + Host 头；HttpClient 无法构造不一致）。 */
    private String raw(String request) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", server.port()), 3000);
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.ISO_8859_1);
        }
    }

    private static int statusOf(String response) {
        String first = response.split("\r\n", 2)[0];
        return Integer.parseInt(first.split(" ")[1]);
    }

    // ------------------------------------------------------------------
    // 1) absolute-form Host 一致性（Tomcat 10.1 默认 allowHostHeaderMismatch=false）
    // ------------------------------------------------------------------

    @Test
    void absoluteFormRequiresHostToMatchAuthority() throws Exception {
        start();
        int port = server.port();

        // authority ≠ Host → 400（此前 OWC 放行 200；Tomcat 10.1 默认拒绝）
        String mismatch = raw("GET http://evil.example/params/ok HTTP/1.1\r\nHost: 127.0.0.1:" + port
                + "\r\nConnection: close\r\n\r\n");
        assertThat(statusOf(mismatch)).isEqualTo(400);

        // authority 与 Host 一致 → 按路径正常路由
        String match = raw("GET http://evil.example/params/ok HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n");
        assertThat(statusOf(match)).isEqualTo(200);
        assertThat(match).endsWith("ok");

        // 显式端口一致（host:port 形式）→ 200
        String samePort = raw("GET http://127.0.0.1:" + port + "/params/ok HTTP/1.1\r\nHost: 127.0.0.1:" + port
                + "\r\nConnection: close\r\n\r\n");
        assertThat(statusOf(samePort)).isEqualTo(200);

        // 端口不一致 → 400
        String portMismatch = raw("GET http://evil.example:8080/params/ok HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n");
        assertThat(statusOf(portMismatch)).isEqualTo(400);

        // origin-form 不受影响（Host 与路径无关）→ 200
        String originForm = raw("GET /params/ok HTTP/1.1\r\nHost: whatever.example\r\nConnection: close\r\n\r\n");
        assertThat(statusOf(originForm)).isEqualTo(200);

        // HTTP/1.0 absolute-form 无 Host 头 → 无 mismatch 检查，按路径路由 → 200
        String http10 = raw("GET http://evil.example/params/ok HTTP/1.0\r\n\r\n");
        assertThat(statusOf(http10)).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    // 2) maxParameterCount：默认 10,000 / 可配 / <0 不限 / 超限忽略
    // ------------------------------------------------------------------

    @Test
    void maxParameterCountDefaultIsTenThousandAndExcessAreIgnored() throws Exception {
        start();
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 10_005; i++) {
            if (i > 0) {
                body.append('&');
            }
            body.append("p").append(i).append('=').append(i);
        }
        HttpResponse<String> r = postForm("/defaults/probe", body.toString());
        assertThat(r.statusCode()).isEqualTo(200);
        String response = r.body();
        assertThat(response).startsWith("count=10000\n");
        assertThat(response).contains("\np9999=[9999]\n");
        assertThat(response).doesNotContain("p10000=");
        assertThat(response).doesNotContain("p10004=");
    }

    @Test
    void maxParameterCountConfiguredByContextParamAndIgnoredBeyondLimit() throws Exception {
        start();

        // 上限 3：a/b/c 保留，d/e 被忽略
        HttpResponse<String> r = get("/params/probe?a=1&b=2&c=3&d=4&e=5");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .startsWith("count=3\n")
                .contains("a=[1]\n")
                .contains("b=[2]\n")
                .contains("c=[3]\n")
                .doesNotContain("d=")
                .doesNotContain("e=");

        // 重复参数按「值」计数：a=1&a=2 占 2 个，b=3 占第 3 个，c=4 被忽略
        HttpResponse<String> dup = get("/params/probe?a=1&a=2&b=3&c=4");
        assertThat(dup.body())
                .startsWith("count=3\n")
                .contains("a=[1, 2]\n")
                .contains("b=[3]\n")
                .doesNotContain("c=");

        // <0 表示不限（20 个参数全部保留）
        StringBuilder q = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0) {
                q.append('&');
            }
            q.append("u").append(i).append('=').append(i);
        }
        HttpResponse<String> unlimited = get("/unlimited/probe?" + q);
        assertThat(unlimited.body()).startsWith("count=20\n");
    }

    @Test
    void maxParameterCountCanBeEnabledByServletContextAttributeAndProgrammaticOverride() throws Exception {
        start();

        // ServletContext 属性（listener 设为 2）：a/b 保留，c 忽略
        HttpResponse<String> attr = get("/attr/probe?a=1&b=2&c=3");
        assertThat(attr.body())
                .startsWith("count=2\n")
                .contains("a=[1]\n")
                .contains("b=[2]\n")
                .doesNotContain("c=");

        // 程序化：OwcServerBuilder.webapp(ctx -> ctx.setMaxParameterCount(2))
        Path base = tempDir.resolve("base-align-prog");
        OwcServer prog = OwcServerBuilder.create().baseDir(base).port(0)
                .webapp(ctx -> {
                    ctx.setMaxParameterCount(2);
                    try {
                        ctx.addServlet("probe", ParameterProbeServlet.class).addMapping("/probe");
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                })
                .start();
        try {
            HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5)).build();
            long deadline = System.currentTimeMillis() + 10_000;
            HttpResponse<String> resp = null;
            while (System.currentTimeMillis() < deadline) {
                try {
                    resp = client.send(HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + prog.port() + "/probe?a=1&b=2&c=3"))
                            .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() == 200) {
                        break;
                    }
                } catch (IOException ignored) {
                    // server not listening yet
                }
                Thread.sleep(100);
            }
            assertThat(resp).isNotNull();
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body())
                    .startsWith("count=2\n")
                    .contains("a=[1]\n")
                    .contains("b=[2]\n")
                    .doesNotContain("c=");
        } finally {
            if (prog.getState() == LifecycleState.STARTED) {
                prog.stop();
            }
            if (prog.getState() != LifecycleState.DESTROYED) {
                prog.destroy();
            }
        }
    }
}
