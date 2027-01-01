package com.openweb.owc.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWC-DX：`owc init <app>` 应用脚手架（生成标准 Maven WAR 工程、防误覆盖、参数校验、--help）。
 */
class InitCommandTest {

    @TempDir
    Path tempDir;

    private record Result(int code, String out, String err) {
    }

    /** 以 cwd 为调用方当前目录运行 CLI（模拟启动脚本传入 -Dowc.cwd）。 */
    private Result runIn(Path cwd, String... args) {
        String old = System.getProperty("owc.cwd");
        System.setProperty("owc.cwd", cwd.toString());
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int code = CliMain.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8));
            return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } finally {
            if (old == null) {
                System.clearProperty("owc.cwd");
            } else {
                System.setProperty("owc.cwd", old);
            }
        }
    }

    @Test
    void scaffoldsStandardMavenWarProjectInCallerDirectory() throws Exception {
        Result r = runIn(tempDir, "init", "hello-world");
        assertThat(r.code()).as(r.err()).isZero();

        Path app = tempDir.resolve("hello-world");
        assertThat(app.resolve("pom.xml")).isRegularFile();
        assertThat(app.resolve("src/main/java/com/example/helloworld/HelloServlet.java")).isRegularFile();
        assertThat(app.resolve("src/main/webapp/WEB-INF/web.xml")).isRegularFile();
        assertThat(app.resolve("src/main/webapp/index.html")).isRegularFile();
        assertThat(app.resolve("README.md")).isRegularFile();
        assertThat(app.resolve(".gitignore")).hasContent("target/\n");

        String pom = Files.readString(app.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertThat(pom)
                .contains("<groupId>com.example</groupId>")
                .contains("<artifactId>hello-world</artifactId>")
                .contains("<version>1.0.0-SNAPSHOT</version>")
                .contains("<packaging>war</packaging>")
                .contains("<artifactId>jakarta.servlet-api</artifactId>")
                .contains("<version>6.0.0</version>")
                .contains("<scope>provided</scope>")
                .contains("<release>21</release>")
                .contains("<finalName>${project.artifactId}</finalName>")
                .contains("<artifactId>maven-war-plugin</artifactId>")
                .contains("<version>3.4.0</version>")
                .contains("<failOnMissingWebXml>false</failOnMissingWebXml>");

        String java = Files.readString(app.resolve("src/main/java/com/example/helloworld/HelloServlet.java"),
                StandardCharsets.UTF_8);
        assertThat(java)
                .contains("package com.example.helloworld;")
                .contains("@WebServlet(\"/hello\")")
                .contains("public class HelloServlet extends HttpServlet")
                .contains("Hello from hello-world");

        String webXml = Files.readString(app.resolve("src/main/webapp/WEB-INF/web.xml"), StandardCharsets.UTF_8);
        assertThat(webXml)
                .contains("version=\"6.0\"")
                .contains("<display-name>hello-world</display-name>")
                .contains("<welcome-file>index.html</welcome-file>");

        String readme = Files.readString(app.resolve("README.md"), StandardCharsets.UTF_8);
        assertThat(readme)
                .contains("mvn package")
                .contains("target/hello-world.war")
                .contains("http://127.0.0.1:8080/hello-world/hello")
                .contains("src/main/webapp/WEB-INF/web.xml");

        assertThat(r.out())
                .contains("Created OWC web app 'hello-world'")
                .contains("mvn package")
                .contains("target/hello-world.war")
                .contains("http://127.0.0.1:8080/hello-world/hello");
        assertThat(r.err()).isEmpty();
    }

    @Test
    void supportsCustomCoordinatesAndAbsoluteTargetDirectory() throws Exception {
        Path target = tempDir.resolve("custom-dir");
        Result r = runIn(tempDir, "init", "demo", "--dir", target.toString(), "--group-id", "org.acme.apps",
                "--artifact-id", "demo-web", "--package", "org.acme.web", "--version", "2.0.0");
        assertThat(r.code()).as(r.err()).isZero();

        assertThat(target.resolve("src/main/java/org/acme/web/HelloServlet.java")).isRegularFile();
        String java = Files.readString(target.resolve("src/main/java/org/acme/web/HelloServlet.java"),
                StandardCharsets.UTF_8);
        assertThat(java).contains("package org.acme.web;").contains("Hello from demo");
        String pom = Files.readString(target.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertThat(pom)
                .contains("<groupId>org.acme.apps</groupId>")
                .contains("<artifactId>demo-web</artifactId>")
                .contains("<version>2.0.0</version>");
        String readme = Files.readString(target.resolve("README.md"), StandardCharsets.UTF_8);
        assertThat(readme).contains("target/demo-web.war").contains("http://127.0.0.1:8080/demo-web/hello")
                .contains("org.acme.apps:demo-web:2.0.0");
        assertThat(target.resolve("src/main/webapp/WEB-INF/web.xml")).isRegularFile();
    }

    @Test
    void noWebXmlOmitsDescriptorAndKeepsAnnotation() throws Exception {
        Result r = runIn(tempDir, "init", "annotated", "--no-webxml");
        assertThat(r.code()).as(r.err()).isZero();
        Path app = tempDir.resolve("annotated");
        assertThat(app.resolve("src/main/webapp/WEB-INF/web.xml")).doesNotExist();
        String java = Files.readString(app.resolve("src/main/java/com/example/annotated/HelloServlet.java"),
                StandardCharsets.UTF_8);
        assertThat(java).contains("@WebServlet(\"/hello\")");
        String readme = Files.readString(app.resolve("README.md"), StandardCharsets.UTF_8);
        assertThat(readme).contains("No `web.xml` is generated").doesNotContain("WEB-INF/web.xml` — Servlet 6.0 descriptor");
    }

    @Test
    void allowsEmptyExistingDirectoryAndRefusesNonEmptyOrFileTargets() throws Exception {
        Path empty = tempDir.resolve("empty");
        Files.createDirectories(empty);
        Result ok = runIn(tempDir, "init", "emptyapp", "--dir", "empty");
        assertThat(ok.code()).as(ok.err()).isZero();
        assertThat(empty.resolve("pom.xml")).isRegularFile();
        assertThat(empty.resolve("src/main/java/com/example/emptyapp/HelloServlet.java")).isRegularFile();

        Path occupied = tempDir.resolve("occupied");
        Files.createDirectories(occupied);
        Path keep = occupied.resolve("keep.txt");
        Files.writeString(keep, "keep", StandardCharsets.UTF_8);
        Result refused = runIn(tempDir, "init", "occupied");
        assertThat(refused.code()).isEqualTo(2);
        assertThat(refused.err()).contains("not empty").contains("refusing to overwrite");
        assertThat(keep).hasContent("keep");
        assertThat(occupied.resolve("pom.xml")).doesNotExist();

        Path fileTarget = tempDir.resolve("file-target");
        Files.writeString(fileTarget, "x", StandardCharsets.UTF_8);
        Result fileRefused = runIn(tempDir, "init", "anyapp", "--dir", fileTarget.toString());
        assertThat(fileRefused.code()).isEqualTo(2);
        assertThat(fileRefused.err()).contains("not a directory");
        assertThat(fileTarget).hasContent("x");
    }

    @Test
    void derivesKeywordSafePackageAndKeepsArtifactId() throws Exception {
        Result r = runIn(tempDir, "init", "class");
        assertThat(r.code()).as(r.err()).isZero();
        Path app = tempDir.resolve("class");
        assertThat(app.resolve("src/main/java/com/example/classapp/HelloServlet.java")).isRegularFile();
        String java = Files.readString(app.resolve("src/main/java/com/example/classapp/HelloServlet.java"),
                StandardCharsets.UTF_8);
        assertThat(java).contains("package com.example.classapp;");
        assertThat(Files.readString(app.resolve("pom.xml"), StandardCharsets.UTF_8))
                .contains("<artifactId>class</artifactId>");
    }

    @Test
    void rejectsInvalidArgumentsWithoutCreatingFiles() {
        assertThat(runIn(tempDir, "init").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "1bad").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "bad name").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "ok", "extra").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "ok", "--bogus").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "ok", "--group-id", "Bad-Id").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "ok", "--package", "com.example.class").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "ok", "--artifact-id", "bad id").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "ok", "--version", "1.0 beta").code()).isEqualTo(2);
        assertThat(runIn(tempDir, "init", "ok", "--dir").code()).isEqualTo(2);
        assertThat(tempDir.resolve("ok")).doesNotExist();
    }

    @Test
    void helpPrintsUsageAndExitZero() {
        Result r = runIn(tempDir, "init", "--help");
        assertThat(r.code()).isZero();
        assertThat(r.err()).isEmpty();
        assertThat(r.out())
                .contains("Usage: owc init <app>")
                .contains("--dir DIR")
                .contains("--group-id ID")
                .contains("--artifact-id ID")
                .contains("--package PKG")
                .contains("--version VER")
                .contains("--no-webxml")
                .contains("non-empty");
        assertThat(tempDir.toFile().list()).isNullOrEmpty();
    }
}
