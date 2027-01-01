package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * 默认静态资源 Servlet（DefaultServlet）集成测试：由 HostDeployer 自动注册到 {@code "/"}。
 *
 * <p>覆盖：静态文件 + MIME、目录 welcome（web.xml welcome-file 与容器默认列表）、目录 slash 重定向、
 * HEAD、ETag/Last-Modified 条件请求（304）、单段 Range（206/416/If-Range）、405、路径安全
 * （WEB-INF/META-INF/点文件/JSP 源/穿越/符号链接逃逸）、应用自声明 {@code "/"} 映射时让位。</p>
 */
class StaticResourceIntegrationTest {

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

    // ------------------------------------------------------------------

    private Path appDir(String appName) {
        return tempDir.resolve("base").resolve("apps").resolve(appName);
    }

    private Path writeFiles(String appName, Map<String, String> files) throws IOException {
        Path app = appDir(appName);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = app.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
        Files.createDirectories(app);
        return app;
    }

    private void startServer(DeployerConfig cfg) throws Exception {
        Path baseDir = tempDir.resolve("base");
        server = OwcServerBuilder.create()
                .baseDir(baseDir)
                .port(0)
                .deploy(baseDir.resolve("apps"))
                .deployerConfig(cfg)
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private DeployerConfig defaultConfig() {
        return DeployerConfig.builder().scanIntervalMs(100).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return get(path, Map.of());
    }

    private HttpResponse<String> get(String path, Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET();
        headers.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> request(String method, String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> sendRaw(String method, String path, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).method(method, HttpRequest.BodyPublishers.noBody());
        headers.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static byte[] gunzip(byte[] data) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data));
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            in.transferTo(out);
            return out.toByteArray();
        }
    }

    private static byte[] gzipOf(byte[] data) throws IOException {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
                GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(data);
            gz.finish();
            return out.toByteArray();
        }
    }

    // ------------------------------------------------------------------

    @Test
    void servesStaticFilesWithMimeTypesWelcomeAndHead() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <welcome-file-list><welcome-file>index.html</welcome-file></welcome-file-list>
                </web-app>
                """);
        files.put("index.html", "<h1>home</h1>");
        files.put("sub/index.html", "sub-home");
        files.put("static/hello.txt", "0123456789ABCDEF");
        files.put("static/style.css", "body{color:red}");
        files.put("static/app.js", "console.log('hi');");
        files.put("static/data.json", "{\"ok\":true}");
        files.put("assets/data.txt", "asset-data");
        Path app = writeFiles("staticapp", files);
        byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3};
        Files.write(app.resolve("static/img.png"), png);
        startServer(defaultConfig());

        // welcome（web.xml welcome-file-list → index.html；静态文件由默认 Servlet 提供）
        HttpResponse<String> root = get("/staticapp/");
        assertThat(root.statusCode()).isEqualTo(200);
        assertThat(root.body()).contains("<h1>home</h1>");
        assertThat(root.headers().firstValue("Content-Type").orElse("")).startsWith("text/html");

        assertThat(get("/staticapp/index.html").statusCode()).isEqualTo(200);
        HttpResponse<String> sub = get("/staticapp/sub/");
        assertThat(sub.statusCode()).isEqualTo(200);
        assertThat(sub.body()).isEqualTo("sub-home");

        // 目录无尾斜杠 → 302 到带斜杠
        HttpResponse<String> redirect = get("/staticapp/sub");
        assertThat(redirect.statusCode()).isEqualTo(302);
        assertThat(redirect.headers().firstValue("Location").orElse("")).endsWith("/staticapp/sub/");

        // 静态文件 + MIME + 缓存/范围头
        HttpResponse<String> txt = get("/staticapp/static/hello.txt");
        assertThat(txt.statusCode()).isEqualTo(200);
        assertThat(txt.body()).isEqualTo("0123456789ABCDEF");
        assertThat(txt.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
        assertThat(txt.headers().firstValue("Content-Length").orElse("")).isEqualTo("16");
        assertThat(txt.headers().firstValue("ETag").orElse("")).isNotBlank();
        assertThat(txt.headers().firstValue("Last-Modified").orElse("")).isNotBlank();
        assertThat(txt.headers().firstValue("Accept-Ranges").orElse("")).isEqualTo("bytes");

        assertThat(get("/staticapp/static/style.css").headers().firstValue("Content-Type").orElse(""))
                .startsWith("text/css");
        assertThat(get("/staticapp/static/app.js").headers().firstValue("Content-Type").orElse(""))
                .startsWith("application/javascript");
        assertThat(get("/staticapp/static/data.json").headers().firstValue("Content-Type").orElse(""))
                .startsWith("application/json");
        HttpResponse<byte[]> img = getBytes("/staticapp/static/img.png");
        assertThat(img.statusCode()).isEqualTo(200);
        assertThat(img.headers().firstValue("Content-Type").orElse("")).isEqualTo("image/png");
        assertThat(img.body()).isEqualTo(png);

        // HEAD：无响应体，但 Content-Length / 头齐备
        HttpResponse<String> head = request("HEAD", "/staticapp/static/hello.txt");
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.headers().firstValue("Content-Length").orElse("")).isEqualTo("16");
        assertThat(head.body()).isEmpty();

        // 目录无 welcome → 404（不做目录列表）；无尾斜杠目录 → 302
        assertThat(get("/staticapp/assets/").statusCode()).isEqualTo(404);
        assertThat(get("/staticapp/assets").statusCode()).isEqualTo(302);
        // 不存在的文件 → 404
        assertThat(get("/staticapp/nope.txt").statusCode()).isEqualTo(404);
    }

    @Test
    void supportsConditionalRequestsAndSingleByteRanges() throws Exception {
        writeFiles("rangeapp", Map.of("data.txt", "0123456789ABCDEF"));
        startServer(defaultConfig());

        HttpResponse<String> first = get("/rangeapp/data.txt");
        assertThat(first.statusCode()).isEqualTo(200);
        String etag = first.headers().firstValue("ETag").orElseThrow();
        String lastModified = first.headers().firstValue("Last-Modified").orElseThrow();

        // 304：If-None-Match / If-Modified-Since
        assertThat(get("/rangeapp/data.txt", Map.of("If-None-Match", etag)).statusCode()).isEqualTo(304);
        assertThat(get("/rangeapp/data.txt", Map.of("If-Modified-Since", lastModified)).statusCode())
                .isEqualTo(304);
        assertThat(get("/rangeapp/data.txt", Map.of("If-None-Match", "\"bogus\"")).statusCode()).isEqualTo(200);

        // 206：单段 Range（闭区间 / 开区间 / 后缀）
        HttpResponse<String> r1 = get("/rangeapp/data.txt", Map.of("Range", "bytes=0-4"));
        assertThat(r1.statusCode()).isEqualTo(206);
        assertThat(r1.body()).isEqualTo("01234");
        assertThat(r1.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes 0-4/16");
        assertThat(r1.headers().firstValue("Content-Length").orElse("")).isEqualTo("5");

        HttpResponse<String> r2 = get("/rangeapp/data.txt", Map.of("Range", "bytes=6-"));
        assertThat(r2.statusCode()).isEqualTo(206);
        assertThat(r2.body()).isEqualTo("6789ABCDEF");
        assertThat(r2.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes 6-15/16");

        HttpResponse<String> r3 = get("/rangeapp/data.txt", Map.of("Range", "bytes=-3"));
        assertThat(r3.statusCode()).isEqualTo(206);
        assertThat(r3.body()).isEqualTo("DEF");
        assertThat(r3.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes 13-15/16");

        // 416：越界 Range
        HttpResponse<String> r4 = get("/rangeapp/data.txt", Map.of("Range", "bytes=100-200"));
        assertThat(r4.statusCode()).isEqualTo(416);
        assertThat(r4.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes */16");

        // If-Range 不匹配 → 忽略 Range，返回整文件 200
        HttpResponse<String> r5 = get("/rangeapp/data.txt",
                Map.of("Range", "bytes=0-4", "If-Range", "\"stale\""));
        assertThat(r5.statusCode()).isEqualTo(200);
        assertThat(r5.body()).isEqualTo("0123456789ABCDEF");
        // If-Range 匹配 → 206
        HttpResponse<String> r6 = get("/rangeapp/data.txt",
                Map.of("Range", "bytes=0-4", "If-Range", etag));
        assertThat(r6.statusCode()).isEqualTo(206);
        assertThat(r6.body()).isEqualTo("01234");

        // 非 GET/HEAD → 405 + Allow
        HttpResponse<String> post = request("POST", "/rangeapp/data.txt");
        assertThat(post.statusCode()).isEqualTo(405);
        assertThat(post.headers().firstValue("Allow").orElse("")).contains("GET").contains("HEAD");
    }

    @Test
    void protectsWebInfMetaInfDotfilesJspSourcesAndSymlinkEscapes() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0"/>
                """);
        files.put("WEB-INF/secret.txt", "top-secret");
        files.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0");
        files.put(".env", "SECRET=1");
        files.put(".git/config", "git-config");
        files.put(".well-known/security.txt", "well-known-ok");
        files.put("page.jsp", "JSP SOURCE SHOULD NOT LEAK");
        files.put("static/ok.txt", "static-ok");
        Path app = writeFiles("secapp", files);
        // 符号链接逃逸：static/outside.txt → 应用外文件
        Path outside = tempDir.resolve("outside-secret.txt");
        Files.writeString(outside, "outside-secret", StandardCharsets.UTF_8);
        Files.createSymbolicLink(app.resolve("static/outside.txt"), outside);

        // 关闭 JSP 自动注册：*.jsp 没有 JspServlet 映射时，默认 Servlet 也不得暴露 JSP 源码
        startServer(DeployerConfig.builder().scanIntervalMs(100).jspAutoRegister(false).build());

        // WEB-INF / META-INF（大小写不敏感）
        assertThat(get("/secapp/WEB-INF/secret.txt").statusCode()).isEqualTo(404);
        assertThat(get("/secapp/web-inf/secret.txt").statusCode()).isEqualTo(404);
        assertThat(get("/secapp/WEB-INF/web.xml").statusCode()).isEqualTo(404);
        assertThat(get("/secapp/META-INF/MANIFEST.MF").statusCode()).isEqualTo(404);
        assertThat(get("/secapp/meta-inf/MANIFEST.MF").statusCode()).isEqualTo(404);
        assertThat(get("/secapp/WEB-INF/secret.txt").body()).doesNotContain("top-secret");

        // 点文件 / 点目录被拒；.well-known 例外放行
        assertThat(get("/secapp/.env").statusCode()).isEqualTo(404);
        assertThat(get("/secapp/.git/config").statusCode()).isEqualTo(404);
        assertThat(get("/secapp/.well-known/security.txt").statusCode()).isEqualTo(200);
        assertThat(get("/secapp/.well-known/security.txt").body()).isEqualTo("well-known-ok");

        // JSP 源文件不通过默认 Servlet 暴露
        HttpResponse<String> jsp = get("/secapp/page.jsp");
        assertThat(jsp.statusCode()).isEqualTo(404);
        assertThat(jsp.body()).doesNotContain("JSP SOURCE");

        // 符号链接逃逸被拒
        HttpResponse<String> symlink = get("/secapp/static/outside.txt");
        assertThat(symlink.statusCode()).isEqualTo(404);
        assertThat(symlink.body()).doesNotContain("outside-secret");

        // 正常静态文件仍可访问
        assertThat(get("/secapp/static/ok.txt").statusCode()).isEqualTo(200);

        // 编码穿越：由 HTTP 解析器拒绝（400）或默认 Servlet 拒绝（404），绝不 200
        HttpResponse<String> trav = get("/secapp/%2e%2e/%2e%2e/etc/passwd");
        assertThat(trav.statusCode()).isIn(400, 404);
        assertThat(trav.body()).doesNotContain("root:");
        HttpResponse<String> trav2 = get("/secapp/static/..%2f..%2f..%2fetc%2fpasswd");
        assertThat(trav2.statusCode()).isIn(400, 404);
    }

    @Test
    void appDeclaredSlashMappingWinsOverAutoRegisteredDefaultServlet() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>custom-default</servlet-name>
                    <servlet-class>owctest.web.CustomDefaultServlet</servlet-class>
                  </servlet>
                  <servlet-mapping>
                    <servlet-name>custom-default</servlet-name>
                    <url-pattern>/</url-pattern>
                  </servlet-mapping>
                </web-app>
                """);
        files.put("static/hello.txt", "hello-static");
        writeFiles("custapp", files);
        startServer(defaultConfig());

        // 应用自己的 "/" 映射优先：任意路径与静态文件路径都进应用 Servlet，而非 OWC 默认静态 Servlet
        HttpResponse<String> any = get("/custapp/whatever");
        assertThat(any.statusCode()).isEqualTo(200);
        assertThat(any.body()).isEqualTo("custom-default:/whatever");

        HttpResponse<String> file = get("/custapp/static/hello.txt");
        assertThat(file.statusCode()).isEqualTo(200);
        assertThat(file.body()).startsWith("custom-default:");
        assertThat(file.body()).isNotEqualTo("hello-static");
    }

    @Test
    void rootContextWelcomeIsServedAtSlash() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <welcome-file-list><welcome-file>index.html</welcome-file></welcome-file-list>
                </web-app>
                """);
        files.put("index.html", "root-home");
        // 放一个其它 JSP 触发 JspServlet 自动注册（*.jsp 扩展映射存在）—— 若 welcome 解析不检查候选存在性，
        // 不存在的 /index.jsp 会被 *.jsp 抢先命中 → 404（LegacyApp 实测遇到的 bug）
        files.put("other.jsp", "other-jsp");
        writeFiles("ROOT", files);
        startServer(defaultConfig());

        HttpResponse<String> root = get("/");
        assertThat(root.statusCode()).isEqualTo(200);
        assertThat(root.body()).isEqualTo("root-home");
        // JSP 本身仍由 JspServlet 正常处理
        HttpResponse<String> other = get("/other.jsp");
        assertThat(other.statusCode()).isEqualTo(200);
        assertThat(other.body()).isEqualTo("other-jsp");
    }

    @Test
    void containerDefaultWelcomeListServesIndexHtmlWhenWebXmlHasNoWelcomeList() throws Exception {
        // 无 web.xml、无 welcome-file-list → 容器默认 welcome 列表（index.html/index.htm/index.jsp）
        writeFiles("nolistapp", Map.of("index.html", "default-welcome"));
        startServer(defaultConfig());

        HttpResponse<String> root = get("/nolistapp/");
        assertThat(root.statusCode()).isEqualTo(200);
        assertThat(root.body()).isEqualTo("default-welcome");
        assertThat(get("/nolistapp").statusCode()).isEqualTo(302);
    }

    // ------------------------------------------------------------------
    // 2026-12-25 增强：多段 Range / If-Match / If-Unmodified-Since / gzip 协商 / Cache-Control

    @Test
    void supportsMultiRangeRequestsAndIfMatchPreconditions() throws Exception {
        writeFiles("rangeapp2", Map.of("data.txt", "0123456789ABCDEF"));
        startServer(defaultConfig());

        HttpResponse<String> first = get("/rangeapp2/data.txt");
        assertThat(first.statusCode()).isEqualTo(200);
        String etag = first.headers().firstValue("ETag").orElseThrow();
        String lastModified = first.headers().firstValue("Last-Modified").orElseThrow();
        assertThat(etag).startsWith("\"").endsWith("\"");
        assertThat(first.headers().firstValue("Cache-Control").orElse(""))
                .isEqualTo("public, max-age=3600");

        // 多段 Range → 206 multipart/byteranges（按请求顺序两段，每段带 Content-Type + Content-Range）
        HttpResponse<String> mr = get("/rangeapp2/data.txt", Map.of("Range", "bytes=0-3, 8-11"));
        assertThat(mr.statusCode()).isEqualTo(206);
        String ct = mr.headers().firstValue("Content-Type").orElse("");
        assertThat(ct).startsWith("multipart/byteranges; boundary=");
        assertThat(mr.headers().firstValue("Content-Range")).isEmpty();
        String boundary = ct.substring(ct.indexOf("boundary=") + "boundary=".length()).trim();
        String part1 = "--" + boundary + "\r\nContent-Type: text/plain;charset=UTF-8\r\n"
                + "Content-Range: bytes 0-3/16\r\n\r\n0123\r\n";
        String part2 = "--" + boundary + "\r\nContent-Type: text/plain;charset=UTF-8\r\n"
                + "Content-Range: bytes 8-11/16\r\n\r\n89AB\r\n";
        assertThat(mr.body()).startsWith(part1).contains(part2).endsWith("--" + boundary + "--\r\n");
        int mrBytes = mr.body().getBytes(StandardCharsets.US_ASCII).length;
        assertThat(mr.headers().firstValue("Content-Length").orElse(""))
                .isEqualTo(String.valueOf(mrBytes));

        // 多段中只有一段可满足 → 单段 206（忽略不可满足的段）
        HttpResponse<String> one = get("/rangeapp2/data.txt", Map.of("Range", "bytes=0-3, 100-200"));
        assertThat(one.statusCode()).isEqualTo(206);
        assertThat(one.body()).isEqualTo("0123");
        assertThat(one.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes 0-3/16");

        // 全部不可满足 → 416
        HttpResponse<String> none = get("/rangeapp2/data.txt", Map.of("Range", "bytes=100-200, 300-400"));
        assertThat(none.statusCode()).isEqualTo(416);
        assertThat(none.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes */16");

        // 非法 / 段数超限 → 忽略 Range，返回整文件 200
        assertThat(get("/rangeapp2/data.txt", Map.of("Range", "bytes=abc")).statusCode()).isEqualTo(200);
        assertThat(get("/rangeapp2/data.txt", Map.of("Range", "bytes=x-1")).statusCode()).isEqualTo(200);
        StringBuilder many = new StringBuilder("bytes=");
        for (int i = 0; i < 17; i++) {
            if (i > 0) {
                many.append(',');
            }
            many.append("0-0");
        }
        assertThat(get("/rangeapp2/data.txt", Map.of("Range", many.toString())).statusCode()).isEqualTo(200);

        // HEAD 多段：同样的 Content-Type / Content-Length，但不带 body
        HttpResponse<byte[]> head = sendRaw("HEAD", "/rangeapp2/data.txt",
                Map.of("Range", "bytes=0-3, 8-11"));
        assertThat(head.statusCode()).isEqualTo(206);
        assertThat(head.headers().firstValue("Content-Type").orElse(""))
                .startsWith("multipart/byteranges; boundary=");
        // 每次响应的 boundary 随机（长度可变）→ 不与上一个 GET 的 Content-Length 比，只校验为正整数且无 body
        assertThat(Long.parseLong(head.headers().firstValue("Content-Length").orElse("0"))).isGreaterThan(0);
        assertThat(head.body()).isEmpty();

        // If-Range 支持 HTTP 日期：同日期 → 206；旧日期 → 忽略 Range 返回整文件
        HttpResponse<String> byDate = get("/rangeapp2/data.txt",
                Map.of("Range", "bytes=0-3", "If-Range", lastModified));
        assertThat(byDate.statusCode()).isEqualTo(206);
        assertThat(byDate.body()).isEqualTo("0123");
        HttpResponse<String> staleDate = get("/rangeapp2/data.txt",
                Map.of("Range", "bytes=0-3", "If-Range", "Thu, 01 Jan 1970 00:00:00 GMT"));
        assertThat(staleDate.statusCode()).isEqualTo(200);
        assertThat(staleDate.body()).isEqualTo("0123456789ABCDEF");

        // If-Match：强比较（弱标签 W/ 不匹配）；* 匹配；不匹配 → 412
        assertThat(get("/rangeapp2/data.txt", Map.of("If-Match", etag)).statusCode()).isEqualTo(200);
        assertThat(get("/rangeapp2/data.txt", Map.of("If-Match", "*")).statusCode()).isEqualTo(200);
        assertThat(get("/rangeapp2/data.txt", Map.of("If-Match", "\"bogus\"")).statusCode()).isEqualTo(412);
        assertThat(get("/rangeapp2/data.txt", Map.of("If-Match", "W/" + etag)).statusCode()).isEqualTo(412);

        // If-Unmodified-Since：已修改过 → 412；未修改 → 200；If-Match 存在时 If-Unmodified-Since 被忽略
        assertThat(get("/rangeapp2/data.txt",
                Map.of("If-Unmodified-Since", "Thu, 01 Jan 1970 00:00:00 GMT")).statusCode()).isEqualTo(412);
        assertThat(get("/rangeapp2/data.txt",
                Map.of("If-Unmodified-Since", lastModified)).statusCode()).isEqualTo(200);
        assertThat(get("/rangeapp2/data.txt",
                Map.of("If-Match", etag, "If-Unmodified-Since", "Thu, 01 Jan 1970 00:00:00 GMT")).statusCode())
                .isEqualTo(200);

        // If-None-Match 为弱比较：W/ 前缀仍匹配 → 304
        assertThat(get("/rangeapp2/data.txt", Map.of("If-None-Match", "W/" + etag)).statusCode()).isEqualTo(304);
    }

    @Test
    void negotiatesGzipAndCacheControlForCompressibleStaticFiles() throws Exception {
        String big = "OWC gzip negotiation line with repeated content. ".repeat(80);
        writeFiles("gzapp", Map.of("big.txt", big, "small.txt", "tiny"));
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3, 4};
        Files.write(appDir("gzapp").resolve("img.png"), png);
        startServer(defaultConfig());

        // 无 Accept-Encoding → identity；Vary / Cache-Control / ETag 已设置
        HttpResponse<byte[]> plain = sendRaw("GET", "/gzapp/big.txt", Map.of());
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.body()).isEqualTo(big.getBytes(StandardCharsets.UTF_8));
        assertThat(plain.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(plain.headers().firstValue("Vary").orElse("")).contains("Accept-Encoding");
        assertThat(plain.headers().firstValue("Cache-Control").orElse("")).isEqualTo("public, max-age=3600");
        assertThat(plain.headers().firstValue("Accept-Ranges").orElse("")).isEqualTo("bytes");
        String etagPlain = plain.headers().firstValue("ETag").orElseThrow();

        // Accept-Encoding: gzip → 动态 gzip（Content-Encoding / gzip 变体 ETag / 压缩后 Content-Length）
        HttpResponse<byte[]> gz = sendRaw("GET", "/gzapp/big.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(gz.statusCode()).isEqualTo(200);
        assertThat(gz.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(gz.headers().firstValue("Vary").orElse("")).contains("Accept-Encoding");
        assertThat(gz.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
        assertThat(gz.headers().firstValue("Accept-Ranges")).isEmpty();
        assertThat(gz.body().length).isLessThan(big.getBytes(StandardCharsets.UTF_8).length);
        assertThat(gunzip(gz.body())).isEqualTo(big.getBytes(StandardCharsets.UTF_8));
        assertThat(gz.headers().firstValue("Content-Length").orElse(""))
                .isEqualTo(String.valueOf(gz.body().length));
        String etagGz = gz.headers().firstValue("ETag").orElseThrow();
        assertThat(etagGz).isNotEqualTo(etagPlain).contains("-gzip");

        // 304 用 gzip 变体 ETag 复验
        assertThat(sendRaw("GET", "/gzapp/big.txt",
                Map.of("Accept-Encoding", "gzip", "If-None-Match", etagGz)).statusCode()).isEqualTo(304);
        // q=0 / 只接受 identity → 不压
        assertThat(sendRaw("GET", "/gzapp/big.txt", Map.of("Accept-Encoding", "gzip;q=0"))
                .headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(sendRaw("GET", "/gzapp/big.txt", Map.of("Accept-Encoding", "identity"))
                .headers().firstValue("Content-Encoding")).isEmpty();
        // q 值 / 组合列表仍可协商 gzip
        assertThat(sendRaw("GET", "/gzapp/big.txt", Map.of("Accept-Encoding", "br;q=1, gzip;q=0.5"))
                .headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");

        // 小于阈值 / 不可压缩类型 → 不压
        assertThat(sendRaw("GET", "/gzapp/small.txt", Map.of("Accept-Encoding", "gzip"))
                .headers().firstValue("Content-Encoding")).isEmpty();
        HttpResponse<byte[]> pngResp = sendRaw("GET", "/gzapp/img.png", Map.of("Accept-Encoding", "gzip"));
        assertThat(pngResp.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(pngResp.body()).isEqualTo(png);
        assertThat(pngResp.headers().firstValue("Vary")).isEmpty();

        // Range 优先：带 Range 的请求按 identity 分片（不做 gzip）
        HttpResponse<byte[]> rangeGz = sendRaw("GET", "/gzapp/big.txt",
                Map.of("Accept-Encoding", "gzip", "Range", "bytes=0-9"));
        assertThat(rangeGz.statusCode()).isEqualTo(206);
        assertThat(rangeGz.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(rangeGz.body()).isEqualTo(big.substring(0, 10).getBytes(StandardCharsets.UTF_8));

        // HEAD 协商 gzip：同样的 Content-Encoding / Content-Length，无 body
        HttpResponse<byte[]> head = sendRaw("HEAD", "/gzapp/big.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(head.headers().firstValue("Content-Length").orElse(""))
                .isEqualTo(String.valueOf(gz.body().length));
        assertThat(head.body()).isEmpty();
    }

    @Test
    void skipsDynamicGzipWhenApplicationFilterWrapsResponse() throws Exception {
        String big = "OWC wrapped response gzip test. ".repeat(120);
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <filter>
                    <filter-name>wrap</filter-name>
                    <filter-class>owctest.web.ResponseWrappingFilter</filter-class>
                  </filter>
                  <filter-mapping>
                    <filter-name>wrap</filter-name>
                    <url-pattern>/*</url-pattern>
                  </filter-mapping>
                </web-app>
                """);
        files.put("big.txt", big);
        writeFiles("wrapapp", files);
        writeFiles("plainapp", Map.of("big.txt", big));
        startServer(defaultConfig());

        // 有应用 Filter 包装响应（如 GZipFilter 的 Wrapper）→ 默认 Servlet 不动态 gzip（避免双重压缩）
        HttpResponse<byte[]> wrapped = sendRaw("GET", "/wrapapp/big.txt",
                Map.of("Accept-Encoding", "gzip"));
        assertThat(wrapped.statusCode()).isEqualTo(200);
        assertThat(wrapped.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(wrapped.body()).isEqualTo(big.getBytes(StandardCharsets.UTF_8));

        // 无包装的应用照常 gzip
        HttpResponse<byte[]> plain = sendRaw("GET", "/plainapp/big.txt",
                Map.of("Accept-Encoding", "gzip"));
        assertThat(plain.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(gunzip(plain.body())).isEqualTo(big.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 2026-12-25 追加：precompressed `.gz` 变体 / 目录列表（listings）

    @Test
    void servesPrecompressedGzipVariantWhenAvailable() throws Exception {
        String big = "OWC precompressed gzip variant test line. ".repeat(80);
        String alt = "PRECOMPRESSED-CONTENT " + "x".repeat(500);
        String altSmall = "PRECOMPRESSED-SMALL";
        byte[] altGz = gzipOf(alt.getBytes(StandardCharsets.UTF_8));
        byte[] altSmallGz = gzipOf(altSmall.getBytes(StandardCharsets.UTF_8));
        Path app = writeFiles("pcapp", Map.of("big.txt", big, "small.txt", "tiny", "nopc.txt", big));
        Files.write(app.resolve("big.txt.gz"), altGz);         // 写在其后 → mtime 不早于原文件
        Files.write(app.resolve("small.txt.gz"), altSmallGz);
        // 陈旧的 .gz（早于原文件）→ 必须忽略，回退动态 gzip
        Files.write(app.resolve("stale.txt"), big.getBytes(StandardCharsets.UTF_8));
        Files.write(app.resolve("stale.txt.gz"), gzipOf("STALE".getBytes(StandardCharsets.UTF_8)));
        Files.setLastModifiedTime(app.resolve("stale.txt.gz"),
                FileTime.fromMillis(System.currentTimeMillis() - 3_600_000L));
        startServer(defaultConfig());

        // 接受 gzip → 发送 .gz 变体（解压后是 PRECOMPRESSED 内容，而非原文件内容）
        HttpResponse<byte[]> pc = sendRaw("GET", "/pcapp/big.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(pc.statusCode()).isEqualTo(200);
        assertThat(pc.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(pc.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
        assertThat(pc.headers().firstValue("Vary").orElse("")).contains("Accept-Encoding");
        assertThat(pc.headers().firstValue("Accept-Ranges")).isEmpty();
        assertThat(pc.headers().firstValue("Content-Length").orElse(""))
                .isEqualTo(String.valueOf(altGz.length));
        assertThat(pc.body()).isEqualTo(altGz);
        assertThat(new String(gunzip(pc.body()), StandardCharsets.UTF_8)).isEqualTo(alt);
        String etagGz = pc.headers().firstValue("ETag").orElseThrow();
        assertThat(etagGz).endsWith("-gzip\"");

        // 不接受 gzip → 原文件 identity（Content-Length 为原文件大小）
        HttpResponse<byte[]> plain = sendRaw("GET", "/pcapp/big.txt", Map.of());
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(plain.body()).isEqualTo(big.getBytes(StandardCharsets.UTF_8));

        // 304：用 gzip 变体 ETag 复验
        assertThat(sendRaw("GET", "/pcapp/big.txt",
                Map.of("Accept-Encoding", "gzip", "If-None-Match", etagGz)).statusCode()).isEqualTo(304);

        // HEAD：同样的 gzip 头（Content-Length = .gz 大小），无 body
        HttpResponse<byte[]> head = sendRaw("HEAD", "/pcapp/big.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(head.headers().firstValue("Content-Length").orElse(""))
                .isEqualTo(String.valueOf(altGz.length));
        assertThat(head.body()).isEmpty();

        // Range 优先：带 Range 的 gzip 请求仍按 identity 分片（不返回 .gz 变体）
        HttpResponse<byte[]> range = sendRaw("GET", "/pcapp/big.txt",
                Map.of("Accept-Encoding", "gzip", "Range", "bytes=0-9"));
        assertThat(range.statusCode()).isEqualTo(206);
        assertThat(range.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(new String(range.body(), StandardCharsets.UTF_8)).isEqualTo(big.substring(0, 10));

        // 小文件：有 .gz 变体时也直接发（precompressed 不受 1 KiB 动态压缩阈值限制）
        HttpResponse<byte[]> small = sendRaw("GET", "/pcapp/small.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(small.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(new String(gunzip(small.body()), StandardCharsets.UTF_8)).isEqualTo(altSmall);

        // 陈旧的 .gz 被忽略 → 回退动态 gzip（解压后是原文件内容，而不是 STALE）
        HttpResponse<byte[]> stale = sendRaw("GET", "/pcapp/stale.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(stale.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(new String(gunzip(stale.body()), StandardCharsets.UTF_8)).isEqualTo(big);

        // 无 .gz 变体 → 动态 gzip 照旧
        HttpResponse<byte[]> dyn = sendRaw("GET", "/pcapp/nopc.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(dyn.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(new String(gunzip(dyn.body()), StandardCharsets.UTF_8)).isEqualTo(big);
    }

    @Test
    void directoryListingIsOffByDefaultAndEnabledByListingsInitParam() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>owc-default-manual</servlet-name>
                    <servlet-class>com.openweb.owc.servlet.DefaultServlet</servlet-class>
                    <init-param>
                      <param-name>listings</param-name>
                      <param-value>true</param-value>
                    </init-param>
                  </servlet>
                  <servlet-mapping>
                    <servlet-name>owc-default-manual</servlet-name>
                    <url-pattern>/</url-pattern>
                  </servlet-mapping>
                </web-app>
                """);
        files.put("docs/a.txt", "alpha");
        files.put("docs/sub/b.txt", "beta");
        files.put("docs/.secret", "hidden");
        files.put("docs/page.jsp", "jsp source");
        files.put("docs/中文 文件.txt", "cn");
        files.put("docs/<b>x.txt", "xss");
        writeFiles("listapp", files);
        writeFiles("nolistapp", Map.of("docs/a.txt", "alpha"));
        startServer(defaultConfig());

        // 默认关闭：无 welcome 的目录 → 404（既有行为不变）
        assertThat(get("/nolistapp/docs/").statusCode()).isEqualTo(404);

        // listings=true（web.xml init-param）→ 200 HTML 索引
        HttpResponse<String> listing = get("/listapp/docs/");
        assertThat(listing.statusCode()).isEqualTo(200);
        assertThat(listing.headers().firstValue("Content-Type").orElse("")).startsWith("text/html");
        assertThat(listing.headers().firstValue("Cache-Control").orElse("")).isEqualTo("no-store");
        assertThat(listing.body()).contains("Index of /listapp/docs/");
        assertThat(listing.body()).contains("<a href=\"../\">../</a>");
        assertThat(listing.body()).contains("href=\"sub/\"").contains("href=\"a.txt\"");
        // 点文件 / JSP 源 不展示
        assertThat(listing.body()).doesNotContain(".secret").doesNotContain("page.jsp");
        // HTML 转义 + URL 编码（中文 / 空格）
        assertThat(listing.body()).doesNotContain("<b>x.txt").contains("&lt;b&gt;x.txt");
        assertThat(listing.body()).contains("href=\"%E4%B8%AD%E6%96%87%20%E6%96%87%E4%BB%B6.txt\"");
        // 子目录也列出（目录在前；文件名按名排序）
        HttpResponse<String> sub = get("/listapp/docs/sub/");
        assertThat(sub.statusCode()).isEqualTo(200);
        assertThat(sub.body()).contains("Index of /listapp/docs/sub/").contains("href=\"b.txt\"");
        // 根目录列表：含 docs/，不含 WEB-INF
        HttpResponse<String> rootListing = get("/listapp/");
        assertThat(rootListing.statusCode()).isEqualTo(200);
        assertThat(rootListing.body()).contains("href=\"docs/\"").doesNotContain("WEB-INF");
        // 无尾斜杠 → 302
        assertThat(get("/listapp/docs").statusCode()).isEqualTo(302);
        // HEAD：Content-Length 与 GET 一致、无 body
        HttpResponse<byte[]> head = sendRaw("HEAD", "/listapp/docs/", Map.of());
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.body()).isEmpty();
        assertThat(Long.parseLong(head.headers().firstValue("Content-Length").orElse("0")))
                .isEqualTo(listing.body().getBytes(StandardCharsets.UTF_8).length);
    }

    // ------------------------------------------------------------------
    // 2026-12-25 追加：静态资源内存缓存（OWC-DESIGN-011）

    @Test
    void staticResourceCacheTtlViaInitParamKeepsOldUntilExpiryThenRefreshes() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>owc-default-manual</servlet-name>
                    <servlet-class>com.openweb.owc.servlet.DefaultServlet</servlet-class>
                    <init-param><param-name>cacheTtl</param-name><param-value>600</param-value></init-param>
                  </servlet>
                  <servlet-mapping>
                    <servlet-name>owc-default-manual</servlet-name>
                    <url-pattern>/</url-pattern>
                  </servlet-mapping>
                </web-app>
                """);
        files.put("data.txt", "v1");
        writeFiles("cachettlapp", files);
        startServer(defaultConfig());

        HttpResponse<String> first = get("/cachettlapp/data.txt");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).isEqualTo("v1");

        // TTL（600 ms）内写新内容 → 仍命中旧缓存
        Files.writeString(appDir("cachettlapp").resolve("data.txt"), "v2");
        HttpResponse<String> cached = get("/cachettlapp/data.txt");
        assertThat(cached.statusCode()).isEqualTo(200);
        assertThat(cached.body()).isEqualTo("v1");

        // TTL 到期 → 重解析 → 新内容
        Thread.sleep(800);
        HttpResponse<String> fresh = get("/cachettlapp/data.txt");
        assertThat(fresh.statusCode()).isEqualTo(200);
        assertThat(fresh.body()).isEqualTo("v2");
    }

    @Test
    void staticResourceCacheCanBeDisabledByInitParam() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>owc-default-manual</servlet-name>
                    <servlet-class>com.openweb.owc.servlet.DefaultServlet</servlet-class>
                    <init-param><param-name>cachingAllowed</param-name><param-value>false</param-value></init-param>
                  </servlet>
                  <servlet-mapping>
                    <servlet-name>owc-default-manual</servlet-name>
                    <url-pattern>/</url-pattern>
                  </servlet-mapping>
                </web-app>
                """);
        files.put("data.txt", "v1");
        writeFiles("nocacheapp", files);
        startServer(defaultConfig());

        HttpResponse<String> first = get("/nocacheapp/data.txt");
        assertThat(first.body()).isEqualTo("v1");
        Files.writeString(appDir("nocacheapp").resolve("data.txt"), "v2");
        // 缓存关闭 → 立即看到新内容
        HttpResponse<String> second = get("/nocacheapp/data.txt");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).isEqualTo("v2");
    }

    @Test
    void staticResourceCacheContextAttributeOverridesDefaultTtl() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <context-param>
                    <param-name>owc.cache.cacheTtl</param-name>
                    <param-value>600</param-value>
                  </context-param>
                  <listener>
                    <listener-class>owctest.web.StaticCacheConfigListener</listener-class>
                  </listener>
                </web-app>
                """);
        files.put("data.txt", "v1");
        writeFiles("cacheattr", files);
        startServer(defaultConfig());

        HttpResponse<String> first = get("/cacheattr/data.txt");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).isEqualTo("v1");

        Files.writeString(appDir("cacheattr").resolve("data.txt"), "v2");
        HttpResponse<String> cached = get("/cacheattr/data.txt");
        assertThat(cached.body()).isEqualTo("v1"); // TTL 内（600 ms，覆盖默认 5000 ms 才会出现）
        Thread.sleep(800);
        HttpResponse<String> fresh = get("/cacheattr/data.txt");
        assertThat(fresh.body()).isEqualTo("v2");
    }

    @Test
    void staticResourceCacheWorksWithRangeGzipPrecompressedAndConditional() throws Exception {
        String big = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".repeat(60); // 2160 B ≥ 1 KiB 动态 gzip 阈值
        Map<String, String> files = new LinkedHashMap<>();
        files.put("big.txt", big);
        files.put("pc.txt", "ORIGINAL-PC");
        Path app = writeFiles("cacheopsapp", files);
        Files.write(app.resolve("pc.txt.gz"), gzipOf("PRECOMPRESSED-PC".getBytes(StandardCharsets.UTF_8)));
        startServer(defaultConfig());

        HttpResponse<String> first = get("/cacheopsapp/big.txt");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).isEqualTo(big);
        String etag = first.headers().firstValue("ETag").orElseThrow();

        // 命中缓存后：单段 Range 从缓存内容切片
        HttpResponse<String> r = get("/cacheopsapp/big.txt", Map.of("Range", "bytes=0-9"));
        assertThat(r.statusCode()).isEqualTo(206);
        assertThat(r.body()).isEqualTo("0123456789");
        assertThat(r.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes 0-9/2160");

        // 多段 Range 从缓存内容切片
        HttpResponse<String> mr = get("/cacheopsapp/big.txt", Map.of("Range", "bytes=0-3, 8-11"));
        assertThat(mr.statusCode()).isEqualTo(206);
        String ct = mr.headers().firstValue("Content-Type").orElse("");
        assertThat(ct).startsWith("multipart/byteranges; boundary=");
        String boundary = ct.substring(ct.indexOf("boundary=") + "boundary=".length()).trim();
        assertThat(mr.body()).contains("--" + boundary + "\r\nContent-Type: text/plain;charset=UTF-8\r\n"
                + "Content-Range: bytes 0-3/2160\r\n\r\n0123\r\n");
        assertThat(mr.body()).contains("Content-Range: bytes 8-11/2160\r\n\r\n89AB\r\n");

        // 动态 gzip：仍等于缓存内容的压缩
        HttpResponse<byte[]> gz = sendRaw("GET", "/cacheopsapp/big.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(gz.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(gunzip(gz.body())).isEqualTo(big.getBytes(StandardCharsets.UTF_8));

        // 304（缓存命中路径）
        assertThat(get("/cacheopsapp/big.txt", Map.of("If-None-Match", etag)).statusCode()).isEqualTo(304);

        // precompressed 变体（缓存条目里的 pre 探测结果）
        HttpResponse<byte[]> pc = sendRaw("GET", "/cacheopsapp/pc.txt", Map.of("Accept-Encoding", "gzip"));
        assertThat(pc.headers().firstValue("Content-Encoding").orElse("")).isEqualTo("gzip");
        assertThat(new String(gunzip(pc.body()), StandardCharsets.UTF_8)).isEqualTo("PRECOMPRESSED-PC");
        assertThat(get("/cacheopsapp/pc.txt").body()).isEqualTo("ORIGINAL-PC");
    }
}
