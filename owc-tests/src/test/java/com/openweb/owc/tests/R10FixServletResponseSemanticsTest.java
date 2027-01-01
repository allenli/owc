package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * Round-1（r2-servlet-response）：Servlet 6.0 TCK `getLocaleTest` / `resetTest` / `resetTest1` /
 * `TrailerTest` / `TrailerTestWithHTTP10` 回归。
 *
 * <ul>
 *   <li>{@code setLocale()} 在 {@code getWriter()} 之后仍须更新 locale 与 {@code Content-Language}（仅 charset 推导关闭）。</li>
 *   <li>{@code reset()}/{@code resetBuffer()} 后已取得的 OutputStream/Writer 仍可继续写（TCK 通过旧流写 PASSED）；</li>
 *   <li>{@code reset()} 清空状态/头/charset/locale，并清除 writer/outputStream 互斥占用标志；</li>
 *   <li>{@code getTrailerFields()} 返回 {@code setTrailerFields()} 声明的 supplier；</li>
 *   <li>HTTP/1.0 调用 {@code setTrailerFields()} 抛 {@link IllegalStateException}。</li>
 * </ul>
 */
class R10FixServletResponseSemanticsTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    public static class LocaleAfterWriterServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            PrintWriter pw = resp.getWriter();
            resp.setLocale(Locale.US);
            resp.setContentType("text/plain");
            pw.write("locale=" + resp.getLocale() + ";lang=" + resp.getHeader("Content-Language")
                    + ";enc=" + resp.getCharacterEncoding());
        }
    }

    public static class LocaleBeforeWriterServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setLocale(new Locale("ja"));
            resp.setContentType("text/html");
            PrintWriter pw = resp.getWriter();
            pw.write("locale=" + resp.getLocale() + ";enc=" + resp.getCharacterEncoding());
        }
    }

    public static class ResetStreamServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ServletOutputStream os = resp.getOutputStream();
            resp.setBufferSize(64);
            resp.setLocale(new Locale("ja"));
            resp.setCharacterEncoding("Shift_Jis");
            resp.setContentType("application/java-archive");
            os.println("BigNoNo");
            os.println("Test FAILED");
            resp.reset();
            os.println("YesPlease");
            os.println("Test PASSED");
            resp.flushBuffer();
        }
    }

    public static class ResetThenWriterServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ServletOutputStream os = resp.getOutputStream();
            os.write("old".getBytes(StandardCharsets.US_ASCII));
            resp.reset();
            String localeAfterReset = String.valueOf(resp.getLocale().equals(Locale.getDefault()));
            PrintWriter w = resp.getWriter(); // reset 清除了互斥占用标志，允许改用 Writer
            w.write("writer-after-reset;defaultLocale=" + localeAfterReset);
        }
    }

    public static class ResetBufferServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ServletOutputStream os = resp.getOutputStream();
            resp.setContentType("text/html");
            os.write("before-resetBuffer".getBytes(StandardCharsets.US_ASCII));
            resp.resetBuffer();
            os.write("after-resetBuffer".getBytes(StandardCharsets.US_ASCII));
        }
    }

    public static class TrailerSupplierServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setTrailerFields(() -> Map.of("X-Checksum", "abc"));
            Supplier<Map<String, String>> supplier = resp.getTrailerFields();
            resp.getWriter().write(supplier == null ? "null" : "supplier=" + supplier.get().get("X-Checksum"));
        }
    }

    public static class TrailerHttp10Servlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String result;
            try {
                resp.setTrailerFields(() -> Map.of("X-Test", "1"));
                result = "NO_ISE";
            } catch (IllegalStateException e) {
                result = "GotISE(" + req.getProtocol() + ")";
            }
            resp.getWriter().write(result);
        }
    }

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

    private void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("localeAfter", LocaleAfterWriterServlet.class).addMapping("/locale-after");
                    ctx.addServlet("localeBefore", LocaleBeforeWriterServlet.class).addMapping("/locale-before");
                    ctx.addServlet("resetStream", ResetStreamServlet.class).addMapping("/reset-stream");
                    ctx.addServlet("resetWriter", ResetThenWriterServlet.class).addMapping("/reset-writer");
                    ctx.addServlet("resetBuffer", ResetBufferServlet.class).addMapping("/reset-buffer");
                    ctx.addServlet("trailer", TrailerSupplierServlet.class).addMapping("/trailer");
                    ctx.addServlet("trailer10", TrailerHttp10Servlet.class).addMapping("/trailer10");
                }).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String text(HttpResponse<byte[]> r) {
        return new String(r.body(), StandardCharsets.ISO_8859_1);
    }

    private static String header(HttpResponse<byte[]> r, String name) {
        return r.headers().firstValue(name).orElse("");
    }

    @Test
    void setLocaleAfterGetWriterUpdatesLocaleAndContentLanguage() throws Exception {
        start();
        HttpResponse<byte[]> r = get("/locale-after");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(header(r, "content-language")).isEqualTo("en-US");
        // getWriter() 后再 setLocale 不得改变已固定的字符集。
        assertThat(header(r, "content-type")).contains("text/plain").containsIgnoringCase("charset=ISO-8859-1");
        assertThat(text(r)).isEqualTo("locale=en_US;lang=en-US;enc=ISO-8859-1");
    }

    @Test
    void setLocaleBeforeGetWriterSetsContentLanguageAndCharset() throws Exception {
        start();
        HttpResponse<byte[]> r = get("/locale-before");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(header(r, "content-language")).isEqualTo("ja");
        assertThat(header(r, "content-type")).containsIgnoringCase("charset=Shift_JIS");
        assertThat(text(r)).isEqualTo("locale=ja;enc=Shift_JIS");
    }

    @Test
    void resetKeepsPreviouslyObtainedOutputStreamUsableAndClearsHeaders() throws Exception {
        start();
        HttpResponse<byte[]> r = get("/reset-stream");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(text(r)).contains("YesPlease").contains("Test PASSED");
        assertThat(text(r)).doesNotContain("BigNoNo").doesNotContain("Test FAILED");
        assertThat(header(r, "content-type")).doesNotContain("application/java-archive");
        assertThat(header(r, "content-language")).isEmpty();
    }

    @Test
    void resetAllowsSwitchingFromStreamToWriterAndResetsLocale() throws Exception {
        start();
        HttpResponse<byte[]> r = get("/reset-writer");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(text(r)).isEqualTo("writer-after-reset;defaultLocale=true");
        assertThat(text(r)).doesNotContain("old");
    }

    @Test
    void resetBufferDiscardsBufferedBytesButKeepsStreamAndContentType() throws Exception {
        start();
        HttpResponse<byte[]> r = get("/reset-buffer");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(text(r)).isEqualTo("after-resetBuffer");
        assertThat(header(r, "content-type")).startsWith("text/html");
    }

    @Test
    void getTrailerFieldsReturnsSupplierAfterSetTrailerFields() throws Exception {
        start();
        String raw = rawExchange("GET /trailer HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n");
        assertThat(raw).contains("200 OK").contains("supplier=abc");
        assertThat(raw).containsIgnoringCase("x-checksum: abc");
    }

    @Test
    void setTrailerFieldsThrowsIllegalStateExceptionOnHttp10() throws Exception {
        start();
        String raw = rawExchange("GET /trailer10 HTTP/1.0\r\nHost: t\r\nConnection: close\r\n\r\n");
        assertThat(raw).contains("200 OK").contains("GotISE(HTTP/1.0)");
    }

    private String rawExchange(String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) >= 0) {
                buf.write(chunk, 0, n);
            }
            return buf.toString(StandardCharsets.ISO_8859_1);
        }
    }
}
