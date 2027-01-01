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
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployException;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.HostDeployer;

/**
 * 第三轮 C（P2 审查 Minor-4）：packed WAR（{@code unpackWars=false}，zipfs 只读挂载）的
 * {@code maxExtractedBytes} / {@code maxEntries} 上限。
 *
 * <p>覆盖：外层条目数超限、外层解压字节超限、嵌套 jar 内层条目数超限、嵌套 jar 内层实际解压字节超限
 * （外层 jar 本身很小 → 必须靠内层计数才能拦住）；超限 → 部署 FAILED、错误消息带上限值、zipfs 释放
 * （{@code mountedWarFileSystems()==0}）、不解压目录不残留；界内 WAR 正常部署；以及回归
 * {@code unpackWars=true} 仍按 {@code WarExtractor} 原语义（消息/行为不变）。</p>
 */
class PackedWarLimitsIntegrationTest {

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

    private Path workDeploy() {
        return baseDir.resolve("work").resolve("deploy");
    }

    private OwcServer startServer(DeployerConfig config) throws Exception {
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase)
                .deployerConfig(config).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        return server;
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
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
    // 编译 / 打包辅助
    // ------------------------------------------------------------------

    private static final String SMALL_SERVLET_SRC = """
            package demo;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class SmallServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("small-ok");
                }
            }
            """;

    private static final String SMALL_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet><servlet-name>small</servlet-name><servlet-class>demo.SmallServlet</servlet-class></servlet>
              <servlet-mapping><servlet-name>small</servlet-name><url-pattern>/hi</url-pattern></servlet-mapping>
            </web-app>
            """;

    private static final String EMPTY_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
            </web-app>
            """;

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

    private static byte[] zeros(int size) {
        return new byte[size];
    }

    /** 正常（界内）packed WAR：web.xml + 一个小 servlet 类 + 一个静态文件。 */
    private Path buildSmallWar(Path warFile) throws Exception {
        Path classes = compile("small-" + warFile.getFileName(), Map.of("demo/SmallServlet.java", SMALL_SERVLET_SRC));
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.putAll(classEntries(classes, "WEB-INF/classes/"));
        entries.put("WEB-INF/web.xml", SMALL_WEB_XML.getBytes(StandardCharsets.UTF_8));
        entries.put("hello.txt", "hello-packed".getBytes(StandardCharsets.UTF_8));
        writeZip(warFile, entries);
        return warFile;
    }

