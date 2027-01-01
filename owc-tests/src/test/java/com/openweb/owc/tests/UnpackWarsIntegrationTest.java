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
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;
import com.openweb.owc.deployer.HostDeployer;

/**
 * P2-2 验收：{@code DeployerConfig.unpackWars(false)} —— WAR 以 zipfs 只读挂载直接运行，不解压到
 * {@code work/deploy/<ctx>}。
 *
 * <p>覆盖：类加载（WEB-INF/classes + WEB-INF/lib/*.jar 嵌套 jar）、web.xml、web-fragment、注解扫描、
 * SCI/@HandlesTypes、ServletContext 资源 API、静态资源（含大文件 / 绕过 sendfile 的回退路径）、JSP 冒烟、
 * 卸载 / 重部署 / 热重载 / stop-start、失败清理与 zipfs 关闭；并回归 {@code unpackWars=true} 仍解压。</p>
 */
class UnpackWarsIntegrationTest {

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
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase);
        if (config != null) {
            builder.deployerConfig(config);
        }
        server = builder.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        return server;
    }

    private DeployerConfig packedConfig() {
        return DeployerConfig.builder().unpackWars(false).scanIntervalMs(100).build();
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

    private HttpResponse<byte[]> getBytes(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).header("Accept-Encoding", "identity").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> getBytesRange(String path, String range) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).header("Accept-Encoding", "identity")
                .header("Range", range).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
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
    // 运行时编译 / 打包辅助（与 DeploymentIntegrationTest 同风格）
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

    private static byte[] pattern(int size, int seed) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            bytes[i] = (byte) ((i * 31 + seed) & 0xFF);
        }
        return bytes;
    }

    private static Map<String, byte[]> merge(Map<String, byte[]>... parts) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (Map<String, byte[]> part : parts) {
            out.putAll(part);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 测试用 Servlet 源码
    // ------------------------------------------------------------------

    private static final String PACKED_SERVLET_SRC = """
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

    private static final String CTX_RES_SERVLET_SRC = """
            package demo;
            import java.io.IOException;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.Set;
            import jakarta.servlet.ServletContext;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class CtxResServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    ServletContext sc = getServletContext();
                    String a;
                    try (InputStream in = sc.getResourceAsStream("/static/hello.txt")) {
                        a = in == null ? "null" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    }
                    String b;
                    try (InputStream in = sc.getResource("/static/hello.txt").openStream()) {
                        b = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    }
                    Set<String> paths = sc.getResourcePaths("/static");
                    List<String> names = new ArrayList<>(paths == null ? List.of() : paths);
                    Collections.sort(names);
                    // packed WAR（zipfs）没有真实文件系统路径 → getRealPath 应为 null（Tomcat 语义）；
                    // 展开目录部署仍返回真实路径。
                    String realRoot = String.valueOf(sc.getRealPath("/"));
                    String realFile = String.valueOf(sc.getRealPath("/static/hello.txt"));
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("as=" + a + "|url=" + b + "|paths=" + names
                            + "|realPath=" + realRoot + "|realPathFile=" + realFile);
                }
            }
            """;

    private static final String CLASS_RES_SERVLET_SRC = """
            package demo;
            import java.io.IOException;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class ClassResServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    String viaClass;
                    try (InputStream in = getClass().getResourceAsStream("/demo/config.properties")) {
                        viaClass = in == null ? "null" : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                    }
                    String viaTccl;
                    try (InputStream in = Thread.currentThread().getContextClassLoader()
                            .getResourceAsStream("demo/config.properties")) {
                        viaTccl = in == null ? "null" : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                    }
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("class=" + viaClass + ";tccl=" + viaTccl);
                }
            }
            """;

    private static final String PACKED_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet>
                <servlet-name>packed</servlet-name>
                <servlet-class>demo.PackedServlet</servlet-class>
                <init-param><param-name>who</param-name><param-value>OWC</param-value></init-param>
              </servlet>
              <servlet-mapping><servlet-name>packed</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
              <servlet>
                <servlet-name>ctxres</servlet-name>
                <servlet-class>demo.CtxResServlet</servlet-class>
              </servlet>
              <servlet-mapping><servlet-name>ctxres</servlet-name><url-pattern>/ctxres</url-pattern></servlet-mapping>
              <servlet>
                <servlet-name>classres</servlet-name>
                <servlet-class>demo.ClassResServlet</servlet-class>
              </servlet>
              <servlet-mapping><servlet-name>classres</servlet-name><url-pattern>/classres</url-pattern></servlet-mapping>
            </web-app>
            """;

    /** 构造带 classes + web.xml + 静态文件（含 sendfile 阈值以上 / 缓存对象上限以上）的 WAR。 */
    private Path buildPackedWar(Path warFile, String servletSource) throws Exception {
        Path classes = compile("packed-" + warFile.getFileName(), Map.of(
                "demo/PackedServlet.java", servletSource,
                "demo/CtxResServlet.java", CTX_RES_SERVLET_SRC,
                "demo/ClassResServlet.java", CLASS_RES_SERVLET_SRC));
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.putAll(classEntries(classes, "WEB-INF/classes/"));
        entries.put("WEB-INF/classes/demo/config.properties",
                "res=from-classes\n".getBytes(StandardCharsets.UTF_8));
        entries.put("WEB-INF/web.xml", PACKED_WEB_XML.getBytes(StandardCharsets.UTF_8));
        entries.put("static/hello.txt", "static-hello".getBytes(StandardCharsets.UTF_8));
        // 100_000 B：≥ sendfile 阈值（48 KiB），压缩缓存命中路径仍会尝试 sendfile → 必须回退字节体。
        entries.put("static/big.bin", pattern(100_000, 7));
        // 600_000 B：> 缓存对象上限（512 KiB），content 为 null → 必须走 zipfs 流式读取路径。
        entries.put("static/huge.bin", pattern(600_000, 13));
        writeZip(warFile, entries);
        return warFile;
    }

    // ------------------------------------------------------------------
    // 1. 核心：打包运行 + 资源 + 静态 + 生命周期 + 不落解压目录
    // ------------------------------------------------------------------

    @Test
    void packedWarRunsWithoutUnpackingAndLifecycle() throws Exception {
        Path appBase = appBaseDir();
        Path war = buildPackedWar(appBase.resolve("packed-app.war"), PACKED_SERVLET_SRC);

        startServer(packedConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/packed-app").state()).isEqualTo(DeploymentState.RUNNING);

        // servlet（WEB-INF/classes）200
        HttpResponse<String> hello = get("/packed-app/hello");
        assertThat(hello.statusCode()).isEqualTo(200);
        assertThat(hello.body()).isEqualTo("packed:OWC");

        // 静态资源 200：小文件（缓存内容路径）
        HttpResponse<String> staticRes = get("/packed-app/static/hello.txt");
        assertThat(staticRes.statusCode()).isEqualTo(200);
        assertThat(staticRes.body()).isEqualTo("static-hello");

        // 静态资源：≥ sendfile 阈值（走字节回退，而非 FileChannel 零拷贝）
        HttpResponse<byte[]> big = getBytes("/packed-app/static/big.bin");
        assertThat(big.statusCode()).isEqualTo(200);
        assertThat(big.body()).hasSize(100_000);
        assertThat(big.body()).isEqualTo(pattern(100_000, 7));

        // 静态资源：> 缓存对象上限（content==null → zipfs 流式读取，Page 不被缓存）
        HttpResponse<byte[]> huge = getBytes("/packed-app/static/huge.bin");
        assertThat(huge.statusCode()).isEqualTo(200);
        assertThat(huge.body()).hasSize(600_000);
        assertThat(huge.body()).isEqualTo(pattern(600_000, 13));
        // 再取一次（缓存 TTL 内/外均须成功）
        Thread.sleep(120);
        assertThat(getBytes("/packed-app/static/huge.bin").body()).isEqualTo(pattern(600_000, 13));
        // Range（content==null 的 zipfs 文件）：copyFileRange 跳过 start 偏移后只写区间
        HttpResponse<byte[]> ranged = getBytesRange("/packed-app/static/huge.bin", "bytes=100-199");
        assertThat(ranged.statusCode()).isEqualTo(206);
        assertThat(ranged.body()).hasSize(100);
        assertThat(ranged.body()).isEqualTo(java.util.Arrays.copyOfRange(pattern(600_000, 13), 100, 200));

        // ServletContext 资源 API：getResourceAsStream / getResource（可 openStream）/ getResourcePaths
        HttpResponse<String> ctxres = get("/packed-app/ctxres");
        assertThat(ctxres.statusCode()).isEqualTo(200);
        assertThat(ctxres.body()).isEqualTo(
                "as=static-hello|url=static-hello|paths=[/static/big.bin, /static/hello.txt, /static/huge.bin]"
                        + "|realPath=null|realPathFile=null");

        // 类加载器资源：getClass().getResourceAsStream 与 TCCL 均可读 WEB-INF/classes 下资源
        HttpResponse<String> classres = get("/packed-app/classres");
        assertThat(classres.statusCode()).isEqualTo(200);
        assertThat(classres.body()).isEqualTo("class=res=from-classes;tccl=res=from-classes");

        assertThat(get("/packed-app/missing").statusCode()).isEqualTo(404);

        // 类确由 WebappClassLoader 加载，且 webappRoot 是 zipfs 路径（不是 work/deploy 解压目录）
        WebappClassLoader cl = (WebappClassLoader) deployer.classLoader("/packed-app");
        assertThat(cl).isNotNull();
        assertThat(cl.isPackedWar()).isTrue();
        assertThat(cl.webappRoot().getFileSystem()).isNotSameAs(java.nio.file.FileSystems.getDefault());
        Class<?> servletClass = cl.loadClass("demo.PackedServlet");
        assertThat(cl.isLoadedByWebapp(servletClass)).isTrue();
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);

        // 未解压到 work/deploy/<ctx>，也没有 deployed/<ctx>
        assertThat(Files.exists(workDeploy().resolve("packed-app"))).isFalse();
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("packed-app"))).isFalse();

        // 卸载：404 + zipfs 关闭
        Path zipRoot = cl.webappRoot();
        deployer.undeploy("/packed-app");
        assertThat(deployer.status("/packed-app").state()).isEqualTo(DeploymentState.UNDEPLOYED);
        assertThat(get("/packed-app/hello").statusCode()).isEqualTo(404);
        assertThat(server.servletContainer().context("/packed-app")).isNull();
        assertThat(deployer.mountedWarFileSystems()).isZero();
        assertThat(zipRoot.getFileSystem().isOpen()).isFalse();
        assertThat(Files.exists(workDeploy().resolve("packed-app"))).isFalse();

        // 通过 API 重新部署同一 WAR（重新挂载 zipfs）
        DeploymentStatus redeployed = deployer.deploy(war);
        assertThat(redeployed.state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/packed-app/hello").body()).isEqualTo("packed:OWC");
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);
        assertThat(Files.exists(workDeploy().resolve("packed-app"))).isFalse();

        // stop → start：保留挂载，可重新启动
        deployer.stop("/packed-app");
        assertThat(deployer.status("/packed-app").state()).isEqualTo(DeploymentState.STOPPED);
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);
        deployer.start("/packed-app");
        assertThat(deployer.status("/packed-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/packed-app/hello").body()).isEqualTo("packed:OWC");

        // 手工 reload：重新挂载（旧 FS 关闭、新 FS 打开，计数仍为 1）
        WebappClassLoader beforeReload = (WebappClassLoader) deployer.classLoader("/packed-app");
        Path firstRoot = beforeReload.webappRoot();
        deployer.reload("/packed-app");
        assertThat(deployer.status("/packed-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get("/packed-app/hello").body()).isEqualTo("packed:OWC");
        assertThat(firstRoot.getFileSystem().isOpen()).isFalse();
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);

        // 热部署（轮询）：替换 WAR 内容 → 重新挂载并以新版本运行
        Path warV2 = buildPackedWar(tempDir.resolve("packed-v2.war"),
                PACKED_SERVLET_SRC.replace("packed:", "packed-v2:"));
        Files.copy(warV2, war, StandardCopyOption.REPLACE_EXISTING);
        awaitBody("/packed-app/hello", "packed-v2:OWC", 8000);
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);
        assertThat(Files.exists(workDeploy().resolve("packed-app"))).isFalse();

        // HostDeployer.stop() → 全部卸载并关闭 zipfs
        WebappClassLoader live = (WebappClassLoader) deployer.classLoader("/packed-app");
        Path liveRoot = live.webappRoot();
        server.stop();
        assertThat(liveRoot.getFileSystem().isOpen()).isFalse();
        assertThat(deployer.mountedWarFileSystems()).isZero();
        assertThat(Files.exists(workDeploy().resolve("packed-app"))).isFalse();
    }

    // ------------------------------------------------------------------
    // 2. 嵌套 lib jar：类加载 / web-fragment / 注解 / SCI / @HandlesTypes / 资源
    // ------------------------------------------------------------------

    private static final String LIB_MARKER_SRC = """
            package lib;
            public interface Marker {
            }
            """;

    private static final String LIB_MARKED_SRC = """
            package lib;
            public class Marked implements Marker {
            }
            """;

    private static final String LIB_SERVLET_SRC = """
            package lib;
            import java.io.IOException;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class LibServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    String res;
                    try (InputStream in = getClass().getClassLoader().getResourceAsStream("lib/lib.properties")) {
                        res = in == null ? "null" : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                    }
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("lib-ok:" + res + ";loader="
                            + getClass().getClassLoader().getClass().getSimpleName());
                }
            }
            """;

    private static final String LIB_ANNOTATED_SRC = """
            package lib;
            import java.io.IOException;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            @WebServlet("/anno")
            public class AnnotatedLibServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("anno-ok");
                }
            }
            """;

    private static final String LIB_FRAG_SRC = """
            package lib;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class FragServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("frag-ok");
                }
            }
            """;

    private static final String LIB_SCI_SERVLET_SRC = """
            package lib;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class SciServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("sci-ok");
                }
            }
            """;

    private static final String LIB_SCI_SRC = """
            package lib;
            import java.util.Set;
            import jakarta.servlet.ServletContainerInitializer;
            import jakarta.servlet.ServletContext;
            import jakarta.servlet.ServletException;
            import jakarta.servlet.annotation.HandlesTypes;
            @HandlesTypes(Marker.class)
            public class LibSci implements ServletContainerInitializer {
                @Override
                public void onStartup(Set<Class<?>> handled, ServletContext ctx) throws ServletException {
                    boolean marked = false;
                    if (handled != null) {
                        for (Class<?> c : handled) {
                            if ("lib.Marked".equals(c.getName())) {
                                marked = true;
                            }
                        }
                    }
                    if (!marked) {
                        throw new ServletException("HandlesTypes did not deliver lib.Marked (handled=" + handled + ")");
                    }
                    ctx.addServlet("sci", new SciServlet()).addMapping("/sci");
                }
            }
            """;

    private static final String LIB_FRAGMENT_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-fragment xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <name>ext-lib</name>
              <servlet>
                <servlet-name>frag</servlet-name>
                <servlet-class>lib.FragServlet</servlet-class>
              </servlet>
              <servlet-mapping><servlet-name>frag</servlet-name><url-pattern>/frag</url-pattern></servlet-mapping>
            </web-fragment>
            """;

    private static final String HOST_ANNOTATED_SRC = """
            package demo;
            import java.io.IOException;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            @WebServlet("/host-anno")
            public class AnnoHostServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("host-anno");
                }
            }
            """;

    @Test
    void packedWarLibJarAnnotationsWebFragmentAndSci() throws Exception {
        Path appBase = appBaseDir();

        // 编译并打包嵌套 lib jar（类 + web-fragment + SCI service + 资源）
        Path libClasses = compile("packed-lib", Map.of(
                "lib/Marker.java", LIB_MARKER_SRC,
                "lib/Marked.java", LIB_MARKED_SRC,
                "lib/LibServlet.java", LIB_SERVLET_SRC,
                "lib/AnnotatedLibServlet.java", LIB_ANNOTATED_SRC,
                "lib/FragServlet.java", LIB_FRAG_SRC,
                "lib/SciServlet.java", LIB_SCI_SERVLET_SRC,
                "lib/LibSci.java", LIB_SCI_SRC));
        Map<String, byte[]> libEntries = new LinkedHashMap<>();
        libEntries.putAll(classEntries(libClasses, ""));
        libEntries.put("lib/lib.properties", "from-lib-jar\n".getBytes(StandardCharsets.UTF_8));
        libEntries.put("META-INF/web-fragment.xml", LIB_FRAGMENT_XML.getBytes(StandardCharsets.UTF_8));
        libEntries.put("META-INF/services/jakarta.servlet.ServletContainerInitializer",
                "lib.LibSci\n".getBytes(StandardCharsets.UTF_8));
        Path libJar = tempDir.resolve("ext-lib.jar");
        writeZip(libJar, libEntries);

        Path hostClasses = compile("packed-host", Map.of(
                "demo/AnnoHostServlet.java", HOST_ANNOTATED_SRC));
        String webXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>lib</servlet-name>
                    <servlet-class>lib.LibServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>lib</servlet-name><url-pattern>/lib</url-pattern></servlet-mapping>
                </web-app>
                """;
        Map<String, byte[]> warEntries = new LinkedHashMap<>();
        warEntries.putAll(classEntries(hostClasses, "WEB-INF/classes/"));
        warEntries.put("WEB-INF/web.xml", webXml.getBytes(StandardCharsets.UTF_8));
        warEntries.put("WEB-INF/lib/" + libJar.getFileName(), Files.readAllBytes(libJar));
        writeZip(appBase.resolve("lib-app.war"), warEntries);

        startServer(packedConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/lib-app").state()).isEqualTo(DeploymentState.RUNNING);

        // web.xml 声明的 servlet 类来自嵌套 lib jar；其类加载器是 WebappClassLoader；嵌套 jar 资源可读
        HttpResponse<String> lib = get("/lib-app/lib");
        assertThat(lib.statusCode()).as("GET /lib-app/lib body=" + lib.body()).isEqualTo(200);
        assertThat(lib.body()).isEqualTo("lib-ok:from-lib-jar;loader=WebappClassLoader");

        // 注解扫描（嵌套 jar 内 @WebServlet）
        HttpResponse<String> anno = get("/lib-app/anno");
        assertThat(anno.statusCode()).as("GET /lib-app/anno body=" + anno.body()).isEqualTo(200);
        assertThat(anno.body()).isEqualTo("anno-ok");

        // web-fragment.xml（嵌套 jar）合并 → lib.FragServlet 从嵌套 jar 加载
        HttpResponse<String> frag = get("/lib-app/frag");
        assertThat(frag.statusCode()).as("GET /lib-app/frag body=" + frag.body()).isEqualTo(200);
        assertThat(frag.body()).isEqualTo("frag-ok");

        // 注解扫描（WEB-INF/classes 内 @WebServlet）
        HttpResponse<String> hostAnno = get("/lib-app/host-anno");
        assertThat(hostAnno.statusCode()).as("GET /lib-app/host-anno body=" + hostAnno.body()).isEqualTo(200);
        assertThat(hostAnno.body()).isEqualTo("host-anno");

        // SCI（嵌套 jar 的 META-INF/services）+ @HandlesTypes 命中嵌套 jar 的 lib.Marked → 动态注册 /sci
        HttpResponse<String> sci = get("/lib-app/sci");
        assertThat(sci.statusCode()).as("GET /lib-app/sci body=" + sci.body()).isEqualTo(200);
        assertThat(sci.body()).isEqualTo("sci-ok");

        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);
        assertThat(Files.exists(workDeploy().resolve("lib-app"))).isFalse();
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("lib-app"))).isFalse();
    }

    // ------------------------------------------------------------------
    // 3. JSP 冒烟：webappRoot=zipfs 下自动注册 *.jsp，编译产物落 work/deploy/jsp（非解压目录）
    // ------------------------------------------------------------------

    @Test
    void packedWarJspSmoke() throws Exception {
        Path appBase = appBaseDir();
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                </web-app>
                """.getBytes(StandardCharsets.UTF_8));
        entries.put("index.jsp", "<html><body>packed-jsp:<%= 6 * 7 %></body></html>"
                .getBytes(StandardCharsets.UTF_8));
        entries.put("static/hello.txt", "static-hello".getBytes(StandardCharsets.UTF_8));
        writeZip(appBase.resolve("jsp-app.war"), entries);

        startServer(packedConfig());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/jsp-app").state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> jsp = get("/jsp-app/index.jsp");
        assertThat(jsp.statusCode()).as("GET /jsp-app/index.jsp body=" + jsp.body()).isEqualTo(200);
        assertThat(jsp.body()).contains("packed-jsp:42");

        // 静态资源仍可服务；JSP 编译缓存写到 work/deploy/jsp（解压目录 work/deploy/jsp-app 不存在）
        assertThat(get("/jsp-app/static/hello.txt").body()).isEqualTo("static-hello");
        assertThat(Files.exists(workDeploy().resolve("jsp-app"))).isFalse();
        assertThat(Files.exists(workDeploy().resolve("deployed").resolve("jsp-app"))).isFalse();
    }

    // ------------------------------------------------------------------
    // 4. 回归：unpackWars=true（默认）仍解压到 work/deploy/deployed/<ctx>
    // ------------------------------------------------------------------

    @Test
    void unpackWarsTrueStillExtracts() throws Exception {
        Path appBase = appBaseDir();
        Path war = appBase.resolve("exploded-app.war");
        Path classes = compile("exploded", Map.of(
                "demo/PackedServlet.java", PACKED_SERVLET_SRC,
                "demo/CtxResServlet.java", CTX_RES_SERVLET_SRC,
                "demo/ClassResServlet.java", CLASS_RES_SERVLET_SRC));
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.putAll(classEntries(classes, "WEB-INF/classes/"));
        entries.put("WEB-INF/web.xml", PACKED_WEB_XML.getBytes(StandardCharsets.UTF_8));
        entries.put("static/hello.txt", "static-hello".getBytes(StandardCharsets.UTF_8));
        writeZip(war, entries);

        assertThat(DeployerConfig.defaults().unpackWars()).isTrue();
        // 显式 unpackWars(true) 与默认一致
        startServer(DeployerConfig.builder().unpackWars(true).scanIntervalMs(100).build());
        HostDeployer deployer = server.deployer();
        assertThat(deployer.status("/exploded-app").state()).isEqualTo(DeploymentState.RUNNING);

        Path expanded = workDeploy().resolve("deployed").resolve("exploded-app");
        assertThat(Files.isDirectory(expanded)).isTrue();
        assertThat(Files.isRegularFile(expanded.resolve("WEB-INF").resolve("web.xml"))).isTrue();

        WebappClassLoader cl = (WebappClassLoader) deployer.classLoader("/exploded-app");
        assertThat(cl).isNotNull();
        assertThat(cl.isPackedWar()).isFalse();
        assertThat(cl.webappRoot()).isEqualTo(expanded);
        assertThat(deployer.mountedWarFileSystems()).isZero();

        HttpResponse<String> hello = get("/exploded-app/hello");
        assertThat(hello.statusCode()).isEqualTo(200);
        assertThat(hello.body()).isEqualTo("packed:OWC");
        assertThat(get("/exploded-app/static/hello.txt").body()).isEqualTo("static-hello");
        HttpResponse<String> explodedCtxres = get("/exploded-app/ctxres");
        assertThat(explodedCtxres.statusCode()).isEqualTo(200);
        // 展开目录部署：getRealPath 仍返回真实文件系统路径（与 packed 的 null 相对）
        assertThat(explodedCtxres.body())
                .contains("|realPath=" + expanded + "/|realPathFile=" + expanded.resolve("static").resolve("hello.txt"));
        // 静态文件由展开目录真实文件提供（非 zipfs）
        assertThat(Files.isRegularFile(expanded.resolve("static").resolve("hello.txt"))).isTrue();
    }

    // ------------------------------------------------------------------
    // 5. 失败清理：损坏 WAR / 启动失败 → zipfs 关闭；修复后热部署可恢复
    // ------------------------------------------------------------------

    @Test
    void packedWarFailureCleanupAndRecovery() throws Exception {
        Path appBase = appBaseDir();
        Path war = appBase.resolve("broken-app.war");
        Files.writeString(war, "this is not a zip file", StandardCharsets.UTF_8);

        startServer(packedConfig());
        HostDeployer deployer = server.deployer();
        awaitState(deployer, "/broken-app", DeploymentState.FAILED, 5000);
        assertThat(deployer.mountedWarFileSystems()).isZero();
        assertThat(Files.exists(workDeploy().resolve("broken-app"))).isFalse();

        // 第 2 阶段：合法 zip 但 web.xml 引用了不存在的 servlet 类 → 部署期失败，zipfs 必须被关闭
        Path badClasses = compile("broken-badclass", Map.of("demo/PackedServlet.java", PACKED_SERVLET_SRC));
        Map<String, byte[]> badEntries = new LinkedHashMap<>();
        badEntries.putAll(classEntries(badClasses, "WEB-INF/classes/"));
        badEntries.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>missing</servlet-name>
                    <servlet-class>demo.NoSuchServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>missing</servlet-name>
                    <url-pattern>/missing</url-pattern></servlet-mapping>
                </web-app>
                """.getBytes(StandardCharsets.UTF_8));
        Path badWar = tempDir.resolve("bad-class.war");
        writeZip(badWar, badEntries);
        Files.copy(badWar, war, StandardCopyOption.REPLACE_EXISTING);
        // 等待 scanner 以新 stamp 重试并再次失败（failedStamps 被刷新）
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            DeploymentStatus st = deployer.status("/broken-app");
            if (st != null && st.state() == DeploymentState.FAILED
                    && st.message() != null && st.message().contains("NoSuchServlet")) {
                break;
            }
            Thread.sleep(50);
        }
        DeploymentStatus afterBadClass = deployer.status("/broken-app");
        assertThat(afterBadClass.state()).isEqualTo(DeploymentState.FAILED);
        assertThat(afterBadClass.message()).contains("NoSuchServlet");
        assertThat(deployer.mountedWarFileSystems()).isZero();
        assertThat(Files.exists(workDeploy().resolve("broken-app"))).isFalse();

        // 第 3 阶段：写入合法 WAR → 热部署恢复
        Path goodWar = buildPackedWar(tempDir.resolve("good-war.war"), PACKED_SERVLET_SRC);
        Files.copy(goodWar, war, StandardCopyOption.REPLACE_EXISTING);
        awaitBody("/broken-app/hello", "packed:OWC", 8000);
        assertThat(deployer.status("/broken-app").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(deployer.mountedWarFileSystems()).isEqualTo(1);
        assertThat(Files.exists(workDeploy().resolve("broken-app"))).isFalse();
    }
}
