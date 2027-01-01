package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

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

import owctest.web.InitGateListener;
import owctest.web.InitSessionCountListener;
import owctest.web.SessionCreatingErrorPageServlet;

/**
 * 上下文初始化期错误页 / session 加固回归（TODO：LegacyApp 部署窗口访问 → errorChain.jsp → getSession → 类初始化毒化）。
 *
 * <p>场景：热部署一个在 {@code contextInitialized} 中卡住的应用（模拟部署/初始化窗口），此时请求该 Context：
 * 容器按「上下文未 STARTED」直接返回纯 404，<b>不派发应用 error-page</b>（不执行错误页 JSP/Servlet），
 * 因而不会触发应用错误页里的 {@code getSession(true)}，不创建 session、无 {@code Set-Cookie: JSESSIONID}。
 * 初始化完成后再请求：404/500 应用错误页正常派发；不主动创建 session 的错误页响应不出现 JSESSIONID
 * （容器错误页派发本身不创建 session）；调用 {@code getSession(true)} 的错误页才创建 session（应用自身行为）。
 * 初始化失败（listener 抛错）后同样不派发错误页、不创建 session。</p>
 */
class InitErrorPageSessionIntegrationTest {

    @TempDir
    Path tempDir;

    private Path appsDir;
    private OwcServer server;
    private HttpClient http;

    private static final String SLOW = "/slowapp";
    private static final String FAIL = "/failapp";

