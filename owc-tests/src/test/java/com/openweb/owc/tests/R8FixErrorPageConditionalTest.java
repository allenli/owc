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
 * R8-CONT-03 回归：静态 error-page 派发（ERROR dispatch / 存在 {@code jakarta.servlet.error.status_code}）
 * 时，{@code DefaultServlet} 不得因请求带 {@code If-None-Match}/{@code If-Modified-Since}/{@code If-Match}
 * 把错误页响应改成 304/412——必须保持容器状态（500/404）并返回完整自定义错误页；普通静态请求的
 * 条件语义（304/412/200）不变。
 */
class R8FixErrorPageConditionalTest {

    private static final String FUTURE_HTTP_DATE = "Thu, 31 Dec 2099 23:59:59 GMT";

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
            throw new RuntimeException("r8-boom");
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
    void errorPageRequestsBypassConditional304And412WhileNormalStaticRequestsKeepThem() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        Files.writeString(docroot.resolve("err.html"), "CUSTOM-500-PAGE", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve("notfound.html"), "CUSTOM-404-PAGE", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve("static.txt"), "STATIC-CONTENT", StandardCharsets.UTF_8);
        start(docroot);

        // 基线：无条件的 500 → 自定义错误页；记录错误页 ETag（供匹配 ETag 的条件请求使用）
        HttpResponse<byte[]> plain500 = get("/boom");
        assertThat(plain500.statusCode()).as("unconditional exception → custom 500 page").isEqualTo(500);
        assertThat(body(plain500)).contains("CUSTOM-500-PAGE");
        String errEtag = plain500.headers().firstValue("ETag").orElse("");
        assertThat(errEtag).as("custom error page should carry its static ETag").isNotBlank();

        // R8-CONT-03：If-None-Match: * 不得把 500 错误页变 304
        HttpResponse<byte[]> inmStar = get("/boom", "If-None-Match", "*");
        assertThat(inmStar.statusCode()).as("If-None-Match:* on 500 error page must stay 500").isEqualTo(500);
        assertThat(body(inmStar)).contains("CUSTOM-500-PAGE");

        // If-None-Match 命中错误页 ETag → 仍 500 + 完整页面（不是 304）
        HttpResponse<byte[]> inmEtag = get("/boom", "If-None-Match", errEtag);
        assertThat(inmEtag.statusCode()).as("matching If-None-Match on 500 error page must stay 500").isEqualTo(500);
        assertThat(body(inmEtag)).contains("CUSTOM-500-PAGE");

        // If-Modified-Since 未来时间 → 仍 500 + 完整页面（不是 304）
        HttpResponse<byte[]> ims = get("/boom", "If-Modified-Since", FUTURE_HTTP_DATE);
        assertThat(ims.statusCode()).as("If-Modified-Since on 500 error page must stay 500").isEqualTo(500);
        assertThat(body(ims)).contains("CUSTOM-500-PAGE");

        // If-Match 不匹配 → 仍 500 + 完整页面（不是 412）
        HttpResponse<byte[]> ifMatch = get("/boom", "If-Match", "\"bogus-etag\"");
        assertThat(ifMatch.statusCode()).as("If-Match mismatch on 500 error page must stay 500").isEqualTo(500);
        assertThat(body(ifMatch)).contains("CUSTOM-500-PAGE");

        // 404 自定义错误页同样不被条件请求改成 304/412（仍 404 + CUSTOM-404-PAGE）
        HttpResponse<byte[]> missingStar = get("/does-not-exist", "If-None-Match", "*");
        assertThat(missingStar.statusCode()).as("If-None-Match:* on 404 error page must stay 404").isEqualTo(404);
        assertThat(body(missingStar)).contains("CUSTOM-404-PAGE");
        HttpResponse<byte[]> missingMatch = get("/does-not-exist", "If-Match", "\"bogus-etag\"");
        assertThat(missingMatch.statusCode()).as("If-Match mismatch on 404 error page must stay 404").isEqualTo(404);
        assertThat(body(missingMatch)).contains("CUSTOM-404-PAGE");

        // 对照：普通静态请求的条件语义不变（200 / 304 / 412）
        HttpResponse<byte[]> normal = get("/static.txt");
        assertThat(normal.statusCode()).isEqualTo(200);
        assertThat(body(normal)).isEqualTo("STATIC-CONTENT");
        String staticEtag = normal.headers().firstValue("ETag").orElse("");
        assertThat(staticEtag).isNotBlank();

        HttpResponse<byte[]> normal304 = get("/static.txt", "If-None-Match", "*");
        assertThat(normal304.statusCode()).as("normal static: If-None-Match:* → 304").isEqualTo(304);
        assertThat(normal304.body()).isEmpty();
        HttpResponse<byte[]> normal304Etag = get("/static.txt", "If-None-Match", staticEtag);
        assertThat(normal304Etag.statusCode()).as("normal static: matching ETag → 304").isEqualTo(304);
        assertThat(normal304Etag.body()).isEmpty();
        HttpResponse<byte[]> normal304Ims = get("/static.txt", "If-Modified-Since", FUTURE_HTTP_DATE);
        assertThat(normal304Ims.statusCode()).as("normal static: future If-Modified-Since → 304").isEqualTo(304);
        assertThat(normal304Ims.body()).isEmpty();
        HttpResponse<byte[]> normal412 = get("/static.txt", "If-Match", "\"bogus-etag\"");
        assertThat(normal412.statusCode()).as("normal static: If-Match mismatch → 412").isEqualTo(412);
    }
}
