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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.MultipartReader;
import com.openweb.owc.servlet.MultipartSettings;
import com.openweb.owc.servlet.MultipartSpillTracker;

import owctest.web.MultipartEchoServlet;
import owctest.web.MultipartSpillServlet;

/**
 * Multipart 全局（JVM 级、跨请求 / 跨 Context）落盘临时文件配额测试（2026-12-26，OWC-DESIGN-012 §8.13）。
 *
 * <p>覆盖：并发请求累计超限（单请求各自低于配额）→ 后者 {@code IllegalStateException} 且临时文件清理；
 * 单请求超限；请求收尾后配额释放可再次使用；CTE 解码重写（raw + decoded 两份临时文件）计入并归还；
 * {@code MultipartReader} 调用方 {@code Part.delete()} 归还；{@code <=0} 关闭全局配额。</p>
 */
class MultipartGlobalSpillQuotaIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private final List<Runnable> restores = new ArrayList<>();

    @BeforeEach
    void resetTracker() {
        MultipartSpillTracker.resetForTests();
        HoldServlet.reset();
    }

    @AfterEach
    void tearDown() throws Exception {
        HoldServlet.releaseAll();
        for (int i = restores.size() - 1; i >= 0; i--) {
            try {
                restores.get(i).run();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
        MultipartSpillTracker.resetForTests();
    }

    private void setProperty(String name, String value) {
        String old = System.getProperty(name);
        System.setProperty(name, value);
        restores.add(() -> {
            if (old == null) {
                System.clearProperty(name);
            } else {
                System.setProperty(name, old);
            }
        });
    }

    private void start(java.util.function.Consumer<ApplicationContextImpl> configurer) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp("", configurer).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private static void register(ApplicationContextImpl ctx, String name, String mapping,
                                 Class<? extends HttpServlet> servletClass, Path location, int threshold) {
        jakarta.servlet.ServletRegistration.Dynamic reg = ctx.addServlet(name, servletClass);
        reg.addMapping(mapping);
        reg.setInitParameter("spillDir", location.toString());
        reg.setMultipartConfig(new MultipartConfigElement(location.toString(), -1, -1, threshold));
    }

    private static List<Path> spillFiles(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith("owc_mp_")).sorted().toList();
        }
    }

    private static String fileBody(String boundary, String name, String filename, String content) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\""
                + filename + "\"\r\nContent-Type: application/octet-stream\r\n\r\n" + content + "\r\n--"
                + boundary + "--\r\n";
    }

    private HttpResponse<String> postMultipart(String path, String boundary, byte[] body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    // ==================================================================
    // 1) 并发累加超限：单请求各自低于配额，合计超限 → 后者失败并清理；先到者完成后配额全部归还
    // ==================================================================

    @Test
    void globalQuotaRejectsConcurrentCumulativeSpillAndReleasesWhenComplete() throws Exception {
        // 全局配额 1500B；每个请求落盘 1000B（单请求配额 64MiB 不触发）→ 并发两个请求合计 2000B > 1500B
        setProperty(MultipartSettings.MAX_TOTAL_SPILL_BYTES_PROPERTY, "1500");
        Path uploads = tempDir.resolve("uploads-global-concurrent");
        start(ctx -> register(ctx, "hold", "/hold", HoldServlet.class, uploads, 0));
        String boundary = "----owcGlobalT1";
        byte[] body = fileBody(boundary, "file", "a.bin", "G".repeat(1000)).getBytes(StandardCharsets.UTF_8);

        CompletableFuture<HttpResponse<String>> first = http.sendAsync(
                HttpRequest.newBuilder(uri("/hold")).timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(HoldServlet.arrived.await(10, TimeUnit.SECONDS))
                .as("第一个请求已解析并持有 1000B 落盘临时文件").isTrue();
        assertThat(MultipartSpillTracker.inUseBytes()).as("第一个请求占用 1000B").isEqualTo(1000L);
        assertThat(spillFiles(uploads)).hasSize(1);

        // 并发第二个请求：累计 2000B > 1500B → 该请求失败（如实报错），不静默丢数据
        HttpResponse<String> second = postMultipart("/hold", boundary, body);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).contains("ERROR:IllegalStateException")
                .contains("exceeds maxTotalSpillBytes 1500");
        assertThat(spillFiles(uploads)).as("被拒绝的请求不残留临时文件（先到者的文件仍在）").hasSize(1);
        assertThat(MultipartSpillTracker.inUseBytes()).as("仅第一个请求占用").isEqualTo(1000L);

        // 释放第一个请求 → 200 且清理临时文件 → 全局配额归零
        HoldServlet.releaseAll();
        HttpResponse<String> firstResp = first.get(20, TimeUnit.SECONDS);
        assertThat(firstResp.statusCode()).isEqualTo(200);
        assertThat(firstResp.body()).contains("PARTS=1").contains("size=1000");
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline
                && (MultipartSpillTracker.inUseBytes() != 0 || !spillFiles(uploads).isEmpty())) {
            Thread.sleep(20);
        }
        assertThat(MultipartSpillTracker.inUseBytes()).as("请求收尾后全局配额释放").isZero();
        assertThat(spillFiles(uploads)).as("请求收尾后临时文件清理").isEmpty();

        // 配额释放后可再次使用：再发一个 1000B 的请求成功
        HoldServlet.passThrough();
        HttpResponse<String> third = postMultipart("/hold", boundary, body);
        assertThat(third.statusCode()).isEqualTo(200);
        assertThat(third.body()).contains("PARTS=1").contains("size=1000");
        assertThat(MultipartSpillTracker.inUseBytes()).isZero();
    }

    // ==================================================================
    // 2) 单请求超全局配额 → IllegalStateException + 清理；默认值合理（256 MiB）
    // ==================================================================

    @Test
    void globalQuotaRejectsSingleRequestOverLimitAndCleansTempFiles() throws Exception {
        assertThat(MultipartSpillTracker.limitBytes())
                .as("默认全局落盘配额 256 MiB（未设置系统属性时）")
                .isEqualTo(256L * 1024 * 1024);
        setProperty(MultipartSettings.MAX_TOTAL_SPILL_BYTES_PROPERTY, "500");
        Path uploads = tempDir.resolve("uploads-global-single");
        start(ctx -> register(ctx, "echo", "/echo", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcGlobalT2";
        byte[] body = fileBody(boundary, "file", "big.bin", "H".repeat(1000)).getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> res = postMultipart("/echo", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("ILLEGAL_STATE:").contains("maxTotalSpillBytes 500");
        assertThat(spillFiles(uploads)).as("全局配额超限后清理临时文件").isEmpty();
        assertThat(MultipartSpillTracker.inUseBytes()).as("失败请求归还配额").isZero();
    }

    @Test
    void globalQuotaReleasedAfterSuccessfulRequestAllowsSubsequentUploads() throws Exception {
        setProperty(MultipartSettings.MAX_TOTAL_SPILL_BYTES_PROPERTY, "1500");
        Path uploads = tempDir.resolve("uploads-global-sequential");
        start(ctx -> register(ctx, "echo2", "/echo2", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcGlobalT3";
        String content = "S".repeat(1000);
        byte[] body = fileBody(boundary, "file", "s.bin", content).getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> res = postMultipart("/echo2", boundary, body);
            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(res.body()).contains("parts=1").contains("size=1000").contains("content=" + content);
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline && MultipartSpillTracker.inUseBytes() != 0) {
                Thread.sleep(20);
            }
            assertThat(MultipartSpillTracker.inUseBytes()).as("第 %d 次请求收尾后配额归零", i + 1).isZero();
            assertThat(spillFiles(uploads)).isEmpty();
        }
    }

    // ==================================================================
    // 3) CTE 解码重写（raw + decoded 两份临时文件）计入全局配额并在清理后归还
    // ==================================================================

    @Test
    void globalQuotaAccountsForCteRewriteAndReleasesAfterCleanup() throws Exception {
        // threshold=0 → raw 落盘；base64 解码重写 → decoded 落盘：峰值占用 ≈ raw(≈1200) + decoded(900)
        setProperty(MultipartSettings.MAX_TOTAL_SPILL_BYTES_PROPERTY, "2200");
        Path uploads = tempDir.resolve("uploads-global-cte");
        start(ctx -> register(ctx, "cte", "/cte", MultipartSpillServlet.class, uploads, 0));
        String boundary = "----owcGlobalT4";
        String decoded = "D".repeat(900);
        String encoded = Base64.getMimeEncoder(60, "\r\n".getBytes(StandardCharsets.ISO_8859_1))
                .encodeToString(decoded.getBytes(StandardCharsets.ISO_8859_1));
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"d.bin\"\r\n"
                + "Content-Transfer-Encoding: base64\r\n\r\n" + encoded + "\r\n--" + boundary + "--\r\n";
        HttpResponse<String> res = postMultipart("/cte", boundary, body.getBytes(StandardCharsets.ISO_8859_1));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("part:file|size=900|content=" + decoded);
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && MultipartSpillTracker.inUseBytes() != 0) {
            Thread.sleep(20);
        }
        assertThat(MultipartSpillTracker.inUseBytes()).as("CTE 请求收尾后 raw + decoded 配额均归还").isZero();
        assertThat(spillFiles(uploads)).as("CTE 请求收尾后临时文件清理").isEmpty();

        // 配额仍可复用于后续上传（证明中间 raw/decoded 文件释放无泄漏）
        setProperty(MultipartSettings.MAX_TOTAL_SPILL_BYTES_PROPERTY, "1000");
        String plain = "P".repeat(900);
        HttpResponse<String> res2 = postMultipart("/cte", boundary,
                fileBody(boundary, "file", "p.bin", plain).getBytes(StandardCharsets.UTF_8));
        assertThat(res2.statusCode()).isEqualTo(200);
        assertThat(res2.body()).contains("part:file|size=900|content=" + plain);
        assertThat(MultipartSpillTracker.inUseBytes()).isZero();
        assertThat(spillFiles(uploads)).isEmpty();
    }

    // ==================================================================
    // 4) MultipartReader：调用方 Part.delete() 归还；<=0 关闭全局配额
    // ==================================================================

    @Test
    void multipartReaderDeleteReleasesGlobalQuota() throws Exception {
        setProperty(MultipartSettings.MAX_TOTAL_SPILL_BYTES_PROPERTY, "1200");
        Path location = tempDir.resolve("reader-global");
        String boundary = "----owcGlobalT5";
        byte[] body = fileBody(boundary, "file", "r.bin", "R".repeat(1000)).getBytes(StandardCharsets.UTF_8);
        MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, -1, 0);
        List<jakarta.servlet.http.Part> parts = MultipartReader.parse(
                new java.io.ByteArrayInputStream(body), "multipart/form-data; boundary=" + boundary,
                cfg, location.toString(), body.length, null);
        assertThat(parts).hasSize(1);
        assertThat(parts.get(0).getSize()).isEqualTo(1000L);
        assertThat(MultipartSpillTracker.inUseBytes()).as("MultipartReader 落盘计入全局配额").isEqualTo(1000L);
        parts.get(0).delete();
        assertThat(MultipartSpillTracker.inUseBytes()).as("Part.delete() 归还全局配额").isZero();
        assertThat(spillFiles(location)).isEmpty();

        // 配额已归还 → 再解析一次成功（否则 1000+1000 > 1200 会失败）
        List<jakarta.servlet.http.Part> again = MultipartReader.parse(
                new java.io.ByteArrayInputStream(body), "multipart/form-data; boundary=" + boundary,
                cfg, location.toString(), body.length, null);
        assertThat(again).hasSize(1);
        again.get(0).delete();
        assertThat(MultipartSpillTracker.inUseBytes()).isZero();
    }

    @Test
    void nonPositiveGlobalQuotaDisablesLimit() throws Exception {
        setProperty(MultipartSettings.MAX_TOTAL_SPILL_BYTES_PROPERTY, "-1");
        Path uploads = tempDir.resolve("uploads-global-unlimited");
        start(ctx -> register(ctx, "unl", "/unl", MultipartSpillServlet.class, uploads, 0));
        String boundary = "----owcGlobalT6";
        String content = "U".repeat(2000);
        HttpResponse<String> res = postMultipart("/unl", boundary,
                fileBody(boundary, "file", "u.bin", content).getBytes(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("part:file|size=2000|content=" + content);
        assertThat(MultipartSpillTracker.inUseBytes()).isZero();
        assertThat(spillFiles(uploads)).isEmpty();
    }

    /**
     * 测试用：解析 multipart（落盘）后阻塞，直到测试放行；用于制造「两个并发请求同时持有落盘临时文件」。
     */
    public static class HoldServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        static volatile CountDownLatch arrived;
        static volatile CountDownLatch release;
        static volatile boolean bypass;

        static void reset() {
            arrived = new CountDownLatch(1);
            release = new CountDownLatch(1);
            bypass = false;
        }

        static void passThrough() {
            bypass = true;
            release.countDown();
        }

        static void releaseAll() {
            CountDownLatch r = release;
            if (r != null) {
                r.countDown();
            }
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            StringBuilder sb = new StringBuilder();
            try {
                java.util.Collection<jakarta.servlet.http.Part> parts = req.getParts();
                sb.append("PARTS=").append(parts.size()).append('\n');
                for (jakarta.servlet.http.Part p : parts) {
                    sb.append("size=").append(p.getSize()).append('\n');
                }
                if (!bypass) {
                    arrived.countDown();
                    try {
                        release.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            } catch (ServletException | IllegalStateException e) {
                sb.setLength(0);
                sb.append("ERROR:").append(e.getClass().getSimpleName()).append(':').append(e.getMessage());
            }
            resp.getWriter().write(sb.toString());
        }
    }
}
