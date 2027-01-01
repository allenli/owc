package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.ref.WeakReference;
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
import com.openweb.owc.classloader.LeakDetector;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;
import com.openweb.owc.deployer.HostDeployer;

/**
 * Phase 7：资源泄漏测试——重复「部署 → 请求（含 Session 创建）→ 卸载」15 轮，
 * 每轮断言 WebappClassLoader 可被 GC 回收，并采样堆/元空间/已加载类/线程/FD 趋势。
 */
class LeakSoakTest {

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

    private static final String HELLO_SRC = """
            package demo;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            import jakarta.servlet.http.HttpSession;
            public class HelloServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    HttpSession session = req.getSession(true);
                    session.setAttribute("who", "OWC");
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("Hello from WAR:" + getServletConfig().getInitParameter("who")
                            + ";session=" + (session.getAttribute("who") != null));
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
    // 运行时编译 / 打包（与 DeploymentIntegrationTest 同模式）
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

    private Path buildWar(Path warFile, Path classesDir, String webXml) throws IOException {
        Files.createDirectories(warFile.getParent());
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(warFile))) {
            try (var stream = Files.walk(classesDir)) {
                for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                    String entry = "WEB-INF/classes/" + classesDir.relativize(file).toString().replace('\\', '/');
                    put(out, entry, Files.readAllBytes(file));
                }
            }
            put(out, "WEB-INF/web.xml", webXml.getBytes(StandardCharsets.UTF_8));
        }
        return warFile;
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

    private static void awaitContextsEmpty(OwcServer server, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (server.servletContainer() == null || server.servletContainer().contexts().isEmpty()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Servlet contexts not cleaned after undeploy");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------------
    // 采样
    // ------------------------------------------------------------------

    record Sample(int cycle, long heapUsedBytes, long heapCommittedBytes, long metaspaceUsedBytes,
                  int loadedClasses, int liveThreads, long openFds) {
    }

    private static Sample measure(int cycle) throws InterruptedException {
        System.gc();
        Thread.sleep(80);
        System.gc();
        Thread.sleep(30);
        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();
        long heapCommitted = runtime.totalMemory();
        long metaspace = -1;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if ("Metaspace".equals(pool.getName())) {
                metaspace = pool.getUsage().getUsed();
            }
        }
        int loadedClasses = ManagementFactory.getClassLoadingMXBean().getLoadedClassCount();
        int threads = ManagementFactory.getThreadMXBean().getThreadCount();
        long fds = -1;
        try {
            Object os = ManagementFactory.getOperatingSystemMXBean();
            if (os instanceof com.sun.management.UnixOperatingSystemMXBean unix) {
                fds = unix.getOpenFileDescriptorCount();
            }
        } catch (Throwable ignored) {
            fds = -1;
        }
        return new Sample(cycle, heapUsed, heapCommitted, metaspace, loadedClasses, threads, fds);
    }

    private static double mb(long bytes) {
        return Math.round(bytes / 1048576.0 * 10.0) / 10.0;
    }

    // ------------------------------------------------------------------

    @Test
    void repeatedDeployUndeployKeepsClassLoadersAndMemoryStable() throws Exception {
        Path base = tempDir.resolve("base");
        Path appBase = base.resolve("apps");
        Files.createDirectories(appBase);
        Path classes = compile("leak", Map.of("demo/HelloServlet.java", HELLO_SRC));
        Path war = buildWar(appBase.resolve("leak-app.war"), classes, HELLO_WEB_XML);

        // 泄漏场景用较小的 maxThreads=8：ThreadPoolExecutor 在 workerCount<corePoolSize 时会为每个新任务
        // 新建线程（标准 TPE 惰性扩容，封顶 corePoolSize，非泄漏）；预热到 core 后线程数应保持稳定。
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), "{\"limits\": {\"maxThreads\": 8}}", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0).deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build()).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        for (int i = 0; i < 8; i++) {
            get("/warmup-" + i);
        }
        HostDeployer deployer = server.deployer();
        awaitState(deployer, "/leak-app", DeploymentState.RUNNING, 8000);

        final int cycles = 15;
        List<Sample> samples = new ArrayList<>();
        java.util.Set<String> baselineThreads = null;
        for (int cycle = 0; cycle < cycles; cycle++) {
            if (cycle > 0) {
                deployer.deploy(war);
                awaitState(deployer, "/leak-app", DeploymentState.RUNNING, 8000);
            }
            HttpResponse<String> res = get("/leak-app/hello");
            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(res.body()).contains("Hello from WAR:OWC").contains("session=true");

            WeakReference<ClassLoader> reference = new WeakReference<>(deployer.classLoader("/leak-app"));
            assertThat(reference.get()).isNotNull();

            deployer.undeploy("/leak-app");
            assertThat(LeakDetector.isGarbageCollected(reference, 8000))
                    .as("cycle " + cycle + ": WebappClassLoader must be GC-able after undeploy")
                    .isTrue();
            awaitContextsEmpty(server, 5000);

            if (cycle == 2) {
                baselineThreads = new java.util.HashSet<>();
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    baselineThreads.add(t.getName());
                }
            }
            Sample sample = measure(cycle);
            samples.add(sample);
            System.out.printf("[leak] cycle=%d heapUsed=%.1fMB metaspace=%.1fMB loadedClasses=%d threads=%d fds=%d%n",
                    cycle, mb(sample.heapUsedBytes), mb(sample.metaspaceUsedBytes),
                    sample.loadedClasses, sample.liveThreads, sample.openFds);
        }

        // 趋势断言（跳过前 2 轮预热；允许 JIT/缓存等带来的小幅非泄漏增长）
        Sample baseline = samples.get(2);
        Sample last = samples.get(cycles - 1);
        long heapGrowth = last.heapUsedBytes - baseline.heapUsedBytes;
        long metaGrowth = last.metaspaceUsedBytes - baseline.metaspaceUsedBytes;
        int classGrowth = last.loadedClasses - baseline.loadedClasses;
        int threadGrowth = last.liveThreads - baseline.liveThreads;
        long fdGrowth = last.openFds >= 0 && baseline.openFds >= 0 ? last.openFds - baseline.openFds : 0;

        System.out.printf("[leak] growth(cycle2->cycle14): heap=%+.1fMB metaspace=%+.1fMB classes=%+d threads=%+d fds=%+d%n",
                mb(heapGrowth), mb(metaGrowth), classGrowth, threadGrowth, fdGrowth);

        java.util.Map<String, Integer> newThreads = new java.util.TreeMap<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (!baselineThreads.contains(t.getName())) {
                String norm = t.getName().replaceAll("-\\d+$", "-N");
                newThreads.merge(norm, 1, Integer::sum);
            }
        }
        System.out.println("[leak] new thread names (normalized): " + newThreads);

        assertThat(heapGrowth).as("heap used growth after GC (bytes)").isLessThan(32L * 1024 * 1024);
        assertThat(metaGrowth).as("metaspace growth (bytes)").isLessThan(16L * 1024 * 1024);
        assertThat(classGrowth).as("loaded class growth").isLessThan(1500);
        assertThat(threadGrowth).as("live thread growth").isLessThanOrEqualTo(8);
        assertThat(fdGrowth).as("open FD growth").isLessThanOrEqualTo(16);

        // 所有轮次后无残留 Context
        assertThat(server.servletContainer().contexts()).isEmpty();

        // 原始趋势数据（供报告引用；surefire 工作目录 = owc-tests 模块目录）
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Sample sample : samples) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("cycle", sample.cycle);
            row.put("heapUsedMB", mb(sample.heapUsedBytes));
            row.put("heapCommittedMB", mb(sample.heapCommittedBytes));
            row.put("metaspaceMB", mb(sample.metaspaceUsedBytes));
            row.put("loadedClasses", sample.loadedClasses);
            row.put("threads", sample.liveThreads);
            row.put("openFds", sample.openFds);
            rows.add(row);
        }
        StringBuilder json = new StringBuilder();
        json.append("{\n  \"cycles\": ").append(cycles).append(",\n  \"samples\": [\n");
        for (int i = 0; i < rows.size(); i++) {
            json.append("    ").append(toJson(rows.get(i)));
            if (i < rows.size() - 1) {
                json.append(',');
            }
            json.append('\n');
        }
        json.append("  ],\n  \"growthCycle2ToLast\": {\"heapMB\": ").append(mb(heapGrowth))
                .append(", \"metaspaceMB\": ").append(mb(metaGrowth))
                .append(", \"classes\": ").append(classGrowth)
                .append(", \"threads\": ").append(threadGrowth)
                .append(", \"fds\": ").append(fdGrowth).append("}\n}\n");
        Path out = Path.of("target", "leak-trend.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, json.toString(), StandardCharsets.UTF_8);
    }

    private static String toJson(Map<String, Object> row) {
        StringBuilder sb = new StringBuilder("{");
        int i = 0;
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (i++ > 0) {
                sb.append(", ");
            }
            sb.append('"').append(entry.getKey()).append("\": ");
            Object v = entry.getValue();
            if (v instanceof String s) {
                sb.append('"').append(s).append('"');
            } else {
                sb.append(v);
            }
        }
        return sb.append('}').toString();
    }
}
