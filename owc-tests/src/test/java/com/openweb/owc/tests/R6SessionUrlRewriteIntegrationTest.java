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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * R6 审计补齐：{@code ;jsessionid=ID} URL 重写会话跟踪的端到端回归（此前仅有
 * {@code SessionIdSupport} 单元测试与访问日志脱敏测试，无真实请求链路覆盖）。
 *
 * <p>覆盖 R6 新增的 {@code SessionIdSupport} 两处接线：{@code ContainerAdapter} 路由前剥离
 * path parameter、{@code RequestImpl.getRequestedSessionId()} 从原始 request path 提取 ID。
 * 断言公开 {@code getRequestURI()} 保留 path parameter（Servlet 6.0 §7.1.3：路径参数属于请求 URI），
 * 而 {@code getServletPath()} 已剥离；同时验证大写参数名、无效 ID、查询串共存。
 */
class R6SessionUrlRewriteIntegrationTest {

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

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet>
                <servlet-name>probe</servlet-name>
                <servlet-class>owctest.web.R6SessionUrlProbeServlet</servlet-class>
              </servlet>
              <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/probe</url-pattern></servlet-mapping>
            </web-app>
            """;

    private void start() throws Exception {
        Path base = tempDir.resolve("base-session-url");
        Path app = base.resolve("apps").resolve("app");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), WEB_XML, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps")).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/app/probe");
    }

    private HttpResponse<String> get(String rawPath) throws Exception {
        return http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + rawPath))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get(path).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    private static String extract(String body, String key) {
        Matcher m = Pattern.compile("(?m)^" + Pattern.quote(key) + "=(.*)$").matcher(body);
        assertThat(m.find()).as("missing " + key + " in:\n" + body).isTrue();
        return m.group(1);
    }

    @Test
    void jsessionIdInPathResolvesExistingSessionWithoutCookie() throws Exception {
        start();

        // ① 无 Cookie 首次请求：建立会话，无 requestedSessionId。
        HttpResponse<String> first = get("/app/probe");
        assertThat(first.statusCode()).isEqualTo(200);
        String body = first.body();
        assertThat(extract(body, "created")).isEqualTo("true");
        assertThat(extract(body, "reqId")).isEqualTo("null");
        assertThat(extract(body, "fromURL")).isEqualTo("false");
        assertThat(extract(body, "fromCookie")).isEqualTo("false");
        assertThat(extract(body, "valid")).isEqualTo("false");
        String id = extract(body, "id");
        assertThat(id).isNotBlank();
        assertThat(first.headers().allValues("Set-Cookie")).anyMatch(c -> c.contains("JSESSIONID=" + id));

        // ② 仅用 ;jsessionid=ID（不带 Cookie）：命中同一会话；公开 requestURI 保留路径参数，servletPath 已剥离。
        HttpResponse<String> second = get("/app/probe;jsessionid=" + id);
        assertThat(second.statusCode()).isEqualTo(200);
        String b2 = second.body();
        assertThat(extract(b2, "id")).isEqualTo(id);
        assertThat(extract(b2, "created")).isEqualTo("false");
        assertThat(extract(b2, "attr")).isEqualTo("m1");
        assertThat(extract(b2, "reqId")).isEqualTo(id);
        assertThat(extract(b2, "fromURL")).isEqualTo("true");
        assertThat(extract(b2, "fromCookie")).isEqualTo("false");
        assertThat(extract(b2, "valid")).isEqualTo("true");
        assertThat(extract(b2, "uri")).isEqualTo("/app/probe;jsessionid=" + id);
        assertThat(extract(b2, "url")).contains("/app/probe;jsessionid=" + id);
        assertThat(extract(b2, "servletPath")).isEqualTo("/probe");
        assertThat(extract(b2, "pathInfo")).isEqualTo("null");
        assertThat(second.headers().allValues("Set-Cookie")).isEmpty();

        // ③ 参数名大小写不敏感（;JSESSIONID=）；与查询串共存时 query 不受影响。
        HttpResponse<String> third = get("/app/probe;JSESSIONID=" + id + "?x=1");
        assertThat(third.statusCode()).isEqualTo(200);
        String b3 = third.body();
        assertThat(extract(b3, "id")).isEqualTo(id);
        assertThat(extract(b3, "created")).isEqualTo("false");
        assertThat(extract(b3, "fromURL")).isEqualTo("true");
        assertThat(extract(b3, "valid")).isEqualTo("true");
        assertThat(extract(b3, "servletPath")).isEqualTo("/probe");
        assertThat(extract(b3, "query")).isEqualTo("x=1");

        // ④ 无效 ID：requestedSessionId 回显该 ID 且 valid=false；getSession(true) 新建会话并回写新 Cookie。
        HttpResponse<String> fourth = get("/app/probe;jsessionid=deadbeef");
        assertThat(fourth.statusCode()).isEqualTo(200);
        String b4 = fourth.body();
        assertThat(extract(b4, "created")).isEqualTo("true");
        assertThat(extract(b4, "reqId")).isEqualTo("deadbeef");
        assertThat(extract(b4, "fromURL")).isEqualTo("true");
        assertThat(extract(b4, "valid")).isEqualTo("false");
        assertThat(extract(b4, "id")).isNotEqualTo("deadbeef");
        assertThat(fourth.headers().allValues("Set-Cookie"))
                .anyMatch(c -> c.contains("JSESSIONID=" + extract(b4, "id")));
    }
}
