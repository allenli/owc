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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.DefaultServlet;

/**
 * R8 B1 性能回归（R7-SERVLET-05 / R7-CONT-03）：DefaultServlet 的逐段真实大小写校验不得在每个请求
 * 都 {@code Files.list} 每个目录。
 *
 * <p>覆盖：大目录（1000 项 × 多层）冷请求只列每目录一次；TTL 内重复请求 0 次列目录；
 * 同请求 memo 让 welcome 的二次校验不再重复列目录（含 {@code caseCacheTtlMs=0} 关闭跨请求缓存时）；
 * 目录项增/删/改名 → 目录 mtime 变化 → 立即失效（不依赖 TTL）；NFC/NFD、大小写敏感（/Admin → 404）、
 * symlink → .jsp/.env 防护、.well-known 例外在索引预热后全部保持。</p>
 */
class R8FixStaticCaseCacheTest {

    private static final int BIG_ENTRIES = 1000;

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
            server = null;
        }
    }

    private void start(Path docroot, String caseCacheTtlMs) throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0);
        builder.webapp(ctx -> {
            if (caseCacheTtlMs != null) {
                ctx.setAttribute(DefaultServlet.CASE_CACHE_TTL_ATTRIBUTE, caseCacheTtlMs);
            }
            // 关闭静态资源内容缓存：让每个请求都走 DefaultServlet 的路径解析/大小写校验（本测试的目标路径），
            // 否则默认开启的 StaticResourceCache 会让重复请求根本不执行 matchesExactCase。
            ctx.setAttribute(DefaultServlet.CACHING_ALLOWED_ATTRIBUTE, "false");
            ctx.addServlet("static", new DefaultServlet(docroot)).addMapping("/*");
        });
        server = builder.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(30)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ==================================================================
    // B1 perf: large directories + warm cache + welcome memo
    // ==================================================================

    @Test
    void largeDirectoriesAreIndexedOnceAndReusedAcrossRequestsAndWelcome() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Path level1 = docroot.resolve("level1");
        Path level2 = level1.resolve("level2");
        Files.createDirectories(level2);
        for (int i = 0; i < BIG_ENTRIES; i++) {
            Files.writeString(level1.resolve(String.format("l1-%04d.txt", i)), "x", StandardCharsets.UTF_8);
            Files.writeString(level2.resolve(String.format("l2-%04d.txt", i)), "x", StandardCharsets.UTF_8);
        }
        Files.writeString(level2.resolve("target.txt"), "deep-target", StandardCharsets.UTF_8);
        Files.writeString(level2.resolve("index.html"), "welcome-page", StandardCharsets.UTF_8);
        // 另一个尚未被索引的目录：冷 welcome 请求应只列它一次（同请求 memo 复用，不再重复列）
        Path welcomeOnly = docroot.resolve("welcomeonly");
        Files.createDirectories(welcomeOnly);
        Files.writeString(welcomeOnly.resolve("index.html"), "welcome-only-page", StandardCharsets.UTF_8);
        start(docroot, "60000"); // 足够长的 TTL，确保断言不受 TTL 到期影响

        DefaultServlet.StaticCaseIndexStats s0 = DefaultServlet.staticCaseIndexStats();

        // 冷请求：路径 docroot/level1/level2/target.txt 逐目录各列一次
        HttpResponse<String> first = get("/level1/level2/target.txt");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).isEqualTo("deep-target");
        DefaultServlet.StaticCaseIndexStats s1 = DefaultServlet.staticCaseIndexStats();
        assertThat(s1.directoryListings() - s0.directoryListings())
                .as("cold deep request lists exactly docroot, level1, level2 once each")
                .isEqualTo(3L);

        // 预热后重复请求：不得再列任何目录（旧实现：12 × 3 = 36 次 Files.list），全部命中索引
        for (int i = 0; i < 12; i++) {
            HttpResponse<String> r = get("/level1/level2/target.txt");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).isEqualTo("deep-target");
        }
        DefaultServlet.StaticCaseIndexStats s2 = DefaultServlet.staticCaseIndexStats();
        assertThat(s2.directoryListings() - s1.directoryListings())
                .as("warm repeated requests must not re-list directories").isZero();
        assertThat(s2.hits() - s1.hits()).as("12 warm requests × 3 directory lookups all from cache")
                .isEqualTo(12L * 3);

        // 大小写变体（缓存索引为负向依据，mtime 未变）：404 且 0 次列目录
        assertThat(get("/level1/Level2/target.txt").statusCode()).isEqualTo(404);
        assertThat(get("/Level1/level2/target.txt").statusCode()).isEqualTo(404);
        DefaultServlet.StaticCaseIndexStats s3 = DefaultServlet.staticCaseIndexStats();
        assertThat(s3.directoryListings() - s2.directoryListings())
                .as("cached negative exact-case lookups do not re-list directories").isZero();

        // 冷 welcome：docroot 已索引命中；welcomeonly 列一次；welcome 二次校验用同请求 memo（0 额外列目录）
        HttpResponse<String> welcome = get("/welcomeonly/");
        assertThat(welcome.statusCode()).isEqualTo(200);
        assertThat(welcome.body()).isEqualTo("welcome-only-page");
        DefaultServlet.StaticCaseIndexStats s4 = DefaultServlet.staticCaseIndexStats();
        assertThat(s4.directoryListings() - s3.directoryListings())
                .as("cold welcome lists the new directory once; welcome re-check reuses request memo")
                .isEqualTo(1L);

        // 已预热目录的 welcome：0 次列目录
        HttpResponse<String> warmWelcome = get("/level1/level2/");
        assertThat(warmWelcome.statusCode()).isEqualTo(200);
        assertThat(warmWelcome.body()).isEqualTo("welcome-page");
        DefaultServlet.StaticCaseIndexStats s5 = DefaultServlet.staticCaseIndexStats();
        assertThat(s5.directoryListings() - s4.directoryListings())
                .as("warm welcome must not list any directory").isZero();

        // 大目录中其它条目仍可正常访问（索引不是只记目标文件）
        assertThat(get("/level1/level2/l2-0999.txt").statusCode()).isEqualTo(200);
        assertThat(get("/level1/l1-0500.txt").statusCode()).isEqualTo(200);
    }

    // ==================================================================
    // B1 perf: 目录项变更（mtime）→ 索引立即失效，不等 TTL
    // ==================================================================

    @Test
    void directoryEntryChangesInvalidateCachedIndexImmediately() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Path dir = docroot.resolve("casecheck");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("File.txt"), "upper-file", StandardCharsets.UTF_8);
        start(docroot, "60000");

        assertThat(get("/casecheck/File.txt").statusCode()).isEqualTo(200);
        assertThat(get("/casecheck/file.txt").statusCode()).isEqualTo(404); // index warmed for dir

        // 仅改大小写的改名：目录 mtime 变化 → 索引立即重建；旧大小写 404、新大小写 200（不等 TTL）。
        // 注意：APFS 大小写不敏感时 Java Files.move 对「同 inode 仅改大小写」会视为同一文件而 no-op，
        // 故用两步改名模拟真实的大小写改名（中间经一个临时名）。
        Files.move(dir.resolve("File.txt"), dir.resolve("move-tmp.bin"));
        Files.move(dir.resolve("move-tmp.bin"), dir.resolve("FILE.txt"));
        HttpResponse<String> oldCase = get("/casecheck/File.txt");
        assertThat(oldCase.statusCode()).as("stale case after rename must be 404 immediately").isEqualTo(404);
        HttpResponse<String> newCase = get("/casecheck/FILE.txt");
        assertThat(newCase.statusCode()).isEqualTo(200);
        assertThat(newCase.body()).isEqualTo("upper-file");

        // 新建条目立即可见
        Files.writeString(dir.resolve("New.txt"), "new-entry", StandardCharsets.UTF_8);
        HttpResponse<String> created = get("/casecheck/New.txt");
        assertThat(created.statusCode()).isEqualTo(200);
        assertThat(created.body()).isEqualTo("new-entry");

        // 删除条目立即 404
        Files.delete(dir.resolve("FILE.txt"));
        assertThat(get("/casecheck/FILE.txt").statusCode()).isEqualTo(404);
    }

    // ==================================================================
    // B1 semantics: NFC/NFD、大小写敏感、S-17 symlink、.well-known（索引预热后）
    // ==================================================================

    @Test
    void unicodeNfcCaseSensitivityAndSymlinkGuardsHoldWithWarmIndex() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot.resolve("admin"));
        Files.createDirectories(docroot.resolve("Dir").resolve("Sub"));
        Files.createDirectories(docroot.resolve(".well-known").resolve("acme-challenge"));
        Files.writeString(docroot.resolve("admin").resolve("secret.txt"), "admin-ok", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve("Dir").resolve("Sub").resolve("File.txt"), "nested-ok",
                StandardCharsets.UTF_8);
        // NFD 存储：cafe + combining acute
        Files.writeString(docroot.resolve("cafe\u0301.txt"), "nfd-ok", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve("secret.jsp"), "JSP-SOURCE-SECRET", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve(".env"), "DB_PASSWORD=secret", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve(".well-known").resolve("acme-challenge").resolve("token"), "wk-ok",
                StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(docroot.resolve("alias.txt"), Path.of("secret.jsp"));
            Files.createSymbolicLink(docroot.resolve("env.txt"), Path.of(".env"));
        } catch (IOException | UnsupportedOperationException ignored) {
            // 平台不支持符号链接 → 后面按 Files.isSymbolicLink 跳过对应断言
        }
        start(docroot, "60000");

        // 预热 docroot / Dir / Sub / admin / .well-known 等索引
        assertThat(get("/Dir/Sub/File.txt").statusCode()).isEqualTo(200);
        assertThat(get("/admin/secret.txt").statusCode()).isEqualTo(200);

        // NFC 请求与 NFD 请求都命中 NFD 存储的文件（索引两侧 NFC 归一化后匹配，仍大小写敏感）
        HttpResponse<String> nfc = get("/caf%C3%A9.txt");
        assertThat(nfc.statusCode()).as("NFC request for NFD-stored file with warm index").isEqualTo(200);
        assertThat(nfc.body()).isEqualTo("nfd-ok");
        HttpResponse<String> nfd = get("/cafe%CC%81.txt");
        assertThat(nfd.statusCode()).as("NFD request for NFD-stored file with warm index").isEqualTo(200);
        assertThat(nfd.body()).isEqualTo("nfd-ok");

        // B1 保持：大小写变体 404（索引预热后仍由归一化精确 equals 决定）
        assertThat(get("/Admin/secret.txt").statusCode()).as("/Admin must stay 404").isEqualTo(404);
        assertThat(get("/ADMIN/secret.txt").statusCode()).isEqualTo(404);
        assertThat(get("/dir/Sub/File.txt").statusCode()).isEqualTo(404);
        assertThat(get("/Dir/sub/File.txt").statusCode()).isEqualTo(404);
        assertThat(get("/Dir/Sub/file.txt").statusCode()).isEqualTo(404);

        // S-17：真实路径点段 / JSP 源拦截（含 symlink 别名）
        assertThat(get("/secret.jsp").statusCode()).isEqualTo(404);
        assertThat(get("/.env").statusCode()).isEqualTo(404);
        if (Files.isSymbolicLink(docroot.resolve("alias.txt"))) {
            HttpResponse<String> alias = get("/alias.txt");
            assertThat(alias.statusCode()).as("symlink alias to .jsp source must be 404").isEqualTo(404);
            assertThat(alias.body()).doesNotContain("JSP-SOURCE-SECRET");
        }
        if (Files.isSymbolicLink(docroot.resolve("env.txt"))) {
            HttpResponse<String> env = get("/env.txt");
            assertThat(env.statusCode()).as("symlink alias to .env must be 404").isEqualTo(404);
            assertThat(env.body()).doesNotContain("DB_PASSWORD");
        }
        // .well-known 例外保持
        HttpResponse<String> wellKnown = get("/.well-known/acme-challenge/token");
        assertThat(wellKnown.statusCode()).isEqualTo(200);
        assertThat(wellKnown.body()).isEqualTo("wk-ok");
    }

    // ==================================================================
    // B1 perf: caseCacheTtlMs=0（关闭跨请求缓存）时仍保留同请求 memo（welcome 不重复列目录）
    // ==================================================================

    @Test
    void welcomeWithCrossRequestCacheDisabledStillUsesPerRequestMemo() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Path dir = docroot.resolve("wdir");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("index.html"), "welcome-page", StandardCharsets.UTF_8);
        start(docroot, "0");

        DefaultServlet.StaticCaseIndexStats s0 = DefaultServlet.staticCaseIndexStats();
        HttpResponse<String> welcome = get("/wdir/");
        assertThat(welcome.statusCode()).isEqualTo(200);
        assertThat(welcome.body()).isEqualTo("welcome-page");
        DefaultServlet.StaticCaseIndexStats s1 = DefaultServlet.staticCaseIndexStats();
        // 每请求 3 次目录查找：serve 查 docroot(1)，welcome 再查 docroot(命中 memo)+wdir(2)；
        // 其中 1 次由同请求 memo 命中，2 次实际列目录（旧实现欢迎页会列 docroot 两次 + wdir 一次 = 3 次）
        assertThat(s1.lookups() - s0.lookups()).as("3 directory lookups per welcome").isEqualTo(3L);
        assertThat(s1.hits() - s0.hits()).as("1 of them served by same-request memo").isEqualTo(1L);
        assertThat(s1.directoryListings() - s0.directoryListings())
                .as("TTL=0: welcome lists docroot + wdir once each (old: docroot twice + wdir once = 3)")
                .isEqualTo(2L);

        for (int i = 0; i < 3; i++) {
            HttpResponse<String> r = get("/wdir/");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).isEqualTo("welcome-page");
        }
        DefaultServlet.StaticCaseIndexStats s4 = DefaultServlet.staticCaseIndexStats();
        assertThat(s4.directoryListings() - s0.directoryListings())
                .as("TTL=0: each of 4 welcome requests lists 2 directories once (not 3)").isEqualTo(8L);
        assertThat(s4.lookups() - s0.lookups()).as("4 requests × 3 lookups").isEqualTo(12L);
        assertThat(s4.hits() - s0.hits()).as("memo hits accumulate even without cross-request caching").isEqualTo(4L);

        // 大小写语义在关闭跨请求缓存时同样保持
        assertThat(get("/Wdir/").statusCode()).isEqualTo(404);
        assertThat(get("/wdir/Index.html").statusCode()).isEqualTo(404);
        assertThat(get("/wdir/index.html").statusCode()).isEqualTo(200);
    }
}
