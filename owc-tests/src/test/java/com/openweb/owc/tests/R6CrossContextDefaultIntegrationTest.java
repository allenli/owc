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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * R6 审计补齐：{@code ServletContext.getContext()} 在「目标 Context 未做任何跨 Context 配置」时的
 * 默认允许语义（R2 起由默认拒绝改为默认允许；Servlet 6.0 / TCK httpsessionx）。
 *
 * <p>既有 {@code CrossContextIntegrationTest} 的每个 Context 都显式写了 {@code owc.crossContext}
 * （true 或 false），因此「完全不写该 context-param → 默认允许」这条安全默认变化没有回归覆盖；
 * 本测试同时验证显式 {@code owc.crossContext=false} 仍拒绝、以及默认允许下的跨 Context forward。</p>
 */
class R6CrossContextDefaultIntegrationTest {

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

    private static String webXml(String who, Boolean crossContextParam) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>cc</servlet-name>
                    <servlet-class>owctest.web.R6CrossContextDefaultProbeServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>cc</servlet-name><url-pattern>/probe</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>cc</servlet-name><url-pattern>/target</url-pattern></servlet-mapping>
                """);
        sb.append("  <context-param><param-name>who</param-name><param-value>").append(who)
                .append("</param-value></context-param>\n");
        if (crossContextParam != null) {
            sb.append("  <context-param><param-name>owc.crossContext</param-name><param-value>")
                    .append(crossContextParam ? "true" : "false").append("</param-value></context-param>\n");
        }
        sb.append("</web-app>\n");
        return sb.toString();
    }

    private void writeApp(Path base, String name, String webXml) throws Exception {
        Path app = base.resolve("apps").resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
    }

    private void start() throws Exception {
        Path base = tempDir.resolve("base-cross-default");
        // app / open / explicit：均不写 owc.crossContext（或写 true）→ 目标可被跨 Context 访问。
        // closed：显式 false → 拒绝。
        writeApp(base, "app", webXml("app", null));
        writeApp(base, "open", webXml("open", null));
        writeApp(base, "explicit", webXml("explicit", true));
        writeApp(base, "closed", webXml("closed", false));
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/app/probe");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + path))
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

    @Test
    void getContextAllowsUnconfiguredSiblingByDefaultAndHonorsExplicitDeny() throws Exception {
        start();

        // 默认允许：目标未写任何 owc.crossContext → getContext 返回目标 Context（非 null）。
        HttpResponse<String> open = get("/app/probe?to=/open");
        assertThat(open.statusCode()).isEqualTo(200);
        assertThat(open.body())
                .contains("self=/app\n")
                .contains("other=/open\n")
                .contains("who=open\n")
                .contains("res=true\n");

        // 兼容旧配置的显式 true 仍可见。
        HttpResponse<String> explicit = get("/app/probe?to=/explicit");
        assertThat(explicit.statusCode()).isEqualTo(200);
        assertThat(explicit.body()).contains("other=/explicit\n");

        // 显式 false 拒绝（安全 opt-out 仍生效）。
        HttpResponse<String> closed = get("/app/probe?to=/closed");
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(closed.body()).contains("other=null\n").doesNotContain("who=");

        // 自身与不存在路径：自身始终返回；未知 → null；相对路径 → null。
        assertThat(get("/app/probe?to=/app").body()).contains("other=/app\n");
        assertThat(get("/app/probe?to=/nope").body()).contains("other=null\n");
        assertThat(get("/app/probe?to=open").body()).contains("other=null\n");

        // 默认允许下的跨 Context forward：目标 Context 的 /target 被执行，contextPath 切换为目标。
        HttpResponse<String> forward = get("/app/probe?to=/open&op=forward");
        assertThat(forward.statusCode()).isEqualTo(200);
        assertThat(forward.body()).isEqualTo("target:/open");
        // 显式拒绝的目标 forward → NO_OTHER（不进入目标）。
        assertThat(get("/app/probe?to=/closed&op=forward").body()).isEqualTo("NO_OTHER:/closed");
    }
}
