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
 * 跨 Context {@code getNamedDispatcher}（P2-10）：同 Host 目标 Context 显式 opt-in
 * （{@code owc.crossContext=true}）后，源 Context 经
 * {@code getContext("/other").getNamedDispatcher(name)} 解析目标 Context 的命名 servlet，
 * {@code forward}/{@code include} 走目标 Context 的 servlet 与 Filter 链；未 opt-in 时
 * {@code getContext} 返回 null（既有拒绝语义）；同 Context 命名派发保持正常。
 */
class CrossContextNamedDispatchIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    private static String webXml(String who, boolean caller, boolean crossContextParam, boolean markFilter) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <context-param><param-name>who</param-name><param-value>%s</param-value></context-param>
                  <servlet>
                    <servlet-name>named-target</servlet-name>
                    <servlet-class>owctest.web.NamedDispatchTargetServlet</servlet-class>
                  </servlet>
                """.formatted(who));
        if (caller) {
            sb.append("""
                      <servlet>
                        <servlet-name>cc-caller</servlet-name>
                        <servlet-class>owctest.web.CrossContextNamedCallerServlet</servlet-class>
                      </servlet>
                      <servlet-mapping><servlet-name>cc-caller</servlet-name><url-pattern>/call</url-pattern></servlet-mapping>
                    """);
        }
        // Servlet 6.0 / TCK：跨 Context 默认允许；测试用显式 false opt-out 覆盖「拒绝」分支。
        sb.append("  <context-param><param-name>owc.crossContext</param-name><param-value>")
                .append(crossContextParam ? "true" : "false")
                .append("</param-value></context-param>\n");
        if (markFilter) {
            sb.append("""
                      <filter>
                        <filter-name>mark</filter-name>
                        <filter-class>owctest.web.MarkFilter</filter-class>
                      </filter>
                      <filter-mapping>
                        <filter-name>mark</filter-name>
                        <url-pattern>/*</url-pattern>
                        <dispatcher>REQUEST</dispatcher>
                        <dispatcher>FORWARD</dispatcher>
                        <dispatcher>INCLUDE</dispatcher>
                      </filter-mapping>
                    """);
        }
        sb.append("</web-app>\n");
        return sb.toString();
    }

    private void start() throws Exception {
        Path base = tempDir.resolve("base-cross-named");
        writeApp(base, "ctxa", webXml("ctxa", true, false, false));
        writeApp(base, "ctxb", webXml("ctxb", true, true, true));
        writeApp(base, "ctxc", webXml("ctxc", true, false, false));
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/ctxa/call?op=probe");
    }

    private static void writeApp(Path base, String name, String webXml) throws Exception {
        Path app = base.resolve("apps").resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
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

    @Test
    void crossContextNamedForwardResolvesTargetContextNamedServlet() throws Exception {
        start();

        HttpResponse<String> f = get("/ctxa/call?op=forward");
        assertThat(f.statusCode()).isEqualTo(200);
        assertThat(f.headers().firstValue("x-target").orElse("")).isEqualTo("ctxb");
        assertThat(f.headers().firstValue("x-ctxb-filter").orElse("")).isEqualTo("yes");
        assertThat(f.body())
                .contains("who=ctxb\n")
                .contains("servletName=named-target\n")
                // 命名派发不切换请求路径（沿用源请求的映射字段；与 Tomcat ApplicationDispatcher 一致）
                .contains("requestURI=/ctxa/call\n")
                .contains("contextPath=/ctxa\n")
                .contains("servletPath=/call\n")
                .contains("dispatcherType=FORWARD\n")
                // Servlet 6.0 §8.4：jakarta.servlet.forward.* 仅由路径型 forward 设置，命名 forward 不设置。
                .contains("forwardURI=null\n")
                .contains("forwardContext=null\n")
                .contains("forwardServletPath=null\n")
                .contains("includeURI=null\n")
                .contains("ownContextPath=/ctxb\n");

        // 目标命名 servlet 没有 URL 映射：只能按名字访问，直接请求路径 404（named dispatch 无 path 安全约束）
        assertThat(get("/ctxb/named-target").statusCode()).isEqualTo(404);
    }

    @Test
    void crossContextNamedIncludeMergesOutputAndRestoresCallerState() throws Exception {
        start();

        HttpResponse<String> r = get("/ctxa/call?op=include");
        assertThat(r.statusCode()).isEqualTo(200);
        // Servlet 6.0 §8.3 / Tomcat ApplicationHttpResponse(included=true)：include 目标（含其 Filter）不得修改
        // 响应头 —— 目标 Servlet 的 X-Target 与 MarkFilter 的 X-CtxB-Filter 必须被忽略。
        assertThat(r.headers().firstValue("x-target")).isEmpty();
        assertThat(r.headers().firstValue("x-ctxb-filter")).isEmpty();
        assertThat(r.body())
                .contains("before|who=ctxb\n")
                .contains("servletName=named-target\n")
                // 目标 Context 的 Filter 链在 include 中确实执行（经请求属性回显；头写入被 §8.3 抑制）。
                .contains("filterRan=yes\n")
                .contains("dispatcherType=INCLUDE\n")
                // Servlet 6.0 §8.3：jakarta.servlet.include.* 仅由路径型 include 设置，命名 include 不设置。
                .contains("includeURI=null\n")
                .contains("includeContext=null\n")
                .contains("includeServletPath=null\n")
                .contains("forwardURI=null\n")
                .contains("ownContextPath=/ctxb\n")
                .contains("|after;uri=/ctxa/call;ctx=/ctxa;disp=REQUEST;sc=/ctxa");
    }

    @Test
    void crossContextNamedDispatchRequiresTargetOptIn() throws Exception {
        start();

        // ctxc 未 opt-in → getContext 返回 null（既有拒绝语义；不会解析到其命名 servlet）
        assertThat(get("/ctxa/call?op=forward&ctx=/ctxc").body()).isEqualTo("NO_OTHER:/ctxc");
        assertThat(get("/ctxa/call?op=include&ctx=/ctxc").body()).isEqualTo("NO_OTHER:/ctxc");

        // ctxa 未 opt-in → ctxb 也取不到 ctxa
        assertThat(get("/ctxb/call?op=forward&ctx=/ctxa").body()).isEqualTo("NO_OTHER:/ctxa");
        assertThat(get("/ctxb/call?op=include&ctx=/ctxa").body()).isEqualTo("NO_OTHER:/ctxa");

        // 未 opt-in 的 Context 自身仍可同 Context 命名派发
        HttpResponse<String> self = get("/ctxc/call?op=forward&ctx=/ctxc");
        assertThat(self.statusCode()).isEqualTo(200);
        assertThat(self.body()).contains("who=ctxc\n").contains("dispatcherType=FORWARD\n");
    }

    @Test
    void sameContextNamedDispatchStillWorks() throws Exception {
        start();

        HttpResponse<String> f = get("/ctxa/call?op=forward&ctx=/ctxa");
        assertThat(f.statusCode()).isEqualTo(200);
        assertThat(f.headers().firstValue("x-target").orElse("")).isEqualTo("ctxa");
        // 同 Context 不经过 ctxb 的 Filter
        assertThat(f.headers().firstValue("x-ctxb-filter")).isEmpty();
        assertThat(f.body())
                .contains("who=ctxa\n")
                .contains("dispatcherType=FORWARD\n")
                .contains("forwardURI=null\n")
                .contains("ownContextPath=/ctxa\n");

        HttpResponse<String> inc = get("/ctxa/call?op=include&ctx=/ctxa");
        assertThat(inc.statusCode()).isEqualTo(200);
        assertThat(inc.body())
                .contains("before|who=ctxa\n")
                .contains("dispatcherType=INCLUDE\n")
                .contains("includeContext=null\n")
                .contains("|after;uri=/ctxa/call;ctx=/ctxa;disp=REQUEST;sc=/ctxa");
    }

    @Test
    void namedDispatcherReturnsNullForUnknownOrNullName() throws Exception {
        start();

        // 同 Context 与跨 Context（目标 opt-in）的解析语义一致：null 名/未注册名 → null
        assertThat(get("/ctxa/call?op=probe&ctx=/ctxa").body())
                .isEqualTo("nullName=true;missing=true;present=true");
        assertThat(get("/ctxa/call?op=probe&ctx=/ctxb").body())
                .isEqualTo("nullName=true;missing=true;present=true");
    }
}
