package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * R6 严格审查修复回归（r6-fix-servlet）——静态资源：B1 / S-17 / S-04。
 *
 * <ul>
 *   <li><b>B1</b>：大小写不敏感文件系统上，受 {@code /admin/*} 约束的静态目录不得被 {@code /Admin/...}
 *       大小写变体匿名读取；DefaultServlet 逐段精确校验真实目录条目名称（不一致 → 404），
 *       而 {@code /admin/*} 正确大小写仍按约束要求 401 / 带凭据 200。约束/Mapper 保持大小写敏感。</li>
 *   <li><b>S-17</b>：docBase 内指向 {@code *.jsp} 的符号链接别名按 toRealPath 后的真实文件名/路径拦截。</li>
 *   <li><b>S-04</b>：多段 Range 合并重叠/重复/相邻区间（不产生 16× 放大），多段总字节超上限 → 忽略 Range 返回 200；
 *       正常多段 multipart/byteranges 字节与 boundary 正确。</li>
 * </ul>
 */
class R6FixServletStaticTest {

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
    // fixtures / helpers
    // ------------------------------------------------------------------

    private HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(30)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(60)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String basic(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private void startDeploy(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = client();
    }

    /** 轮询直到资源可服务（非 404）；只取状态码，避免把大文件读入字符串。 */
    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<Void> r = http.send(HttpRequest.newBuilder(URI.create(url(path)))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.discarding());
            if (r.statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    // ==================================================================
    // B1: case-insensitive FS x case-sensitive URL security constraint
    // ==================================================================

    @Test
    void caseVariantOfProtectedStaticDirectoryIs404() throws Exception {
        Path base = tempDir.resolve("case-base");
        Path app = base.resolve("apps").resolve("caseapp");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.createDirectories(app.resolve("admin"));
        Files.writeString(app.resolve("admin").resolve("secret.txt"), "TOP-SECRET-PAGE", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <security-constraint>
                    <web-resource-collection><web-resource-name>admin</web-resource-name>
                      <url-pattern>/admin/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <login-config><auth-method>BASIC</auth-method><realm-name>OWC-Test</realm-name></login-config>
                  <security-role><role-name>admin</role-name></security-role>
                </web-app>
                """, StandardCharsets.UTF_8);
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("realm.properties"), "alice=secret,admin\n",
                StandardCharsets.UTF_8);
        startDeploy(base);
        awaitDeployed("/caseapp/admin/secret.txt");

        // 正确大小写：受 /admin/* 约束 → 匿名 401
        assertThat(get("/caseapp/admin/secret.txt").statusCode()).isEqualTo(401);

        // 大小写变体：必须 404（不得解析到受保护目录），匿名/带凭据都不得泄漏内容
        HttpResponse<String> upper = get("/caseapp/Admin/secret.txt");
        assertThat(upper.statusCode()).as("B1: /Admin/secret.txt anonymous must be 404").isEqualTo(404);
        assertThat(upper.body()).doesNotContain("TOP-SECRET-PAGE");
        HttpResponse<String> upperAuth = get("/caseapp/Admin/secret.txt",
                "Authorization", basic("alice", "secret"));
        assertThat(upperAuth.statusCode()).as("B1: /Admin/secret.txt with creds must be 404").isEqualTo(404);
        assertThat(upperAuth.body()).doesNotContain("TOP-SECRET-PAGE");
        // 受保护目录内的大小写变体：URL 约束先命中 /admin/* → 401（不泄漏内容；401 本身也安全）
        assertThat(get("/caseapp/admin/Secret.txt").statusCode()).as("file-name case variant under constraint")
                .isEqualTo(401);
        assertThat(get("/caseapp/admin/Secret.txt", "Authorization", basic("alice", "secret"))
                .statusCode()).as("wrong-case file name even with creds must not 200").isEqualTo(404);
        assertThat(get("/caseapp/ADMIN/secret.txt").statusCode()).as("dir case variant").isEqualTo(404);

        // 正确大小写 + 凭据仍正常 200（约束本身未被放宽/改大小写不敏感）
        HttpResponse<String> ok = get("/caseapp/admin/secret.txt", "Authorization", basic("alice", "secret"));
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).isEqualTo("TOP-SECRET-PAGE");
    }

    // ==================================================================
    // S-17: symlink alias to JSP source inside docBase
    // ==================================================================

    @Test
    void symlinkAliasToJspSourceAndWebInfAreBlocked() throws Exception {
        Path base = tempDir.resolve("symlink-base");
        Path app = base.resolve("apps").resolve("st2");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("secret.jsp"), "<% out.print(\"TOP-SECRET-JSP-SOURCE\"); %>",
                StandardCharsets.UTF_8);
        Files.writeString(app.resolve("normal.txt"), "normal-file", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0"/>
                """, StandardCharsets.UTF_8);
        Files.createSymbolicLink(app.resolve("alias.txt"), Path.of("secret.jsp"));
        Files.createSymbolicLink(app.resolve("webinf.txt"), Path.of("WEB-INF", "web.xml"));
        startDeploy(base);
        awaitDeployed("/st2/normal.txt");

        HttpResponse<String> alias = get("/st2/alias.txt");
        assertThat(alias.statusCode()).as("S-17: symlink alias to .jsp source must be 404").isEqualTo(404);
        assertThat(alias.body()).doesNotContain("TOP-SECRET-JSP-SOURCE");

        HttpResponse<String> webinf = get("/st2/webinf.txt");
        assertThat(webinf.statusCode()).as("S-17: symlink alias into WEB-INF must be 404").isEqualTo(404);
        assertThat(webinf.body()).doesNotContain("<web-app");

        // 控制：普通静态文件不受影响
        HttpResponse<String> normal = get("/st2/normal.txt");
        assertThat(normal.statusCode()).isEqualTo(200);
        assertThat(normal.body()).isEqualTo("normal-file");
    }

    // ==================================================================
    // S-04: multi-range merge + total byte cap
    // ==================================================================

    @Test
    void duplicateAndOverlappingRangesAreMergedNotAmplified() throws Exception {
        Path base = tempDir.resolve("range-base");
        Path app = base.resolve("apps").resolve("rangeapp");
        Files.createDirectories(app);
        byte[] data = new byte[64];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) ('A' + (i % 26));
        }
        Files.write(app.resolve("data.txt"), data);
        startDeploy(base);
        awaitDeployed("/rangeapp/data.txt");

        // 重复区间 bytes=0-1,0-1 → 合并为单段 206（2 字节，而非 2×）
        HttpResponse<byte[]> dup = getBytes("/rangeapp/data.txt", "Range", "bytes=0-1,0-1");
        assertThat(dup.statusCode()).isEqualTo(206);
        assertThat(dup.body()).isEqualTo(new byte[] {data[0], data[1]});
        assertThat(dup.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes 0-1/64");
        assertThat(dup.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");

        // 重叠/相邻区间合并：bytes=0-3,2-5 → bytes 0-5；bytes=0-1,2-3 → bytes 0-3
        HttpResponse<byte[]> overlap = getBytes("/rangeapp/data.txt", "Range", "bytes=0-3,2-5");
        assertThat(overlap.statusCode()).isEqualTo(206);
        assertThat(overlap.body()).isEqualTo(new byte[] {data[0], data[1], data[2], data[3], data[4], data[5]});
        assertThat(overlap.headers().firstValue("Content-Range").orElse("")).isEqualTo("bytes 0-5/64");

        // 16× 完整区间（原 16× 放大向量）→ 合并为单段 206，只发 1× 文件
        StringBuilder range = new StringBuilder("bytes=");
        for (int i = 0; i < 16; i++) {
            if (i > 0) {
                range.append(',');
            }
            range.append("0-63");
        }
        HttpResponse<byte[]> full = getBytes("/rangeapp/data.txt", "Range", range.toString());
        assertThat(full.statusCode()).isEqualTo(206);
        assertThat(full.body()).isEqualTo(data);
        assertThat(full.headers().firstValue("Content-Length").orElse("")).isEqualTo("64");
        assertThat(full.headers().firstValue("Content-Type").orElse("")).doesNotContain("multipart/byteranges");

        // 正常多段（不相交、非相邻）：multipart/byteranges 字节/boundary 正确
        HttpResponse<byte[]> mr = getBytes("/rangeapp/data.txt", "Range", "bytes=0-3, 8-11");
        assertThat(mr.statusCode()).isEqualTo(206);
        String ct = mr.headers().firstValue("Content-Type").orElse("");
        assertThat(ct).startsWith("multipart/byteranges; boundary=");
        String boundary = ct.substring(ct.indexOf("boundary=") + "boundary=".length()).trim();
        String part1 = "--" + boundary + "\r\nContent-Type: text/plain;charset=UTF-8\r\n"
                + "Content-Range: bytes 0-3/64\r\n\r\n" + new String(data, 0, 4, StandardCharsets.US_ASCII) + "\r\n";
        String part2 = "--" + boundary + "\r\nContent-Type: text/plain;charset=UTF-8\r\n"
                + "Content-Range: bytes 8-11/64\r\n\r\n" + new String(data, 8, 4, StandardCharsets.US_ASCII) + "\r\n";
        String body = new String(mr.body(), StandardCharsets.ISO_8859_1);
        assertThat(body).startsWith(part1).contains(part2).endsWith("--" + boundary + "--\r\n");
        assertThat(mr.headers().firstValue("Content-Length").orElse("")).isEqualTo(String.valueOf(mr.body().length));

        // 17 段仍超过 MAX_RANGES → 忽略 Range 返回 200 整文件（既有语义保持）
        StringBuilder many = new StringBuilder("bytes=");
        for (int i = 0; i < 17; i++) {
            if (i > 0) {
                many.append(',');
            }
            many.append("0-0");
        }
        assertThat(getBytes("/rangeapp/data.txt", "Range", many.toString()).statusCode()).isEqualTo(200);
    }

    @Test
    void multiRangeTotalBytesOverCapFallsBackTo200WholeFile() throws Exception {
        Path base = tempDir.resolve("rangecap-base");
        Path app = base.resolve("apps").resolve("rangecap");
        Files.createDirectories(app);
        byte[] data = new byte[9 * 1024 * 1024];
        for (int i = 0; i < data.length; i += 4096) {
            data[i] = (byte) (i / 4096);
        }
        Files.write(app.resolve("big.bin"), data);
        startDeploy(base);
        awaitDeployed("/rangecap/big.bin");

        // 单段控制：1 MiB → 206
        HttpResponse<byte[]> single = getBytes("/rangecap/big.bin", "Range", "bytes=0-1048575");
        assertThat(single.statusCode()).isEqualTo(206);
        assertThat(single.body().length).isEqualTo(1024 * 1024);
        // 单段大区间（8 MiB+1）仍 206（总字节上限只约束多段，不影响单段 206/sendfile 语义）
        HttpResponse<byte[]> singleLarge = getBytes("/rangecap/big.bin", "Range", "bytes=0-8388608");
        assertThat(singleLarge.statusCode()).isEqualTo(206);
        assertThat(singleLarge.body().length).isEqualTo(8388609);

        // 3 段不相交（有 1 字节间隔）共约 9 MiB > 默认上限 8 MiB → 忽略 Range 返回 200 整文件（非 9MiB 多段响应）
        HttpResponse<byte[]> over = getBytes("/rangecap/big.bin", "Range",
                "bytes=0-3145727,3145729-6291456,6291458-9437183");
        assertThat(over.statusCode()).isEqualTo(200);
        assertThat(over.headers().firstValue("Content-Range")).isEmpty();
        assertThat(over.body().length).isEqualTo(data.length);

        // 2 段不相交各 2 MiB（总 4 MiB ≤ 上限）→ 正常 multipart 206，Content-Length = 实际 body 字节
        HttpResponse<byte[]> under = getBytes("/rangecap/big.bin", "Range", "bytes=0-2097151,2097153-4194304");
        assertThat(under.statusCode()).isEqualTo(206);
        assertThat(under.headers().firstValue("Content-Type").orElse(""))
                .startsWith("multipart/byteranges; boundary=");
        assertThat(under.headers().firstValue("Content-Length").orElse(""))
                .isEqualTo(String.valueOf(under.body().length));
        assertThat(under.body().length).isGreaterThan(4 * 1024 * 1024);
    }
}