    /** 无 servlet 的极小 WAR（2 条目：web.xml + hello.txt）——用于在很低的 maxEntries 下验证界内可通过。 */
    private Path buildTinyWar(Path warFile) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        entries.put("hello.txt", "tiny-hello".getBytes(StandardCharsets.UTF_8));
        writeZip(warFile, entries);
        return warFile;
    }

    /** 6 个条目的 packed WAR（web.xml + 5 个静态文件），超过 maxEntries=5。 */
    private Path buildSixEntryWar(Path warFile) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 5; i++) {
            entries.put("f" + i + ".txt", ("v" + i).getBytes(StandardCharsets.UTF_8));
        }
        writeZip(warFile, entries);
        return warFile;
    }

    /** 外层 2 条目（web.xml + 嵌套 jar）；嵌套 jar 内含 {@code innerCount} 个文件条目。 */
    private Path buildWarWithNestedJar(Path warFile, String jarName, int innerCount, Map<String, byte[]> extraInner)
            throws IOException {
        Map<String, byte[]> inner = new LinkedHashMap<>();
        for (int i = 0; i < innerCount; i++) {
            inner.put("inner/f" + i + ".txt", ("x" + i).getBytes(StandardCharsets.UTF_8));
        }
        if (extraInner != null) {
            inner.putAll(extraInner);
        }
        Path jar = tempDir.resolve(jarName + ".jar");
        writeZip(jar, inner);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        entries.put("WEB-INF/lib/" + jarName + ".jar", Files.readAllBytes(jar));
        writeZip(warFile, entries);
        return warFile;
    }

    // ------------------------------------------------------------------
    // 1. packed：外层条目数超 maxEntries → FAILED、zipfs 释放；界内 WAR 通过
    // ------------------------------------------------------------------

    @Test
    void packedWarExceedsMaxEntriesFailsAndReleasesZipfs() throws Exception {
        appBaseDir();
        // autoDeploy=false：通过 API 直接部署，避免扫描线程把 appBase 之外的临时 WAR 当作已删除而卸载。
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(false).maxEntries(5).build());
        HostDeployer deployer = server.deployer();

        Path tooMany = buildSixEntryWar(tempDir.resolve("too-many-entries.war"));
        assertThatThrownBy(() -> deployer.deploy(tooMany))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("too many entries")
                .hasMessageContaining("5")
                .hasMessageContaining("packed WAR");

        assertThat(deployer.status("/too-many-entries").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(deployer.status("/too-many-entries").message())
                .contains("too many entries").contains("5");
        assertThat(deployer.mountedWarFileSystems()).isZero();
        assertThat(server.servletContainer().context("/too-many-entries")).isNull();
        assertThat(Files.exists(workDeploy().resolve("too-many-entries"))).isFalse();
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("too-many-entries"))).isFalse();

        // 同一配置（maxEntries=5）下界内 WAR（2 条目）正常部署、可服务、zipfs 正常挂载。
        Path tiny = buildTinyWar(tempDir.resolve("tiny-app.war"));
        assertThat(deployer.deploy(tiny).state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);
        assertThat(get("/tiny-app/hello.txt").statusCode()).isEqualTo(200);
        assertThat(get("/tiny-app/hello.txt").body()).isEqualTo("tiny-hello");
        assertThat(Files.exists(workDeploy().resolve("tiny-app"))).isFalse();

        deployer.undeploy("/tiny-app");
        assertThat(deployer.mountedWarFileSystems()).isZero();
    }

    // ------------------------------------------------------------------
    // 2. packed：外层解压字节超 maxExtractedBytes → FAILED、zipfs 释放；界内 WAR 通过
    // ------------------------------------------------------------------

    @Test
    void packedWarExceedsMaxExtractedBytesFailsAndReleasesZipfs() throws Exception {
        appBaseDir();
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(false)
                .maxEntries(1000).maxExtractedBytes(8192).build());
        HostDeployer deployer = server.deployer();

        // 高度可压缩的 100_000 字节：压缩后很小，但解压后（ZipEntry.getSize）远超 8192。
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        entries.put("static/zeros.bin", zeros(100_000));
        Path tooBig = tempDir.resolve("too-big-bytes.war");
        writeZip(tooBig, entries);

        assertThatThrownBy(() -> deployer.deploy(tooBig))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("extracted size exceeds limit")
                .hasMessageContaining("8192")
                .hasMessageContaining("packed WAR");

        assertThat(deployer.status("/too-big-bytes").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(deployer.status("/too-big-bytes").message())
                .contains("extracted size exceeds limit").contains("8192");
        assertThat(deployer.mountedWarFileSystems()).isZero();
        assertThat(server.servletContainer().context("/too-big-bytes")).isNull();
        assertThat(Files.exists(workDeploy().resolve("too-big-bytes"))).isFalse();
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("too-big-bytes"))).isFalse();

        // 同一配置下界内 WAR（约 1–2 KB）正常部署并可加载类（类加载/资源读取路径未被误伤）。
        Path small = buildSmallWar(tempDir.resolve("small-app.war"));
        assertThat(deployer.deploy(small).state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);
        HttpResponse<String> hi = get("/small-app/hi");
        assertThat(hi.statusCode()).as("body=" + hi.body()).isEqualTo(200);
        assertThat(hi.body()).isEqualTo("small-ok");
        assertThat(get("/small-app/hello.txt").body()).isEqualTo("hello-packed");
        assertThat(Files.exists(workDeploy().resolve("small-app"))).isFalse();
    }

    // ------------------------------------------------------------------
    // 3. packed：嵌套 jar 内层条目数计入 maxEntries
    // ------------------------------------------------------------------

    @Test
    void packedWarNestedJarEntriesCountTowardMaxEntries() throws Exception {
        appBaseDir();
        // maxEntries=5：外层仅 2 条目（web.xml + WEB-INF/lib/bomb.jar）本身不会超限；
        // 嵌套 jar 内 6 个条目 → 2+6=8 > 5 → 必须 FAILED（证明遍历嵌套 jar 路径受上界约束）。
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(false).maxEntries(5).build());
        HostDeployer deployer = server.deployer();

        Path war = buildWarWithNestedJar(tempDir.resolve("nested-entries.war"), "bomb", 6, null);
        assertThatThrownBy(() -> deployer.deploy(war))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("too many entries")
                .hasMessageContaining("5")
                .hasMessageContaining("nested jar");

        assertThat(deployer.status("/nested-entries").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(deployer.status("/nested-entries").message()).contains("nested jar").contains("5");
        assertThat(deployer.mountedWarFileSystems()).isZero();
        assertThat(server.servletContainer().context("/nested-entries")).isNull();
        assertThat(Files.exists(workDeploy().resolve("nested-entries"))).isFalse();
    }

    // ------------------------------------------------------------------
    // 4. packed：嵌套 jar 内层实际解压字节计入 maxExtractedBytes（外层 jar 很小也能拦住）
    // ------------------------------------------------------------------

    @Test
    void packedWarNestedJarExpansionCountsTowardMaxExtractedBytes() throws Exception {
        appBaseDir();
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(false)
                .maxEntries(1000).maxExtractedBytes(8192).build());
        HostDeployer deployer = server.deployer();

        // 外层 WEB-INF/lib/bomb.jar 自身解压后只有约几百字节（<< 8192），
        // 但内层 big.bin 实际解压 100_000 字节 → 嵌套 jar 内层字节计数必须拦住。
        Path war = buildWarWithNestedJar(tempDir.resolve("nested-bytes.war"), "bomb", 0,
                Map.of("inner/big.bin", zeros(100_000)));
        assertThatThrownBy(() -> deployer.deploy(war))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("extracted size exceeds limit")
                .hasMessageContaining("8192")
                .hasMessageContaining("nested jar");

        assertThat(deployer.status("/nested-bytes").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(deployer.status("/nested-bytes").message())
                .contains("extracted size exceeds limit").contains("8192");
        assertThat(deployer.mountedWarFileSystems()).isZero();
        assertThat(server.servletContainer().context("/nested-bytes")).isNull();
        assertThat(Files.exists(workDeploy().resolve("nested-bytes"))).isFalse();
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("nested-bytes"))).isFalse();
    }

    // ------------------------------------------------------------------
    // 5. 回归：unpackWars=true 仍按 WarExtractor 原语义（解压时条目/字节上限）
    // ------------------------------------------------------------------

    @Test
    void unpackWarsTrueKeepsOriginalExtractorLimits() throws Exception {
        appBaseDir();
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true)
                .maxEntries(5).maxExtractedBytes(8192).build());
        HostDeployer deployer = server.deployer();

        // 超条目数：WarExtractor 原有消息 "too many entries (> 5)"（不带 packed 标记）。
        Path tooMany = buildSixEntryWar(tempDir.resolve("exploded-many.war"));
        assertThatThrownBy(() -> deployer.deploy(tooMany))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("too many entries (> 5)")
                .hasMessageNotContaining("packed WAR");
        assertThat(deployer.status("/exploded-many").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("exploded-many"))).isFalse();
        assertThat(deployer.mountedWarFileSystems()).isZero();

        // 超解压字节：WarExtractor 原消息 "extracted size exceeds limit (8192 bytes; zip bomb protection)"。
        Map<String, byte[]> bigEntries = new LinkedHashMap<>();
        bigEntries.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        bigEntries.put("static/zeros.bin", zeros(100_000));
        Path tooBig = tempDir.resolve("exploded-big.war");
        writeZip(tooBig, bigEntries);
        assertThatThrownBy(() -> deployer.deploy(tooBig))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("extracted size exceeds limit (8192 bytes; zip bomb protection)")
                .hasMessageNotContaining("packed WAR");
        assertThat(deployer.status("/exploded-big").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("exploded-big"))).isFalse();
        assertThat(deployer.mountedWarFileSystems()).isZero();

        // 界内 WAR 仍正常解压运行。
        Path small = buildSmallWar(tempDir.resolve("exploded-small.war"));
        assertThat(deployer.deploy(small).state()).isEqualTo(DeploymentState.RUNNING);
        Path expanded = workDeploy().resolve("deployed").resolve("exploded-small");
        assertThat(Files.isRegularFile(expanded.resolve("WEB-INF").resolve("web.xml"))).isTrue();
        assertThat(deployer.mountedWarFileSystems()).isZero();
        HttpResponse<String> hi = get("/exploded-small/hi");
        assertThat(hi.statusCode()).as("body=" + hi.body()).isEqualTo(200);
        assertThat(hi.body()).isEqualTo("small-ok");
    }
}
