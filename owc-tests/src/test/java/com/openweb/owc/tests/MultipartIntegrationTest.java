package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletRegistration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.servlet.ApplicationContextImpl;

import owctest.web.AnnotatedMultipartServlet;
import owctest.web.MultipartAsyncSpillServlet;
import owctest.web.MultipartEchoServlet;
import owctest.web.MultipartSpillServlet;
import owctest.web.MultipartWriteServlet;

/**
 * Multipart 上传（Servlet 6.0 {@code @MultipartConfig} / {@code getPart(s)} / {@code Part}）端到端测试（OWC-DESIGN-012）。
 */
class MultipartIntegrationTest {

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

    private void start(Consumer<ApplicationContextImpl> configurer) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp("", configurer).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private void startDeploy(Path baseDir) throws Exception {
        server = OwcServerBuilder.create().baseDir(baseDir).port(0)
                .deploy(baseDir.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> postMultipart(String path, String boundary, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body.getBytes(StandardCharsets.UTF_8))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String field(String boundary, String name, String value) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
    }

    private static String filePart(String boundary, String name, String filename, String contentType, String content) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename
                + "\"\r\nContent-Type: " + contentType + "\r\n\r\n" + content + "\r\n";
    }

    private static String tail(String boundary) {
        return "--" + boundary + "--\r\n";
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(2))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    /** 注册一个带 spillDir init-param 与 fileSizeThreshold 的 multipart 测试 Servlet。 */
    private static void registerSpill(ApplicationContextImpl ctx, String name, String mapping,
                                      Class<? extends Servlet> servletClass, Path location, int threshold) {
        ServletRegistration.Dynamic reg = ctx.addServlet(name, servletClass);
        reg.addMapping(mapping);
        // R6 M9：async-supported 默认 false（Async 超时/异步 multipart 夹具显式声明支持）。
        reg.setAsyncSupported(true);
        reg.setInitParameter("spillDir", location.toString());
        reg.setMultipartConfig(new MultipartConfigElement(location.toString(), -1, -1, threshold));
    }

