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
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;
import com.openweb.owc.deployer.HostDeployer;

/**
 * 目录（exploded）部署与热更新回归（2026-12-30）：
 *
 * <ul>
 *   <li>apps/ 内同名目录 + WAR：目录优先、无抖动；删除目录回退 WAR；目录回归重新接管；</li>
 *   <li>apps/ 外手工部署（显式 deploy(dir)）：autoDeploy=true 时保持运行并监控，源变更热重载、源删除自动卸载；
 *       显式 undeploy 不删除源目录；</li>
 *   <li>host.reloadable 开关：false 时 class/web.xml 变更不自动 reload（手工 reload 生效）；
 *       true 时仅 WEB-INF/classes、WEB-INF/lib、web.xml/web-fragment.xml 等 reload-sensitive 变更触发 Context reload；</li>
 *   <li>jsp.development=true：JSP 请求时热编译，且不再被目录扫描冗余整应用 reload；静态文件不触发 reload；</li>
 *   <li>autoDeploy=false + reloadable=true：启动扫描部署一次，之后仅监控已有目录变更（不发现新应用/删除应用）。</li>
 * </ul>
 */
class DirectoryDeploymentIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path baseDir;
    private Path appBase;

    private Path initBase() throws IOException {
        baseDir = tempDir.resolve("base");
        appBase = baseDir.resolve("apps");
        Files.createDirectories(appBase);
        return appBase;
    }

    private void startServer(DeployerConfig config) throws Exception {
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase)
                .deployerConfig(config).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private static DeployerConfig fastConfig(boolean autoDeploy, Boolean reloadable, boolean jspDevelopment) {
        DeployerConfig.Builder b = DeployerConfig.builder().scanIntervalMs(100).jspDevelopment(jspDevelopment)
                .autoDeploy(autoDeploy);
        if (reloadable != null) {
            b.reloadable(reloadable);
        }
        return b.build();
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

    private String awaitBody(String path, String expected, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int lastStatus = -1;
        String last = "";
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> res = get(path);
            lastStatus = res.statusCode();
            last = res.body() == null ? "" : res.body();
            if (lastStatus == 200 && last.contains(expected)) {
                return last;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for [" + expected + "] at " + path
                + " (lastStatus=" + lastStatus + ", lastBody=" + last + ")");
    }

    private void awaitState(HostDeployer deployer, String contextPath, DeploymentState expected, long timeoutMs)
            throws Exception {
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

    private long deployTime(String contextPath) {
        return server.deployer().status(contextPath).deployTime();
    }

    private static void writeExploded(Path dir, String indexHtml) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("index.html"), indexHtml, StandardCharsets.UTF_8);
    }

    private static void writeWar(Path war, String indexHtml) throws IOException {
        Files.createDirectories(war.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(war))) {
            putEntry(zip, "index.html", indexHtml);
            putEntry(zip, "WEB-INF/web.xml", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                      <display-name>collide-war</display-name>
                    </web-app>
                    """);
        }
    }

    private static void putEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static String verSource(String version) {
        return """
                package demo;
                import java.io.IOException;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                public class VerServlet extends HttpServlet {
                    @Override
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("%s|cfg=" + getServletContext().getInitParameter("cfg"));
                    }
                }
                """.formatted(version);
    }

    private static String verWebXml(String cfg) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <display-name>ver-app</display-name>
                  <context-param><param-name>cfg</param-name><param-value>%s</param-value></context-param>
                  <servlet><servlet-name>ver</servlet-name><servlet-class>demo.VerServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>ver</servlet-name><url-pattern>/ver</url-pattern></servlet-mapping>
                </web-app>
                """.formatted(cfg);
    }

    private void compileVer(Path webapp, String version) throws IOException {
        Path classes = webapp.resolve("WEB-INF").resolve("classes");
        Files.createDirectories(classes);
        Path src = tempDir.resolve("src").resolve("ver-" + System.nanoTime()).resolve("demo").resolve("VerServlet.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, verSource(version), StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler not available");
        }
        List<String> args = new ArrayList<>(List.of("-d", classes.toString(), "-classpath",
                System.getProperty("java.class.path"), src.toString()));
        int rc = compiler.run(null, null, null, args.toArray(new String[0]));
        assertThat(rc).as("javac exit code").isZero();
        // 让 class 文件的 mtime 明确前进，避免粗粒度时间戳误判（内容长度也已变化）。
        Files.setLastModifiedTime(classes.resolve("demo").resolve("VerServlet.class"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 1000));
    }

    private Path writeVerApp(String name) throws IOException {
        Path app = appBase.resolve(name);
        (app.resolve("WEB-INF")).toFile().mkdirs();
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), verWebXml("cfg-v1"), StandardCharsets.UTF_8);
        compileVer(app, "version-one");
        return app;
    }

    // ------------------------------------------------------------------
    // 1. 同名目录 + WAR：目录优先、无抖动、删除目录回退 WAR、目录回归
    // ------------------------------------------------------------------

    @Test
    void explodedDirectoryTakesPrecedenceOverSameNameWarWithoutRedeployThrash() throws Exception {
        Path appBase = initBase();
        Path dir = appBase.resolve("collide");
        writeExploded(dir, "dir-collide-v1");
        writeWar(appBase.resolve("collide.war"), "war-collide");
        startServer(fastConfig(true, null, false));
        HostDeployer deployer = server.deployer();

        awaitBody("/collide/", "dir-collide-v1", 5000);
        DeploymentStatus running = deployer.status("/collide");
        assertThat(running.state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(Path.of(running.sourcePath()).getFileName().toString())
                .as("exploded directory must take precedence over same-name WAR").isEqualTo("collide");

        // 4 个扫描周期内不应发生 reload/undeploy/deploy（否则 deployTime 会变化）
        long deployTime = running.deployTime();
        Thread.sleep(450);
        DeploymentStatus afterScans = deployer.status("/collide");
        assertThat(afterScans.state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(afterScans.deployTime())
                .as("no redeploy thrash while both apps/collide and apps/collide.war exist")
                .isEqualTo(deployTime);
        assertThat(get("/collide/").body()).contains("dir-collide-v1");

        // 删除目录 → 下一轮扫描回退到 WAR
        deleteRecursively(dir);
        awaitBody("/collide/", "war-collide", 5000);
        DeploymentStatus warRunning = deployer.status("/collide");
        assertThat(warRunning.state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(Path.of(warRunning.sourcePath()).getFileName().toString()).isEqualTo("collide.war");

        // 目录再次出现 → 目录重新接管，之后仍无抖动
        writeExploded(dir, "dir-collide-v2");
        awaitBody("/collide/", "dir-collide-v2", 5000);
        DeploymentStatus dirAgain = deployer.status("/collide");
        assertThat(Path.of(dirAgain.sourcePath()).getFileName().toString()).isEqualTo("collide");
        long dirAgainDeployTime = dirAgain.deployTime();
        Thread.sleep(450);
        assertThat(deployer.status("/collide").deployTime()).isEqualTo(dirAgainDeployTime);
        assertThat(deployer.status("/collide").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/collide/").body()).contains("dir-collide-v2");
    }

    // ------------------------------------------------------------------
    // 2. apps/ 外手工部署目录：保持运行、热重载、源删除自动卸载、显式 undeploy 不删源
    // ------------------------------------------------------------------

    @Test
    void externalDirectoryDeploymentIsWatchedAndNotAutoUndeployedByAppBaseScan() throws Exception {
        initBase();
        startServer(fastConfig(true, true, false));
        HostDeployer deployer = server.deployer();
        Path external = tempDir.resolve("external-app");
        writeExploded(external, "external-v1");

        DeploymentStatus deployed = deployer.deploy(external);
        assertThat(deployed.state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(deployed.contextPath()).isEqualTo("/external-app");
        awaitBody("/external-app/", "external-v1", 5000);

        // autoDeploy=true 多轮扫描后仍保持运行（不再被当作「源已移除」卸载）
        long deployTime = deployer.status("/external-app").deployTime();
        Thread.sleep(500);
        DeploymentStatus afterScans = deployer.status("/external-app");
        assertThat(afterScans.state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(afterScans.deployTime()).isEqualTo(deployTime);
        assertThat(get("/external-app/").statusCode()).isEqualTo(200);

        // 源目录内容变化 → 自动热重载（静态文件本身不触发 reload；这里修改 index.html 并手动 reload 验证？
        // 注意：静态文件按 cacheTtl 生效不触发 reload；用 WEB-INF/web.xml 这类 reload-sensitive 文件触发。
        Path webXml = external.resolve("WEB-INF").resolve("web.xml");
        Files.createDirectories(webXml.getParent());
        Files.writeString(webXml, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<web-app xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"6.0\"/>\n", StandardCharsets.UTF_8);
        long before = deployer.status("/external-app").deployTime();
        awaitCondition(() -> deployer.status("/external-app") != null
                && deployer.status("/external-app").deployTime() != before
                && deployer.status("/external-app").state() == DeploymentState.RUNNING, 5000,
                "external dir reload after WEB-INF/web.xml added");
        assertThat(get("/external-app/").body()).contains("external-v1");

        // 显式 undeploy：不删除 appBase 外的源目录
        deployer.undeploy("/external-app");
        assertThat(deployer.status("/external-app").state()).isEqualTo(DeploymentState.UNDEPLOYED);
        assertThat(Files.isRegularFile(external.resolve("index.html"))).isTrue();

        // 重新部署后删除源目录 → 扫描器自动卸载
        deployer.deploy(external);
        awaitBody("/external-app/", "external-v1", 5000);
        deleteRecursively(external);
        awaitState(deployer, "/external-app", DeploymentState.UNDEPLOYED, 5000);
        assertThat(get("/external-app/").statusCode()).isEqualTo(404);
    }

    private interface Condition {
        boolean test();
    }

    private static void awaitCondition(Condition condition, long timeoutMs, String message) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.test()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out: " + message);
    }

    // ------------------------------------------------------------------
    // 3. reloadable=false：autoDeploy 仍工作，但目录内容变更不自动 reload（手工 reload 生效）
    // ------------------------------------------------------------------

    @Test
    void reloadableFalseKeepsClassChangesUntilManualReload() throws Exception {
        initBase();
        Path app = writeVerApp("ver-app");
        startServer(fastConfig(true, false, false));
        HostDeployer deployer = server.deployer();

        awaitBody("/ver-app/ver", "version-one|cfg=cfg-v1", 5000);
        long before = deployTime("/ver-app");

        compileVer(app, "version-two-updated");
        Thread.sleep(500); // ≥4 个扫描周期
        assertThat(get("/ver-app/ver").body()).as("reloadable=false: class change must not auto reload")
                .isEqualTo("version-one|cfg=cfg-v1");
        assertThat(deployTime("/ver-app")).isEqualTo(before);

        deployer.reload("/ver-app");
        awaitBody("/ver-app/ver", "version-two-updated|cfg=cfg-v1", 5000);
        assertThat(deployTime("/ver-app")).isNotEqualTo(before);
    }

    // ------------------------------------------------------------------
    // 4. reloadable=true（autoDeploy=true）：class 与 web.xml 变更 → 自动 Context reload（无 OWC 重启）
    // ------------------------------------------------------------------

    @Test
    void reloadableTrueReloadsOnClassAndWebXmlChanges() throws Exception {
        initBase();
        Path app = writeVerApp("ver-app");
        startServer(fastConfig(true, true, false));
        HostDeployer deployer = server.deployer();

        awaitBody("/ver-app/ver", "version-one|cfg=cfg-v1", 5000);
        long t1 = deployTime("/ver-app");

        // WEB-INF/classes 变更 → reload
        compileVer(app, "version-two-updated");
        awaitBody("/ver-app/ver", "version-two-updated|cfg=cfg-v1", 5000);
        long t2 = deployTime("/ver-app");
        assertThat(t2).isNotEqualTo(t1);
        assertThat(deployer.status("/ver-app").state()).isEqualTo(DeploymentState.RUNNING);

        // WEB-INF/web.xml 变更 → reload（上下文参数变化生效）
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), verWebXml("cfg-v2-longer"), StandardCharsets.UTF_8);
        awaitBody("/ver-app/ver", "version-two-updated|cfg=cfg-v2-longer", 5000);
        assertThat(deployTime("/ver-app")).isNotEqualTo(t2);
        assertThat(deployer.status("/ver-app").state()).isEqualTo(DeploymentState.RUNNING);
    }

    // ------------------------------------------------------------------
    // 5. autoDeploy=false + reloadable=true：启动扫描部署一次；只监控已有目录，不发现新应用
    // ------------------------------------------------------------------

    @Test
    void reloadableTrueWorksWithAutoDeployFalseWithoutDiscoveringNewApps() throws Exception {
        initBase();
        Path app = writeVerApp("ver-app");
        startServer(fastConfig(false, true, false));
        HostDeployer deployer = server.deployer();

        awaitBody("/ver-app/ver", "version-one|cfg=cfg-v1", 5000);
        long before = deployTime("/ver-app");

        // 已有目录的 class 变更仍自动 reload
        compileVer(app, "version-two-updated");
        awaitBody("/ver-app/ver", "version-two-updated|cfg=cfg-v1", 5000);
        assertThat(deployTime("/ver-app")).isNotEqualTo(before);

        // autoDeploy=false：新出现的应用目录不自动发现/部署
        writeExploded(appBase.resolve("late-app"), "late-app-v1");
        Thread.sleep(500);
        assertThat(deployer.status("/late-app")).isNull();
        assertThat(get("/late-app/").statusCode()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // 6. jsp.development=true + autoDeploy=true：JSP 热编译且不触发整应用 reload；静态文件不触发 reload
    // ------------------------------------------------------------------

    @Test
    void jspDevelopmentHotRecompilesWithoutContextReloadAndStaticFilesDoNotTriggerReload() throws Exception {
        Path appBase = initBase();
        Path app = appBase.resolve("jsp-app");
        Files.createDirectories(app);
        Files.writeString(app.resolve("page.jsp"),
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>jsp-v1", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("index.html"), "static-v1", StandardCharsets.UTF_8);
        startServer(fastConfig(true, true, true));
        HostDeployer deployer = server.deployer();

        awaitBody("/jsp-app/page.jsp", "jsp-v1", 5000);
        assertThat(get("/jsp-app/index.html").body()).isEqualTo("static-v1");
        long deployTime = deployTime("/jsp-app");

        // JSP 修改：请求时热编译（1s 级），且等待多个扫描周期后仍不触发整应用 reload
        Files.writeString(app.resolve("page.jsp"),
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>jsp-v2-longer", StandardCharsets.UTF_8);
        awaitBody("/jsp-app/page.jsp", "jsp-v2-longer", 5000);
        Thread.sleep(450);
        assertThat(deployer.status("/jsp-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(deployTime("/jsp-app"))
                .as("jsp.development=true: JSP change must not trigger full context reload")
                .isEqualTo(deployTime);

        // 静态文件修改：不触发 reload；cacheTtl（默认 5s）到期后新内容可见
        Files.writeString(app.resolve("index.html"), "static-v2-longer", StandardCharsets.UTF_8);
        awaitBody("/jsp-app/index.html", "static-v2-longer", 9000);
        assertThat(deployTime("/jsp-app")).as("static file change must not trigger context reload")
                .isEqualTo(deployTime);
    }

    // ------------------------------------------------------------------
    // 7. jsp.development=false + reloadable=true：JSP 变更通过 Context reload 生效
    // ------------------------------------------------------------------

    @Test
    void jspDevelopmentFalseReloadableTrueUpdatesJspViaContextReload() throws Exception {
        Path appBase = initBase();
        Path app = appBase.resolve("jsp-reload-app");
        Files.createDirectories(app);
        Files.writeString(app.resolve("page.jsp"),
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>jsp-v1", StandardCharsets.UTF_8);
        startServer(fastConfig(true, true, false));
        HostDeployer deployer = server.deployer();

        awaitBody("/jsp-reload-app/page.jsp", "jsp-v1", 5000);
        long before = deployTime("/jsp-reload-app");
        Files.writeString(app.resolve("page.jsp"),
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>jsp-v2-longer", StandardCharsets.UTF_8);
        awaitBody("/jsp-reload-app/page.jsp", "jsp-v2-longer", 5000);
        assertThat(deployTime("/jsp-reload-app")).as("JSP change with development=false should reload context")
                .isNotEqualTo(before);
        assertThat(deployer.status("/jsp-reload-app").state()).isEqualTo(DeploymentState.RUNNING);
    }

    // ------------------------------------------------------------------
    // 8. 静态应用首次新增 JSP：即使 jsp.development=true（尚无 *.jsp 映射）也应 reload 注册 JspServlet
    // ------------------------------------------------------------------

    @Test
    void firstJspAddedToStaticApplicationTriggersReloadAndRegistersJspServlet() throws Exception {
        Path appBase = initBase();
        Path app = appBase.resolve("static-app");
        writeExploded(app, "static-only");
        startServer(fastConfig(true, true, true));
        HostDeployer deployer = server.deployer();

        awaitBody("/static-app/", "static-only", 5000);
        assertThat(get("/static-app/page.jsp").statusCode()).isEqualTo(404); // 尚无 JSP Servlet 注册
        long before = deployTime("/static-app");

        Files.writeString(app.resolve("page.jsp"),
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>first-jsp", StandardCharsets.UTF_8);
        awaitBody("/static-app/page.jsp", "first-jsp", 6000);
        assertThat(deployTime("/static-app")).isNotEqualTo(before);
        assertThat(deployer.status("/static-app").state()).isEqualTo(DeploymentState.RUNNING);

        // 注册后再次修改 JSP：jspLive=true → 请求时热编译，不再 reload
        long after = deployTime("/static-app");
        Files.writeString(app.resolve("page.jsp"),
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>second-jsp-live", StandardCharsets.UTF_8);
        awaitBody("/static-app/page.jsp", "second-jsp-live", 5000);
        Thread.sleep(350);
        assertThat(deployTime("/static-app")).isEqualTo(after);
    }
}
