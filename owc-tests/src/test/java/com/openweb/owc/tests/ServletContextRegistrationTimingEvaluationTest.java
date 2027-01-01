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
import com.openweb.owc.deployer.DeploymentStatus;

/**
 * 第三轮 J 评估记录：{@code ServletContext.addServlet/addFilter/addListener} 的规范调用时机
 * （Servlet 6.0 §4.4 / {@code ServletContext} Javadoc）。
 *
 * <p>TCK-D 修复后（Servlet 6.0 §4.4）：</p>
 * <ul>
 *   <li>{@code StandardContext} 在所有 {@code ServletContextListener.contextInitialized} 之后才
 *       {@code freeze()}；声明式监听器（web.xml/web-fragment/@WebListener）在 contextInitialized 中
 *       addServlet/addFilter/addListener/setInitParameter/setSessionTrackingModes/SessionCookieConfig
 *       均成功，注册的组件在启动后生效；</li>
 *   <li>程序化加入的监听器（SCI 中 addListener）在 contextInitialized 中调用配置 API 抛
 *       {@code UnsupportedOperationException}（见 TckDeployCoreRegressionTest / TCK sci 用例）；</li>
 *   <li>Context 初始化完成后（Servlet 请求处理期间）调用 add* 仍抛 {@code IllegalStateException}。</li>
 * </ul>
 */
class ServletContextRegistrationTimingEvaluationTest {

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

    private static final String ADDING_LISTENER_SRC = """
            package eval;
            import jakarta.servlet.ServletContext;
            import jakarta.servlet.ServletContextEvent;
            import jakarta.servlet.ServletContextListener;
            import jakarta.servlet.annotation.WebListener;
            @WebListener
            public class AddingListener implements ServletContextListener {
                @Override
                public void contextInitialized(ServletContextEvent event) {
                    ServletContext ctx = event.getServletContext();
                    ctx.addServlet("late", LateServlet.class).addMapping("/late");
                }
            }
            """;

    private static final String LATE_SERVLET_SRC = """
            package eval;
            import java.io.IOException;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            public class LateServlet extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    resp.getWriter().write("late-ok");
                }
            }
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

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------------
    // 1. @WebListener 的 contextInitialized 调 addServlet：按 Servlet 6.0 §4.4 允许 → 注册生效
    //    （TCK-D D1/D2 修复：freeze 后移到 contextInitialized 之后）
    // ------------------------------------------------------------------

    @Test
    void webListenerInContextInitializedCanRegisterServlet() throws Exception {
        Path base = tempDir.resolve("base-listener-eval");
        Path app = base.resolve("apps").resolve("listener-eval");
        Path classes = compile("listener-eval", Map.of(
                "eval/AddingListener.java", ADDING_LISTENER_SRC,
                "eval/LateServlet.java", LATE_SERVLET_SRC));
        Path target = app.resolve("WEB-INF").resolve("classes");
        try (var stream = Files.walk(classes)) {
            for (Path file : stream.filter(Files::isRegularFile).toList()) {
                Path dest = target.resolve(classes.relativize(file).toString());
                Files.createDirectories(dest.getParent());
                Files.copy(file, dest);
            }
        }

        server = OwcServerBuilder.create().baseDir(base).port(0).deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build()).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        long deadline = System.currentTimeMillis() + 10_000;
        DeploymentStatus st = null;
        while (System.currentTimeMillis() < deadline) {
            st = server.deployer().status("/listener-eval");
            if (st != null && st.state() != DeploymentState.DEPLOYING) {
                break;
            }
            Thread.sleep(50);
        }
        // 规范：contextInitialized 期间允许 addServlet/addMapping；freeze 在其后 → 部署成功且新 servlet 可达。
        assertThat(st).isNotNull();
        assertThat(st.state()).as("message=" + st.message()).isEqualTo(DeploymentState.RUNNING);
        assertThat(server.servletContainer().context("/listener-eval")).isNotNull();
        HttpResponse<String> late = get("/listener-eval/late");
        assertThat(late.statusCode()).as("body=" + late.body()).isEqualTo(200);
        assertThat(late.body()).isEqualTo("late-ok");
        assertThat(server.deployer().mountedWarFileSystems()).isZero();
    }

    // ------------------------------------------------------------------
    // 2. 请求处理中（Servlet）调用 add* → 当前 ISE；嵌入 builder 初始化前 add* 仍可用
    // ------------------------------------------------------------------

    @Test
    void servletCallingRegistrationApisGetsIllegalStateExceptionWhileBuilderRegistrationWorks() throws Exception {
        Path base = tempDir.resolve("base-late-eval");
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .webapp(ctx -> ctx.addServlet("probe", owctest.web.LateRegistrationProbeServlet.class)
                        .addMapping("/probe"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        // builder（context 初始化前）注册的 servlet 正常可达；servlet 内调用 add* 当前均抛 IllegalStateException。
        HttpResponse<String> res = get("/probe");
        assertThat(res.statusCode()).as("body=" + res.body()).isEqualTo(200);
        assertThat(res.body()).isEqualTo(
                "addServlet=IllegalStateException;addFilter=IllegalStateException;addListener=IllegalStateException");
    }
}
