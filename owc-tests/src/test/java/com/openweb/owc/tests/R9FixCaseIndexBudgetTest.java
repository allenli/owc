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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.DefaultServlet;

/**
 * R9-PERF-01 回归（R9-E3 Major）：{@code DefaultServlet.CaseIndexCache} 的默认预算从 65536 名提到
 * 131072 名，并改淘汰策略（祖先 pinned / 大目录保护 / 先算后逐）。
 *
 * <p>旧缺陷：docroot(1 名) + 65536 项目录 = 65537 名 &gt; 旧 65536 预算 → docroot 与大目录互相 LRU
 * 逐出；20 次 warm 每请求重列 2 个目录（listings +40、hits=0）、重建 ~12MB map（warm 53ms）。</p>
 *
 * <p>本测试：docroot 仅有 1 个目录 big65536（65536 个条目，含 target.txt）。TTL=60s、
 * {@code cachingAllowed=false}（强制每请求走 B1 路径）。期望：冷请求列 2 个目录（docroot + big）；
 * 20 次 warm 的 listings 增量 0、hits 增量 40（每请求 2 次目录命中）；names=65537 ≤ 新上限 131072；
 * 常驻堆有界；删 6 个文件（65530 项）后只重列大目录一次，再 20 次 warm listings 仍 0。</p>
 */
class R9FixCaseIndexBudgetTest {

    private static final int BIG = 65_536;
    private static final int SHRUNK = 65_530;
    private static final int WARM_REQUESTS = 20;
    /** 新默认上限（见 DefaultServlet.CASE_CACHE_MAX_NAMES；原 65536）。 */
    private static final long MAX_NAMES = 131_072L;
    private static final int MAX_DIRS = 256;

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