    private static String webXml(boolean failInit) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <context-param><param-name>initGate.fail</param-name><param-value>%s</param-value></context-param>
                  <listener><listener-class>owctest.web.InitGateListener</listener-class></listener>
                  <listener><listener-class>owctest.web.InitSessionCountListener</listener-class></listener>
                  <servlet>
                    <servlet-name>error-session</servlet-name>
                    <servlet-class>owctest.web.SessionCreatingErrorPageServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>error-session</servlet-name><url-pattern>/error-session</url-pattern></servlet-mapping>
                  <servlet>
                    <servlet-name>error-plain</servlet-name>
                    <servlet-class>owctest.web.PlainErrorPageServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>error-plain</servlet-name><url-pattern>/error-plain</url-pattern></servlet-mapping>
                  <servlet>
                    <servlet-name>boom</servlet-name>
                    <servlet-class>owctest.web.InitBoomServlet</servlet-class>
                  </servlet>
                  <servlet-mapping><servlet-name>boom</servlet-name><url-pattern>/boom</url-pattern></servlet-mapping>
                  <error-page><error-code>404</error-code><location>/error-session</location></error-page>
                  <error-page><error-code>500</error-code><location>/error-plain</location></error-page>
                </web-app>
                """.formatted(failInit);
    }

    private void startEmptyAppBase() throws Exception {
        appsDir = tempDir.resolve("apps");
        Files.createDirectories(appsDir);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .deploy(appsDir)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(50).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    /** 把完整应用目录（含 web.xml）原子移入 appBase → 触发热部署；初始化在 contextInitialized 处被 gate 卡住。 */
    private void deployGatedApp(String name, boolean failInit) throws Exception {
        Path stage = tempDir.resolve("stage-" + name);
        Files.createDirectories(stage.resolve("WEB-INF"));
        Files.writeString(stage.resolve("WEB-INF").resolve("web.xml"), webXml(failInit), StandardCharsets.UTF_8);
        Files.move(stage, appsDir.resolve(name));
    }

    @AfterEach
    void tearDown() throws Exception {
        InitGateListener.release(SLOW);
        InitGateListener.release(FAIL);
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void await(java.util.function.BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(40);
        }
        fail("Timed out waiting for " + what);
    }

    private HttpResponse<String> awaitBodyContains(String path, String needle) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        String last = "";
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> response = get(path);
            last = response.statusCode() + ":" + response.body();
            if (response.body() != null && response.body().contains(needle)) {
                return response;
            }
            Thread.sleep(40);
        }
        fail("Timed out waiting for [" + needle + "] from " + path + "; last=" + last);
        return null;
    }

    // ------------------------------------------------------------------

    @Test
    void requestsDuringContextInitializationDoNotDispatchErrorPageOrCreateSession() throws Exception {
        InitGateListener.reset(SLOW);
        InitSessionCountListener.reset(SLOW);
        SessionCreatingErrorPageServlet.reset(SLOW);
        startEmptyAppBase();

        deployGatedApp("slowapp", false);
        await(() -> InitGateListener.isEntered(SLOW), "contextInitialized entered (deploy window)");

        // 初始化窗口内：404 与异常请求都只会得到容器纯 404；不派发应用 error-page → 不创建 session
        HttpResponse<String> during404 = get(SLOW + "/missing");
        assertThat(during404.statusCode()).isEqualTo(404);
        assertThat(during404.body()).isEqualTo("404 Not Found\n");
        assertThat(during404.headers().firstValue("set-cookie")).isEmpty();

        HttpResponse<String> duringBoom = get(SLOW + "/boom");
        assertThat(duringBoom.statusCode()).isEqualTo(404);
        assertThat(duringBoom.body()).isEqualTo("404 Not Found\n");
        assertThat(duringBoom.headers().firstValue("set-cookie")).isEmpty();

        assertThat(SessionCreatingErrorPageServlet.hits(SLOW)).isZero();
        assertThat(InitSessionCountListener.created(SLOW)).isZero();

        // 放行初始化 → 应用可服务；应用自己的 404 错误页（会 getSession(true)）才派发并创建 session
        InitGateListener.release(SLOW);
        // 初始化完成后的第一次请求（await 轮询的命中响应）即应用自己的 404 错误页
        HttpResponse<String> after404 = awaitBodyContains(SLOW + "/missing", "errorPage=session");
        assertThat(after404.statusCode()).isEqualTo(404);
        assertThat(after404.headers().firstValue("set-cookie").orElse("")).contains("JSESSIONID=");
        assertThat(after404.body())
                .contains("errorPage=session")
                .contains("contextPath=/slowapp")
                .contains("dispatcherType=ERROR")
                .contains("isError=true")
                .contains("errorStatus=404")
                .contains("errorRequestURI=/slowapp/missing")
                .contains("session=true");
        assertThat(SessionCreatingErrorPageServlet.hits(SLOW)).isEqualTo(1);
        assertThat(InitSessionCountListener.created(SLOW)).isEqualTo(1);

        // 不主动创建 session 的 500 错误页：容器错误页派发本身不创建 session → 无 Set-Cookie
        HttpResponse<String> afterBoom = get(SLOW + "/boom");
        assertThat(afterBoom.statusCode()).isEqualTo(500);
        assertThat(afterBoom.headers().firstValue("set-cookie")).isEmpty();
        assertThat(afterBoom.body())
                .contains("errorPage=plain")
                .contains("contextPath=/slowapp")
                .contains("dispatcherType=ERROR")
                .contains("isError=true")
                .contains("errorStatus=500")
                .contains("errorRequestURI=/slowapp/boom")
                .contains("sessionExisting=false");
        assertThat(InitSessionCountListener.created(SLOW)).isEqualTo(1);
    }

    @Test
    void failedContextInitializationDoesNotDispatchErrorPageOrCreateSession() throws Exception {
        InitGateListener.reset(FAIL);
        InitSessionCountListener.reset(FAIL);
        SessionCreatingErrorPageServlet.reset(FAIL);
        startEmptyAppBase();

        deployGatedApp("failapp", true);
        await(() -> InitGateListener.isEntered(FAIL), "contextInitialized entered (fail app)");

        HttpResponse<String> during = get(FAIL + "/missing");
        assertThat(during.statusCode()).isEqualTo(404);
        assertThat(during.body()).isEqualTo("404 Not Found\n");
        assertThat(during.headers().firstValue("set-cookie")).isEmpty();
        assertThat(SessionCreatingErrorPageServlet.hits(FAIL)).isZero();
        assertThat(InitSessionCountListener.created(FAIL)).isZero();

        InitGateListener.release(FAIL);
        await(() -> {
            HostDeployer deployer = server.deployer();
            DeploymentStatus status = deployer.status(FAIL);
            return status != null && status.state() == DeploymentState.FAILED;
        }, "deployment FAILED after contextInitialized throws");

        // 初始化失败后：应用不可用，仍不派发错误页、不创建 session
        HttpResponse<String> after = get(FAIL + "/missing");
        assertThat(after.statusCode()).isEqualTo(404);
        assertThat(after.body()).isEqualTo("404 Not Found\n");
        assertThat(after.headers().firstValue("set-cookie")).isEmpty();
        assertThat(SessionCreatingErrorPageServlet.hits(FAIL)).isZero();
        assertThat(InitSessionCountListener.created(FAIL)).isZero();
    }
}
