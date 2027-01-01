package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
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
 * R4（2026-12-27）：HTTP/1.1 应用层流式响应 + chunked 非 multipart 流式请求体（ReadListener）。
 *
 * <p>覆盖：{@code flushBuffer()} 在 Servlet 返回前把已缓冲字节送到客户端（chunked 与已声明
 * Content-Length 两种定界）；流式响应 trailer；chunked 请求体按数据就绪分批回调
 * {@code ReadListener.onDataAvailable()}。</p>
 */
class R4ServletStreamingIntegrationTest {

    @TempDir
    java.nio.file.Path tempDir;

    private OwcServer server;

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

    /** flushBuffer 后 sleep 再写剩余内容；无 Content-Length → chunked 增量发送。 */
    public static class FlushTimingServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("first-chunk\n");
            resp.flushBuffer();
            sleepQuietly(1800);
            resp.getWriter().write("second-chunk\n");
        }
    }

    /** 声明 Content-Length 后分两次 flush：定长流式（不 chunked、长度原样保留）。 */
    public static class FixedLengthStreamingServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            byte[] all = "first|second".getBytes(StandardCharsets.UTF_8);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.setContentLength(all.length);
            resp.getOutputStream().write("first".getBytes(StandardCharsets.UTF_8));
            resp.getOutputStream().flush();
            sleepQuietly(900);
            resp.getOutputStream().write("|second".getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 流式响应 + trailer：首块后继续写，终止 chunk 携带 trailer 字段。 */
    public static class TrailerStreamingServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.setTrailerFields(() -> Map.of("X-Stream-Trail", "yes"));
            resp.getOutputStream().write("part1".getBytes(StandardCharsets.UTF_8));
            resp.getOutputStream().flush();
            resp.getOutputStream().write("part2".getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * SR4-04：首块响应头含非法字符 → {@code flushBuffer()} 的流式首帧序列化失败（500 回退）；之后继续写/flush
     * 不得再经泵写出任何流式字节（失败标记粘性）。
     */
    public static class InvalidStreamingHeaderServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.setHeader("X-Bad", "a\r\nb");
            resp.getOutputStream().write("LEAK-BODY".getBytes(StandardCharsets.UTF_8));
            try {
                resp.flushBuffer();
            } catch (RuntimeException expected) {
                // 首块序列化失败：进入 500 回退路径
            }
            // 失败后应用仍继续写/flush：必须被丢弃，不能再与 500 写回交错。
            resp.getOutputStream().write("AFTER-FAIL".getBytes(StandardCharsets.UTF_8));
            try {
                resp.flushBuffer();
            } catch (RuntimeException ignored) {
                // 仍为失败状态
            }
        }
    }

    /** chunked 非 multipart 请求体：ReadListener 按数据就绪分批回调。 */
    public static class ChunkedReadListenerServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            AsyncContext ac = req.startAsync();
            ServletInputStream in = req.getInputStream();
            ServletOutputStream out = resp.getOutputStream();
            in.setReadListener(new ReadListener() {
                @Override
                public void onDataAvailable() {
                    try {
                        out.print("[D:");
                        byte[] b = new byte[1024];
                        int n;
                        while (in.isReady() && (n = in.read(b)) != -1) {
                            out.print(new String(b, 0, n, StandardCharsets.UTF_8));
                        }
                        out.print("]");
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }

                @Override
                public void onAllDataRead() {
                    try {
                        out.print("[E]");
                    } catch (IOException ignored) {
                        // ignore
                    } finally {
                        ac.complete();
                    }
                }

                @Override
                public void onError(Throwable t) {
                    ac.complete();
                }
            });
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("flush", FlushTimingServlet.class).addMapping("/flush");
                    ctx.addServlet("fixed", FixedLengthStreamingServlet.class).addMapping("/fixed");
                    ctx.addServlet("trailer", TrailerStreamingServlet.class).addMapping("/trailer");
                    ctx.addServlet("badstream", InvalidStreamingHeaderServlet.class).addMapping("/badstream");
                    jakarta.servlet.ServletRegistration.Dynamic rl =
                            ctx.addServlet("rl", ChunkedReadListenerServlet.class);
                    rl.addMapping("/readlistener");
                    rl.setAsyncSupported(true);
                })
                .start();
    }

    /** 逐字节读取直至出现 needle；返回读到的全部原始字节（可能超出 needle）。 */
    private static byte[] readUntil(InputStream in, String needle, long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (System.currentTimeMillis() < deadline) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            buf.write(b);
            if ((char) b == needle.charAt(state)) {
                state++;
                if (state == needle.length()) {
                    return buf.toByteArray();
                }
            } else {
                state = ((char) b == needle.charAt(0)) ? 1 : 0;
            }
        }
        return buf.toByteArray();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) >= 0) {
            buf.write(b, 0, n);
        }
        return buf.toByteArray();
    }

    private static String rawGet(int port, String path) throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(10_000);
            OutputStream out = s.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return new String(readAll(s.getInputStream()), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void flushBufferSendsBufferedBytesBeforeServletReturns() throws Exception {
        start();
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(8_000);
            long t0 = System.currentTimeMillis();
            OutputStream out = s.getOutputStream();
            out.write(("GET /flush HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = s.getInputStream();
            byte[] headAndFirst = readUntil(in, "first-chunk", 5_000);
            long firstAt = System.currentTimeMillis() - t0;
            String headText = new String(headAndFirst, StandardCharsets.ISO_8859_1);
            assertThat(headText).as("chunked 定界").contains("Transfer-Encoding: chunked");
            assertThat(firstAt).as("flushBuffer 后、Servlet 返回前首块即到达客户端（不整包缓冲）")
                    .isLessThan(1200L);
            String rest = new String(readAll(in), StandardCharsets.ISO_8859_1);
            assertThat(headText + rest).contains("second-chunk");
        }
    }

    @Test
    void fixedLengthStreamingKeepsDeclaredContentLengthAndFlushesIncrementally() throws Exception {
        start();
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(8_000);
            long t0 = System.currentTimeMillis();
            OutputStream out = s.getOutputStream();
            out.write(("GET /fixed HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = s.getInputStream();
            byte[] upToFirst = readUntil(in, "first", 5_000);
            long firstAt = System.currentTimeMillis() - t0;
            String text = new String(upToFirst, StandardCharsets.ISO_8859_1);
            assertThat(text).as("定长流式：保留应用声明的 Content-Length").contains("Content-Length: 12");
            assertThat(text).as("定长流式不使用 chunked").doesNotContain("Transfer-Encoding");
            assertThat(firstAt).as("定长流式同样在 flush 后立即发出首块").isLessThan(600L);
            String rest = new String(readAll(in), StandardCharsets.ISO_8859_1);
            assertThat(new String(upToFirst, StandardCharsets.ISO_8859_1) + rest).contains("|second");
        }
    }

    @Test
    void streamingResponseWithTrailersUsesChunkedAndSendsTrailersOnLastChunk() throws Exception {
        start();
        String raw = rawGet(server.port(), "/trailer");
        assertThat(raw).contains("Transfer-Encoding: chunked").contains("X-Stream-Trail: yes");
        int bodyStart = raw.indexOf("\r\n\r\n") + 4;
        String body = raw.substring(bodyStart);
        // 终止块 0\r\nX-Stream-Trail: yes\r\n\r\n 之前为消息体 chunk(s)
        assertThat(body).contains("0\r\nX-Stream-Trail: yes\r\n\r\n");
        assertThat(body).endsWith("0\r\nX-Stream-Trail: yes\r\n\r\n");
    }

    @Test
    void invalidStreamingResponseHeaderFallsBackTo500WithoutStreamBytesLeaking() throws Exception {
        start();
        String raw = rawGet(server.port(), "/badstream");
        assertThat(raw).as("serialization failure before any byte must fall back to a single 500 response")
                .startsWith("HTTP/1.1 500 ");
        assertThat(raw).as("first-block failure must never emit the 200 streaming headers or chunked body")
                .doesNotContain("200 OK", "LEAK-BODY", "AFTER-FAIL", "Transfer-Encoding: chunked");
        assertThat(raw.split("HTTP/1.1 ", -1).length - 1)
                .as("exactly one response status line (no interleaved/second response)").isEqualTo(1);
        assertThat(raw).contains("Connection: close");
    }

    @Test
    void chunkedRequestBodyReadListenerFiresPerArrivingBatch() throws Exception {
        start();
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(10_000);
            OutputStream out = s.getOutputStream();
            out.write(("POST /readlistener HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            // 第一批 chunk
            out.write("5\r\nHello\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            sleepQuietly(500);
            // 第二批 chunk + 终止块
            out.write("5\r\nWorld\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String raw = new String(readAll(s.getInputStream()), StandardCharsets.ISO_8859_1);
            int idx = raw.indexOf("\r\n\r\n");
            assertThat(idx).isGreaterThan(0);
            String body = raw.substring(idx + 4);
            assertThat(body).as("ReadListener 必须按到达批次回调 onDataAvailable，而非整包一次回调")
                    .isEqualTo("[D:Hello][D:World][E]");
        }
    }
}
