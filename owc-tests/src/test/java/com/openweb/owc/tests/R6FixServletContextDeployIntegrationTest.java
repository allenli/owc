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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

import owctest.web.R6TldListener;

/**
 * Round-1 ServletContext 部署语义回归（Servlet 6.0 TCK 对应簇）：
 * <ul>
 *   <li>{@code <default-context-path>} 决定 context path（TCK default-context-path）；</li>
 *   <li>{@code <display-name>} → {@code getServletContextName()}（TCK getServletContextName）；</li>
 *   <li>web.xml {@code version="5.0"} → {@code getEffectiveMajorVersion()==5}（TCK servletcontext-version）；</li>
 *   <li>{@code <mime-mapping>} → {@code getMimeType()}（TCK GetMimeTypeTest）；</li>
 *   <li>属性 {@code jakarta.servlet.context.tempdir} 指向存在的目录（TCK GetServletTempDirTest）；</li>
 *   <li>TLD {@code <listener>} 监听器被调用，但按非声明式监听器受限（contextInitialized 中程序化配置 → UOE；TCK servletcontext40 addJspContextListenerInTLD/setSessionTimeoutContextListenerInTLD）。</li>
 * </ul>
 */
class R6FixServletContextDeployIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    @AfterEach
    void tearDown() throws Exception {
        R6TldListener.RESULT.set("");
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    private static final String WEB_XML_TEMPLATE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="5.0">
              <display-name>SerJaxSerServletContext</display-name>
              %s
              <servlet>
                <servlet-name>info</servlet-name>
                <servlet-class>owctest.web.R6ServletContextInfoServlet</servlet-class>
              </servlet>
              <servlet-mapping>
                <servlet-name>info</servlet-name>
                <url-pattern>/echo</url-pattern>
              </servlet-mapping>
            </web-app>
            """;

    private void writeWebapp(String name, String extra) throws IOException {
        Path app = tempDir.resolve("base").resolve("apps").resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"),
                WEB_XML_TEMPLATE.formatted(extra), StandardCharsets.UTF_8);
    }

    /** 写入 WEB-INF/lib/tagfile.jar，其中 META-INF/listener.tld 声明 {@link R6TldListener}。 */
    private void writeTldListenerJar(String name) throws IOException {
        Path lib = tempDir.resolve("base").resolve("apps").resolve(name).resolve("WEB-INF").resolve("lib");
        Files.createDirectories(lib);
        String tld = """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.2</tlib-version>
                  <short-name>RegressionListener</short-name>
                  <listener>
                    <listener-class>owctest.web.R6TldListener</listener-class>
                  </listener>
                </taglib>
                """;
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(lib.resolve("tagfile.jar")))) {
            zip.putNextEntry(new ZipEntry("META-INF/listener.tld"));
            zip.write(tld.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    private void start() throws Exception {
        Path base = tempDir.resolve("base");
        writeWebapp("appname", """
                <default-context-path>/customCtx</default-context-path>
                <mime-mapping>
                  <extension>class</extension>
                  <mime-type>application/x-java-class</mime-type>
                </mime-mapping>
                """);
        writeWebapp("tldapp", "");
        writeTldListenerJar("tldapp");
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        awaitDeployed("/customCtx/echo");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get(path).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    @Test
    void descriptorMetadataDefaultContextPathMimeTempDirAndTldListenerRestriction() throws Exception {
        start();

        HttpResponse<String> info = get("/customCtx/echo");
        assertThat(info.statusCode()).isEqualTo(200);
        assertThat(info.body())
                .contains("ctxPath=/customCtx\n")
                .contains("name=SerJaxSerServletContext\n")
                .contains("version=5.0\n")
                .contains("mime=application/x-java-class\n")
                .contains("tempdir=exists\n");
        // <default-context-path> 覆盖制品名：原目录名不再映射
        assertThat(get("/appname/echo").statusCode()).isEqualTo(404);

        // TLD <listener> 已被调用（不是被忽略），且其 contextInitialized 中程序化配置受限 → UOE
        HttpResponse<String> tld = get("/tldapp/echo");
        assertThat(tld.statusCode()).isEqualTo(200);
        assertThat(R6TldListener.RESULT.get()).isEqualTo("uoe");
    }
}
