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
 * R6-AUDIT-01 回归测试（R6 修复后启用）。
 *
 * <p>R6 修改 {@code RequestImpl.getSession(boolean)}：去掉原来对缓存会话的 {@code isValid()} 校验
 * （为修 TCK {@code sessionTimeoutTest}：后台超时不应让当前请求中途丢会话），但改为
 * <b>无条件返回 cachedSession</b>。后果：同一请求内 {@code session.invalidate()} 之后，
 * {@code getSession(false)} 仍返回已失效会话（规范应为 null），{@code getSession(true)} 也返回同一个
 * 已失效对象，其 {@code getAttribute(...)} 抛 {@code IllegalStateException}。</p>
 *
 * <p>影响：常见的“登录前 invalidate 旧会话、再 getSession(true) 建新会话”（防会话固定）在 R6 后会
 * 拿到失效会话并 500；登出后同请求再取会话同样失败。修复建议见 REPORT §R6-AUDIT-01：
 * 显式失效（如 {@code OwcpSession} 标记 app-invalidated，或 invalidate 时回清 request cache）应清缓存，
 * 而后台超时仍保留当前请求的缓存会话。</p>
 */
class R6SessionInvalidateRegressionTest {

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

    private String get(String path) throws Exception {
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return res.body();
    }

    private static String extract(String body, String key) {
        Matcher m = Pattern.compile("(?m)^" + Pattern.quote(key) + "=(.*)$").matcher(body);
        assertThat(m.find()).as("missing " + key + " in:\n" + body).isTrue();
        return m.group(1);
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + path))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    @Test
    void getSessionAfterExplicitInvalidateMustNotReturnInvalidatedSession() throws Exception {
        Path base = tempDir.resolve("base-invalidate");
        Path app = base.resolve("apps").resolve("app");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), WEB_XML, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0).deploy(base.resolve("apps")).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/app/probe");

        // 先建立一个会话，再用 ;jsessionid 携带“客户端请求的 session ID”进入同一请求的 invalidate 探针。
        String created = get("/app/probe");
        String carriedId = extract(created, "id");
        assertThat(carriedId).isNotBlank();
        String body = get("/app/probe;jsessionid=" + carriedId + "?op=invalidate");
        String oldId = extract(body, "oldId");
        assertThat(oldId).isEqualTo(carriedId);
        // Servlet 6.0：已失效会话的 getSession(false) 应为 null；getSession(true) 应创建新会话。
        assertThat(extract(body, "afterFalseNull")).as(body).isEqualTo("true");
        assertThat(extract(body, "afterTrueId")).as(body).isNotBlank()
                .isNotEqualTo("null").isNotEqualTo("throws:IllegalStateException").isNotEqualTo(oldId);
        // 新会话必须可用（getAttribute 不抛 IllegalStateException）。
        assertThat(extract(body, "attr")).as(body).isEqualTo("ok:null");
        // R7 SR-8：getRequestedSessionId() 仍返回客户端携带的原始 ID（旧会话已失效），不能变成 null；
        // 与 isRequestedSessionIdFromURL() 保持一致；其有效性应为 false。
        assertThat(extract(body, "requestedId")).as(body).isEqualTo(oldId);
        assertThat(extract(body, "fromURL")).as(body).isEqualTo("true");
        assertThat(extract(body, "fromCookie")).as(body).isEqualTo("false");
        assertThat(extract(body, "valid")).as(body).isEqualTo("false");
    }
}
