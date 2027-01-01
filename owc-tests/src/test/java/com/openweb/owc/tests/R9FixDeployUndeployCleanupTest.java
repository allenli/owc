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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
 * R9-DEPLOY-03 修复回归：undeploy / 失败部署后清理 work/deploy/deployed/&lt;ctx&gt; 与按 context 隔离的
 * JSP 编译 work（work/deploy/jsp/&lt;contextKey&gt;）；不触碰 appBase 原 WAR / 目录部署。
 */
class R9FixDeployUndeployCleanupTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private Path baseDir;
    private Path appBase;

    private static final String EMPTY_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
            </web-app>
            """;

    @AfterEach
    void tearDown() throws Exception {
        stopServer();
    }

    private void stopServer() throws Exception {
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

    private void startServer(DeployerConfig config) throws Exception {
        baseDir = tempDir.resolve("base");
        appBase = baseDir.resolve("apps");
        Files.createDirectories(appBase);
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase)
                .deployerConfig(config).start();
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

    private Path tinyWar(Path warFile, String webXml) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", webXml.getBytes(StandardCharsets.UTF_8));
        entries.put("secret-static.txt", "stale-extracted-content".getBytes(StandardCharsets.UTF_8));
        entries.put("WEB-INF/src/ServerSecret.java", "class ServerSecret {}".getBytes(StandardCharsets.UTF_8));
        writeZip(warFile, entries);
        return warFile;
    }

    private Path jspWar(Path warFile, String marker) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        entries.put("index.jsp", ("<html><body>" + marker + ":<%= 1 + 2 %></body></html>")
                .getBytes(StandardCharsets.UTF_8));
        writeZip(warFile, entries);
        return warFile;
    }

    private static HttpResponse<String> get(OwcServer server, String path) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static long countRegularFiles(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return 0;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void undeployRemovesExpandedApplicationDirectoryAndKeepsOriginalWar() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true).build());
        HostDeployer deployer = server.deployer();
        Path war = tinyWar(tempDir.resolve("leftover.war"), EMPTY_WEB_XML);
        Path expanded = baseDir.resolve("work").resolve("deploy").resolve("deployed").resolve("leftover");

        assertThat(deployer.deploy(war).state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(expanded).isDirectory();
        assertThat(expanded.resolve("secret-static.txt")).exists();

        deployer.undeploy("/leftover");
        assertThat(deployer.status("/leftover").state()).isEqualTo(DeploymentState.UNDEPLOYED);
        assertThat(Files.exists(expanded)).as("expanded dir must be removed after undeploy").isFalse();
        assertThat(Files.exists(war)).as("original WAR in apps/ must remain").isTrue();
        assertThat(server.servletContainer().context("/leftover")).isNull();
    }

    @Test
    void failedDeployAfterExtractionRemovesExpandedApplicationDirectory() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true).build());
        HostDeployer deployer = server.deployer();
        // malformed web.xml: extraction succeeds, parsing fails afterwards
        Path war = tinyWar(tempDir.resolve("badextract.war"),
                "<web-app><servlet><servlet-name>x</servlet-name></servlet></web-app>");
        Path expanded = baseDir.resolve("work").resolve("deploy").resolve("deployed").resolve("badextract");

        assertThatThrownBy(() -> deployer.deploy(war)).isInstanceOf(DeployException.class);
        assertThat(deployer.status("/badextract").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(Files.exists(expanded)).as("failed deploy must not leave expanded dir").isFalse();
        assertThat(Files.exists(war)).as("original WAR must remain").isTrue();
    }

    @Test
    void jspWorkIsPerContextAndRemovedOnUndeployWithoutAffectingOtherContext() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true).build());
        HostDeployer deployer = server.deployer();
        Path jsps = baseDir.resolve("work").resolve("deploy").resolve("jsp");

        Path warA = jspWar(tempDir.resolve("jspctx.war"), "jsp-a");
        Path warB = jspWar(tempDir.resolve("otherjsp.war"), "jsp-b");
        assertThat(deployer.deploy(warA).state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(deployer.deploy(warB).state()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> resA = get(server, "/jspctx/index.jsp");
        assertThat(resA.statusCode()).as("body=" + resA.body()).isEqualTo(200);
        assertThat(resA.body()).contains("jsp-a:3");
        HttpResponse<String> resB = get(server, "/otherjsp/index.jsp");
        assertThat(resB.statusCode()).as("body=" + resB.body()).isEqualTo(200);
        assertThat(resB.body()).contains("jsp-b:3");
        assertThat(countRegularFiles(jsps)).as("JSP compile work should exist per context").isGreaterThan(0);

        deployer.undeploy("/jspctx");
        assertThat(Files.exists(baseDir.resolve("work").resolve("deploy").resolve("deployed").resolve("jspctx")))
                .isFalse();
        // 另一个 context 的 JSP 仍可服务（其 work 不被误删）
        HttpResponse<String> resB2 = get(server, "/otherjsp/index.jsp");
        assertThat(resB2.statusCode()).as("body=" + resB2.body()).isEqualTo(200);
        assertThat(resB2.body()).contains("jsp-b:3");
        assertThat(countRegularFiles(jsps)).isGreaterThan(0);

        deployer.undeploy("/otherjsp");
        try (Stream<Path> s = Files.list(jsps)) {
            assertThat(s.findAny()).as("JSP work for all undeployed contexts should be removed").isEmpty();
        }
    }

    @Test
    void redeployOfUnpackedWarWithJspStillWorksAfterCleanup() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true).build());
        HostDeployer deployer = server.deployer();
        Path war = jspWar(tempDir.resolve("redeployjsp.war"), "redeploy");
        assertThat(deployer.deploy(war).state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(get(server, "/redeployjsp/index.jsp").body()).contains("redeploy:3");
        deployer.undeploy("/redeployjsp");

        assertThat(deployer.deploy(war).state()).isEqualTo(DeploymentState.RUNNING);
        HttpResponse<String> res = get(server, "/redeployjsp/index.jsp");
        assertThat(res.statusCode()).as("body=" + res.body()).isEqualTo(200);
        assertThat(res.body()).contains("redeploy:3");
    }

    @Test
    void directoryDeploymentIsNeverDeletedByUndeploy() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true).build());
        HostDeployer deployer = server.deployer();
        Path dir = appBase.resolve("dirdep");
        Files.createDirectories(dir.resolve("WEB-INF"));
        Files.writeString(dir.resolve("WEB-INF/web.xml"), EMPTY_WEB_XML, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);

        assertThat(deployer.deploy(dir).state()).isEqualTo(DeploymentState.RUNNING);
        deployer.undeploy("/dirdep");
        assertThat(Files.exists(dir)).isTrue();
        assertThat(Files.isRegularFile(dir.resolve("keep.txt"))).isTrue();
    }
}
