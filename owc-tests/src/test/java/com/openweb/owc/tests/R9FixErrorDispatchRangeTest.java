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

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.DefaultServlet;

/**
 * R9-CONT-02 回归（R8-CONT-03 残变体）：静态 error-page 派发（ERROR dispatch）必须忽略 {@code Range}
 * （含 If-Range / 多段 / 416）——否则错误页被切为 206 片段或 416。错误页必须保持 500/404 并返回完整页面；
 * 普通静态请求的 Range 语义（206 / 多段 / 416 / 200）不变。
 */
class R9FixErrorDispatchRangeTest {

    private static final String FUTURE_HTTP_DATE = "Thu, 31 Dec 2099 23:59:59 GMT";
    private static final String STATIC = "0123456789ABCDEFGHIJ";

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

    public static class BoomServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            throw new RuntimeException("r9-boom");
        }
    }

    private void start(Path docroot) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("boom", BoomServlet.class).addMapping("/boom");
                    ctx.addServlet("static", new DefaultServlet(docroot)).addMapping("/*");
                })
                .context(std -> std.addErrorPage(500, "/err.html").addErrorPage(404, "/notfound.html"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<byte[]> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String body(HttpResponse<byte[]> r) {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    @Test
    void staticErrorPageIgnoresRangeWhileNormalStaticRangeStillWorks() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        Files.writeString(docroot.resolve("err.html"), "CUSTOM-500-PAGE", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve("notfound.html"), "CUSTOM-404-PAGE", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve("static.txt"), STATIC, StandardCharsets.UTF_8);
        start(docroot);

        // 基线：普通静态 Range → 206 切片
        HttpResponse<byte[]> slice = get("/static.txt", "Range", "bytes=0-3");
        assertThat(slice.statusCode()).as("normal static Range → 206").isEqualTo(206);
        assertThat(body(slice)).isEqualTo("0123");
        assertThat(slice.headers().firstValue("Content-Range")).contains("bytes 0-3/" + STATIC.length());

        // 普通静态：不可满足 Range → 416；无 Range → 200 完整
        assertThat(get("/static.txt", "Range", "bytes=999-1000").statusCode())
                .as("normal static unsatisfiable Range → 416").isEqualTo(416);
        HttpResponse<byte[]> fullStatic = get("/static.txt");
        assertThat(fullStatic.statusCode()).isEqualTo(200);
        assertThat(body(fullStatic)).isEqualTo(STATIC);
        // 普通静态多段 Range 仍为 206 multipart/byteranges
        HttpResponse<byte[]> multi = get("/static.txt", "Range", "bytes=0-1,3-4");
        assertThat(multi.statusCode()).as("normal static multi-range → 206").isEqualTo(206);
        assertThat(multi.headers().firstValue("content-type").orElse("")).contains("multipart/byteranges");
        assertThat(body(multi)).contains("01").contains("34");

        // R9-CONT-02：500 error-page + Range → 仍 500 且完整 CUSTOM-500-PAGE（不是 206 "CUST" / 416）
        HttpResponse<byte[]> errRange = get("/boom", "Range", "bytes=0-3");
        assertThat(errRange.statusCode()).as("500 error page with Range must stay 500").isEqualTo(500);
        assertThat(body(errRange)).as("500 error page must be complete, not a 206 slice").isEqualTo("CUSTOM-500-PAGE");
        assertThat(errRange.headers().firstValue("Content-Range")).as("no Content-Range on error page").isEmpty();

        // 500 error-page + 多段 Range / 不可满足 Range / If-Range 同样忽略 Range
        HttpResponse<byte[]> errMulti = get("/boom", "Range", "bytes=0-1,3-4");
        assertThat(errMulti.statusCode()).isEqualTo(500);
        assertThat(body(errMulti)).isEqualTo("CUSTOM-500-PAGE");

        HttpResponse<byte[]> errUnsatisfiable = get("/boom", "Range", "bytes=999-1000");
        assertThat(errUnsatisfiable.statusCode()).as("500 error page with unsatisfiable Range must stay 500")
                .isEqualTo(500);
        assertThat(body(errUnsatisfiable)).isEqualTo("CUSTOM-500-PAGE");

        HttpResponse<byte[]> errIfRange = get("/boom", "Range", "bytes=0-3", "If-Range", "\"bogus-etag\"");
        assertThat(errIfRange.statusCode()).isEqualTo(500);
        assertThat(body(errIfRange)).isEqualTo("CUSTOM-500-PAGE");

        HttpResponse<byte[]> errIfRangeDate = get("/boom", "Range", "bytes=0-3", "If-Range", FUTURE_HTTP_DATE);
        assertThat(errIfRangeDate.statusCode()).isEqualTo(500);
        assertThat(body(errIfRangeDate)).isEqualTo("CUSTOM-500-PAGE");

        // 404 error-page + Range → 404 完整 CUSTOM-404-PAGE（不是 206/416）
        HttpResponse<byte[]> notFoundRange = get("/does-not-exist", "Range", "bytes=0-3");
        assertThat(notFoundRange.statusCode()).as("404 error page with Range must stay 404").isEqualTo(404);
        assertThat(body(notFoundRange)).as("404 error page must be complete, not a 206 slice")
                .isEqualTo("CUSTOM-404-PAGE");

        HttpResponse<byte[]> notFoundUnsatisfiable = get("/does-not-exist", "Range", "bytes=999-1000");
        assertThat(notFoundUnsatisfiable.statusCode()).isEqualTo(404);
        assertThat(body(notFoundUnsatisfiable)).isEqualTo("CUSTOM-404-PAGE");
    }
}
