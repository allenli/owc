package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;

/**
 * HTTP/2 应用层流式响应端到端测试（2026-12-26）：
 * {@code ServletOutputStream.flush()} / {@code PrintWriter.flush()} / {@code response.flushBuffer()} /
 * 缓冲写满 → 首次先发 HEADERS，之后增量 DATA（客户端在响应完成前即可读到首块）；
 * 多块有序、Content-Length 已知、小流控窗口、gzip、Filter 包装回退整包、HTTP/1.1 不变。
 */
class Http2StreamingIntegrationTest {

    /**
     * 首块到达期限（R9-TEST-08）：这些用例的 servlet 每段 sleep 500ms（总耗时约 1000ms），
     * 原阈值 500ms 与"首块先于响应完成到达"的语义绑得太紧；放宽到 800ms 仍早于完成（约 1000ms），
     * 保留流式语义检查，同时给共享 CI runner 留余量。
     */
    private static final long FIRST_CHUNK_DEADLINE_MS = 800L;

    @TempDir
    Path tempDir;

    private OwcServer server;

    // ------------------------------------------------------------------
    // 测试 servlet
    // ------------------------------------------------------------------

    public static class H2StreamServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String mode = req.getParameter("mode");
            if (mode == null) {
                mode = "stream";
            }
            long sleepMs = longParam(req, "sleep", 400);
            switch (mode) {
                case "stream" -> {
                    resp.setContentType("text/plain;charset=UTF-8");
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("first;".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    sleep(sleepMs);
                    out.write("second;".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    sleep(sleepMs);
                    out.write("third".getBytes(StandardCharsets.UTF_8));
                }
                case "writer" -> {
                    resp.setContentType("text/plain;charset=UTF-8");
                    PrintWriter w = resp.getWriter();
                    w.write("w-first;");
                    w.flush();
                    sleep(sleepMs);
                    w.write("w-second;");
                    w.flush();
                    sleep(sleepMs);
                    w.print("w-third");
                }
                case "flushbuffer" -> {
                    resp.setContentType("text/plain;charset=UTF-8");
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("fb-first;".getBytes(StandardCharsets.UTF_8));
                    resp.flushBuffer();
                    sleep(sleepMs);
                    out.write("fb-second".getBytes(StandardCharsets.UTF_8));
                }
                case "cl" -> {
                    String total = "first;second;third";
                    resp.setContentType("text/plain;charset=UTF-8");
                    resp.setContentLengthLong(total.length());
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("first;".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    sleep(sleepMs);
                    out.write("second;third".getBytes(StandardCharsets.UTF_8));
                }
                case "big" -> {
                    int n = intParam(req, "n", 70_000);
                    byte[] data = pattern(n);
                    resp.setContentType("application/octet-stream");
                    resp.setContentLengthLong(n);
                    ServletOutputStream out = resp.getOutputStream();
                    int half = n / 2;
                    out.write(data, 0, half);
                    out.flush();
                    sleep(sleepMs);
                    out.write(data, half, n - half);
                }
                case "auto" -> {
                    // 不显式 flush：写入量超过默认 8 KiB 缓冲时应自动增量提交
                    int n = intParam(req, "n", 30_000);
                    resp.setContentType("application/octet-stream");
                    resp.setContentLengthLong(n + 1000);
                    ServletOutputStream out = resp.getOutputStream();
                    out.write(pattern(n));
                    sleep(sleepMs);
                    out.write(pattern(1000));
                }
                case "chunks" -> {
                    int n = intParam(req, "n", 100_000);
                    int chunk = intParam(req, "chunk", 5000);
                    byte[] data = pattern(n);
                    resp.setContentType("application/octet-stream");
                    resp.setContentLengthLong(n);
                    ServletOutputStream out = resp.getOutputStream();
                    for (int off = 0; off < n; off += chunk) {
                        int len = Math.min(chunk, n - off);
                        out.write(data, off, len);
                        out.flush();
                        sleep(5);
                    }
                }
                case "error" -> resp.sendError(404, "stream-error");
                default -> resp.sendError(400, "unknown mode");
            }
        }

        private static void sleep(long ms) {
            if (ms <= 0) {
                return;
            }
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static int intParam(HttpServletRequest req, String name, int def) {
            String v = req.getParameter(name);
            if (v == null) {
                return def;
            }
            try {
                return Integer.parseInt(v);
            } catch (NumberFormatException e) {
                return def;
            }
        }

        private static long longParam(HttpServletRequest req, String name, long def) {
            String v = req.getParameter(name);
            if (v == null) {
                return def;
            }
            try {
                return Long.parseLong(v);
            } catch (NumberFormatException e) {
                return def;
            }
        }
    }

    static byte[] pattern(int n) {
        byte[] data = new byte[n];
        for (int i = 0; i < n; i++) {
            data[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        return data;
    }

    /** 模拟应用 GZipFilter / 业务 Filter：包装响应并整包缓冲，最后一次性写回真实响应（不暴露内层 flush）。 */
    public static class BufferingFilter implements Filter {
        @Override
        public void init(FilterConfig filterConfig) {
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            HttpServletRequest req = (HttpServletRequest) request;
            HttpServletResponse resp = (HttpServletResponse) response;
            if (!"1".equals(req.getHeader("X-Wrap-Filter"))) {
                chain.doFilter(request, response);
                return;
            }
            BufferingWrapper wrapper = new BufferingWrapper(resp);
            chain.doFilter(request, wrapper);
            byte[] captured = wrapper.captured();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.setContentLength(captured.length);
            resp.getOutputStream().write(captured);
        }
    }

    /** 类似 GZipFilter 的响应包装器：写自己的缓冲，flushBuffer/flush 不转发给真实响应。 */
    public static class BufferingWrapper extends HttpServletResponseWrapper {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private PrintWriter writer;
        private ServletOutputStream stream;

        public BufferingWrapper(HttpServletResponse response) {
            super(response);
        }

        @Override
        public PrintWriter getWriter() {
            if (writer == null) {
                writer = new PrintWriter(new OutputStreamWriter(buffer, StandardCharsets.UTF_8), true);
            }
            return writer;
        }

        @Override
        public ServletOutputStream getOutputStream() {
            if (stream == null) {
                stream = new ServletOutputStream() {
                    @Override
                    public void write(int b) {
                        buffer.write(b);
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(jakarta.servlet.WriteListener writeListener) {
                    }
                };
            }
            return stream;
        }

        @Override
        public void flushBuffer() {
            if (writer != null) {
                writer.flush();
            }
        }

        byte[] captured() {
            if (writer != null) {
                writer.flush();
            }
            return buffer.toByteArray();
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

    // ------------------------------------------------------------------
    // 启动
    // ------------------------------------------------------------------

    private void startPlain() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("h2stream", H2StreamServlet.class).addMapping("/h2/stream");
                    var wrap = ctx.addFilter("bufferFilter", BufferingFilter.class);
                    wrap.addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, "/*");
                })
                .start();
    }

    private void startStaticDeploy(Path appBase) throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
    }

    private void awaitStaticReady(String path) throws Exception {
        HttpClient probe = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> r = probe.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                                .timeout(Duration.ofSeconds(2)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() != 404) {
                    return;
                }
            } catch (IOException ignored) {
                // 启动/部署中
            }
            Thread.sleep(100);
        }
        throw new AssertionError("static app not deployed in time: " + path);
    }

