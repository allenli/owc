package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.classloader.LeakDetector;
import com.openweb.owc.classloader.WebappClassLoader;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployException;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;
import com.openweb.owc.deployer.HostDeployer;

/**
 * Phase 5 验收：应用部署（WAR/目录、web.xml、注解、web-fragment、SCI、隔离、热部署、回滚、泄漏）。
 *
 * <p>测试在运行时用 JDK 编译器编译 Servlet 并打成 WAR/JAR，全程经真实 HTTP 验证。</p>
 */
class DeploymentIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path baseDir;
    private Path appBase;

    // ------------------------------------------------------------------
    // 基础设施
    // ------------------------------------------------------------------

    private Path appBaseDir() throws IOException {
        baseDir = tempDir.resolve("base");
        appBase = baseDir.resolve("apps");
        Files.createDirectories(appBase);
        return appBase;
    }

    private OwcServer startServer(DeployerConfig config) throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase);
        if (config != null) {
            builder.deployerConfig(config);
        }
        server = builder.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        return server;
    }

    private DeployerConfig fastConfig() {
        return DeployerConfig.builder().scanIntervalMs(100).build();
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

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitState(HostDeployer deployer, String contextPath, DeploymentState expected,
                                   long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        DeploymentStatus last = null;
        while (System.currentTimeMillis() < deadline) {
            last = deployer.status(contextPath);
            if (last != null && last.state() == expected) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for state " + expected + " on [" + contextPath + "], last=" + last);
    }

    private String awaitBody(String path, String expected, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String last = null;
        int lastStatus = -1;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> res = get(path);
            last = res.body();
            lastStatus = res.statusCode();
            if (res.statusCode() == 200 && expected.equals(res.body())) {
                return res.body();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for body [" + expected + "] at " + path
                + ", last status=" + lastStatus + " body=" + last);
    }

    // ------------------------------------------------------------------
    // 运行时编译 / 打包辅助
    // ------------------------------------------------------------------

    private Path compile(String key, Map<String, String> sources) throws Exception {
        Path srcDir = tempDir.resolve("src").resolve(key);
        Path outDir = tempDir.resolve("classes").resolve(key);
        Files.createDirectories(outDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler not available");
        }
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(outDir.toString());
        args.add("-classpath");
        args.add(System.getProperty("java.class.path"));
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = srcDir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            args.add(file.toString());
        }
        int rc = compiler.run(null, null, null, args.toArray(new String[0]));
        assertThat(rc).as("javac exit code for " + key).isZero();
        return outDir;
    }

    private static void put(ZipOutputStream out, String name, byte[] bytes) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(bytes);
        out.closeEntry();
    }

    private Path buildWar(Path warFile, Path classesDir, String webXml, Path libJar, String serviceContent)
            throws IOException {
        Files.createDirectories(warFile.getParent());
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(warFile))) {
            if (classesDir != null && Files.isDirectory(classesDir)) {
                try (var stream = Files.walk(classesDir)) {
                    for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                        String entry = "WEB-INF/classes/"
                                + classesDir.relativize(file).toString().replace('\\', '/');
                        put(out, entry, Files.readAllBytes(file));
                    }
                }
            }
            if (webXml != null) {
                put(out, "WEB-INF/web.xml", webXml.getBytes(StandardCharsets.UTF_8));
            }
            if (libJar != null) {
                put(out, "WEB-INF/lib/" + libJar.getFileName(), Files.readAllBytes(libJar));
            }
            if (serviceContent != null) {
                // ServletContainerInitializer 的 ServiceLoader 文件位于 classpath（WEB-INF/classes 或 WEB-INF/lib jar）
                put(out, "WEB-INF/classes/META-INF/services/jakarta.servlet.ServletContainerInitializer",
                        serviceContent.getBytes(StandardCharsets.UTF_8));
            }
        }
        return warFile;
    }

    private Path buildJar(Path jarFile, Path classesDir, String fragmentXml) throws IOException {
        Files.createDirectories(jarFile.getParent());
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jarFile))) {
            try (var stream = Files.walk(classesDir)) {
                for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                    put(out, classesDir.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file));
                }
            }
            if (fragmentXml != null) {
                put(out, "META-INF/web-fragment.xml", fragmentXml.getBytes(StandardCharsets.UTF_8));
            }
        }
        return jarFile;
    }

    private void copyTree(Path from, Path to) throws IOException {
        try (var stream = Files.walk(from)) {
            for (Path source : stream.toList()) {
                Path target = to.resolve(from.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private void buildExploded(Path appDir, Path classesDir, String webXml) throws IOException {
        copyTree(classesDir, appDir.resolve("WEB-INF").resolve("classes"));
        if (webXml != null) {
            Path webInf = appDir.resolve("WEB-INF");
            Files.createDirectories(webInf);
            Files.writeString(webInf.resolve("web.xml"), webXml, StandardCharsets.UTF_8);
        }
    }

    private static String plainServletSource(String pkg, String cls, String text) {
        return "package " + pkg + ";\n"
                + "import java.io.IOException;\n"
                + "import jakarta.servlet.http.HttpServlet;\n"
                + "import jakarta.servlet.http.HttpServletRequest;\n"
                + "import jakarta.servlet.http.HttpServletResponse;\n"
                + "public class " + cls + " extends HttpServlet {\n"
                + "    @Override\n"
                + "    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {\n"
                + "        resp.setContentType(\"text/plain;charset=UTF-8\");\n"
                + "        resp.getWriter().write(\"" + text + "\");\n"
                + "    }\n"
                + "}\n";
    }

    private static String mappingWebXml(String servletName, String className, String pattern) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<web-app xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"6.0\">\n"
                + "  <servlet><servlet-name>" + servletName + "</servlet-name>"
                + "<servlet-class>" + className + "</servlet-class></servlet>\n"
                + "  <servlet-mapping><servlet-name>" + servletName + "</servlet-name>"
                + "<url-pattern>" + pattern + "</url-pattern></servlet-mapping>\n"
                + "</web-app>\n";
    }

    private static final String HELLO_SRC = """
            package demo;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class HelloServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("Hello from WAR:" + getServletConfig().getInitParameter("who"));
                }
            }
            """;

    private static final String HELLO_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet>
                <servlet-name>hello</servlet-name>
                <servlet-class>demo.HelloServlet</servlet-class>
                <init-param><param-name>who</param-name><param-value>OWC</param-value></init-param>
              </servlet>
              <servlet-mapping><servlet-name>hello</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
            </web-app>
            """;

    // ------------------------------------------------------------------
    // 1. WAR 部署端到端 + 卸载 + 重新部署 + reload
    // ------------------------------------------------------------------

    @Test
    void warDeploymentEndToEnd() throws Exception {
        Path appBase = appBaseDir();
        Path classes = compile("hello", Map.of("demo/HelloServlet.java", HELLO_SRC));
        Path war = buildWar(appBase.resolve("hello-app.war"), classes, HELLO_WEB_XML, null, null);

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/hello-app").state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> res = get("/hello-app/hello");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("Hello from WAR:OWC");

        // servlet 类确由 WebappClassLoader 加载
        WebappClassLoader cl = (WebappClassLoader) deployer.classLoader("/hello-app");
        assertThat(cl).isNotNull();
        assertThat(cl.webappRoot()).isEqualTo(baseDir.resolve("work").resolve("deploy").resolve("deployed").resolve("hello-app"));
        Class<?> servletClass = cl.loadClass("demo.HelloServlet");
        assertThat(cl.isLoadedByWebapp(servletClass)).isTrue();

        // 卸载
        deployer.undeploy("/hello-app");
        assertThat(deployer.status("/hello-app").state()).isEqualTo(DeploymentState.UNDEPLOYED);
        assertThat(get("/hello-app/hello").statusCode()).isEqualTo(404);
        assertThat(server.servletContainer().context("/hello-app")).isNull();

        // 通过 API 重新部署
        DeploymentStatus redeployed = deployer.deploy(war);
        assertThat(redeployed.state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/hello-app/hello").body()).isEqualTo("Hello from WAR:OWC");

        // reload：替换制品内容并 reload（内容长度不同，保证 stamp 变化）
        Path classesV2 = compile("hello-v2", Map.of("demo/HelloServlet.java", HELLO_SRC.replace("Hello from WAR:", "Hello v2:")));
        Path warV2 = buildWar(tempDir.resolve("hello-v2.war"), classesV2, HELLO_WEB_XML, null, null);
        Files.copy(warV2, war, StandardCopyOption.REPLACE_EXISTING);
        deployer.reload("/hello-app");
        assertThat(deployer.status("/hello-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/hello-app/hello").body()).isEqualTo("Hello v2:OWC");
    }

    // ------------------------------------------------------------------
    // 2. 目录部署 + 注解扫描（@WebServlet/@WebFilter/@WebListener）
    // ------------------------------------------------------------------

    @Test
    void directoryDeploymentWithAnnotations() throws Exception {
        Path appBase = appBaseDir();
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("anno/AnnoServlet.java", """
                package anno;
                import java.io.IOException;
                import jakarta.servlet.annotation.WebInitParam;
                import jakarta.servlet.annotation.WebServlet;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                @WebServlet(name = "anno", urlPatterns = {"/anno", "/anno/*"},
                        initParams = @WebInitParam(name = "k", value = "v"), loadOnStartup = 1)
                public class AnnoServlet extends HttpServlet {
                    @Override
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("anno;param=" + getServletConfig().getInitParameter("k")
                                + ";pathInfo=" + req.getPathInfo()
                                + ";ctx=" + getServletContext().getAttribute("anno.ctx"));
                    }
                }
                """);
        sources.put("anno/AnnoFilter.java", """
                package anno;
                import java.io.IOException;
                import jakarta.servlet.Filter;
                import jakarta.servlet.FilterChain;
                import jakarta.servlet.ServletException;
                import jakarta.servlet.ServletRequest;
                import jakarta.servlet.ServletResponse;
                import jakarta.servlet.annotation.WebFilter;
                import jakarta.servlet.http.HttpServletResponse;
                @WebFilter("/*")
                public class AnnoFilter implements Filter {
                    @Override
                    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                            throws IOException, ServletException {
                        ((HttpServletResponse) response).setHeader("X-Anno-Filter", "yes");
                        chain.doFilter(request, response);
                    }
                }
                """);
        sources.put("anno/AnnoListener.java", """
                package anno;
                import jakarta.servlet.ServletContextEvent;
                import jakarta.servlet.ServletContextListener;
                import jakarta.servlet.annotation.WebListener;
                @WebListener
                public class AnnoListener implements ServletContextListener {
                    @Override
                    public void contextInitialized(ServletContextEvent event) {
                        event.getServletContext().setAttribute("anno.ctx", "from-listener");
                    }
                }
                """);
        Path classes = compile("anno", sources);
        buildExploded(appBase.resolve("anno-app"), classes, null);

        startServer(fastConfig());
        assertThat(server.deployer().status("/anno-app").state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> res = get("/anno-app/anno");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("param=v").contains("ctx=from-listener").contains("pathInfo=null");
        assertThat(res.headers().firstValue("x-anno-filter")).contains("yes");

        HttpResponse<String> deep = get("/anno-app/anno/deep/path");
        assertThat(deep.body()).contains("pathInfo=/deep/path");
    }

    // ------------------------------------------------------------------
    // 3. web.xml 完整能力：filter/listener/init-param/error-page/welcome/session-timeout
    // ------------------------------------------------------------------

    @Test
    void webXmlDeclarativeFeatures() throws Exception {
        Path appBase = appBaseDir();
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("full/FullServlet.java", """
                package full;
                import java.io.IOException;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                public class FullServlet extends HttpServlet {
                    @Override
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("param=" + getServletConfig().getInitParameter("g")
                                + ";ctx=" + getServletContext().getInitParameter("app.name")
                                + ";attr=" + getServletContext().getAttribute("boot")
                                + ";timeout=" + getServletContext().getSessionTimeout()
                                + ";path=" + req.getServletPath());
                    }
                }
                """);
        sources.put("full/FullFilter.java", """
                package full;
                import java.io.IOException;
                import jakarta.servlet.Filter;
                import jakarta.servlet.FilterChain;
                import jakarta.servlet.FilterConfig;
                import jakarta.servlet.ServletException;
                import jakarta.servlet.ServletRequest;
                import jakarta.servlet.ServletResponse;
                import jakarta.servlet.http.HttpServletResponse;
                public class FullFilter implements Filter {
                    private String tag;
                    @Override
                    public void init(FilterConfig config) {
                        tag = config.getInitParameter("tag");
                    }
                    @Override
                    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                            throws IOException, ServletException {
                        ((HttpServletResponse) response).setHeader("X-Full-Filter", tag);
                        chain.doFilter(request, response);
                    }
                }
                """);
        sources.put("full/FullListener.java", """
                package full;
                import jakarta.servlet.ServletContextEvent;
                import jakarta.servlet.ServletContextListener;
                public class FullListener implements ServletContextListener {
                    @Override
                    public void contextInitialized(ServletContextEvent event) {
                        event.getServletContext().setAttribute("boot", "yes");
                    }
                }
                """);
        sources.put("full/FullErrorServlet.java", """
                package full;
                import java.io.IOException;
                import jakarta.servlet.RequestDispatcher;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                public class FullErrorServlet extends HttpServlet {
                    @Override
                    protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("err:" + req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)
                                + ";uri=" + req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI));
                    }
                }
                """);
        Path classes = compile("full", sources);

        String webXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <display-name>Full WebXml App</display-name>
                  <context-param><param-name>app.name</param-name><param-value>Demo</param-value></context-param>
                  <listener><listener-class>full.FullListener</listener-class></listener>
                  <filter>
                    <filter-name>full</filter-name>
                    <filter-class>full.FullFilter</filter-class>
                    <init-param><param-name>tag</param-name><param-value>filtered</param-value></init-param>
                  </filter>
                  <filter-mapping><filter-name>full</filter-name><url-pattern>/*</url-pattern></filter-mapping>
                  <servlet>
                    <servlet-name>full</servlet-name>
                    <servlet-class>full.FullServlet</servlet-class>
                    <init-param><param-name>g</param-name><param-value>G1</param-value></init-param>
                    <load-on-startup>1</load-on-startup>
                  </servlet>
                  <servlet-mapping><servlet-name>full</servlet-name><url-pattern>/full</url-pattern></servlet-mapping>
                  <servlet>
                    <servlet-name>err</servlet-name>
                    <servlet-class>full.FullErrorServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>err</servlet-name><url-pattern>/err</url-pattern></servlet-mapping>
                  <welcome-file-list><welcome-file>full</welcome-file></welcome-file-list>
                  <error-page><error-code>404</error-code><location>/err</location></error-page>
                  <session-config><session-timeout>1</session-timeout></session-config>
                </web-app>
                """;
        buildWar(appBase.resolve("full-app.war"), classes, webXml, null, null);

        startServer(fastConfig());
        assertThat(server.deployer().status("/full-app").state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> res = get("/full-app/full");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("param=G1").contains("ctx=Demo").contains("attr=yes")
                .contains("timeout=1").contains("path=/full");
        assertThat(res.headers().firstValue("x-full-filter")).contains("filtered");

        // 欢迎文件（web.xml 声明 full）
        HttpResponse<String> welcome = get("/full-app/");
        assertThat(welcome.statusCode()).isEqualTo(200);
        assertThat(welcome.body()).contains("param=G1");

        // 错误页（404 → /err）
        HttpResponse<String> err = get("/full-app/missing");
        assertThat(err.statusCode()).isEqualTo(404);
        assertThat(err.body()).contains("err:404").contains("/full-app/missing");
    }

    // ------------------------------------------------------------------
    // 4. web-fragment 合并（jar 内 META-INF/web-fragment.xml）
    // ------------------------------------------------------------------

    @Test
    void webFragmentMergedFromLibJar() throws Exception {
        Path appBase = appBaseDir();
        Path fragClasses = compile("frag", Map.of(
                "frag/FragServlet.java", plainServletSource("frag", "FragServlet", "from-fragment")));

        String fragmentXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-fragment xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <display-name>Fragment</display-name>
                  <servlet>
                    <servlet-name>frag</servlet-name>
                    <servlet-class>frag.FragServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>frag</servlet-name><url-pattern>/frag</url-pattern></servlet-mapping>
                </web-fragment>
                """;
        Path fragmentJar = buildJar(tempDir.resolve("frag-lib.jar"), fragClasses, fragmentXml);
        String mainWebXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <display-name>Fragment Host App</display-name>
                </web-app>
                """;
        buildWar(appBase.resolve("frag-app.war"), null, mainWebXml, fragmentJar, null);

        startServer(fastConfig());
        assertThat(server.deployer().status("/frag-app").state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> res = get("/frag-app/frag");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("from-fragment");
    }

    @Test
    void metadataCompleteTrueSkipsWebFragmentsAndAnnotations() throws Exception {
        Path appBase = appBaseDir();
        Path fragClasses = compile("frag-mc", Map.of(
                "frag/FragServlet.java", plainServletSource("frag", "FragServlet", "from-fragment")));
        String fragmentXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-fragment xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>frag</servlet-name>
                    <servlet-class>frag.FragServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>frag</servlet-name><url-pattern>/frag</url-pattern></servlet-mapping>
                </web-fragment>
                """;
        Path fragmentJar = buildJar(tempDir.resolve("frag-mc.jar"), fragClasses, fragmentXml);

        Path hostClasses = compile("meta-host", Map.of(
                "demo/HostServlet.java", plainServletSource("demo", "HostServlet", "meta-hello"),
                "demo/AnnotatedServlet.java", """
                        package demo;
                        import java.io.IOException;
                        import jakarta.servlet.annotation.WebServlet;
                        import jakarta.servlet.http.HttpServlet;
                        import jakarta.servlet.http.HttpServletRequest;
                        import jakarta.servlet.http.HttpServletResponse;
                        @WebServlet("/annotated")
                        public class AnnotatedServlet extends HttpServlet {
                            @Override
                            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                                resp.setContentType("text/plain;charset=UTF-8");
                                resp.getWriter().write("annotated");
                            }
                        }
                        """));

        String metaTrueWebXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0" metadata-complete="true">
                  <servlet><servlet-name>host</servlet-name><servlet-class>demo.HostServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>host</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
                </web-app>
                """;
        String metaFalseWebXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>host</servlet-name><servlet-class>demo.HostServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>host</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
                </web-app>
                """;
        buildWar(appBase.resolve("meta-true-app.war"), hostClasses, metaTrueWebXml, fragmentJar, null);
        buildWar(appBase.resolve("meta-false-app.war"), hostClasses, metaFalseWebXml, fragmentJar, null);

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/meta-true-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(deployer.status("/meta-false-app").state()).isEqualTo(DeploymentState.RUNNING);

        // metadata-complete="true"（主 web.xml）→ 不合并 web-fragment、不做注解扫描（Servlet 6.0 §15.5.1）
        assertThat(get("/meta-true-app/hello").statusCode()).isEqualTo(200);
        assertThat(get("/meta-true-app/hello").body()).isEqualTo("meta-hello");
        assertThat(get("/meta-true-app/frag").statusCode()).isEqualTo(404);
        assertThat(get("/meta-true-app/annotated").statusCode()).isEqualTo(404);

        // 对照：未设置 metadata-complete → fragment 合并 + 注解扫描照常生效
        assertThat(get("/meta-false-app/frag").statusCode()).isEqualTo(200);
        assertThat(get("/meta-false-app/frag").body()).isEqualTo("from-fragment");
        assertThat(get("/meta-false-app/annotated").statusCode()).isEqualTo(200);
        assertThat(get("/meta-false-app/annotated").body()).isEqualTo("annotated");
    }

    @Test
    void listenerContextInitializedRunsBeforeFilterInit() throws Exception {
        // Servlet 6.0 生命周期顺序：ServletContextListener.contextInitialized → Filter.init → load-on-startup Servlet。
        // 真实应用（Spring ContextLoaderListener 建立 ApplicationContext；Struts 的 StrutsPrepareAndExecuteFilter.init
        // 使用它）依赖该顺序；OWC 原先在 init 阶段就 filter.init（早于 contextInitialized）→ NPE。
        Path appBase = appBaseDir();
        Path classes = compile("order", Map.of(
                "order/InitOrder.java", """
                        package order;
                        public class InitOrder {
                            public static final java.util.List<String> EVENTS = new java.util.ArrayList<>();
                        }
                        """,
                "order/OrderListener.java", """
                        package order;
                        import jakarta.servlet.ServletContextEvent;
                        import jakarta.servlet.ServletContextListener;
                        public class OrderListener implements ServletContextListener {
                            @Override
                            public void contextInitialized(ServletContextEvent event) {
                                InitOrder.EVENTS.add("listener:contextInitialized");
                            }
                        }
                        """,
                "order/OrderFilter.java", """
                        package order;
                        import java.io.IOException;
                        import jakarta.servlet.Filter;
                        import jakarta.servlet.FilterChain;
                        import jakarta.servlet.FilterConfig;
                        import jakarta.servlet.ServletException;
                        import jakarta.servlet.ServletRequest;
                        import jakarta.servlet.ServletResponse;
                        public class OrderFilter implements Filter {
                            @Override
                            public void init(FilterConfig config) throws ServletException {
                                InitOrder.EVENTS.add("filter:init");
                                if (!InitOrder.EVENTS.contains("listener:contextInitialized")) {
                                    throw new ServletException("filter init before listener contextInitialized");
                                }
                            }
                            @Override
                            public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                                    throws IOException, ServletException {
                                chain.doFilter(request, response);
                            }
                        }
                        """,
                "order/OrderServlet.java", """
                        package order;
                        import java.io.IOException;
                        import jakarta.servlet.http.HttpServlet;
                        import jakarta.servlet.http.HttpServletRequest;
                        import jakarta.servlet.http.HttpServletResponse;
                        public class OrderServlet extends HttpServlet {
                            @Override
                            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                                resp.setContentType("text/plain;charset=UTF-8");
                                resp.getWriter().write(String.join(",", InitOrder.EVENTS));
                            }
                        }
                        """));
        String webXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <listener><listener-class>order.OrderListener</listener-class></listener>
                  <filter><filter-name>order</filter-name><filter-class>order.OrderFilter</filter-class></filter>
                  <filter-mapping><filter-name>order</filter-name><url-pattern>/*</url-pattern></filter-mapping>
                  <servlet><servlet-name>order</servlet-name><servlet-class>order.OrderServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>order</servlet-name><url-pattern>/order</url-pattern></servlet-mapping>
                </web-app>
                """;
        buildWar(appBase.resolve("order-app.war"), classes, webXml, null, null);

        startServer(fastConfig());
        assertThat(server.deployer().status("/order-app").state()).isEqualTo(DeploymentState.RUNNING);
        HttpResponse<String> res = get("/order-app/order");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("listener:contextInitialized,filter:init");
    }

    // ------------------------------------------------------------------
    // 5. 应用间类加载隔离（同名类 FQN 两个应用返回不同结果）
    // ------------------------------------------------------------------

    @Test
    void applicationClassLoaderIsolation() throws Exception {
        Path appBase = appBaseDir();
        Path classesA = compile("who-a", Map.of(
                "demo/WhoServlet.java", plainServletSource("demo", "WhoServlet", "A")));
        Path classesB = compile("who-b", Map.of(
                "demo/WhoServlet.java", plainServletSource("demo", "WhoServlet", "B")));
        String webXml = mappingWebXml("who", "demo.WhoServlet", "/who");
        buildWar(appBase.resolve("a-app.war"), classesA, webXml, null, null);
        buildWar(appBase.resolve("b-app.war"), classesB, webXml, null, null);

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/a-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(deployer.status("/b-app").state()).isEqualTo(DeploymentState.RUNNING);

        assertThat(get("/a-app/who").body()).isEqualTo("A");
        assertThat(get("/b-app/who").body()).isEqualTo("B");

        ClassLoader clA = deployer.classLoader("/a-app");
        ClassLoader clB = deployer.classLoader("/b-app");
        assertThat(clA).isNotSameAs(clB);
        Class<?> classA = clA.loadClass("demo.WhoServlet");
        Class<?> classB = clB.loadClass("demo.WhoServlet");
        assertThat(classA).isNotSameAs(classB);
        assertThat(classA.getClassLoader()).isSameAs(clA);
        assertThat(classB.getClassLoader()).isSameAs(clB);
    }

    // ------------------------------------------------------------------
    // 6. 部署失败回滚（清理无残留 + 服务器保持健康 + 修复后可重新部署）
    // ------------------------------------------------------------------

    @Test
    void failedDeploymentRollsBackAndServerStaysHealthy() throws Exception {
        Path appBase = appBaseDir();
        Path goodClasses = compile("good", Map.of("demo/HelloServlet.java", HELLO_SRC));
        buildWar(appBase.resolve("good-app.war"), goodClasses, HELLO_WEB_XML, null, null);

        // 坏制品：web.xml 声明的 servlet 类不存在
        Path brokenClasses = compile("broken", Map.of("demo/Other.java", plainServletSource("demo", "Other", "x")));
        String brokenXml = mappingWebXml("missing", "demo.NotThereServlet", "/broken");
        Path brokenWar = appBase.resolve("broken-app.war");
        buildWar(brokenWar, brokenClasses, brokenXml, null, null);

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();

        // 好应用正常，坏应用 FAILED，且无残留上下文
        assertThat(deployer.status("/good-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/good-app/hello").body()).isEqualTo("Hello from WAR:OWC");

        DeploymentStatus failed = deployer.status("/broken-app");
        assertThat(failed).isNotNull();
        assertThat(failed.state()).isEqualTo(DeploymentState.FAILED);
        assertThat(failed.message()).isNotBlank();
        assertThat(server.servletContainer().context("/broken-app")).isNull();
        assertThat(get("/broken-app/broken").statusCode()).isEqualTo(404);
        assertThat(get("/good-app/hello").statusCode()).isEqualTo(200);

        // 修复坏制品后重新部署成功
        Path fixedClasses = compile("fixed", Map.of(
                "demo/FixedServlet.java", plainServletSource("demo", "FixedServlet", "fixed-ok")));
        String fixedXml = mappingWebXml("fixed", "demo.FixedServlet", "/broken");
        buildWar(brokenWar, fixedClasses, fixedXml, null, null);
        deployer.deploy(brokenWar);
        assertThat(deployer.status("/broken-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/broken-app/broken").body()).isEqualTo("fixed-ok");
    }

    // ------------------------------------------------------------------
    // 7. 安全：Zip Slip WAR / XXE web.xml 被部署器拒绝
    // ------------------------------------------------------------------

    @Test
    void zipSlipWarIsRejected() throws Exception {
        Path appBase = appBaseDir();
        Path evil = appBase.resolve("evil-app.war");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(evil))) {
            put(out, "WEB-INF/web.xml", "<web-app/>".getBytes(StandardCharsets.UTF_8));
            put(out, "../evil.txt", "pwned".getBytes(StandardCharsets.UTF_8));
        }

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();

        assertThatThrownBy(() -> deployer.deploy(evil))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("path traversal");
        assertThat(deployer.status("/evil-app").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(server.servletContainer().context("/evil-app")).isNull();
        assertThat(baseDir.resolve("evil.txt")).doesNotExist();
        assertThat(appBase.resolve("evil.txt")).doesNotExist();
        assertThat(get("/evil-app/anything").statusCode()).isEqualTo(404);
    }

    @Test
    void xxeInWebXmlIsRejected() throws Exception {
        Path appBase = appBaseDir();
        Path classes = compile("xxe", Map.of("demo/X.java", plainServletSource("demo", "X", "x")));
        String secret = tempDir.resolve("secret.txt").toAbsolutePath().toString();
        String xxeXml = "<?xml version=\"1.0\"?>\n"
                + "<!DOCTYPE web-app [<!ENTITY xxe SYSTEM \"file://" + secret + "\">]>\n"
                + "<web-app><display-name>&xxe;</display-name>"
                + "<servlet><servlet-name>x</servlet-name><servlet-class>demo.X</servlet-class></servlet>"
                + "<servlet-mapping><servlet-name>x</servlet-name><url-pattern>/x</url-pattern></servlet-mapping>"
                + "</web-app>";
        buildWar(appBase.resolve("xxe-app.war"), classes, xxeXml, null, null);

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();
        DeploymentStatus status = deployer.status("/xxe-app");
        assertThat(status).isNotNull();
        assertThat(status.state()).isEqualTo(DeploymentState.FAILED);
        assertThat(status.message()).containsIgnoringCase("web.xml");
        assertThat(server.servletContainer().context("/xxe-app")).isNull();
    }

    // ------------------------------------------------------------------
    // 8. 热部署：新增 → 部署，变更 → 重载，删除 → 卸载
    // ------------------------------------------------------------------

    @Test
    void hotDeployRedeployAndUndeploy() throws Exception {
        Path appBase = appBaseDir();
        Path hotClasses1 = compile("hot1", Map.of(
                "demo/HotServlet.java", plainServletSource("demo", "HotServlet", "version-one")));
        Path hotClasses2 = compile("hot2", Map.of(
                "demo/HotServlet.java", plainServletSource("demo", "HotServlet", "version-two-content")));
        String hotXml = mappingWebXml("hot", "demo.HotServlet", "/hot");
        Path warV1 = buildWar(tempDir.resolve("hot-v1.war"), hotClasses1, hotXml, null, null);
        Path warV2 = buildWar(tempDir.resolve("hot-v2.war"), hotClasses2, hotXml, null, null);

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.statuses()).isEmpty();

        // 新增 WAR → 自动部署
        Files.copy(warV1, appBase.resolve("hot-app.war"));
        awaitState(deployer, "/hot-app", DeploymentState.RUNNING, 8000);
        assertThat(get("/hot-app/hot").body()).isEqualTo("version-one");

        // 替换 WAR（内容长度不同 → stamp 变化）→ 自动重载
        Files.copy(warV2, appBase.resolve("hot-app.war"), StandardCopyOption.REPLACE_EXISTING);
        awaitBody("/hot-app/hot", "version-two-content", 8000);

        // 删除 WAR → 自动卸载
        Files.delete(appBase.resolve("hot-app.war"));
        awaitState(deployer, "/hot-app", DeploymentState.UNDEPLOYED, 8000);
        assertThat(get("/hot-app/hot").statusCode()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // 9. root WAR（ROOT.war → 根上下文 ""）
    // ------------------------------------------------------------------

    @Test
    void rootWarDeploysAtRootContext() throws Exception {
        Path appBase = appBaseDir();
        Path classes = compile("rootapp", Map.of(
                "demo/RootServlet.java", plainServletSource("demo", "RootServlet", "root-app")));
        String rootXml = mappingWebXml("root", "demo.RootServlet", "/root-hello");
        buildWar(appBase.resolve("ROOT.war"), classes, rootXml, null, null);

        startServer(fastConfig());
        assertThat(server.deployer().status("").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/root-hello").body()).isEqualTo("root-app");
    }

    // ------------------------------------------------------------------
    // 10. SCI + @HandlesTypes
    // ------------------------------------------------------------------

    @Test
    void servletContainerInitializerWithHandlesTypes() throws Exception {
        Path appBase = appBaseDir();
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sci/MyMarker.java", "package sci; public interface MyMarker { }\n");
        sources.put("sci/MarkerImpl.java", "package sci; public class MarkerImpl implements MyMarker { }\n");
        sources.put("sci/SciServlet.java", """
                package sci;
                import java.io.IOException;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                public class SciServlet extends HttpServlet {
                    @Override
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("sci;handled=" + getServletContext().getAttribute("sci.handled"));
                    }
                }
                """);
        sources.put("sci/DemoInitializer.java", """
                package sci;
                import java.util.Set;
                import jakarta.servlet.ServletContainerInitializer;
                import jakarta.servlet.ServletContext;
                import jakarta.servlet.annotation.HandlesTypes;
                @HandlesTypes(MyMarker.class)
                public class DemoInitializer implements ServletContainerInitializer {
                    @Override
                    public void onStartup(Set<Class<?>> handled, ServletContext ctx) {
                        StringBuilder sb = new StringBuilder();
                        if (handled != null) {
                            for (Class<?> c : handled) {
                                sb.append(c.getSimpleName()).append(",");
                            }
                        }
                        ctx.setAttribute("sci.handled", sb.toString());
                        try {
                            ctx.addServlet("sci-servlet", SciServlet.class).addMapping("/sci");
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                }
                """);
        Path classes = compile("sci", sources);
        buildWar(appBase.resolve("sci-app.war"), classes, null, null, "sci.DemoInitializer\n");

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/sci-app").state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> res = get("/sci-app/sci");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("sci;handled=MarkerImpl,");
    }

    @Test
    void sciRegisteredSlashMappingWinsOverAutoRegisteredDefaultServlet() throws Exception {
        // 回归（2026-12-25）：默认静态资源 Servlet（Auto-registered owc-default，映射 "/"）必须在 SCI 之后兜底注册。
        // 否则 Spring Boot 的 SpringBootServletInitializer 在 SCI 期间动态注册的 DispatcherServlet("/") 被压住 → 404。
        Path appBase = appBaseDir();
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sciroot/SciRootServlet.java", """
                package sciroot;
                import java.io.IOException;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                public class SciRootServlet extends HttpServlet {
                    @Override
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("sci-root:" + req.getRequestURI());
                    }
                }
                """);
        sources.put("sciroot/SlashInitializer.java", """
                package sciroot;
                import java.util.Set;
                import jakarta.servlet.ServletContainerInitializer;
                import jakarta.servlet.ServletContext;
                public class SlashInitializer implements ServletContainerInitializer {
                    @Override
                    public void onStartup(Set<Class<?>> handled, ServletContext ctx) {
                        try {
                            ctx.addServlet("sci-root", SciRootServlet.class).addMapping("/");
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                }
                """);
        Path classes = compile("sciroot", sources);
        buildWar(appBase.resolve("sci-root.war"), classes, null, null, "sciroot.SlashInitializer\n");

        startServer(fastConfig());
        assertThat(server.deployer().status("/sci-root").state()).isEqualTo(DeploymentState.RUNNING);
        HttpResponse<String> res = get("/sci-root/anything");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("sci-root:/sci-root/anything");
    }

    // ------------------------------------------------------------------
    // 11. 卸载释放 WebappClassLoader（泄漏验证）
    // ------------------------------------------------------------------

    @Test
    void sciDiscoveryIsLimitedToWebappClassPath() throws Exception {
        Path appBase = appBaseDir();
        Path classes = compile("scilimit", Map.of("demo/HelloServlet.java", HELLO_SRC));
        buildWar(appBase.resolve("hello-app.war"), classes, HELLO_WEB_XML, null, null);

        startServer(fastConfig());
        assertThat(server.deployer().status("/hello-app").state()).isEqualTo(DeploymentState.RUNNING);

        // 容器 classpath（父加载器）上的 SCI（logback 的 LogbackServletContextListener）不得被注册到应用上下文
        List<?> listeners = server.servletContainer().context("/hello-app").servletContext().listeners();
        assertThat(listeners).noneMatch(l -> l.getClass().getName().contains("LogbackServletContextListener"));

        // 卸载后日志系统仍然可用（logback LoggerContext 未被应用卸载误停）
        server.deployer().undeploy("/hello-app");
        ch.qos.logback.classic.LoggerContext loggerContext =
                (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        assertThat(loggerContext.isStarted()).isTrue();
    }

    // ------------------------------------------------------------------
    // 12. 卸载释放 WebappClassLoader（泄漏验证）
    // ------------------------------------------------------------------

    @Test
    void explicitUndeployIsNotUndoneByScanUntilArtifactChanges() throws Exception {
        Path appBase = appBaseDir();
        Path classes = compile("suppress-v1", Map.of("demo/HelloServlet.java", HELLO_SRC));
        Path war = buildWar(appBase.resolve("sup-app.war"), classes, HELLO_WEB_XML, null, null);

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/sup-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/sup-app/hello").body()).isEqualTo("Hello from WAR:OWC");

        // 显式 undeploy：制品仍在 appBase 中，但不应被扫描线程立刻自动重部署
        deployer.undeploy("/sup-app");
        assertThat(deployer.status("/sup-app").state()).isEqualTo(DeploymentState.UNDEPLOYED);
        Thread.sleep(500);
        assertThat(deployer.status("/sup-app").state()).isEqualTo(DeploymentState.UNDEPLOYED);
        assertThat(server.servletContainer().context("/sup-app")).isNull();
        assertThat(get("/sup-app/hello").statusCode()).isEqualTo(404);

        // 制品变化（新内容）→ 解除抑制并重新自动部署
        Path classesV2 = compile("suppress-v2", Map.of(
                "demo/HelloServlet.java", HELLO_SRC.replace("Hello from WAR:", "Back again:")));
        Path warV2 = buildWar(tempDir.resolve("sup-v2.war"), classesV2, HELLO_WEB_XML, null, null);
        Files.copy(warV2, war, StandardCopyOption.REPLACE_EXISTING);
        awaitState(deployer, "/sup-app", DeploymentState.RUNNING, 8000);
        assertThat(get("/sup-app/hello").body()).isEqualTo("Back again:OWC");
    }

    @Test
    void unloadingReleasesWebappClassLoader() throws Exception {
        Path appBase = appBaseDir();
        Path classes = compile("leak", Map.of("demo/HelloServlet.java", HELLO_SRC));
        Path war = buildWar(appBase.resolve("leak-app.war"), classes, HELLO_WEB_XML, null, null);

        startServer(fastConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/leak-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/leak-app/hello").statusCode()).isEqualTo(200);

        WeakReference<ClassLoader> reference = new WeakReference<>(deployer.classLoader("/leak-app"));
        assertThat(reference.get()).isNotNull();

        deployer.undeploy("/leak-app");
        assertThat(LeakDetector.isGarbageCollected(reference, 8000))
                .as("WebappClassLoader should be GC-able after undeploy")
                .isTrue();

        // 多轮部署 → 卸载 → 回收，验证无累积泄漏
        for (int i = 0; i < 3; i++) {
            deployer.deploy(war);
            assertThat(deployer.status("/leak-app").state()).isEqualTo(DeploymentState.RUNNING);
            assertThat(get("/leak-app/hello").body()).isEqualTo("Hello from WAR:OWC");
            WeakReference<ClassLoader> roundRef = new WeakReference<>(deployer.classLoader("/leak-app"));
            deployer.undeploy("/leak-app");
            assertThat(LeakDetector.isGarbageCollected(roundRef, 8000))
                    .as("round " + i + ": WebappClassLoader should be collected")
                    .isTrue();
        }
        assertThat(server.servletContainer().contexts()).isEmpty();
    }

    // ------------------------------------------------------------------
    // 2026-12-26：Servlet 6.0 addJspFile（部署级：SCI 调用 → HostDeployer 工厂）
    // ------------------------------------------------------------------

    @Test
    void sciAddJspFileServesFixedJspThroughDeployerFactory() throws Exception {
        Path appBase = appBaseDir();
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("addjsp/AddJspInitializer.java", """
                package addjsp;
                import java.util.Set;
                import jakarta.servlet.ServletContainerInitializer;
                import jakarta.servlet.ServletContext;
                public class AddJspInitializer implements ServletContainerInitializer {
                    @Override
                    public void onStartup(Set<Class<?>> c, ServletContext ctx) {
                        ctx.addJspFile("fixed-jsp", "/fixed/page.jsp").addMapping("/fixed-jsp");
                    }
                }
                """);
        Path classes = compile("addjsp", sources);
        Path appDir = appBase.resolve("addjsp-app");
        buildExploded(appDir, classes, null);
        Files.createDirectories(appDir.resolve("fixed"));
        Files.writeString(appDir.resolve("fixed/page.jsp"), "ADDJSP-DEPLOY ${2 * 3}", StandardCharsets.UTF_8);
        Path services = appDir.resolve("WEB-INF/classes/META-INF/services");
        Files.createDirectories(services);
        Files.writeString(services.resolve("jakarta.servlet.ServletContainerInitializer"),
                "addjsp.AddJspInitializer\n", StandardCharsets.UTF_8);

        startServer(fastConfig());
        assertThat(server.deployer().status("/addjsp-app").state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> res = get("/addjsp-app/fixed-jsp");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("ADDJSP-DEPLOY 6");
    }
}
