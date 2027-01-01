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
import java.util.List;
import java.util.Map;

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
import com.openweb.owc.deployer.HostDeployer;

/**
 * 周期泄漏检测（2026-12-26）：{@code HostDeployer} 默认每 60s 对当前已部署应用调用
 * {@code LeakDetector.cleanup}（系统属性 {@code owc.leakDetectIntervalMs} 可覆盖；&lt;=0 禁用），
 * stop 时取消任务。
 *
 * <p>用「webapp 注册自己的 JDBC Driver」制造可清理的真实泄漏：Driver 类由 WebappClassLoader 加载，
 * 周期 cleanup 经 TCCL 注销它并返回计数 → 断言 WARN/指标（{@code owc.deployer.leakDetect.*}）与
 * 清理有效性；再注册可再次被清理，证明任务在周期运行。</p>
 */
class LeakDetectPeriodicIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private String savedInterval;

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (server != null) {
                if (server.getState() == LifecycleState.STARTED) {
                    server.stop();
                }
                if (server.getState() != LifecycleState.DESTROYED) {
                    server.destroy();
                }
            }
        } finally {
            server = null;
            restoreInterval();
        }
    }

    private void restoreInterval() {
        if (savedInterval == null) {
            System.clearProperty(HostDeployer.LEAK_DETECT_INTERVAL_PROPERTY);
        } else {
            System.setProperty(HostDeployer.LEAK_DETECT_INTERVAL_PROPERTY, savedInterval);
        }
    }

    private void setInterval(String value) {
        if (savedInterval == null) {
            savedInterval = System.getProperty(HostDeployer.LEAK_DETECT_INTERVAL_PROPERTY);
        }
        System.setProperty(HostDeployer.LEAK_DETECT_INTERVAL_PROPERTY, value);
    }

    // ------------------------------------------------------------------
    // 1. 周期任务运行：清理 webapp JDBC Driver 泄漏 + 指标/计数 + stop 取消
    // ------------------------------------------------------------------

    @Test
    void periodicLeakDetectionCleansWebappJdbcDriverAndStopsOnShutdown() throws Exception {
        // 默认间隔 60s（未设属性）
        System.clearProperty(HostDeployer.LEAK_DETECT_INTERVAL_PROPERTY);
        assertThat(HostDeployer.leakDetectIntervalMs()).isEqualTo(60_000L);

        setInterval("100");
        assertThat(HostDeployer.leakDetectIntervalMs()).isEqualTo(100L);

        Path appBase = tempDir.resolve("apps");
        writeExplodedLeakApp(appBase.resolve("leakdemo"));
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        HostDeployer deployer = server.deployer();
        assertThat(deployer).isNotNull();
        awaitState(deployer, "/leakdemo", DeploymentState.RUNNING, 5000);

        // 触发应用把自身类加载器加载的 JDBC Driver 注册到 DriverManager（真实泄漏源）
        HttpResponse<String> reg = get("/leakdemo/register");
        assertThat(reg.statusCode()).as("body=" + reg.body()).isEqualTo(200);
        assertThat(reg.body()).isEqualTo("registered");

        long runs0 = deployer.leakDetectRuns();
        // 周期任务（100ms）应在 5s 内运行并清理到该 Driver
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && deployer.leakDetectLeaksFound() < 1) {
            Thread.sleep(20);
        }
        assertThat(deployer.leakDetectRuns()).as("periodic task runs").isGreaterThan(runs0);
        assertThat(deployer.leakDetectLeaksFound()).as("JDBC driver leak cleaned").isGreaterThanOrEqualTo(1L);

        // 同源指标（/api/v1/metrics 读取同一 registry）
        var snapshot = server.metricsRegistry().snapshot();
        assertThat(snapshot.contains("owc.deployer.leakDetect.runs")).isTrue();
        assertThat(snapshot.contains("owc.deployer.leakDetect.leaks")).isTrue();
        assertThat(snapshot.get("owc.deployer.leakDetect.runs")).isGreaterThan((double) runs0);
        assertThat(snapshot.get("owc.deployer.leakDetect.leaks")).isGreaterThanOrEqualTo(1.0);

        // 再次触发注册 → 下一轮周期任务再次清理（证明任务持续调度，而非一次性）
        long leaks1 = deployer.leakDetectLeaksFound();
        HttpResponse<String> reg2 = get("/leakdemo/register");
        assertThat(reg2.statusCode()).isEqualTo(200);
        long deadline2 = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline2 && deployer.leakDetectLeaksFound() <= leaks1) {
            Thread.sleep(20);
        }
        assertThat(deployer.leakDetectLeaksFound()).as("second leak cleaned by later periodic run")
                .isGreaterThan(leaks1);

        // stop 取消周期任务：stop 返回后不再有新轮次
        server.stop();
        long runsAfterStop = deployer.leakDetectRuns();
        Thread.sleep(450); // > 4 个周期
        assertThat(deployer.leakDetectRuns()).as("periodic leak detection cancelled on stop")
                .isEqualTo(runsAfterStop);
        assertThat(server.getState()).isEqualTo(LifecycleState.STOPPED);
    }

    // ------------------------------------------------------------------
    // 2. <=0 禁用；非法值回退默认
    // ------------------------------------------------------------------

    @Test
    void nonPositiveIntervalDisablesPeriodicTask() throws Exception {
        setInterval("0");
        assertThat(HostDeployer.leakDetectIntervalMs()).isZero();

        Path appBase = tempDir.resolve("apps");
        writeExplodedLeakApp(appBase.resolve("leakdemo"));
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        HostDeployer deployer = server.deployer();
        awaitState(deployer, "/leakdemo", DeploymentState.RUNNING, 5000);

        Thread.sleep(400); // > 4 个（若为 100ms 的）周期
        assertThat(deployer.leakDetectRuns()).as("disabled: no periodic runs").isZero();
        assertThat(deployer.leakDetectLeaksFound()).isZero();

        // 非法值 → 回退默认 60s（不会变成 0 / 负值）
        setInterval("not-a-number");
        assertThat(HostDeployer.leakDetectIntervalMs()).isEqualTo(60_000L);
        setInterval("-1");
        assertThat(HostDeployer.leakDetectIntervalMs()).isNegative();
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private void awaitState(HostDeployer deployer, String contextPath, DeploymentState expected, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        DeploymentState last = null;
        while (System.currentTimeMillis() < deadline) {
            var status = deployer.status(contextPath);
            last = status == null ? null : status.state();
            if (last == expected) {
                return;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Timed out waiting for state " + expected + " on [" + contextPath + "], last=" + last);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <servlet>
                <servlet-name>leak</servlet-name>
                <servlet-class>demo.LeakServlet</servlet-class>
              </servlet>
              <servlet-mapping><servlet-name>leak</servlet-name><url-pattern>/register</url-pattern></servlet-mapping>
            </web-app>
            """;

    private static final String LEAK_SERVLET_SRC = """
            package demo;
            import java.io.IOException;
            import java.sql.DriverManager;
            import java.sql.SQLException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class LeakServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    try {
                        // 每次请求注册一个由 WebappClassLoader 加载的 JDBC Driver（典型卸载泄漏源）
                        DriverManager.registerDriver(new LeakDriver());
                    } catch (SQLException e) {
                        throw new IOException(e);
                    }
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.getWriter().write("registered");
                }
            }
            """;

    private static final String LEAK_DRIVER_SRC = """
            package demo;
            import java.sql.Connection;
            import java.sql.Driver;
            import java.sql.DriverPropertyInfo;
            import java.sql.SQLException;
            import java.sql.SQLFeatureNotSupportedException;
            import java.util.Properties;
            import java.util.logging.Logger;
            public class LeakDriver implements Driver {
                @Override public Connection connect(String url, Properties info) { return null; }
                @Override public boolean acceptsURL(String url) { return false; }
                @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
                @Override public int getMajorVersion() { return 1; }
                @Override public int getMinorVersion() { return 0; }
                @Override public boolean jdbcCompliant() { return false; }
                @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
                    throw new SQLFeatureNotSupportedException();
                }
            }
            """;

    /** 编译 demo.LeakDriver / demo.LeakServlet 并写入展开式 webapp（目录部署）。 */
    private void writeExplodedLeakApp(Path appDir) throws Exception {
        Path classesDir = appDir.resolve("WEB-INF").resolve("classes");
        Path srcDir = tempDir.resolve("src").resolve("leakdemo");
        Files.createDirectories(classesDir);
        Files.createDirectories(srcDir.resolve("demo"));
        List<Path> sources = new ArrayList<>();
        for (Map.Entry<String, String> e : Map.of(
                "demo/LeakDriver.java", LEAK_DRIVER_SRC,
                "demo/LeakServlet.java", LEAK_SERVLET_SRC).entrySet()) {
            Path src = srcDir.resolve(e.getKey());
            Files.writeString(src, e.getValue(), StandardCharsets.UTF_8);
            sources.add(src);
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler not available");
        }
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(classesDir.toString());
        args.add("-classpath");
        args.add(System.getProperty("java.class.path"));
        for (Path src : sources) {
            args.add(src.toString());
        }
        int rc = compiler.run(null, null, null, args.toArray(new String[0]));
        assertThat(rc).as("javac exit code for leakdemo").isZero();
        Files.writeString(appDir.resolve("WEB-INF").resolve("web.xml"), WEB_XML, StandardCharsets.UTF_8);
    }
}
