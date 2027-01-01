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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * ServletContext 资源 API（getRealPath / getResource / getResourceAsStream / getResourcePaths）
 * 与「部署期 JSP 自动注册」（HostDeployer：webapp 含 .jsp 时自动注册 JspServlet → *.jsp）。
 *
 * <p>演示 WAR 应用（servlet/jsp/struts2/springmvc/springboot）依赖这些容器能力。</p>
 */
class ResourceJspAutoDeployIntegrationTest {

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

    private OwcServer start(boolean jspAutoRegister) throws Exception {
        Path baseDir = tempDir.resolve("base");
        Path appBase = baseDir.resolve("apps");
        Path app = appBase.resolve("resapp");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.createDirectories(app.resolve("static"));
        Files.writeString(app.resolve("static/data.txt"), "static-resource-content", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("index.jsp"), """
                <%@ page contentType="text/plain;charset=UTF-8" %>
                JSP-AUTO: <%= 2 + 3 %> el=${param.who}
                """, StandardCharsets.UTF_8);
        Files.writeString(app.resolve("WEB-INF/web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>res</servlet-name><servlet-class>res.ResServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>res</servlet-name><url-pattern>/res</url-pattern></servlet-mapping>
                </web-app>
                """, StandardCharsets.UTF_8);

        // 运行时编译测试 Servlet（javac）→ WEB-INF/classes
        Path srcDir = tempDir.resolve("src");
        Path srcFile = srcDir.resolve("res/ResServlet.java");
        Files.createDirectories(srcFile.getParent());
        Files.writeString(srcFile, RES_SERVLET_SRC, StandardCharsets.UTF_8);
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

        DeployerConfig cfg = DeployerConfig.builder()
                .scanIntervalMs(100)
                .jspAutoRegister(jspAutoRegister)
                .build();
        server = OwcServerBuilder.create()
                .baseDir(baseDir)
                .port(0)
                .deploy(appBase)
                .deployerConfig(cfg)
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        return server;
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void servletContextResourceApisAreBackedByWebappDocBase() throws Exception {
        start(true);

        HttpResponse<String> res = get("/resapp/res");
        assertThat(res.statusCode()).isEqualTo(200);
        String body = res.body();

        // getRealPath("/") → webapp 根；getRealPath(文件) → 真实文件路径
        assertThat(body).contains("realPathRoot=");
        assertThat(body).containsPattern("realPathRoot=.*[/\\\\]apps[/\\\\]resapp");
        // Tomcat 语义：getRealPath("/") 以 "/" 结尾时返回带系统分隔符的路径（应用常用 getRealPath("/") + "system/..." 拼接）
        assertThat(body).containsPattern("realPathRoot=.*[/\\\\]apps[/\\\\]resapp[/\\\\]");
        assertThat(body).containsPattern("realPathFile=.*[/\\\\]static[/\\\\]data\\.txt");
        assertThat(body).containsPattern("realPathMissing=.*[/\\\\]nope\\.txt");
        // 越界路径（../）必须被拒绝
        assertThat(body).contains("realPathTraversal=null");

        // getResource / getResourceAsStream 可读 WEB-INF 外的静态资源；不存在 → null；越界 → null
        assertThat(body).contains("resourceUrl=true");
        assertThat(body).contains("resourceMissing=true");
        assertThat(body).contains("resourceStream=static-resource-content");
        assertThat(body).contains("resourceStreamMissing=true");
        assertThat(body).contains("resourceStreamTraversal=true");

        // getResourcePaths：目录前缀 + 子项（目录带 /）
        assertThat(body).contains("resourcePathsStatic=[/static/data.txt]");
        assertThat(body).contains("/WEB-INF/");
        assertThat(body).contains("/index.jsp");
        assertThat(body).contains("/static/");
    }

    @Test
    void deployedWebappGetsJspServletAutoRegistered() throws Exception {
        start(true);

        // 直接访问 .jsp
        HttpResponse<String> direct = get("/resapp/index.jsp?who=bob");
        assertThat(direct.statusCode()).isEqualTo(200);
        assertThat(direct.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
        assertThat(direct.body()).contains("JSP-AUTO: 5 el=bob");

        // 目录请求 → 默认 welcome-file index.jsp
        HttpResponse<String> welcome = get("/resapp/?who=carol");
        assertThat(welcome.statusCode()).isEqualTo(200);
        assertThat(welcome.body()).contains("JSP-AUTO: 5 el=carol");
    }

    @Test
    void jspAutoRegistrationCanBeDisabled() throws Exception {
        start(false);

        HttpResponse<String> res = get("/resapp/index.jsp");
        assertThat(res.statusCode()).isEqualTo(404);
        // 非 JSP 的 Servlet 仍正常
        assertThat(get("/resapp/res").statusCode()).isEqualTo(200);
    }

    /** 测试用 ResServlet：把 ServletContext 资源 API 的结果以 key=value 文本返回。 */
    private static final String RES_SERVLET_SRC = """
            package res;
            import java.io.IOException;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import java.util.Set;
            import java.util.TreeSet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class ResServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    var ctx = getServletContext();
                    resp.setContentType("text/plain;charset=UTF-8");
                    StringBuilder b = new StringBuilder();
                    b.append("realPathRoot=").append(ctx.getRealPath("/")).append("\\n");
                    b.append("realPathFile=").append(ctx.getRealPath("/static/data.txt")).append("\\n");
                    b.append("realPathMissing=").append(ctx.getRealPath("/nope.txt")).append("\\n");
                    b.append("realPathTraversal=").append(ctx.getRealPath("/../secret.txt")).append("\\n");
                    var url = ctx.getResource("/static/data.txt");
                    b.append("resourceUrl=").append(url != null && url.toString().endsWith("/static/data.txt")).append("\\n");
                    b.append("resourceMissing=").append(ctx.getResource("/nope.txt") == null).append("\\n");
                    try (InputStream in = ctx.getResourceAsStream("/static/data.txt")) {
                        b.append("resourceStream=").append(in == null ? "NULL" : new String(in.readAllBytes(), StandardCharsets.UTF_8)).append("\\n");
                    }
                    b.append("resourceStreamMissing=").append(ctx.getResourceAsStream("/nope.txt") == null).append("\\n");
                    b.append("resourceStreamTraversal=").append(ctx.getResourceAsStream("/../secret.txt") == null).append("\\n");
                    Set<String> paths = ctx.getResourcePaths("/");
                    b.append("resourcePaths=").append(paths == null ? "NULL" : new TreeSet<>(paths)).append("\\n");
                    Set<String> staticPaths = ctx.getResourcePaths("/static/");
                    b.append("resourcePathsStatic=").append(staticPaths == null ? "NULL" : new TreeSet<>(staticPaths)).append("\\n");
                    resp.getWriter().write(b.toString());
                }
            }
            """;
}
