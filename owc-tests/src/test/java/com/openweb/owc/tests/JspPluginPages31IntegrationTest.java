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
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspServlet;

/**
 * P1′D：{@code <jsp:plugin>}（及配套 {@code <jsp:params>}/{@code <jsp:fallback>}）在 Jakarta Pages 4.0
 * 已被移除——OWC 不做；翻译期报错文案需明确标注「removed in Jakarta Pages 4.0」。
 * 客户端仍只得到通用 500（不泄露源码/错误详情），文案只进服务端日志/异常消息。
 */
class JspPluginPages31IntegrationTest {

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

    private void start(Map<String, String> files) throws Exception {
        Path webappRoot = tempDir.resolve("webapp");
        Path workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot);
        for (Map.Entry<String, String> entry : files.entrySet()) {
            Path file = webappRoot.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
        }
        JspOptions options = JspOptions.builder().development(true).taglibEnabled(true).build();
        JspServlet jsp = new JspServlet(webappRoot, workDir, options);
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .context(ctx -> ctx.addWelcomeFile("index.jsp"))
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

    @Test
    void jspPluginSupportedInPages31AndRelatedActionsRequirePlugin() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("plugin.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %>before<jsp:plugin type="applet" code="PLUGIN-SECRET-TOKEN" codebase="/x"/>after
                """);
        files.put("params.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:params><jsp:param name="k" value="v"/></jsp:params>
                """);
        files.put("fallback.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:fallback>PLUGIN-SECRET-TOKEN</jsp:fallback>
                """);
        start(files);

        try (LogCapture logs = new LogCapture(JspServlet.class)) {
            // Jakarta Pages 3.1 仍包含 jsp:plugin（JSP.7.7；Pages 4.0 才移除）：合法 plugin 动作翻译通过，
            // 按 TCK validator 口径不输出 OBJECT/EMBED，也不回显源码/属性。
            HttpResponse<String> plugin = get("/plugin.jsp");
            assertThat(plugin.statusCode()).isEqualTo(200);
            assertThat(plugin.body()).isEqualTo("beforeafter\n")
                    .doesNotContain("PLUGIN-SECRET-TOKEN")
                    .doesNotContain("jsp:plugin")
                    .doesNotContain("Exception");
            assertThat(logs.messages()).noneMatch(m -> m.contains("JSP compilation failed")
                    && m.contains("/plugin.jsp"));

            // 配套动作仅允许出现在 jsp:plugin 内；独立使用 → 翻译期 500 且不泄漏源码
            for (String action : new String[] {"params", "fallback"}) {
                HttpResponse<String> res = get("/" + action + ".jsp");
                assertThat(res.statusCode()).as("/%s.jsp", action).isEqualTo(500);
                assertThat(res.body()).doesNotContain("PLUGIN-SECRET-TOKEN");
                assertThat(logs.messages())
                        .anyMatch(m -> m.contains("JSP compilation failed") && m.contains("/" + action + ".jsp")
                                && m.contains("<jsp:" + action + ">") && m.contains("only allowed inside <jsp:plugin>"));
            }
        }
    }
}
