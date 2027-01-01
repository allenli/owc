package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.EnumSet;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.cli.CliMain;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.security.Pbkdf2PasswordHash;

/**
 * Phase 6：owc-cli 经管理 API 的端到端测试（health/status/apps/deploy/reload/undeploy/shutdown）。
 */
class CliManagementIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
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

    private record CliResult(int code, String out, String err) {
    }

    private CliResult cli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = CliMain.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new CliResult(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private void prepare() throws Exception {
        baseDir = tempDir.resolve("base");
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        Path users = conf.resolve("mgmt-users");
        Files.writeString(users, "admin:admin:" + hasher.hash("admin-token") + "\n"
                + "viewer:viewer:" + hasher.hash("viewer-token") + "\n");
        Files.setPosixFilePermissions(users, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
        // 本测试在数百毫秒内连续发出 >10 个管理面请求（health/status/apps/deploy/reload/undeploy/shutdown…），
        // 会命中默认 management.rateLimitPerSec=10 而偶发 429（限流语义由 ManagementIntegrationTest 覆盖）。
        // 这里显式放宽本测试的限流阈值，消除时序相关的偶发失败。
        Files.writeString(conf.resolve("server.json"),
                "{\"management\": {\"rateLimitPerSec\": 500}}", StandardCharsets.UTF_8);
        appBase = baseDir.resolve("apps");
        Files.createDirectories(appBase);
    }

    private void start() throws Exception {
        prepare();
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).management(0)
                .deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
    }

    private String url() {
        return "http://127.0.0.1:" + server.management().port();
    }

    /** 构建展开目录应用：appBase/cli-app/WEB-INF/classes/demo/CliServlet.class + web.xml → GET /cli-app/hello。 */
    private Path buildExplodedApp() throws Exception {
        Path appDir = appBase.resolve("cli-app");
        Path classes = appDir.resolve("WEB-INF").resolve("classes");
        Files.createDirectories(classes.resolve("demo"));
        Path src = tempDir.resolve("cli-src").resolve("demo").resolve("CliServlet.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, """
                package demo;
                import java.io.IOException;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                public class CliServlet extends HttpServlet {
                    @Override
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                        resp.setContentType("text/plain;charset=UTF-8");
                        resp.getWriter().write("cli-hello");
                    }
                }
                """, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        int rc = compiler.run(null, null, null, "-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path"), src.toString());
        assertThat(rc).isZero();
        Files.writeString(appDir.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>cli</servlet-name><servlet-class>demo.CliServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>cli</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
                </web-app>
                """, StandardCharsets.UTF_8);
        return appDir;
    }

    @Test
    void cliDrivesManagementApiEndToEnd() throws Exception {
        start();
        String url = url();

        // health（公开端点，无需 token）
        CliResult health = cli("health", "--url", url);
        assertThat(health.code()).isZero();
        assertThat(health.out()).contains("\"status\" : \"UP\"").contains("liveness");

        // 未认证 → 非零退出并提示 401
        CliResult unauthorized = cli("status", "--url", url, "--token", "wrong-token");
        assertThat(unauthorized.code()).isEqualTo(2);
        assertThat(unauthorized.err()).contains("401");

        CliResult status = cli("status", "--url", url, "--token", "viewer-token");
        assertThat(status.code()).isZero();
        assertThat(status.out()).contains("OpenWeb Container").contains("httpPort");

        // 空应用列表
        CliResult emptyApps = cli("apps", "--url", url, "--token", "viewer-token");
        assertThat(emptyApps.code()).isZero();
        assertThat(emptyApps.out()).contains("\"applications\" : [ ]");

        // 部署（operator 权限）
        Path appDir = buildExplodedApp();
        CliResult deploy = cli("deploy", appDir.toString(), "--url", url, "--token", "operator-missing");
        // operator 用户不存在：上一步用 viewer 也可以尝试 → 403（退出码 2）
        assertThat(deploy.code()).isEqualTo(2);

        // 用 admin 部署（admin 可执行 operator 操作）
        CliResult deployAdmin = cli("deploy", appDir.toString(), "--url", url, "--token", "admin-token");
        assertThat(deployAdmin.code()).isZero();
        assertThat(deployAdmin.out()).contains("/cli-app").contains("RUNNING");

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        HttpResponse<String> page = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/cli-app/hello")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).isEqualTo("cli-hello");

        CliResult apps = cli("apps", "--url", url, "--token", "viewer-token");
        assertThat(apps.code()).isZero();
        assertThat(apps.out()).contains("/cli-app").contains("RUNNING");

        CliResult reload = cli("reload", "/cli-app", "--url", url, "--token", "admin-token");
        assertThat(reload.code()).isZero();
        assertThat(reload.out()).contains("/cli-app");

        CliResult undeploy = cli("undeploy", "/cli-app", "--url", url, "--token", "admin-token");
        assertThat(undeploy.code()).isZero();
        assertThat(undeploy.out()).contains("UNDEPLOYED");

        // viewer 不能部署 → 403 → 退出码 2
        CliResult forbidden = cli("deploy", appDir.toString(), "--url", url, "--token", "viewer-token");
        assertThat(forbidden.code()).isEqualTo(2);
        assertThat(forbidden.err()).contains("403");

        // 管理 API 优雅关闭
        CliResult shutdown = cli("shutdown", "--url", url, "--token", "admin-token");
        assertThat(shutdown.code()).as("shutdown out=[" + shutdown.out() + "] err=[" + shutdown.err() + "]").isZero();
        assertThat(shutdown.out()).contains("shutting-down");

        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline
                && server.getState() != LifecycleState.STOPPED
                && server.getState() != LifecycleState.DESTROYED) {
            Thread.sleep(50);
        }
        assertThat(server.getState()).isIn(LifecycleState.STOPPED, LifecycleState.DESTROYED);
    }
}