    private void start(Path docroot) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(ctx -> {
                    ctx.setAttribute(DefaultServlet.CASE_CACHE_TTL_ATTRIBUTE, "60000");
                    // 关闭静态内容缓存：每个请求都执行 DefaultServlet 的路径解析/大小写校验（B1 路径）。
                    ctx.setAttribute(DefaultServlet.CACHING_ALLOWED_ATTRIBUTE, "false");
                    ctx.addServlet("static", new DefaultServlet(docroot)).addMapping("/*");
                }).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                        .timeout(Duration.ofSeconds(60)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String fileName(int i) {
        return String.format("f-%05d-xxxxxxxxxxxx.txt", i);
    }

    private static long usedHeap() {
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    private static void gc() throws InterruptedException {
        System.gc();
        Thread.sleep(150);
        System.gc();
    }

    // ==================================================================
    // 65536 项目录 + docroot：不再 thrash；65530 项仍 0 列目录
    // ==================================================================

    @Test
    void largeDirectoryAt65536EntriesStaysCachedWithAncestorAndDoesNotThrash() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Path big = docroot.resolve("big65536");
        Files.createDirectories(big);
        Files.writeString(big.resolve("target.txt"), "big-target", StandardCharsets.UTF_8);
        for (int i = 0; i < BIG - 1; i++) {
            Files.createFile(big.resolve(fileName(i)));
        }
        start(docroot);

        DefaultServlet.StaticCaseIndexStats s0 = DefaultServlet.staticCaseIndexStats();
        gc();
        long heapBefore = usedHeap();

        // 冷请求：docroot + big65536 各列一次；docroot(1) + big(65536) = 65537 名进入 131072 预算
        long t0 = System.nanoTime();
        HttpResponse<String> cold = get("/big65536/target.txt");
        double coldMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertThat(cold.statusCode()).isEqualTo(200);
        assertThat(cold.body()).isEqualTo("big-target");

        DefaultServlet.StaticCaseIndexStats s1 = DefaultServlet.staticCaseIndexStats();
        assertThat(s1.directoryListings() - s0.directoryListings())
                .as("cold: docroot + big65536 listed once each").isEqualTo(2L);
        assertThat(s1.names()).as("cached names = docroot(1) + big65536(65536)").isEqualTo(1L + BIG);
        assertThat(s1.directories()).as("cached dirs = docroot + big65536").isEqualTo(2);
        assertThat(s1.names()).as("names within new default budget 131072").isLessThanOrEqualTo(MAX_NAMES);
        assertThat(s1.directories()).isLessThanOrEqualTo(MAX_DIRS);

        // 常驻堆上界：新上限 131072 名 ≈ 24MB/实例（E3 实测 ~189B/名）；此处实际驻留 65537 名，宽松阈值 64MB。
        gc();
        long heapAfter = usedHeap();
        long heapDelta = heapAfter - heapBefore;
        System.out.println("R9-PERF-01 65536: coldMs=" + String.format("%.1f", coldMs)
                + " heapDelta=" + String.format("%.2f", heapDelta / 1048576.0) + "MB names=" + s1.names());
        assertThat(heapDelta).as("resident heap for 65537 cached names must stay bounded (new budget ≈ 24MB worst-case)")
                .isLessThan(64L * 1024 * 1024);

        // 20 次 warm：旧实现每请求重列 2 个目录（listings +40、hits=0、warm 53ms）；修复后 0 列目录、全命中。
        long t1 = System.nanoTime();
        for (int i = 0; i < WARM_REQUESTS; i++) {
            HttpResponse<String> r = get("/big65536/target.txt");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).isEqualTo("big-target");
        }
        double warmAvgMs = (System.nanoTime() - t1) / 1_000_000.0 / WARM_REQUESTS;
        DefaultServlet.StaticCaseIndexStats s2 = DefaultServlet.staticCaseIndexStats();
        assertThat(s2.directoryListings() - s1.directoryListings())
                .as("20 warm requests must list 0 directories (old thrash: 40 listings, 0 hits)").isZero();
        assertThat(s2.hits() - s1.hits())
                .as("20 warm requests × 2 directory lookups (docroot + big65536) all from cache")
                .isEqualTo(2L * WARM_REQUESTS);
        assertThat(s2.names()).isEqualTo(1L + BIG);
        assertThat(s2.names()).isLessThanOrEqualTo(MAX_NAMES);
        assertThat(s2.directories()).isEqualTo(2);
        System.out.println("R9-PERF-01 65536: warmAvgMs=" + String.format("%.2f", warmAvgMs)
                + " warmListingsDelta=" + (s2.directoryListings() - s1.directoryListings())
                + " warmHitsDelta=" + (s2.hits() - s1.hits()) + " names=" + s2.names());
        assertThat(warmAvgMs)
                .as("warm avg must be far below the cold full-list cost (coldMs=" + coldMs + ")")
                .isLessThan(Math.max(5.0, coldMs / 3.0));

        // 删掉 6 个文件（65536 → 65530）：目录 mtime 变化 → 仅 big 目录重列一次；docroot 仍命中。
        for (int i = 0; i < BIG - SHRUNK; i++) {
            Files.delete(big.resolve(fileName(i)));
        }
        DefaultServlet.StaticCaseIndexStats s3 = DefaultServlet.staticCaseIndexStats();
        HttpResponse<String> afterShrink = get("/big65536/target.txt");
        assertThat(afterShrink.statusCode()).isEqualTo(200);
        assertThat(afterShrink.body()).isEqualTo("big-target");
        DefaultServlet.StaticCaseIndexStats s4 = DefaultServlet.staticCaseIndexStats();
        assertThat(s4.directoryListings() - s3.directoryListings())
                .as("after removing files (mtime change): only big dir re-listed; docroot stayed cached")
                .isEqualTo(1L);
        assertThat(s4.names()).as("65530 + docroot(1)").isEqualTo(1L + SHRUNK);
        assertThat(s4.directories()).isEqualTo(2);

        // 65530 项（旧实现 OK 的边界）仍 0 列目录
        for (int i = 0; i < WARM_REQUESTS; i++) {
            HttpResponse<String> r = get("/big65536/target.txt");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).isEqualTo("big-target");
        }
        DefaultServlet.StaticCaseIndexStats s5 = DefaultServlet.staticCaseIndexStats();
        assertThat(s5.directoryListings() - s4.directoryListings())
                .as("65530-entry dir + docroot: 20 warm requests list 0 directories").isZero();
        assertThat(s5.hits() - s4.hits()).isEqualTo(2L * WARM_REQUESTS);
        assertThat(s5.names()).isEqualTo(1L + SHRUNK);
        assertThat(s5.names()).isLessThanOrEqualTo(MAX_NAMES);
        System.out.println("R9-PERF-01 65530: warmListingsDelta="
                + (s5.directoryListings() - s4.directoryListings())
                + " warmHitsDelta=" + (s5.hits() - s4.hits()) + " names=" + s5.names());
    }
}
