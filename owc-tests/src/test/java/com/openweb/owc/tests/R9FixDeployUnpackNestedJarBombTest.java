package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * R9-DEPLOY-02 修复回归：默认 unpackWars=true 下，嵌套 jar 内层实际解压字节 / 条目计入
 * maxExtractedBytes / maxEntries 统一预算。
 */
class R9FixDeployUnpackNestedJarBombTest {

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

    private Path compileFiller(Path outDir) throws Exception {
        Path srcDir = tempDir.resolve("src/filler");
        Files.createDirectories(outDir);
        Files.createDirectories(srcDir.resolve("demo"));
        Files.writeString(srcDir.resolve("demo/Filler.java"),
                "package demo; public class Filler { public static int x = 1; }\n", StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(outDir.toString());
        args.add(srcDir.resolve("demo/Filler.java").toString());
        assertThat(compiler.run(null, null, null, args.toArray(new String[0]))).isZero();
        return outDir.resolve("demo/Filler.class");
    }

    private Path buildWarWithPaddedClassInNestedJar(Path warFile, int paddedClassBytes) throws Exception {
        byte[] cls = Files.readAllBytes(compileFiller(tempDir.resolve("classes/filler")));
        byte[] padded = new byte[Math.max(paddedClassBytes, cls.length)];
        System.arraycopy(cls, 0, padded, 0, cls.length);

        Map<String, byte[]> inner = new LinkedHashMap<>();
        inner.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        inner.put("demo/Filler.class", padded);
        Path jar = tempDir.resolve("bomb.jar");
        writeZip(jar, inner);

        Map<String, byte[]> war = new LinkedHashMap<>();
        war.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        war.put("WEB-INF/lib/bomb.jar", Files.readAllBytes(jar));
        writeZip(warFile, war);
        return warFile;
    }

    private Path buildWarWithNormalNestedJar(Path warFile) throws Exception {
        byte[] cls = Files.readAllBytes(compileFiller(tempDir.resolve("classes/ok")));
        Map<String, byte[]> inner = new LinkedHashMap<>();
        inner.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        inner.put("demo/Filler.class", cls);
        Path jar = tempDir.resolve("ok.jar");
        writeZip(jar, inner);

        Map<String, byte[]> war = new LinkedHashMap<>();
        war.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        war.put("WEB-INF/lib/ok.jar", Files.readAllBytes(jar));
        war.put("static/hello.txt", "normal-jar-ok".getBytes(StandardCharsets.UTF_8));
        writeZip(warFile, war);
        return warFile;
    }

    private Path buildWarWithNestedJarEntries(Path warFile, int innerEntries) throws IOException {
        Map<String, byte[]> inner = new LinkedHashMap<>();
        inner.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        for (int i = 1; i < innerEntries; i++) {
            inner.put("res/f" + i + ".txt", ("f" + i).getBytes(StandardCharsets.UTF_8));
        }
        Path jar = tempDir.resolve("entries.jar");
        writeZip(jar, inner);
        Map<String, byte[]> war = new LinkedHashMap<>();
        war.put("WEB-INF/web.xml", EMPTY_WEB_XML.getBytes(StandardCharsets.UTF_8));
        war.put("WEB-INF/lib/entries.jar", Files.readAllBytes(jar));
        writeZip(warFile, war);
        return warFile;
    }

    @Test
    void unpackModeRejectsNestedJarBombUnderMaxExtractedBytes() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true)
                .maxExtractedBytes(1_000_000L).maxEntries(1000).build());
        HostDeployer deployer = server.deployer();

        int padded = 12 * 1024 * 1024;
        Path war = buildWarWithPaddedClassInNestedJar(tempDir.resolve("unpack-nested-bomb.war"), padded);
        long warSize = Files.size(war);
        assertThat(warSize).isLessThan(1_000_000L);

        assertThatThrownBy(() -> deployer.deploy(war))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("extracted size exceeds limit")
                .hasMessageContaining("nested jar");
        System.out.println("R9FIX-NESTED-BOMB unpack rejected: warSize=" + warSize
                + " state=" + deployer.status("/unpack-nested-bomb").state());
        assertThat(deployer.status("/unpack-nested-bomb").state()).isEqualTo(DeploymentState.FAILED);
        Path expanded = baseDir.resolve("work").resolve("deploy").resolve("deployed").resolve("unpack-nested-bomb");
        assertThat(Files.exists(expanded)).as("rejected bomb must not leave expanded dir").isFalse();
        assertThat(Files.exists(war)).as("original WAR in apps/ must not be deleted").isTrue();
    }

    @Test
    void unpackModeCountsNestedJarEntriesAgainstMaxEntries() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true)
                .maxExtractedBytes(10_000_000L).maxEntries(5).build());
        HostDeployer deployer = server.deployer();
        // 外层 2 条目（web.xml + nested jar）+ 内层 4 条目 = 6 > 5
        Path over = buildWarWithNestedJarEntries(tempDir.resolve("nested-many.war"), 4);
        assertThatThrownBy(() -> deployer.deploy(over))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("too many entries (> 5")
                .hasMessageContaining("nested jar");
        assertThat(deployer.status("/nested-many").state()).isEqualTo(DeploymentState.FAILED);
        assertThat(Files.exists(baseDir.resolve("work").resolve("deploy").resolve("deployed")
                .resolve("nested-many"))).isFalse();

        // 同配置 maxEntries=6（2 外层 + 4 内层）恰好通过
        stopServer();
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true)
                .maxExtractedBytes(10_000_000L).maxEntries(6).build());
        HostDeployer deployer2 = server.deployer();
        Path ok = buildWarWithNestedJarEntries(tempDir.resolve("nested-exact.war"), 4);
        assertThat(deployer2.deploy(ok).state()).isEqualTo(DeploymentState.RUNNING);
    }

    @Test
    void packedModeStillRejectsTheSameNestedJarBomb() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(false)
                .maxExtractedBytes(1_000_000L).maxEntries(1000).build());
        HostDeployer deployer = server.deployer();

        Path war = buildWarWithPaddedClassInNestedJar(tempDir.resolve("packed-nested-bomb.war"),
                12 * 1024 * 1024);
        assertThatThrownBy(() -> deployer.deploy(war))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("extracted size exceeds limit")
                .hasMessageContaining("nested jar");
        assertThat(deployer.status("/packed-nested-bomb").state()).isEqualTo(DeploymentState.FAILED);
    }

    @Test
    void normalNestedJarApplicationStillDeploysAndIsNotOverRejected() throws Exception {
        startServer(DeployerConfig.builder().autoDeploy(false).unpackWars(true).build());
        HostDeployer deployer = server.deployer();

        Path war = buildWarWithNormalNestedJar(tempDir.resolve("normal-nested.war"));
        assertThat(deployer.deploy(war).state()).isEqualTo(DeploymentState.RUNNING);
        Path expanded = baseDir.resolve("work").resolve("deploy").resolve("deployed").resolve("normal-nested");
        assertThat(Files.isRegularFile(expanded.resolve("WEB-INF").resolve("lib").resolve("ok.jar"))).isTrue();
        java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
        var res = http.send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.port() + "/normal-nested/static/hello.txt"))
                .GET().build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("normal-jar-ok");
    }
}