    /** location 目录下的自动落盘临时文件（{@code owc_mp_*}）。 */
    private static List<Path> spillFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith("owc_mp_")).sorted().toList();
        }
    }

    // ------------------------------------------------------------------

    @Test
    void parsesPartsAndFormFieldsForMultipartFormData() throws Exception {
        Path uploads = tempDir.resolve("uploads");
        start(ctx -> {
            ServletRegistration.Dynamic reg = ctx.addServlet("mp", MultipartEchoServlet.class);
            reg.addMapping("/mp");
            reg.setMultipartConfig(new MultipartConfigElement(uploads.toString(), -1, -1, 0));
        });
        String boundary = "----owcBoundaryT1";
        String body = field(boundary, "title", "你好 OWC")
                + filePart(boundary, "file", "hello.txt", "text/plain", "file-content-123")
                + tail(boundary);
        HttpResponse<String> res = postMultipart("/mp", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        String b = res.body();
        assertThat(b).contains("title=你好 OWC");
        assertThat(b).contains("parts=2");
        assertThat(b).contains("part:title|file=null|size=10|ct=null");
        assertThat(b).contains("part:file|file=hello.txt|size=16|ct=text/plain|content=file-content-123");
        assertThat(b).contains("named=hello.txt");
        assertThat(b).contains("missing=null");
    }

    @Test
    void partWriteAndDeleteUseConfiguredLocation() throws Exception {
        Path uploads = tempDir.resolve("uploads-write");
        start(ctx -> {
            ServletRegistration.Dynamic reg = ctx.addServlet("mpwrite", MultipartWriteServlet.class);
            reg.addMapping("/mpwrite");
            reg.setMultipartConfig(new MultipartConfigElement(uploads.toString(), -1, -1, 0));
        });
        String boundary = "----owcBoundaryT2";
        String body = filePart(boundary, "file", "up.txt", "text/plain", "written-content") + tail(boundary);
        HttpResponse<String> res = postMultipart("/mpwrite", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("written=15").contains("name=up.txt");
        Path written = uploads.resolve("written.txt");
        assertThat(written).exists();
        assertThat(Files.readString(written)).isEqualTo("written-content");

        // del=1 → Part.delete() 删除写出的文件
        String body2 = filePart(boundary, "file", "up.txt", "text/plain", "written-content")
                + field(boundary, "del", "1") + tail(boundary);
        HttpResponse<String> res2 = postMultipart("/mpwrite", boundary, body2);
        assertThat(res2.body()).contains("del=1");
        assertThat(written).doesNotExist();
    }

    @Test
    void missingConfigAndNonMultipartThrowServletException() throws Exception {
        start(ctx -> {
            ServletRegistration.Dynamic noCfg = ctx.addServlet("noconfig", MultipartEchoServlet.class);
            noCfg.addMapping("/no-config");
            ServletRegistration.Dynamic withCfg = ctx.addServlet("withconfig", MultipartEchoServlet.class);
            withCfg.addMapping("/with-config");
            withCfg.setMultipartConfig(new MultipartConfigElement("", -1, -1, 0));
        });
        String boundary = "----owcBoundaryT3";
        String body = field(boundary, "title", "x") + tail(boundary);

        // 无 multipart 配置 → getParts 抛 ServletException
        HttpResponse<String> r1 = postMultipart("/no-config", boundary, body);
        assertThat(r1.statusCode()).isEqualTo(200);
        assertThat(r1.body()).contains("SERVLET_EXCEPTION:ServletException");

        // 有配置但请求不是 multipart/form-data → ServletException
        HttpResponse<String> r2 = http.send(HttpRequest.newBuilder(uri("/with-config"))
                        .timeout(Duration.ofSeconds(15)).header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString("plain")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r2.statusCode()).isEqualTo(200);
        assertThat(r2.body()).contains("SERVLET_EXCEPTION:ServletException");
    }

    @Test
    void sizeLimitsThrowIllegalStateException() throws Exception {
        start(ctx -> {
            ServletRegistration.Dynamic maxFile = ctx.addServlet("maxfile", MultipartEchoServlet.class);
            maxFile.addMapping("/max-file");
            maxFile.setMultipartConfig(new MultipartConfigElement("", 8, -1, 0));
            ServletRegistration.Dynamic maxReq = ctx.addServlet("maxreq", MultipartEchoServlet.class);
            maxReq.addMapping("/max-req");
            maxReq.setMultipartConfig(new MultipartConfigElement("", -1, 60, 0));
            ServletRegistration.Dynamic ok = ctx.addServlet("okmp", MultipartEchoServlet.class);
            ok.addMapping("/ok");
            ok.setMultipartConfig(new MultipartConfigElement("", 8, 1000, 0));
        });
        String boundary = "----owcBoundaryT4";
        String big = filePart(boundary, "file", "big.txt", "text/plain", "0123456789ABCDEFGHIJ") + tail(boundary);

        // maxFileSize=8 → 20 字节文件 → IllegalStateException
        HttpResponse<String> r1 = postMultipart("/max-file", boundary, big);
        assertThat(r1.body()).contains("ILLEGAL_STATE:").contains("exceeds maxFileSize 8");

        // maxRequestSize=60 → 请求体超限 → IllegalStateException
        HttpResponse<String> r2 = postMultipart("/max-req", boundary, big);
        assertThat(r2.body()).contains("ILLEGAL_STATE:").contains("exceeds maxRequestSize 60");

        // 限制内 → 正常
        String okBody = filePart(boundary, "file", "s.txt", "text/plain", "abc") + tail(boundary);
        HttpResponse<String> r3 = postMultipart("/ok", boundary, okBody);
        assertThat(r3.body()).contains("parts=1").contains("size=3").contains("content=abc");
    }

    @Test
    void webXmlMultipartConfigIsApplied() throws Exception {
        Path base = tempDir.resolve("base-webxml");
        Path app = base.resolve("apps").resolve("mpweb");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>mp-echo</servlet-name>
                    <servlet-class>owctest.web.MultipartEchoServlet</servlet-class>
                    <multipart-config>
                      <max-file-size>8</max-file-size>
                      <max-request-size>400</max-request-size>
                    </multipart-config>
                  </servlet>
                  <servlet-mapping>
                    <servlet-name>mp-echo</servlet-name>
                    <url-pattern>/echo</url-pattern>
                  </servlet-mapping>
                </web-app>
                """);
        startDeploy(base);
        awaitDeployed("/mpweb/echo");
        String boundary = "----owcBoundaryT5";

        String ok = filePart(boundary, "file", "a.txt", "text/plain", "abc") + tail(boundary);
        HttpResponse<String> r1 = postMultipart("/mpweb/echo", boundary, ok);
        assertThat(r1.statusCode()).isEqualTo(200);
        assertThat(r1.body()).contains("parts=1").contains("content=abc");

        // 20 字节文件 > max-file-size 8 → web.xml 的 <multipart-config> 生效
        String big = filePart(boundary, "file", "a.txt", "text/plain", "0123456789ABCDEFGHIJ") + tail(boundary);
        HttpResponse<String> r2 = postMultipart("/mpweb/echo", boundary, big);
        assertThat(r2.body()).contains("ILLEGAL_STATE:").contains("maxFileSize 8");
    }

    @Test
    void annotationMultipartConfigIsApplied() throws Exception {
        Path base = tempDir.resolve("base-ann");
        Path app = base.resolve("apps").resolve("mpann");
        Path cls = app.resolve("WEB-INF/classes/owctest/web/AnnotatedMultipartServlet.class");
        Files.createDirectories(cls.getParent());
        try (InputStream in = MultipartIntegrationTest.class
                .getResourceAsStream("/owctest/web/AnnotatedMultipartServlet.class")) {
            assertThat(in).as("AnnotatedMultipartServlet.class on test classpath").isNotNull();
            Files.write(cls, in.readAllBytes());
        }
        startDeploy(base);
        awaitDeployed("/mpann/annotated");
        String boundary = "----owcBoundaryT6";

        String ok = filePart(boundary, "file", "a.txt", "text/plain", "abc") + tail(boundary);
        HttpResponse<String> r1 = postMultipart("/mpann/annotated", boundary, ok);
        assertThat(r1.statusCode()).isEqualTo(200);
        assertThat(r1.body()).contains("parts=1").contains("content=abc");

        // @MultipartConfig(maxFileSize=8) 生效
        String big = filePart(boundary, "file", "a.txt", "text/plain", "0123456789ABCDEFGHIJ") + tail(boundary);
        HttpResponse<String> r2 = postMultipart("/mpann/annotated", boundary, big);
        assertThat(r2.body()).contains("ILLEGAL_STATE:").contains("maxFileSize 8");
    }

    // ------------------------------------------------------------------
    // fileSizeThreshold 落盘（2026-12-26）
    // ------------------------------------------------------------------

    @Test
    void fileSizeThresholdSpillsOnlyPartsAboveThresholdAndCleansUp() throws Exception {
        Path uploads = tempDir.resolve("uploads-spill");
        start(ctx -> registerSpill(ctx, "spill", "/spill", MultipartSpillServlet.class, uploads, 8));
        String boundary = "----owcBoundarySpill1";
        String bigContent = "S".repeat(40);
        String body = field(boundary, "title", "x")
                + filePart(boundary, "file", "big.txt", "text/plain", bigContent)
                + tail(boundary);
        HttpResponse<String> res = postMultipart("/spill", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        String b = res.body();
        assertThat(b).contains("param=x");
        assertThat(b).contains("spillCount=1");
        assertThat(b).containsPattern(
                "spill:owc_mp_[^|\\n]+\\|size=40\\|perms=rw-------");
        assertThat(b).contains("part:title|size=1");
        assertThat(b).contains("part:file|size=40|content=" + bigContent);
        // 请求结束后自动落盘的临时文件被清理
        assertThat(spillFiles(uploads)).as("请求结束后不残留 owc_mp_* 临时文件").isEmpty();
    }

    @Test
    void zeroThresholdSpillsAllNonEmptyPartsAndParameterAccessReadsSpillFile() throws Exception {
        Path uploads = tempDir.resolve("uploads-zero");
        start(ctx -> registerSpill(ctx, "spill0", "/spill0", MultipartSpillServlet.class, uploads, 0));
        String boundary = "----owcBoundarySpill2";
        String body = field(boundary, "title", "hello")
                + filePart(boundary, "file", "z.txt", "text/plain", "0123456789")
                + tail(boundary);
        HttpResponse<String> res = postMultipart("/spill0", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        String b = res.body();
        assertThat(b).contains("param=hello");
        assertThat(b).contains("spillCount=2");
        assertThat(b).contains("part:title|size=5");
        assertThat(b).contains("part:file|size=10|content=0123456789");
        assertThat(spillFiles(uploads)).isEmpty();
    }

    @Test
    void belowThresholdPartsStayInMemory() throws Exception {
        Path uploads = tempDir.resolve("uploads-memory");
        start(ctx -> registerSpill(ctx, "spillmem", "/spillmem", MultipartSpillServlet.class, uploads, 1024));
        String boundary = "----owcBoundarySpill3";
        String body = filePart(boundary, "file", "small.txt", "text/plain", "abcdefghijklmnop") + tail(boundary);
        HttpResponse<String> res = postMultipart("/spillmem", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("spillCount=0");
        assertThat(res.body()).contains("part:file|size=16|content=abcdefghijklmnop");
        assertThat(spillFiles(uploads)).isEmpty();
    }

    @Test
    void partWriteAndDeleteFromSpilledStorageDoesNotLeakTempFiles() throws Exception {
        Path uploads = tempDir.resolve("uploads-write-spill");
        start(ctx -> {
            ServletRegistration.Dynamic reg = ctx.addServlet("mpwritespill", MultipartWriteServlet.class);
            reg.addMapping("/mpwritespill");
            reg.setMultipartConfig(new MultipartConfigElement(uploads.toString(), -1, -1, 0));
        });
        String boundary = "----owcBoundarySpill4";
        String body = filePart(boundary, "file", "up.txt", "text/plain", "written-from-spill") + tail(boundary);
        HttpResponse<String> res = postMultipart("/mpwritespill", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("written=18").contains("name=up.txt");
        // 落盘来源的 Part.write 写出正确内容；显式写出的目标文件不随请求结束被清理
        Path written = uploads.resolve("written.txt");
        assertThat(written).exists();
        assertThat(Files.readString(written)).isEqualTo("written-from-spill");
        assertThat(spillFiles(uploads)).isEmpty();

        String body2 = filePart(boundary, "file", "up.txt", "text/plain", "written-from-spill")
                + field(boundary, "del", "1") + tail(boundary);
        HttpResponse<String> res2 = postMultipart("/mpwritespill", boundary, body2);
        assertThat(res2.body()).contains("del=1");
        assertThat(written).doesNotExist();
        assertThat(spillFiles(uploads)).isEmpty();
    }

    @Test
    void spilledTempFilesAreCleanedWhenParsingFailsOnLaterPart() throws Exception {
        Path uploads = tempDir.resolve("uploads-fail-spill");
        start(ctx -> {
            ServletRegistration.Dynamic reg = ctx.addServlet("mpfailspill", MultipartEchoServlet.class);
            reg.addMapping("/mpfailspill");
            reg.setMultipartConfig(new MultipartConfigElement(uploads.toString(), 20, -1, 4));
        });
        String boundary = "----owcBoundarySpill5";
        // 第一个 part 10B > 阈值 4 → 已落盘；第二个 part 200B > maxFileSize 20 → IllegalStateException
        String body = filePart(boundary, "file", "first.txt", "text/plain", "0123456789")
                + filePart(boundary, "file2", "second.txt", "text/plain", "X".repeat(200))
                + tail(boundary);
        HttpResponse<String> res = postMultipart("/mpfailspill", boundary, body);
        assertThat(res.body()).contains("ILLEGAL_STATE:").contains("exceeds maxFileSize 20");
        assertThat(spillFiles(uploads)).as("解析中途失败后不残留已落盘临时文件").isEmpty();
    }

    @Test
    void asyncMultipartKeepsSpilledPartUntilAsyncCompletion() throws Exception {
        Path uploads = tempDir.resolve("uploads-async-spill");
        start(ctx -> registerSpill(ctx, "spillasync", "/spillasync",
                MultipartAsyncSpillServlet.class, uploads, 0));
        String boundary = "----owcBoundarySpill6";
        String body = field(boundary, "title", "async-title")
                + filePart(boundary, "file", "async.txt", "text/plain", "async-content") + tail(boundary);
        HttpResponse<String> res = postMultipart("/spillasync", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        String b = res.body();
        assertThat(b).doesNotContain("ERROR:");
        assertThat(b).contains("param=async-title");
        // 异步线程延迟 250ms 后才读取 Part：此刻落盘临时文件仍然存在（2 个非空 part 均落盘）
        assertThat(b).contains("duringSpill=2");
        assertThat(b).contains("size=13");
        assertThat(b).contains("content=async-content");
        // 异步完成、请求真正结束后才清理
        assertThat(spillFiles(uploads)).as("异步请求完成后才清理临时文件").isEmpty();
    }
}
