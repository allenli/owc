package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.cli.CliMain;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspServlet;

/**
 * JSP P3 端到端测试：编译错误/运行期异常 → 服务端日志中的 JSP 源行号（客户端仍通用 500、不泄露源码/堆栈）；
 * {@code owc jspc} 预编译产物被运行期 {@link JspServlet} 直接加载（含 development 过期回退）；
 * {@link JspServlet#warmup()} 首请求前 TLD 预扫 + taglib 页面仍可运行。
 */
class JspP3IntegrationTest {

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

    private void writeWebapp(Map<String, String> files) throws IOException {
        webappRoot = tempDir.resolve("webapp");
        workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = webappRoot.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
    }

    private void start(JspServlet jsp) throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .webapp(ctx -> ctx.addServlet("jsp", jsp).addMapping("*.jsp"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final class LogCapture implements AutoCloseable {
        private final Logger logger;
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        LogCapture(Class<?> type) {
            this.logger = (Logger) LoggerFactory.getLogger(type);
            appender.start();
            logger.addAppender(appender);
        }

        List<String> messages() {
            List<String> out = new ArrayList<>();
            for (ILoggingEvent e : appender.list) {
                out.add(e.getFormattedMessage());
            }
            return out;
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    // ------------------------------------------------------------------

    @Test
    void compileAndRuntimeErrorsLogJspSourceLinesWithoutLeakingToClient() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("boom.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %>
                line2
                <%
                    int a = 1;
                    if (a == 1) {
                        throw new IllegalStateException("kaboom-secret-token");
                    }
                %>
                """);
        files.put("bad.jsp", "l1\nl2\nl3\n<% int x = ; %>\n");
        writeWebapp(files);
        JspServlet jsp = new JspServlet(webappRoot, workDir);
        start(jsp);

        try (LogCapture logs = new LogCapture(JspServlet.class)) {
            HttpResponse<String> compileError = get("/bad.jsp");
            assertThat(compileError.statusCode()).isEqualTo(500);
            assertThat(compileError.body()).doesNotContain("int x").doesNotContain("illegal start");
            assertThat(logs.messages())
                    .anyMatch(m -> m.contains("JSP compilation failed") && m.contains("/bad.jsp:4"));

            HttpResponse<String> runtimeError = get("/boom.jsp");
            assertThat(runtimeError.statusCode()).isEqualTo(500);
            // 安全边界：客户端只得到通用 500，不泄露异常消息/源码/堆栈
            assertThat(runtimeError.body())
                    .doesNotContain("kaboom-secret-token")
                    .doesNotContain("IllegalStateException")
                    .doesNotContain("int a = 1");
            assertThat(logs.messages())
                    .anyMatch(m -> m.contains("JSP runtime error") && m.contains("/boom.jsp:6"));
        }
        // 成功编译页面的行号映射可经 JspServlet 诊断接口取得（测试/诊断）
        assertThat(jsp.lineMap("/boom.jsp")).isNotNull();
    }

    @Test
    void jspcPrecompiledPageIsLoadedAtRuntimeAndStaleSourceFallsBackToCompile() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("hello.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>\nPRE:${1 + 2}\n");
        writeWebapp(files);

        ByteArrayOutputStream cliOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cliErr = new ByteArrayOutputStream();
        int code = CliMain.run(new String[] { "jspc", "--webapp", webappRoot.toString() },
                new PrintStream(cliOut, true, StandardCharsets.UTF_8),
                new PrintStream(cliErr, true, StandardCharsets.UTF_8));
        assertThat(code).as("jspc output=%s err=%s", cliOut, cliErr).isZero();
        Path manifest = webappRoot.resolve("WEB-INF/classes/META-INF/owc-jsp/manifest.properties");
        assertThat(manifest).isRegularFile();

        // 改写 JSP 但把 mtime 调早于清单 → development 模式视为未过期，直接用预编译产物
        Files.writeString(webappRoot.resolve("hello.jsp"), "CHANGED:${1 + 2}\n", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(webappRoot.resolve("hello.jsp"),
                FileTime.fromMillis(Files.getLastModifiedTime(manifest).toMillis() - 10_000L));

        JspServlet jsp = new JspServlet(webappRoot, workDir);
        start(jsp);

        HttpResponse<String> precompiled = get("/hello.jsp");
        assertThat(precompiled.statusCode()).isEqualTo(200);
        assertThat(precompiled.body().trim()).isEqualTo("PRE:3");
        assertThat(jsp.precompiledLoads()).isEqualTo(1);
        assertThat(jsp.lineMap("/hello.jsp")).isNotNull();

        // 源比清单新 → 回退现场编译（覆盖旧产物），不增加预编译加载计数
        Files.writeString(webappRoot.resolve("hello.jsp"), "NOW:${2 + 2}\n", StandardCharsets.UTF_8);
        HttpResponse<String> recompiled = get("/hello.jsp");
        assertThat(recompiled.statusCode()).isEqualTo(200);
        assertThat(recompiled.body().trim()).isEqualTo("NOW:4");
        assertThat(jsp.precompiledLoads()).isEqualTo(1);
    }

    @Test
    void warmupPreScansTldBeforeFirstRequestAndTaglibPageStillWorks() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/mytags.tld", """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version>
                  <short-name>mt</short-name>
                  <uri>/mytags</uri>
                  <tag>
                    <name>echo</name>
                    <tag-class>owctest.tags.TestTags$EchoTag</tag-class>
                    <body-content>scriptless</body-content>
                    <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                  </tag>
                </taglib>
                """);
        files.put("echo.jsp", "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %>"
                + "<mt:echo value=\"warm\"/>");
        writeWebapp(files);
        JspOptions options = JspOptions.builder().taglibEnabled(true).development(false).build();
        JspServlet jsp = new JspServlet(webappRoot, workDir, options);
        start(jsp);

        // 首请求之前：显式 warmup 预扫 TLD（此时 servlet 可能尚未 init，用 TCCL 预扫；首请求再绑定 webapp CL）
        jsp.warmup();
        assertThat(jsp.runtimeReady()).isTrue();
        assertThat(jsp.taglibRegistry()).isNotNull();
        assertThat(jsp.taglibRegistry().resolve("/mytags")).isNotNull();
        assertThat(jsp.cachedCount()).isZero();

        HttpResponse<String> res = get("/echo.jsp");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("warm");

        // warmup 幂等；之后请求正常、TLD 注册表仍可用
        jsp.warmup();
        assertThat(jsp.runtimeReady()).isTrue();
        assertThat(jsp.taglibRegistry()).isNotNull();
        assertThat(get("/echo.jsp").body()).isEqualTo("warm");
    }

    @Test
    void precompiledTaglibPageWorksAtRuntime() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/box.tag", "<b><jsp:doBody/></b>\n");
        files.put("tagpage.jsp", "<%@ taglib prefix=\"t\" tagdir=\"/WEB-INF/tags\" %>\n<t:box>IN</t:box>\n");
        writeWebapp(files);

        ByteArrayOutputStream cliOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cliErr = new ByteArrayOutputStream();
        int code = CliMain.run(new String[] { "jspc", "--webapp", webappRoot.toString() },
                new PrintStream(cliOut, true, StandardCharsets.UTF_8),
                new PrintStream(cliErr, true, StandardCharsets.UTF_8));
        assertThat(code).as("jspc output=%s err=%s", cliOut, cliErr).isZero();
        // 让源看起来不被 development 模式重编译：直接设一个很早的 mtime（早于清单）
        Path manifest = webappRoot.resolve("WEB-INF/classes/META-INF/owc-jsp/manifest.properties");
        Files.setLastModifiedTime(webappRoot.resolve("tagpage.jsp"),
                FileTime.fromMillis(Files.getLastModifiedTime(manifest).toMillis() - 10_000L));

        JspServlet jsp = new JspServlet(webappRoot, workDir,
                JspOptions.builder().taglibEnabled(true).development(true).build());
        start(jsp);
        HttpResponse<String> res = get("/tagpage.jsp");
        assertThat(res.statusCode()).as("body=%s", res.body()).isEqualTo(200);
        assertThat(res.body().trim()).isEqualTo("<b>IN</b>");
        assertThat(jsp.precompiledLoads()).isEqualTo(1);
    }
}
