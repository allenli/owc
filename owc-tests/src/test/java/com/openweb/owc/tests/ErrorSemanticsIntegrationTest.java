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
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * 错误/重定向响应语义（浏览器访问体验相关，2026-12-24 Safari 实测暴露）：
 * <ul>
 *   <li> {@code setHeader(name, null)} 移除该头（Spring DispatcherServlet 处理异常时会这样清 Content-Type / Content-Disposition；
 *        若存成字符串 "null" → {@code Content-Disposition: null} → Safari 把错误页当文件下载）；</li>
 *   <li> {@code sendError} 响应必须带 Content-Type（先 setContentType 再 committed）；</li>
 *   <li> {@code /ctx}（无尾斜杠）→ 302 {@code /ctx/}（否则页面相对链接丢掉 context 前缀）；</li>
 *   <li> 未匹配任何 context 的 404 也带 Content-Type。</li>
 * </ul>
 */
class ErrorSemanticsIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    @BeforeEach
    void setUp() throws Exception {
        Path baseDir = tempDir.resolve("base");
        Path appBase = baseDir.resolve("apps");
        Path app = appBase.resolve("err-app");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("index.jsp"), """
                <%@ page contentType="text/html;charset=UTF-8" %>
                INDEX-OK
                """, StandardCharsets.UTF_8);
        Files.writeString(app.resolve("WEB-INF/web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>err</servlet-name><servlet-class>err.ErrServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>err</servlet-name><url-pattern>/err</url-pattern></servlet-mapping>
                </web-app>
                """, StandardCharsets.UTF_8);

        Path srcDir = tempDir.resolve("src");
        Path srcFile = srcDir.resolve("err/ErrServlet.java");
        Files.createDirectories(srcFile.getParent());
        Files.writeString(srcFile, ERR_SERVLET_SRC, StandardCharsets.UTF_8);
        Path classes = tempDir.resolve("classes");
        Files.createDirectories(classes);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("JDK compiler").isNotNull();
        List<String> args = List.of("-d", classes.toString(), "-classpath",
                System.getProperty("java.class.path"), srcFile.toString());
        assertThat(compiler.run(null, null, null, args.toArray(new String[0]))).isZero();
        Path targetClasses = app.resolve("WEB-INF/classes");
        try (Stream<Path> stream = Files.walk(classes)) {
            for (Path f : stream.filter(Files::isRegularFile).toList()) {
                Path target = targetClasses.resolve(classes.relativize(f).toString());
                Files.createDirectories(target.getParent());
                Files.copy(f, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }

        server = OwcServerBuilder.create()
                .baseDir(baseDir)
                .port(0)
                .deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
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

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void contextPathWithoutTrailingSlashRedirects() throws Exception {
        HttpResponse<String> res = get("/err-app");
        assertThat(res.statusCode()).isEqualTo(302);
        assertThat(res.headers().firstValue("Location").orElse("")).isEqualTo("/err-app/");

        // 带 query 时保留
        HttpResponse<String> resQ = get("/err-app?x=1");
        assertThat(resQ.statusCode()).isEqualTo(302);
        assertThat(resQ.headers().firstValue("Location").orElse("")).isEqualTo("/err-app/?x=1");

        // 重定向后 /err-app/（welcome-file index.jsp）正常
        HttpResponse<String> index = get("/err-app/");
        assertThat(index.statusCode()).isEqualTo(200);
        assertThat(index.body()).contains("INDEX-OK");
    }

    @Test
    void setHeaderWithNullRemovesHeaderInsteadOfLiteralNull() throws Exception {
        HttpResponse<String> res = get("/err-app/err?mode=nullheaders");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("headers-null-ok");
        assertThat(res.headers().firstValue("Content-Disposition")).isEmpty();
        assertThat(res.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
        assertThat(res.headers().map().values()).noneMatch(v -> v.contains("null"));
    }

    @Test
    void sendErrorSetsContentTypeAndNoNullHeaders() throws Exception {
        HttpResponse<String> res = get("/err-app/err?mode=senderror");
        assertThat(res.statusCode()).isEqualTo(404);
        // sendError(int) 与 sendError(int, String) 共用默认错误体 Content-Type（text/html），
        // 不再按 msg 有无分叉；错误页（自定义 error-page）仍由错误页自身设置 Content-Type。
        assertThat(res.headers().firstValue("Content-Type").orElse("")).startsWith("text/html");
        assertThat(res.headers().firstValue("Content-Disposition")).isEmpty();
        assertThat(res.body()).contains("404");
        assertThat(res.headers().map().values()).noneMatch(v -> v.contains("null"));
    }

    @Test
    void notFoundOutsideAnyContextStillHasContentType() throws Exception {
        HttpResponse<String> res = get("/no-such-app/whatever");
        assertThat(res.statusCode()).isEqualTo(404);
        assertThat(res.headers().firstValue("Content-Type").orElse("")).isNotBlank();
        assertThat(res.headers().firstValue("Content-Disposition")).isEmpty();
    }

    private static final String ERR_SERVLET_SRC = """
            package err;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class ErrServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    String mode = req.getParameter("mode");
                    if ("nullheaders".equals(mode)) {
                        // Spring DispatcherServlet.processHandlerException 的做法：用 null 清头
                        resp.setHeader("Content-Type", null);
                        resp.setHeader("Content-Disposition", null);
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("headers-null-ok");
                    } else if ("senderror".equals(mode)) {
                        resp.sendError(404);
                    } else {
                        resp.getWriter().write("default");
                    }
                }
            }
            """;
}
