package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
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
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.jsp.JspServlet;
import com.openweb.owc.servlet.ApplicationContextImpl;
import jakarta.servlet.ServletRegistration;

/**
 * Phase 6：JSP 端到端测试（自研翻译器 + JDK javac 编译 + JspServlet + 缓存 + EL 子集）。
 */
class JspIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path webappRoot;
    private Path workDir;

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

    private void start(Map<String, String> files) throws Exception {
        webappRoot = tempDir.resolve("webapp");
        workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot);
        for (Map.Entry<String, String> entry : files.entrySet()) {
            Path file = webappRoot.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
        }
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .context(ctx -> ctx.addWelcomeFile("index.jsp"))
                .webapp(ctx -> {
                    JspServlet jsp = new JspServlet(webappRoot, workDir);
                    ctx.addServlet("jsp", jsp).addMapping("*.jsp");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void rendersTemplateTextScriptletsExpressionsAndEl() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("hello.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" import="java.util.*" %>
                <%! private int count = 0; %>
                <%
                    count++;
                    String who = request.getParameter("who");
                    if (who == null) { who = "world"; }
                    request.setAttribute("greeting", "Hi " + who);
                    response.setHeader("X-From-Jsp", "ok");
                %>
                Hello, <%= who %>! count=<%= count %>|el=${greeting}|sum=${1 + 2}|param=${param.who}|empty=${empty param.missing}
                """);
        start(files);

        HttpResponse<String> res = get("/hello.jsp?who=bob");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
        assertThat(res.headers().firstValue("X-From-Jsp").orElse("")).isEqualTo("ok");
        assertThat(res.body())
                .contains("Hello, bob!")
                .contains("count=1")
                .contains("el=Hi bob")
                .contains("sum=3")
                .contains("param=bob")
                .contains("empty=true");

        // 同一编译后 Servlet 实例复用：实例字段 count 递增（不重新编译）
        HttpResponse<String> res2 = get("/hello.jsp?who=carol");
        assertThat(res2.body()).contains("Hello, carol!").contains("count=2");
    }

    @Test
    void welcomeFileSessionScopeAndImplicitObjects() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("index.jsp", "WELCOME ${1 + 2}");
        files.put("session.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %>
                <% session.setAttribute("user", "alice"); %>S=${sessionScope.user}|U=${user}|P=${param.p}|Q=${param.q == '7' ? 'seven' : 'other'}
                """);
        start(files);

        HttpResponse<String> welcome = get("/");
        assertThat(welcome.statusCode()).isEqualTo(200);
        assertThat(welcome.body()).isEqualTo("WELCOME 3");

        HttpResponse<String> session = get("/session.jsp?p=5&q=7");
        assertThat(session.statusCode()).isEqualTo(200);
        assertThat(session.body().trim()).isEqualTo("S=alice|U=alice|P=5|Q=seven");
        assertThat(session.headers().allValues("Set-Cookie")).anyMatch(c -> c.contains("JSESSIONID"));
    }

    @Test
    void includeDirectiveErrorsAndNotFound() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("include.jsp", "A<%@ include file=\"frag.jspf\" %>B");
        files.put("frag.jspf", "FRAG(${param.x})");
        files.put("err.jsp", "<% if (true) { throw new RuntimeException(\"boom\"); } %>");
        files.put("bad.jsp", "<% int x = ; %>");
        start(files);

        HttpResponse<String> included = get("/include.jsp?x=9");
        assertThat(included.statusCode()).isEqualTo(200);
        assertThat(included.body()).isEqualTo("AFRAG(9)B");

        HttpResponse<String> runtimeError = get("/err.jsp");
        assertThat(runtimeError.statusCode()).isEqualTo(500);

        HttpResponse<String> compileError = get("/bad.jsp");
        assertThat(compileError.statusCode()).isEqualTo(500);

        HttpResponse<String> missing = get("/missing.jsp");
        assertThat(missing.statusCode()).isEqualTo(404);
    }

    @Test
    void developmentModeRecompilesWhenSourceChanges() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("page.jsp", "v1:${1 + 1}");
        start(files);

        assertThat(get("/page.jsp").body()).isEqualTo("v1:2");

        Thread.sleep(50);
        Files.writeString(webappRoot.resolve("page.jsp"), "v2:${2 + 3}", StandardCharsets.UTF_8);
        assertThat(get("/page.jsp").body()).isEqualTo("v2:5");
    }

    // ------------------------------------------------------------------
    // 2026-12-26：Servlet 6.0 ServletContext.addJspFile（清最后一个 PLANNED 标注）
    // ------------------------------------------------------------------

    @Test
    void addJspFileRegistersJspServletThatAlwaysServesTheConfiguredFile() throws Exception {
        webappRoot = tempDir.resolve("webapp");
        workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot.resolve("custom"));
        Files.writeString(webappRoot.resolve("custom/greeting.jsp"), "HELLO-ADDJSP ${1 + 2}", StandardCharsets.UTF_8);
        AtomicReference<ServletRegistration.Dynamic> regRef = new AtomicReference<>();
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .webapp(ctx -> {
                    // HostDeployer 在真实部署时注入工厂；这里用同一 JspServlet 配置模拟（固定 JSP）
                    ctx.setJspServletFactory(jspFile -> new JspServlet(webappRoot, workDir).jspFile(jspFile));
                    ServletRegistration.Dynamic reg = ctx.addJspFile("custom-jsp", "/custom/greeting.jsp");
                    regRef.set(reg);
                    reg.addMapping("/custom-greeting");
                    // 同名重复注册 → null（与 addServlet 一致）
                    assertThat(ctx.addJspFile("custom-jsp", "/other.jsp")).isNull();
                    // 无工厂的 context → IllegalStateException；jspFile 非 "/" 开头 → IllegalArgumentException
                    ApplicationContextImpl noFactory = new ApplicationContextImpl("/no-jsp");
                    assertThatThrownBy(() -> noFactory.addJspFile("x", "/a.jsp"))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("JSP servlet is not available");
                    assertThatThrownBy(() -> ctx.addJspFile("y", "no-slash.jsp"))
                            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("jspFile must start with '/'");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        assertThat(regRef.get().getInitParameter("jspFile")).isEqualTo("/custom/greeting.jsp");
        // 映射 /custom-greeting → 无论请求路径是什么，固定渲染 /custom/greeting.jsp
        HttpResponse<String> r = get("/custom-greeting");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("HELLO-ADDJSP 3");
        // 该 context 未注册 *.jsp 映射 → 直接访问 JSP 源路径 404（addJspFile 的映射才是入口）
        assertThat(get("/custom/greeting.jsp").statusCode()).isEqualTo(404);
    }
}
