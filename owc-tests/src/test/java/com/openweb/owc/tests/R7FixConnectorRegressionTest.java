package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpUpgradeHandler;
import jakarta.servlet.http.WebConnection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.DefaultServlet;

/**
 * R7 回归（r7-fix-connector）：
 *  - R7-CONN-01：S-06 出站上限不得误杀单条合法大消息/快速突发（默认 4 MiB 下 5 MiB 单次写、8×512 KiB 完整送达）；
 *  - R7-CONN-02：UpgradeWebConnection 入站溢出 = 失败态（onError，不触发 onAllDataRead；destroy 在 onError 返回之后）；
 *  - R7-SERVLET-04：DefaultServlet 文件名 NFC/NFD 等价（大小写仍敏感，/Admin 404）；
 *  - R7-CONT-02：静态 error-page 保留 500/404 状态（不得被 DefaultServlet 的 200 覆盖）；
 *  - R7-SERVLET-03：真实路径点段（symlink → .env）404，.well-known 例外仍可访问。
 */
class R7FixConnectorRegressionTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    @AfterEach
    void tearDown() throws Exception {
        System.clearProperty("owc.upgrade.maxInboundBytes");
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

    private void start(java.util.function.Consumer<com.openweb.owc.servlet.ApplicationContextImpl> app,
                       java.util.function.Consumer<StandardContext> std) throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir).port(0);
        builder.webapp(app);
        if (std != null) {
            builder.context(std);
        }
        server = builder.start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static void await(java.util.function.BooleanSupplier cond, long timeoutMs, String what)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(cond.getAsBoolean()).as("timed out waiting for " + what).isTrue();
    }

    // ==================================================================
    // R7-CONN-01：单条大消息 / 快速突发不误杀（默认 4 MiB 上限）
    // ==================================================================

    public static final class BigWriteHandler implements HttpUpgradeHandler {
        static final AtomicInteger ERRORS = new AtomicInteger();
        static final AtomicReference<String> ERROR = new AtomicReference<>();
        static volatile int MODE = 0; // 0 = single 5 MiB; 1 = 8 x 512 KiB

        @Override
        public void init(WebConnection connection) {
            try {
                OutputStream out = connection.getOutputStream();
                if (MODE == 0) {
                    byte[] big = new byte[5 * 1024 * 1024];
                    for (int i = 0; i < big.length; i++) {
                        big[i] = (byte) (i & 0x7f);
                    }
                    out.write(big);
                } else {
                    for (int i = 0; i < 8; i++) {
                        byte[] chunk = new byte[512 * 1024];
                        for (int j = 0; j < chunk.length; j++) {
                            chunk[j] = (byte) ((i + j) & 0x7f);
                        }
                        out.write(chunk);
                    }
                }
                out.flush();
            } catch (Throwable t) {
                ERROR.set(t.toString());
                ERRORS.incrementAndGet();
            }
        }

        @Override
        public void destroy() {
        }
    }

    public static class BigWriteServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            BigWriteHandler.MODE = "burst".equals(req.getParameter("mode")) ? 1 : 0;
            req.upgrade(BigWriteHandler.class);
        }
    }

    private static byte[] readN(Socket so, int n) throws IOException {
        byte[] out = new byte[n];
        InputStream in = so.getInputStream();
        int off = 0;
        while (off < n) {
            int r = in.read(out, off, n - off);
            if (r < 0) {
                break;
            }
            off += r;
        }
        return off == n ? out : java.util.Arrays.copyOf(out, off);
    }

    @Test
    void singleFiveMiBSendIsDeliveredUnderDefaultFourMiBLimit() throws Exception {
        BigWriteHandler.ERRORS.set(0);
        BigWriteHandler.ERROR.set(null);
        start(ctx -> ctx.addServlet("big", BigWriteServlet.class).addMapping("/bigwrite"), null);
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(15000);
            so.getOutputStream().write("GET /bigwrite HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            byte[] got = readN(so, 5 * 1024 * 1024);
            assertThat(BigWriteHandler.ERRORS.get()).as("handler error: " + BigWriteHandler.ERROR.get()).isZero();
            assertThat(got.length).as("5 MiB single write must arrive completely under default 4 MiB limit")
                    .isEqualTo(5 * 1024 * 1024);
            assertThat(got[0]).isEqualTo((byte) 0);
            assertThat(got[100]).isEqualTo((byte) 100);
            assertThat(got[got.length - 1]).isEqualTo((byte) ((got.length - 1) & 0x7f));
        }
    }

    @Test
    void fastBurstOfEight512KiBChunksIsDelivered() throws Exception {
        BigWriteHandler.ERRORS.set(0);
        BigWriteHandler.ERROR.set(null);
        start(ctx -> ctx.addServlet("big", BigWriteServlet.class).addMapping("/bigwrite"), null);
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(15000);
            so.getOutputStream().write("GET /bigwrite?mode=burst HTTP/1.1\r\nHost: h\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            byte[] got = readN(so, 4 * 1024 * 1024);
            assertThat(BigWriteHandler.ERRORS.get()).as("handler error: " + BigWriteHandler.ERROR.get()).isZero();
            assertThat(got.length).as("8 x 512 KiB burst must arrive completely").isEqualTo(4 * 1024 * 1024);
        }
    }

    // ==================================================================
    // R7-CONN-02：入站溢出 → onError（不误报 onAllDataRead，destroy 晚于 onError 返回）
    // ==================================================================

    public static final class SlowListenerHandler implements HttpUpgradeHandler {
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();
        static volatile AsyncContext ASYNC;

        @Override
        public void init(WebConnection connection) {
            try {
                ServletInputStream in = connection.getInputStream();
                in.setReadListener(new ReadListener() {
                    @Override
                    public void onDataAvailable() {
                        EVENTS.add("data");
                        try {
                            Thread.sleep(250); // 故意慢：溢出发生在本回调执行期间
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }

                    @Override
                    public void onAllDataRead() {
                        EVENTS.add("all");
                        if (ASYNC != null) {
                            ASYNC.complete();
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                        EVENTS.add("error:" + t.getClass().getSimpleName());
                        try {
                            Thread.sleep(150);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        EVENTS.add("error-end");
                        if (ASYNC != null) {
                            ASYNC.complete();
                        }
                    }
                });
            } catch (IOException e) {
                EVENTS.add("init-io:" + e);
            }
        }

        @Override
        public void destroy() {
            EVENTS.add("destroy");
        }
    }

    public static class SlowListenerServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            AsyncContext ac = req.startAsync();
            ac.setTimeout(0);
            SlowListenerHandler.ASYNC = ac;
            req.upgrade(SlowListenerHandler.class);
        }
    }

    @Test
    void inboundOverflowDuringReadListenerCallbackFiresOnErrorNotOnAllDataRead() throws Exception {
        System.setProperty("owc.upgrade.maxInboundBytes", Integer.toString(64 * 1024));
        SlowListenerHandler.EVENTS.clear();
        SlowListenerHandler.ASYNC = null;
        start(ctx -> {
            ServletRegistration.Dynamic slow = ctx.addServlet("slow", SlowListenerServlet.class);
            slow.addMapping("/r7slow");
            slow.setAsyncSupported(true);
        }, null);
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(8000);
            so.getOutputStream().write("GET /r7slow HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            // 先发一小段触发首个 onDataAvailable（回调故意 sleep 250ms）；再加大量直到超过 64 KiB 入站上限。
            so.getOutputStream().write(new byte[1024]);
            so.getOutputStream().flush();
            await(() -> SlowListenerHandler.EVENTS.contains("data"), 4000, "first onDataAvailable callback");
            byte[] chunk = new byte[16 * 1024];
            try {
                for (int i = 0; i < 32; i++) { // 512 KiB >> 64 KiB 上限
                    so.getOutputStream().write(chunk);
                    so.getOutputStream().flush();
                }
            } catch (IOException ignored) {
                // 服务端可能已关闭
            }
            await(() -> SlowListenerHandler.EVENTS.contains("destroy"), 5000,
                    "extract events=" + SlowListenerHandler.EVENTS);
        }
        List<String> events = List.copyOf(SlowListenerHandler.EVENTS);
        assertThat(events).as("events=" + events).noneMatch(e -> e.equals("all"));
        assertThat(events).as("events=" + events).anyMatch(e -> e.startsWith("error:"));
        int errorEnd = events.indexOf("error-end");
        int destroy = events.indexOf("destroy");
        assertThat(errorEnd).as("onError must run (events=" + events + ")").isGreaterThanOrEqualTo(0);
        assertThat(destroy).as("destroy must come after onError returned (events=" + events + ")")
                .isGreaterThan(errorEnd);
    }

    // ==================================================================
    // R7-SERVLET-04：NFC/NFD 等价（大小写仍敏感）；R7-SERVLET-03：真实路径点段拒绝
    // ==================================================================

    @Test
    void staticFileNamesMatchAcrossNfcAndNfdWhileCaseRemainsSensitive() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot.resolve("admin"));
        Files.createDirectories(docroot.resolve(".well-known").resolve("acme-challenge"));
        // NFD 存储：cafe + combining acute
        Files.writeString(docroot.resolve("cafe\u0301.txt"), "nfd-file-ok", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve("admin").resolve("secret.txt"), "admin-ok", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve(".well-known").resolve("acme-challenge").resolve("token"),
                "well-known-ok", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve(".env"), "SECRET=1", StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(docroot.resolve("alias.txt"), Path.of(".env"));
        } catch (IOException | UnsupportedOperationException ignored) {
            // 平台不支持符号链接则跳过后面的 symlink 断言
        }
        start(ctx -> ctx.addServlet("static", new DefaultServlet(docroot)).addMapping("/*"), null);

        // NFC 请求（caf%C3%A9.txt）命中 NFD 存储的文件
        HttpResponse<byte[]> nfc = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/caf%C3%A9.txt"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(nfc.statusCode()).as("NFC request for NFD-stored file").isEqualTo(200);
        assertThat(new String(nfc.body(), StandardCharsets.UTF_8)).isEqualTo("nfd-file-ok");

        // NFD 请求（cafe%CC%81.txt）同样可访问
        HttpResponse<byte[]> nfd = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/cafe%CC%81.txt"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(nfd.statusCode()).as("NFD request for NFD-stored file").isEqualTo(200);

        // B1 保持：/Admin 大小写变体仍 404；正确大小写 200
        HttpResponse<byte[]> wrongCase = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/Admin/secret.txt"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(wrongCase.statusCode()).as("/Admin must stay 404 (case-sensitive)").isEqualTo(404);
        HttpResponse<byte[]> rightCase = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/admin/secret.txt"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(rightCase.statusCode()).isEqualTo(200);

        // R7-SERVLET-03：symlink → .env 的真实路径点段被拒（404）；.well-known 例外仍可访问
        if (Files.isSymbolicLink(docroot.resolve("alias.txt"))) {
            HttpResponse<byte[]> alias = http.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/alias.txt"))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(alias.statusCode()).as("symlink to .env must be rejected").isEqualTo(404);
        }
        HttpResponse<byte[]> wellKnown = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/.well-known/acme-challenge/token"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(wellKnown.statusCode()).as(".well-known exception must stay accessible").isEqualTo(200);
    }

    // ==================================================================
    // R7-CONT-02：静态 error-page 保留 500/404 状态
    // ==================================================================

    public static class BoomServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            throw new RuntimeException("r7-boom");
        }
    }

    @Test
    void staticErrorPagesKeepOriginalErrorStatus() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        Files.writeString(docroot.resolve("err.html"), "CUSTOM-500-PAGE", StandardCharsets.UTF_8);
        Files.writeString(docroot.resolve("notfound.html"), "CUSTOM-404-PAGE", StandardCharsets.UTF_8);
        start(ctx -> {
            ctx.addServlet("boom", BoomServlet.class).addMapping("/boom");
            ctx.addServlet("static", new DefaultServlet(docroot)).addMapping("/*");
        }, std -> std.addErrorPage(500, "/err.html").addErrorPage(404, "/notfound.html"));

        HttpResponse<byte[]> boom = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/boom"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(boom.statusCode()).as("exception → static error page must keep 500").isEqualTo(500);
        assertThat(new String(boom.body(), StandardCharsets.UTF_8)).contains("CUSTOM-500-PAGE");

        HttpResponse<byte[]> missing = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/does-not-exist"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(missing.statusCode()).as("404 → static error page must keep 404").isEqualTo(404);
        assertThat(new String(missing.body(), StandardCharsets.UTF_8)).contains("CUSTOM-404-PAGE");
    }
}
