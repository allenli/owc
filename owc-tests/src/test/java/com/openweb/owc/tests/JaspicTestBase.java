package com.openweb.owc.tests;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

import owctest.web.jaspic.JaspicRecorder;

/**
 * Jakarta Authentication 3.0 Servlet profile 对齐集成测试的公共夹具：
 * 部署一个含 {@code JaspicSamListener}（registerServerAuthModule）与 {@code JaspicProbeServlet} 的 Web 应用，
 * 使用嵌入式 OWC + JDK HttpClient 发真实 HTTP 请求。自建对齐测试 —— 不是官方 TCK。
 */
abstract class JaspicTestBase {

    @TempDir
    protected Path tempDir;

    protected OwcServer server;
    protected HttpClient http;
    protected String appName;

    protected static final String SAM_LISTENER = "owctest.web.jaspic.JaspicSamListener";
    protected static final String WRAPPING_LISTENER = "owctest.web.jaspic.JaspicWrappingListener";

    @AfterEach
    void stopServer() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
            server = null;
        }
    }

    protected void deploy() throws Exception {
        deploy("jaspic-app", SAM_LISTENER, "");
    }

    protected void deploy(String name, String listenerClass, String extraWebXml) throws Exception {
        this.appName = name;
        Path apps = tempDir.resolve("apps");
        Path app = apps.resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml(listenerClass, extraWebXml),
                StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .deploy(apps)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/public/servlet?ping=1");
        JaspicRecorder.reset();
    }

    private static String webXml(String listenerClass, String extraWebXml) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <listener><listener-class>%s</listener-class></listener>
                  <servlet>
                    <servlet-name>jaspicProbe</servlet-name>
                    <servlet-class>owctest.web.jaspic.JaspicProbeServlet</servlet-class>
                    <async-supported>true</async-supported>
                  </servlet>
                  <servlet-mapping><servlet-name>jaspicProbe</servlet-name><url-pattern>/protected/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>jaspicProbe</servlet-name><url-pattern>/public/*</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>jaspicProbe</servlet-name><url-pattern>/forwardedServlet</url-pattern></servlet-mapping>
                  <servlet-mapping><servlet-name>jaspicProbe</servlet-name><url-pattern>/includedServlet</url-pattern></servlet-mapping>
                  %s
                  <security-constraint>
                    <web-resource-collection>
                      <web-resource-name>protected</web-resource-name>
                      <url-pattern>/protected/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>architect</role-name></auth-constraint>
                  </security-constraint>
                  <security-role><role-name>architect</role-name></security-role>
                </web-app>
                """.formatted(listenerClass, extraWebXml == null ? "" : extraWebXml);
    }

    /** 应用内路径 → 带 context path 的完整路径。 */
    protected String path(String withinApp) {
        return "/" + appName + withinApp;
    }

    protected URI uri(String fullPath) {
        return URI.create("http://127.0.0.1:" + server.port() + fullPath);
    }

    protected HttpResponse<String> get(String withinApp) throws Exception {
        return get(withinApp, null);
    }

    protected HttpResponse<String> get(String withinApp, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path(withinApp)))
                .timeout(Duration.ofSeconds(20)).GET();
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    protected static String cookieOf(HttpResponse<String> response, String previous) {
        for (String sc : response.headers().allValues("set-cookie")) {
            Matcher m = Pattern.compile("(JSESSIONID=[^;]+)").matcher(sc);
            if (m.find()) {
                return m.group(1);
            }
        }
        return previous;
    }

    private void awaitDeployed(String withinApp) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri(path(withinApp)))
                        .timeout(Duration.ofSeconds(5)).GET().build();
                if (http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode() != 404) {
                    return;
                }
            } catch (Exception ignored) {
                // 未就绪
            }
            Thread.sleep(100);
        }
        throw new AssertionError("JASPIC test app not deployed in time: " + withinApp);
    }
}
