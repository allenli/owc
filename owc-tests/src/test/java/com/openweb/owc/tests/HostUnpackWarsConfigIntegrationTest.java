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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.classloader.WebappClassLoader;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;
import com.openweb.owc.deployer.HostDeployer;

/**
 * A：{@code server.json} 的 {@code host.unpackWars} 配置键接入 {@code OwcServer} → {@code DeployerConfig}。
 *
 * <p>覆盖：false → packed 模式（WAR 由 zipfs 只读挂载，不解压到 work/deploy，应用仍可运行）；
 * true → 仍解压；缺省（无该键 / 无 server.json）默认 true；非布尔 → 启动 fail-fast。</p>
 */
class HostUnpackWarsConfigIntegrationTest {

    private static final String CONTEXT = "/cfg-app";

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path baseDir;
    private Path appBase;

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

    /** serverJson == null → 不写 server.json（使用内置默认）。 */
    private void prepare(String serverJson) throws IOException {
        baseDir = tempDir.resolve("base");
        appBase = baseDir.resolve("apps");
        Files.createDirectories(appBase);
        if (serverJson != null) {
            Path conf = baseDir.resolve("conf");
            Files.createDirectories(conf);
            Files.writeString(conf.resolve("server.json"), serverJson, StandardCharsets.UTF_8);
        }
    }

    private OwcServer start() throws Exception {
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        return server;
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitRunning(HostDeployer deployer, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        DeploymentStatus last = null;
        while (System.currentTimeMillis() < deadline) {
            last = deployer.status(CONTEXT);
            if (last != null && last.state() == DeploymentState.RUNNING) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for " + CONTEXT + " RUNNING, last=" + last);
    }

    private Path workDeploy() {
        return baseDir.resolve("work").resolve("deploy");
    }

    /** 构造最小可运行 WAR：一个 servlet + web.xml。 */
    private void buildWar() throws Exception {
        Path classes = compile("demo/PackedServlet.java", SERVLET_SRC);
        Map<String, byte[]> entries = new LinkedHashMap<>(classEntries(classes, "WEB-INF/classes/"));
        entries.put("WEB-INF/web.xml", WEB_XML.getBytes(StandardCharsets.UTF_8));
        writeZip(appBase.resolve("cfg-app.war"), entries);
    }

    @Test
    void hostUnpackWarsFalseDeploysPackedWithoutExtraction() throws Exception {
        prepare("{\"host\": {\"unpackWars\": false, \"autoDeploy\": true, \"deployCheckIntervalSec\": 1}}");
        buildWar();
        start();

        HostDeployer deployer = server.deployer();
        awaitRunning(deployer, 8000);
        assertThat(deployer.status(CONTEXT).state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> hello = get(CONTEXT + "/hello");
        assertThat(hello.statusCode()).isEqualTo(200);
        assertThat(hello.body()).isEqualTo("packed:OWC");

        WebappClassLoader cl = (WebappClassLoader) deployer.classLoader(CONTEXT);
        assertThat(cl).isNotNull();
        assertThat(cl.isPackedWar()).isTrue();
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);
        // 关键：work/deploy 下没有解压目录（packed 由 zipfs 直接读 WAR）
        assertThat(Files.exists(workDeploy().resolve("cfg-app"))).isFalse();
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("cfg-app"))).isFalse();
    }

    @Test
    void hostUnpackWarsTrueStillExtracts() throws Exception {
        prepare("{\"host\": {\"unpackWars\": true, \"deployCheckIntervalSec\": 1}}");
        buildWar();
        start();

        HostDeployer deployer = server.deployer();
        awaitRunning(deployer, 8000);

        HttpResponse<String> hello = get(CONTEXT + "/hello");
        assertThat(hello.statusCode()).isEqualTo(200);
        assertThat(hello.body()).isEqualTo("packed:OWC");

        Path expanded = workDeploy().resolve("deployed").resolve("cfg-app");
        assertThat(Files.isDirectory(expanded)).isTrue();
        assertThat(Files.isRegularFile(expanded.resolve("WEB-INF").resolve("web.xml"))).isTrue();
        WebappClassLoader cl = (WebappClassLoader) deployer.classLoader(CONTEXT);
        assertThat(cl).isNotNull();
        assertThat(cl.isPackedWar()).isFalse();
        assertThat(deployer.mountedWarFileSystems()).isZero();
    }

    @Test
    void absentHostUnpackWarsDefaultsToTrue() throws Exception {
        // server.json 存在但未写 host.unpackWars
        prepare("{\"host\": {\"deployCheckIntervalSec\": 1}}");
        buildWar();
        start();

        HostDeployer deployer = server.deployer();
        awaitRunning(deployer, 8000);
        assertThat(get(CONTEXT + "/hello").body()).isEqualTo("packed:OWC");
        assertThat(Files.isDirectory(workDeploy().resolve("deployed").resolve("cfg-app"))).isTrue();
        assertThat(((WebappClassLoader) deployer.classLoader(CONTEXT)).isPackedWar()).isFalse();
    }

    @Test
    void absentServerJsonDefaultsToTrue() throws Exception {
        prepare(null);
        buildWar();
        start();

        HostDeployer deployer = server.deployer();
        awaitRunning(deployer, 8000);
        assertThat(get(CONTEXT + "/hello").body()).isEqualTo("packed:OWC");
        assertThat(Files.isDirectory(workDeploy().resolve("deployed").resolve("cfg-app"))).isTrue();
    }

    @Test
    void nonBooleanHostUnpackWarsFailsStartupFast() throws Exception {
        prepare("{\"host\": {\"unpackWars\": \"yes\"}}");
        buildWar();
        assertThatThrownBy(() -> start())
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("host.unpackWars")
                .hasMessageContaining("expected boolean");
    }

    // ------------------------------------------------------------------
    // 运行时编译 / 打包辅助
    // ------------------------------------------------------------------

    private Path compile(String relativeSource, String source) throws Exception {
        Path srcDir = tempDir.resolve("src");
        Path outDir = tempDir.resolve("classes");
        Files.createDirectories(outDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler not available");
        }
        Path file = srcDir.resolve(relativeSource);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source, StandardCharsets.UTF_8);
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(outDir.toString());
        args.add("-classpath");
        args.add(System.getProperty("java.class.path"));
        args.add(file.toString());
        int rc = compiler.run(null, null, null, args.toArray(new String[0]));
        assertThat(rc).as("javac exit code").isZero();
        return outDir;
    }

    private static Map<String, byte[]> classEntries(Path classesDir, String entryPrefix) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (var stream = Files.walk(classesDir)) {
            for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                String rel = classesDir.relativize(file).toString().replace('\\', '/');
                out.put(entryPrefix + rel, Files.readAllBytes(file));
            }
        }
        return out;
    }

    private static void writeZip(Path file, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(file.getParent());
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
    }

    private static final String SERVLET_SRC = """
            package demo;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class PackedServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("packed:" + getServletConfig().getInitParameter("who"));
                }
            }
            """;

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet>
                <servlet-name>packed</servlet-name>
                <servlet-class>demo.PackedServlet</servlet-class>
                <init-param><param-name>who</param-name><param-value>OWC</param-value></init-param>
              </servlet>
              <servlet-mapping><servlet-name>packed</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
            </web-app>
            """;
}
