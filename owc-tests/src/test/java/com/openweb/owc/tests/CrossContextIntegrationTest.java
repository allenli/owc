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
 * 跨 Context 派发（OWC-DESIGN-017，2026-12-25）：{@code ServletContext.getContext(path)} +
 * 跨 Context {@code RequestDispatcher} forward/include（目标 Context 需显式 opt-in）。
 */
class CrossContextIntegrationTest {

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

    private static String webXml(String who, boolean crossContextParam, boolean attrListener, boolean markFilter) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>cc</servlet-name>
                    <servlet-class>owctest.web.CrossContextServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>cc</servlet-name><url-pattern>/probe</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>cc</servlet-name><url-pattern>/call</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>cc</servlet-name><url-pattern>/target</url-pattern></servlet-mapping>
                  <context-param><param-name>who</param-name><param-value>%s</param-value></context-param>
                """.formatted(who));
        // Servlet 6.0 / TCK：跨 Context 默认允许；测试用显式 false opt-out 覆盖「拒绝」分支。
        sb.append("  <context-param><param-name>owc.crossContext</param-name><param-value>")
                .append(crossContextParam ? "true" : "false")
                .append("</param-value></context-param>\n");
        if (attrListener) {
            sb.append("  <listener><listener-class>owctest.web.CrossContextAttrListener</listener-class></listener>\n");
        }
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
        Path base = tempDir.resolve("base-cross");
        writeApp(base, "ctxa", webXml("ctxa", false, false, false));
        writeApp(base, "ctxb", webXml("ctxb", true, false, true));
        writeApp(base, "ctxc", webXml("ctxc", false, false, false));
        writeApp(base, "ctxd", webXml("ctxd", false, true, false));
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/ctxa/probe");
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

    // ------------------------------------------------------------------

    @Test
    void getContextResolvesSiblingContextsOnlyWhenTargetOptsIn() throws Exception {
        start();

        // ctxa 视角：ctxb（context-param 开启）与 ctxd（ServletContext 属性开启）可见；ctxc 未开启 → null
        HttpResponse<String> a = get("/ctxa/probe");
        assertThat(a.statusCode()).isEqualTo(200);
        assertThat(a.body())
                .contains("self=/ctxa\n")
                .contains("\nctxB=/ctxb\n")
                .contains("\nctxBSub=/ctxb\n")
                .contains("\nctxBTrail=/ctxb\n")
                .contains("\nctxA=/ctxa\n")
                .contains("\nctxC=null\n")
                .contains("\nctxD=/ctxd\n")
                .contains("\nctxNone=null\n")
                .contains("\nbadRel=null\n")
                .contains("\nbadNull=null\n")
                .contains("\nwhoB=ctxb\n")
                .contains("\nresB=true\n");

        // ctxc 视角：ctxb/ctxd 可见；ctxa（未 opt-in）不可见
        assertThat(get("/ctxc/probe").body())
                .contains("self=/ctxc\n")
                .contains("\nctxB=/ctxb\n")
                .contains("\nctxA=null\n")
                .contains("\nctxD=/ctxd\n")
                .contains("\nctxC=/ctxc\n");

        // ctxb 视角：ctxa 未 opt-in → null；自己 → 自己
        assertThat(get("/ctxb/probe").body())
                .contains("self=/ctxb\n")
                .contains("\nctxA=null\n")
                .contains("\nctxB=/ctxb\n");

        // ctxd 视角（由 listener 属性开启）
        assertThat(get("/ctxd/probe").body())
                .contains("self=/ctxd\n")
                .contains("\nctxA=null\n")
                .contains("\nctxB=/ctxb\n");
    }

    @Test
    void crossContextForwardRunsTargetContextAndSetsForwardAttributes() throws Exception {
        start();

        HttpResponse<String> f = get("/ctxa/call?op=forward");
        assertThat(f.statusCode()).isEqualTo(200);
        assertThat(f.headers().firstValue("x-target").orElse("")).isEqualTo("ctxb");
        assertThat(f.headers().firstValue("x-ctxb-filter").orElse("")).isEqualTo("yes"); // 目标 Context 的 Filter 链
        assertThat(f.body())
                .contains("who=ctxb\n")
                .contains("requestURI=/ctxb/target\n")
                .contains("contextPath=/ctxb\n")
                .contains("servletPath=/target\n")
                .contains("pathInfo=null\n")
                .contains("query=from=forward\n")
                .contains("dispatcherType=FORWARD\n")
                .contains("forwardURI=/ctxa/call\n")
                .contains("forwardContext=/ctxa\n")
                .contains("forwardServletPath=/call\n")
                .contains("includeURI=null\n")
                .contains("ownContextPath=/ctxb\n")
                .contains("ownWho=ctxb\n")
                .contains("ctxA=null\n");

        // ctxc → ctxb（ctxb 已 opt-in）也能跨 Context forward
        HttpResponse<String> fromC = get("/ctxc/call?op=forward");
        assertThat(fromC.statusCode()).isEqualTo(200);
        assertThat(fromC.headers().firstValue("x-target").orElse("")).isEqualTo("ctxb");
        assertThat(fromC.body())
                .contains("who=ctxb\n")
                .contains("requestURI=/ctxb/target\n")
                .contains("forwardURI=/ctxc/call\n")
                .contains("forwardContext=/ctxc\n");

        // ctxa → ctxd（ServletContext 属性 opt-in）可跨 Context forward
        HttpResponse<String> toD = get("/ctxa/call?op=forward&ctx=/ctxd");
        assertThat(toD.statusCode()).isEqualTo(200);
        assertThat(toD.headers().firstValue("x-target").orElse("")).isEqualTo("ctxd");
        assertThat(toD.body())
                .contains("who=ctxd\n")
                .contains("ownContextPath=/ctxd\n")
                .contains("forwardURI=/ctxa/call\n");
    }

    @Test
    void crossContextIncludeMergesOutputAndRestoresCallerState() throws Exception {
        start();

        HttpResponse<String> r = get("/ctxa/call?op=include");
        assertThat(r.statusCode()).isEqualTo(200);
        // Servlet 6.0 §8.3 / Tomcat ApplicationHttpResponse(included=true)：include 目标（含其 Filter）不得修改
        // 响应头 —— MarkFilter 的 X-CtxB-Filter 与目标 Servlet 的 X-Target 必须被忽略。
        assertThat(r.headers().firstValue("x-ctxb-filter")).isEmpty();
        assertThat(r.headers().firstValue("x-target")).isEmpty();
        assertThat(r.body())
                .contains("before|who=ctxb\n")
                // 目标 Context 的 Filter 链在 include 中确实执行（经请求属性回显；头写入被 §8.3 抑制）。
                .contains("filterRan=yes\n")
                // Servlet 6.0 §8.3：include 内 getRequestURI() 保持调用方原 URI；目标 URI 见 include.request_uri 属性。
                .contains("requestURI=/ctxa/call\n")
                .contains("contextPath=/ctxb\n")
                .contains("servletPath=/target\n")
                .contains("dispatcherType=INCLUDE\n")
                .contains("includeURI=/ctxb/target\n")
                .contains("includeContext=/ctxb\n")
                .contains("includeServletPath=/target\n")
                .contains("forwardURI=null\n")
                .contains("ownContextPath=/ctxb\n")
                .contains("|after;uri=/ctxa/call;ctx=/ctxa;disp=REQUEST;sc=/ctxa");
    }

    @Test
    void crossContextIsDeniedByDefaultAndRequiresOptIn() throws Exception {
        start();

        // ctxc 未 opt-in：ctxa 取不到它的 ServletContext → 无法跨 Context forward/include
        assertThat(get("/ctxa/call?op=forward&ctx=/ctxc").body()).isEqualTo("NO_OTHER:/ctxc");
        assertThat(get("/ctxa/call?op=include&ctx=/ctxc").body()).isEqualTo("NO_OTHER:/ctxc");

        // ctxa 未 opt-in：ctxb 也取不到 ctxa
        assertThat(get("/ctxb/call?op=forward&ctx=/ctxa").body()).isEqualTo("NO_OTHER:/ctxa");

        // 未 opt-in 的 Context 自身仍正常（可访问自己）
        assertThat(get("/ctxc/probe").statusCode()).isEqualTo(200);
    }
}