    // ------------------------------------------------------------------
    // 应用层 flush 增量输出
    // ------------------------------------------------------------------

    @Test
    void h2OutputStreamFlushDeliversFirstChunkBeforeResponseCompletes() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.nanoTime();
            client.sendGet(1, "/h2/stream?mode=stream&sleep=500");
            H2TestClient.Response first = client.awaitBody(1, 6, 3_000);
            long firstChunkMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(first).isNotNull();
            assertThat(first.status).isEqualTo(200);
            assertThat(first.bodyText()).isEqualTo("first;");
            assertThat(first.endStream).as("首块 DATA 到达时响应尚未结束（后续还有两段，各 sleep 500ms）").isFalse();
            assertThat(firstChunkMs).as("首块应在 servlet 完成前到达（总耗时约 1000ms）").isLessThan(FIRST_CHUNK_DEADLINE_MS);

            H2TestClient.Response full = client.awaitEnd(1, 5_000);
            assertThat(full).isNotNull();
            assertThat(full.endStream).isTrue();
            assertThat(full.bodyText()).isEqualTo("first;second;third");
            assertThat(full.dataFrames).as("三次 flush/收尾各自成为 DATA 帧").isGreaterThanOrEqualTo(3);
            assertThat(full.header("content-length")).as("流式模式未声明 Content-Length → 不带该头（h2 以 END_STREAM 定界）").isNull();
        }
    }

    @Test
    void h2WriterFlushDeliversIncrementally() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.nanoTime();
            client.sendGet(1, "/h2/stream?mode=writer&sleep=500");
            H2TestClient.Response first = client.awaitBody(1, 8, 3_000);
            long firstChunkMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(first).isNotNull();
            assertThat(first.status).isEqualTo(200);
            assertThat(first.bodyText()).isEqualTo("w-first;");
            assertThat(first.endStream).isFalse();
            assertThat(firstChunkMs).isLessThan(FIRST_CHUNK_DEADLINE_MS);

            H2TestClient.Response full = client.awaitEnd(1, 5_000);
            assertThat(full.bodyText()).isEqualTo("w-first;w-second;w-third");
            assertThat(full.endStream).isTrue();
        }
    }

    @Test
    void h2FlushBufferDeliversIncrementally() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.nanoTime();
            client.sendGet(1, "/h2/stream?mode=flushbuffer&sleep=500");
            H2TestClient.Response first = client.awaitBody(1, 9, 3_000);
            long firstChunkMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(first).isNotNull();
            assertThat(first.status).isEqualTo(200);
            assertThat(first.bodyText()).isEqualTo("fb-first;");
            assertThat(first.endStream).isFalse();
            assertThat(firstChunkMs).isLessThan(FIRST_CHUNK_DEADLINE_MS);

            H2TestClient.Response full = client.awaitEnd(1, 5_000);
            assertThat(full.bodyText()).isEqualTo("fb-first;fb-second");
            assertThat(full.endStream).isTrue();
        }
    }

    @Test
    void h2BufferFullAutoStreamsWithoutExplicitFlush() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.nanoTime();
            client.sendGet(1, "/h2/stream?mode=auto&n=30000&sleep=500");
            H2TestClient.Response first = client.awaitBody(1, 30_000, 3_000);
            long firstChunkMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(first).isNotNull();
            assertThat(first.status).isEqualTo(200);
            assertThat(first.body.size()).isEqualTo(30_000);
            assertThat(first.endStream).as("写入 30 KiB（>8 KiB 缓冲）应自动增量提交，此时剩余 1 KiB 尚未写").isFalse();
            assertThat(firstChunkMs).isLessThan(FIRST_CHUNK_DEADLINE_MS);
            assertThat(first.header("content-length")).isEqualTo("31000");

            H2TestClient.Response full = client.awaitEnd(1, 5_000);
            assertThat(full.body.size()).isEqualTo(31_000);
            byte[] expected = new byte[31_000];
            System.arraycopy(pattern(30_000), 0, expected, 0, 30_000);
            System.arraycopy(pattern(1000), 0, expected, 30_000, 1000);
            assertThat(full.body.toByteArray()).isEqualTo(expected);
        }
    }

    @Test
    void h2KnownContentLengthStreamsIncrementallyWithFixedLength() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.nanoTime();
            client.sendGet(1, "/h2/stream?mode=cl&sleep=500");
            H2TestClient.Response first = client.awaitBody(1, 6, 3_000);
            long firstChunkMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(first).isNotNull();
            assertThat(first.status).isEqualTo(200);
            assertThat(first.header("content-length")).isEqualTo("18");
            assertThat(first.bodyText()).isEqualTo("first;");
            assertThat(first.endStream).isFalse();
            assertThat(firstChunkMs).isLessThan(FIRST_CHUNK_DEADLINE_MS);

            H2TestClient.Response full = client.awaitEnd(1, 5_000);
            assertThat(full.bodyText()).isEqualTo("first;second;third");
            assertThat(full.endStream).isTrue();
            assertThat(full.header("content-length")).isEqualTo("18");
        }
    }

    @Test
    void h2MultiChunkStreamingIsCompleteAndOrdered() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/stream?mode=chunks&n=100000&chunk=5000");
            H2TestClient.Response full = client.await(1);
            assertThat(full.status).isEqualTo(200);
            assertThat(full.endStream).isTrue();
            assertThat(full.body.size()).isEqualTo(100_000);
            assertThat(full.body.toByteArray()).isEqualTo(pattern(100_000));
            assertThat(full.header("content-length")).isEqualTo("100000");
            assertThat(full.dataFrames).as("100 KB 响应应跨多个 DATA 帧").isGreaterThan(1);
        }
    }

    @Test
    void h2StreamingWithSmallInitialWindowDoesNotDeadlockOrLoseBytes() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            // 客户端 SETTINGS_INITIAL_WINDOW_SIZE = 1024：流窗口远小于 150 KB 响应体
            client.connectPriorKnowledge(0x4, 1024);
            long t0 = System.nanoTime();
            client.sendGet(1, "/h2/stream?mode=big&n=150000&sleep=400");
            H2TestClient.Response first = client.awaitBody(1, 4096, 5_000);
            long firstChunkMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(first).isNotNull();
            assertThat(first.status).isEqualTo(200);
            assertThat(first.body.size()).isGreaterThanOrEqualTo(4096);
            assertThat(first.dataFrames).as("小窗口下每帧 ≤ 1024 字节，首块需多帧").isGreaterThan(1);
            assertThat(first.maxDataFrameLength).as("DATA 帧不得超过对端流窗口 1024").isLessThanOrEqualTo(1024);
            assertThat(first.endStream).isFalse();
            assertThat(firstChunkMs).as("小窗口下仍应在 servlet 睡眠期间先收到已 flush 的数据").isLessThan(2_000L);

            H2TestClient.Response full = client.awaitEnd(1, 15_000);
            assertThat(full.endStream).isTrue();
            assertThat(full.body.size()).as("小窗口 + WINDOW_UPDATE 后完整收到 150 KB（不丢字节/不死锁）").isEqualTo(150_000);
            assertThat(full.body.toByteArray()).isEqualTo(pattern(150_000));
            assertThat(full.header("content-length")).isEqualTo("150000");
        }
    }

    @Test
    void h2ErrorResponseIsStillSentAsWholeBuffer() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/stream?mode=error");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(404);
            assertThat(r.bodyText()).isEqualTo("stream-error");
            assertThat(r.endStream).isTrue();
            assertThat(r.header("content-length")).isEqualTo("12");
        }
    }

    // ------------------------------------------------------------------
    // gzip / Filter 包装 / HTTP/1.1
    // ------------------------------------------------------------------

    @Test
    void h2StaticGzipResponseStillWorks() throws Exception {
        Path appBase = tempDir.resolve("deploy-apps-gzip");
        Path app = appBase.resolve("gzipapp");
        Files.createDirectories(app);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            sb.append("hello gzip streaming line ").append(i).append('\n');
        }
        byte[] content = sb.toString().getBytes(StandardCharsets.UTF_8);
        Files.write(app.resolve("hello.txt"), content);
        startStaticDeploy(appBase);
        awaitStaticReady("/gzipapp/hello.txt");

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/gzipapp/hello.txt", Map.of("accept-encoding", "gzip"));
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.header("content-encoding")).isEqualTo("gzip");
            assertThat(r.header("content-length")).isEqualTo(Integer.toString(r.body.size()));
            byte[] decompressed;
            try (GZIPInputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(r.body.toByteArray()))) {
                decompressed = in.readAllBytes();
            }
            assertThat(decompressed).isEqualTo(content);
        }
    }

    @Test
    void h2FilterBufferedResponseFallsBackToWholePacket() throws Exception {
        startPlain();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/stream?mode=stream&sleep=30", Map.of("x-wrap-filter", "1"));
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText()).isEqualTo("first;second;third");
            assertThat(r.endStream).isTrue();
            assertThat(r.header("content-length")).isEqualTo("18");
            assertThat(r.dataFrames).as("Filter 包装器整包缓冲后一次写回 → 整包单帧 DATA").isEqualTo(1);
        }
    }

    @Test
    void http11ResponseWithFlushStillBuffersWholeBody() throws Exception {
        startPlain();
        HttpClient h1 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> r = h1.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                                + "/h2/stream?mode=writer&sleep=20"))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
        assertThat(r.body()).isEqualTo("w-first;w-second;w-third");
    }
}
