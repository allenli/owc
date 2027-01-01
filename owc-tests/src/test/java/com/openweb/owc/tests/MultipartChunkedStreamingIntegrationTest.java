package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.Servlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.ServletRegistration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.MultipartProgressListener;
import com.openweb.owc.servlet.MultipartSettings;

import owctest.web.MultipartContentLengthProbeServlet;
import owctest.web.MultipartEchoServlet;
import owctest.web.MultipartRawBodyServlet;
import owctest.web.MultipartSpillServlet;
import owctest.web.ParameterProbeServlet;

/**
 * {@code Transfer-Encoding: chunked} multipart 真流式端到端测试（2026-12-26，OWC-DESIGN-012 §8.12）。
 *
 * <p>覆盖：chunked multipart 增量解码并流式喂入现有流式路径（body 未发完即派发/进度）；跨块 / 跨 part 边界 /
 * 大 body（>16KB 读缓冲）/ 逐字节小 chunk / chunk 扩展 / 末 chunk trailers；畸形 chunk → 400；
 * 超 {@code maxRequestBodySize} → 413；chunked 非 multipart（表单 / 原始 body）保持整包路径；keep-alive /
 * 管线化复用；chunked + CTE（base64 / quoted-printable / 未知 / 7bit 透传）。</p>
 */
class MultipartChunkedStreamingIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private final List<Runnable> restores = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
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

    private void start(Consumer<ApplicationContextImpl> configurer) throws Exception {
        startWithLimits(null, configurer);
    }

    /** @param limitsJson 例如 {@code "{\"maxRequestBodySize\":256}"}（写入 baseDir/conf/server.json）；null → 默认。 */
    private void startWithLimits(String limitsJson, Consumer<ApplicationContextImpl> configurer) throws Exception {
        if (limitsJson != null) {
            Path conf = tempDir.resolve("conf");
            Files.createDirectories(conf);
            Files.writeString(conf.resolve("server.json"), "{\"limits\":" + limitsJson + "}", StandardCharsets.UTF_8);
        }
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp("", configurer).start();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private static void register(ApplicationContextImpl ctx, String name, String mapping,
                                 Class<? extends Servlet> servletClass, Path location, int threshold) {
        ServletRegistration.Dynamic reg = ctx.addServlet(name, servletClass);
        reg.addMapping(mapping);
        reg.setInitParameter("spillDir", location.toString()); // MultipartSpillServlet 诊断目录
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

    /**
     * R8-R1-03：413 / 中止请求的临时文件由 worker 侧 abort 清理，可能比响应到达晚若干毫秒
     * （实测 ≤11ms，非泄漏）。轮询等待清理完成（≤2s），最终仍断言无残留。
     */
    private static void awaitSpillFilesEmpty(Path dir) throws Exception {
        long deadline = System.currentTimeMillis() + 2_000;
        List<Path> remaining = spillFiles(dir);
        while (!remaining.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            remaining = spillFiles(dir);
        }
        assertThat(remaining).as("请求结束后落盘临时文件应在 2s 内清理（无泄漏）").isEmpty();
    }

    // ------------------------------------------------------------------
    // multipart 构体
    // ------------------------------------------------------------------

    private static String field(String boundary, String name, String value) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
    }

    private static String filePart(String boundary, String name, String filename, String contentType, String content) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename
                + "\"\r\nContent-Type: " + contentType + "\r\n\r\n" + content + "\r\n";
    }

    private static String tail(String boundary) {
        return "--" + boundary + "--\r\n";
    }

    // ------------------------------------------------------------------
    // 原生 socket + chunked 写入
    // ------------------------------------------------------------------

    private Socket connect() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", server.port()), 5000);
        s.setSoTimeout(15_000);
        return s;
    }

    private static byte[] requestHead(String method, String path, int port, String contentType,
                                      boolean chunked, boolean close) {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: 127.0.0.1:").append(port).append("\r\n");
        if (contentType != null) {
            sb.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if (chunked) {
            sb.append("Transfer-Encoding: chunked\r\n");
        }
        sb.append("Connection: ").append(close ? "close" : "keep-alive").append("\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.ISO_8859_1);

    /** 写一个 chunk：{@code <hex>[;ext]\r\n<data>\r\n}。 */
    private static void writeChunk(OutputStream out, byte[] data, int off, int len, String extension)
            throws IOException {
        out.write(Integer.toHexString(len).getBytes(StandardCharsets.ISO_8859_1));
        if (extension != null) {
            out.write(extension.getBytes(StandardCharsets.ISO_8859_1));
        }
        out.write(CRLF);
        out.write(data, off, len);
        out.write(CRLF);
    }

    /** 按 pattern 循环的块大小把 data[off..off+len) 写成 chunk（每块可带扩展）；返回块数。 */
    private static int writeChunks(OutputStream out, byte[] data, int off, int len, int[] pattern,
                                   boolean withExtension) throws IOException {
        int pos = off;
        int end = off + len;
        int idx = 0;
        while (pos < end) {
            int piece = Math.min(pattern[idx % pattern.length], end - pos);
            writeChunk(out, data, pos, piece, withExtension && idx % 3 == 1 ? ";owc=ext" : null);
            pos += piece;
            idx++;
        }
        return idx;
    }

    private static void writeLastChunk(OutputStream out, String trailers) throws IOException {
        out.write("0\r\n".getBytes(StandardCharsets.ISO_8859_1));
        if (trailers != null && !trailers.isEmpty()) {
            out.write(trailers.getBytes(StandardCharsets.ISO_8859_1));
        }
        out.write(CRLF);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                out.write(b);
            }
        }
        if (b < 0 && out.size() == 0) {
            return null;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static final class RawResponse {
        final int status;
        final String body;

        RawResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static RawResponse readResponse(InputStream in) throws IOException {
        String statusLine = readLine(in);
        if (statusLine == null || statusLine.isEmpty()) {
            throw new EOFException("empty response (connection closed?)");
        }
        String[] parts = statusLine.split(" ");
        int status = Integer.parseInt(parts[1]);
        int contentLength = -1;
        while (true) {
            String line = readLine(in);
            if (line == null) {
                throw new EOFException("truncated response headers");
            }
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                contentLength = Integer.parseInt(line.substring(colon + 1).trim());
            }
        }
        byte[] body = contentLength >= 0 ? in.readNBytes(contentLength) : in.readAllBytes();
        return new RawResponse(status, new String(body, StandardCharsets.UTF_8));
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    // ==================================================================
    // 1) 真流式：chunked body 尚未发完即派发 + 进度回调
    // ==================================================================

    @Test
    void chunkedMultipartIsStreamedIncrementallyBeforeBodyCompletes() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-stream");
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        listener.fileProgressLatch = new CountDownLatch(1);
        start(ctx -> {
            ctx.setAttribute(MultipartProgressListener.CONTEXT_ATTRIBUTE, listener);
            register(ctx, "stream", "/chunked-stream", MultipartEchoServlet.class, uploads, 0);
        });
        String boundary = "----owcChunkStreamT1";
        String fileContent = "CHUNKED-STREAM-PAYLOAD-" + "0123456789".repeat(4);
        byte[] body = (field(boundary, "title", "chunked-title")
                + filePart(boundary, "file", "hello.txt", "text/plain", fileContent)
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
        byte[] marker = "CHUNKED-STREAM-PAYLOAD".getBytes(StandardCharsets.US_ASCII);
        int split = indexOf(body, marker) + 35;
        assertThat(split).isGreaterThan(0).isLessThan(body.length);
        String ct = "multipart/form-data; boundary=" + boundary;

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-stream", server.port(), ct, true, false));
            // 先发前缀（按 64 字节分块）——body 尚未发完
            writeChunks(out, body, 0, split, new int[] {64}, false);
            out.flush();
            // 关键断言：body 尚未发完（suffix 还没写），进度回调已收到 file part 的字节 → 真流式
            boolean progressed = listener.fileProgressLatch.await(5, TimeUnit.SECONDS);
            assertThat(progressed)
                    .as("chunked body 未发完时已派发并解析出 file part 进度（真流式；整包缓冲路径不会触发）")
                    .isTrue();
            // 剩余字节按不齐整的块大小发送 + 末 chunk trailers
            writeChunks(out, body, split, body.length - split, new int[] {1, 7, 13, 100}, true);
            writeLastChunk(out, "X-Owc-Trailer: done\r\n");
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("title=chunked-title").contains("parts=2");
            assertThat(resp.body).contains("part:file|file=hello.txt|size=" + fileContent.length()
                    + "|ct=text/plain|content=" + fileContent);
            assertThat(resp.body).contains("named=hello.txt");
        }
        assertThat(listener.error).isNull();
        assertThat(listener.requestParts).isEqualTo(2);
        assertThat(listener.completed).containsEntry("file", (long) fileContent.length());
        assertThat(spillFiles(uploads)).isEmpty();
    }

    // ==================================================================
    // 1a2) 2026-12-26 第四轮：chunked 流式 multipart 的请求 trailers（getTrailerFields / isTrailerFieldsReady）
    // ==================================================================

    /** 读取完 parts 后回显请求 trailers（验证流式路径的 trailer 已就绪且内容正确）。 */
    public static class TrailerMultipartServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            try {
                int parts = req.getParts().size();
                String ready = String.valueOf(req.isTrailerFieldsReady());
                var tf = ready.equals("true") ? req.getTrailerFields() : java.util.Map.<String, String>of();
                resp.getWriter().write("parts=" + parts + ";ready=" + ready
                        + ";trace=" + tf.get("x-trace") + ";multi=" + tf.get("x-multi"));
            } catch (jakarta.servlet.ServletException e) {
                resp.getWriter().write("SERVLET_EXCEPTION:" + e.getMessage());
            }
        }
    }

    @Test
    void chunkedStreamingMultipartExposesRequestTrailers() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-trailers");
        start(ctx -> register(ctx, "trail", "/chunked-trail", TrailerMultipartServlet.class, uploads, 0));
        String boundary = "----owcChunkTrailT1";
        byte[] body = (field(boundary, "title", "trail-title")
                + filePart(boundary, "file", "t.txt", "text/plain", "TRAILER-STREAM-BODY")
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
        String ct = "multipart/form-data; boundary=" + boundary;
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-trail", server.port(), ct, true, false));
            writeChunks(out, body, 0, body.length, new int[] {37}, false);
            writeLastChunk(out, "X-Trace: abc\r\nX-Multi: a\r\nX-Multi: b\r\n");
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).isEqualTo("parts=2;ready=true;trace=abc;multi=a, b");
        }
    }

    // ==================================================================
    // 1b) 2026-12-26 P2 审查 F2 回归：chunked 流式下 getContentLengthLong()/getContentLength() 不物化 body
    // ==================================================================

    @Test
    void chunkedStreamingGetContentLengthLongReturnsMinusOneWithoutMaterializingBody() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-cl");
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        listener.fileProgressLatch = new CountDownLatch(1);
        start(ctx -> {
            ctx.setAttribute(MultipartProgressListener.CONTEXT_ATTRIBUTE, listener);
            register(ctx, "clprobe", "/chunked-cl", MultipartContentLengthProbeServlet.class, uploads, 0);
        });
        String boundary = "----owcChunkClT1";
        String fileContent = "CHUNKED-CL-PAYLOAD-" + "abcdefghij".repeat(4);
        byte[] body = (field(boundary, "title", "cl-title")
                + filePart(boundary, "file", "cl.txt", "text/plain", fileContent)
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
        byte[] marker = "CHUNKED-CL-PAYLOAD".getBytes(StandardCharsets.US_ASCII);
        int split = indexOf(body, marker) + 30;
        assertThat(split).isGreaterThan(0).isLessThan(body.length);
        String ct = "multipart/form-data; boundary=" + boundary;

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-cl", server.port(), ct, true, false));
            writeChunks(out, body, 0, split, new int[] {64}, false);
            out.flush();
            // 关键：servlet 已先调用 getContentLengthLong()/getContentLength()；若它触发整包物化，
            // 则请求会在读完 body 前阻塞，下面「body 未发完即进度回调」不会发生（超时失败）。
            boolean progressed = listener.fileProgressLatch.await(5, TimeUnit.SECONDS);
            assertThat(progressed).as("getContentLengthLong() 先调用后 chunked 仍真流式（F2）").isTrue();
            writeChunks(out, body, split, body.length - split, new int[] {1, 9, 21}, false);
            writeLastChunk(out, null);
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("clLong=-1").contains("clInt=-1").contains("clLongAfter=-1")
                    .contains("parts=2").contains("title=8").contains("file=" + fileContent.length());
        }
        assertThat(listener.error).isNull();
        assertThat(listener.requestParts).isEqualTo(2);
        assertThat(spillFiles(uploads)).isEmpty();
    }

    // ==================================================================
    // 2) 大 body（>16KB 读缓冲）、跨块 / 跨 part 边界、逐字节小 chunk、落盘阈值
    // ==================================================================

    @Test
    void chunkedMultipartLargeBodyAcrossChunkAndPartBoundariesSpillsAboveThreshold() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-large");
        start(ctx -> register(ctx, "large", "/chunked-large", MultipartSpillServlet.class, uploads, 1024));
        String boundary = "----owcChunkLargeT2";
        // 40KB：远超 16KB 连接器读缓冲；且超过 threshold=1024 → 落盘；跨多个 chunk 与 part 边界
        String content = "L".repeat(40_000);
        byte[] body = (field(boundary, "title", "chunked-large-title")
                + filePart(boundary, "file", "large.bin", "application/octet-stream", content)
                + filePart(boundary, "second", "second.txt", "text/plain", "second-part-content")
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
        assertThat(body.length).isGreaterThan(16 * 1024);
        String ct = "multipart/form-data; boundary=" + boundary;

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-large", server.port(), ct, true, true));
            // 非对齐块大小：1 / 3 / 7 / 13 / 37 / 101 / 257 / 1031 / 4093 循环 → 大量 chunk 边界落在 part 头、
            // boundary 行与文件内容中间；含 chunk 扩展（;owc=ext）；socket 写按 700 字节切（跨 socket 读）。
            byte[] wire = chunkedWire(body, new int[] {1, 3, 7, 13, 37, 101, 257, 1031, 4093}, true,
                    "X-Owc-Checksum: abc123\r\nX-Owc-Trailer: yes\r\n");
            for (int i = 0; i < wire.length; i += 700) {
                out.write(wire, i, Math.min(700, wire.length - i));
                out.flush();
            }
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("param=chunked-large-title");
            assertThat(resp.body).contains("spillCount=1");
            assertThat(resp.body).contains("spill:").contains("|size=" + content.length());
            assertThat(resp.body).contains("part:file|size=" + content.length() + "|content=" + content);
            assertThat(resp.body).contains("part:second|size=19|content=second-part-content");
        }
        assertThat(spillFiles(uploads)).as("请求结束后清理落盘临时文件").isEmpty();
    }

    @Test
    void chunkedMultipartTinyOneByteChunksAreDecoded() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-tiny");
        start(ctx -> register(ctx, "tiny", "/chunked-tiny", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcChunkTinyT3";
        byte[] body = (field(boundary, "title", "tiny")
                + filePart(boundary, "file", "t.txt", "text/plain", "tiny-content-123") + tail(boundary))
                .getBytes(StandardCharsets.UTF_8);
        String ct = "multipart/form-data; boundary=" + boundary;
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-tiny", server.port(), ct, true, true));
            // 每个 body 字节一个 chunk（含 1 字节数据块的 chunk 头/尾跨 socket 读）
            writeChunks(out, body, 0, body.length, new int[] {1}, false);
            writeLastChunk(out, null);
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("title=tiny").contains("parts=2")
                    .contains("content=tiny-content-123");
        }
        assertThat(spillFiles(uploads)).isEmpty();
    }

    private static byte[] chunkedWire(byte[] body, int[] pattern, boolean withExtension, String trailers)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 1024);
        writeChunks(out, body, 0, body.length, pattern, withExtension);
        writeLastChunk(out, trailers);
        return out.toByteArray();
    }

    // ==================================================================
    // 3) keep-alive / 管线化
    // ==================================================================

    @Test
    void chunkedMultipartKeepAliveConnectionIsReusable() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-ka");
        start(ctx -> register(ctx, "ka", "/chunked-ka", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcChunkKaT4";
        String ct = "multipart/form-data; boundary=" + boundary;
        byte[] b1 = (field(boundary, "title", "ka-one")
                + filePart(boundary, "file", "one.txt", "text/plain", "content-one") + tail(boundary))
                .getBytes(StandardCharsets.UTF_8);
        byte[] b2 = (field(boundary, "title", "ka-two")
                + filePart(boundary, "file", "two.txt", "text/plain", "content-two") + tail(boundary))
                .getBytes(StandardCharsets.UTF_8);

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());

            out.write(requestHead("POST", "/chunked-ka", server.port(), ct, true, false));
            writeChunks(out, b1, 0, b1.length, new int[] {50}, false);
            writeLastChunk(out, "X-T: 1\r\n");
            RawResponse r1 = readResponse(in);
            assertThat(r1.status).isEqualTo(200);
            assertThat(r1.body).contains("title=ka-one").contains("content=content-one");

            // 同一 socket 上第二个 chunked multipart 请求（keep-alive 复用）
            out.write(requestHead("POST", "/chunked-ka", server.port(), ct, true, false));
            writeChunks(out, b2, 0, b2.length, new int[] {33}, false);
            writeLastChunk(out, null);
            RawResponse r2 = readResponse(in);
            assertThat(r2.status).isEqualTo(200);
            assertThat(r2.body).contains("title=ka-two").contains("content=content-two");
        }
        assertThat(spillFiles(uploads)).isEmpty();
    }

    @Test
    void pipelinedChunkedRequestAfterChunkedStreamedBodyIsParsed() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-pipe");
        start(ctx -> register(ctx, "pipe", "/chunked-pipe", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcChunkPipeT5";
        String ct = "multipart/form-data; boundary=" + boundary;
        byte[] b1 = (field(boundary, "title", "pipe-one") + tail(boundary))
                .getBytes(StandardCharsets.UTF_8);
        byte[] b2 = (field(boundary, "title", "pipe-two") + tail(boundary))
                .getBytes(StandardCharsets.UTF_8);
        byte[] head1 = requestHead("POST", "/chunked-pipe", server.port(), ct, true, false);
        byte[] head2 = requestHead("POST", "/chunked-pipe", server.port(), ct, true, true);

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            // 两次请求全部一次写出（管线化）：第一请求 chunked 终止后的字节必须留给第二请求
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            all.write(head1);
            writeChunks(all, b1, 0, b1.length, new int[] {17, 40}, false);
            writeLastChunk(all, "X-Trailer: one\r\n");
            all.write(head2);
            writeChunks(all, b2, 0, b2.length, new int[] {23}, false);
            writeLastChunk(all, null);
            out.write(all.toByteArray());
            out.flush();

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            RawResponse r1 = readResponse(in);
            assertThat(r1.status).isEqualTo(200);
            assertThat(r1.body).contains("title=pipe-one");
            RawResponse r2 = readResponse(in);
            assertThat(r2.status).isEqualTo(200);
            assertThat(r2.body).contains("title=pipe-two");
        }
        assertThat(spillFiles(uploads)).isEmpty();
    }

    // ==================================================================
    // 4) 畸形 chunk → 400
    // ==================================================================

    @Test
    void malformedChunkFramingReturns400() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-bad");
        start(ctx -> register(ctx, "bad", "/chunked-bad", MultipartEchoServlet.class, uploads, 0));
        String ct = "multipart/form-data; boundary=----owcChunkBadT6";
        // 每个 case 的 chunked 线格式（headers 之后）；全部为非法 framing
        List<String> cases = List.of(
                "zz\r\nabc\r\n0\r\n\r\n",                    // 非法 hex
                "3\r\nabcX\r\n0\r\n\r\n",                   // chunk 数据后缺 CRLF
                "3\r\nabc\n0\r\n\r\n",                      // 裸 LF 行结束
                "-1\r\nabc\r\n0\r\n\r\n",                   // 负数 / 非法 hex
                "10000000000000000\r\nabc\r\n0\r\n\r\n",     // hex 位数溢出（>16 位）
                "3\r\nabc\r\n0\r\nBad Trailer\r\n\r\n",      // 畸形 trailer 行
                "3\r\nabc\r\n0\r\nX: 1\r\nBadTrailer\r\n\r\n", // 第二个 trailer 畸形
                "3\r\nabc\r\n0\r\n",                         // 提前结束（缺 trailer 终止空行）→ 断连（非 400 也可接受）
                "3\r\nab");                                  // 数据不完整即关闭 → 断连

        for (String wire : cases) {
            try (Socket socket = connect()) {
                OutputStream out = socket.getOutputStream();
                out.write(requestHead("POST", "/chunked-bad", server.port(), ct, true, true));
                out.write(wire.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                if (!wire.endsWith("\r\n\r\n")) {
                    // 不完整的帧（缺 trailer 终止空行 / 数据未发完）：半关闭输出让服务端读到 EOF → 断连
                    socket.shutdownOutput();
                }
                try {
                    RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
                    assertThat(resp.status).as("畸形 chunk 应返回 400（wire=%s）", wire.replace("\r", "\\r")
                            .replace("\n", "\\n")).isEqualTo(400);
                } catch (EOFException | java.net.SocketException e) {
                    // 客户端提前关闭 / 缺终止帧：断连可接受（任务语义：400/断连）
                    assertThat(wire).isIn("3\r\nabc\r\n0\r\n", "3\r\nab");
                }
            }
        }
        assertThat(spillFiles(uploads)).isEmpty();
    }

    // ==================================================================
    // 5) 超 maxRequestBodySize → 413
    // ==================================================================

    @Test
    void chunkedMultipartExceedingMaxRequestBodySizeReturns413() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-413");
        // limits.maxRequestBodySize = 256：chunked 无 Content-Length 头 → 不能头阶段判定，解码中按解码后字节数判定
        startWithLimits("{\"maxRequestBodySize\":256}", ctx ->
                register(ctx, "limit", "/chunked-limit", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcChunkLimitT7";
        String content = "O".repeat(400);
        byte[] body = (field(boundary, "title", "limit")
                + filePart(boundary, "file", "big.txt", "text/plain", content) + tail(boundary))
                .getBytes(StandardCharsets.UTF_8);
        assertThat(body.length).isGreaterThan(256);
        String ct = "multipart/form-data; boundary=" + boundary;

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-limit", server.port(), ct, true, true));
            // R9-R1-05：服务端读满 >256 字节后即发 413 并关闭连接；客户端此时仍在发送剩余 chunk，写端可能先收到
            // Broken pipe / Connection reset。这是「413 提前关闭」的预期竞态（非产品失败），写端异常可忽略；
            // 但响应仍必须被严格读取并断言 413（body 仅 400 字节 << socket 缓冲，顺序写后读不会死锁）。
            try {
                writeChunks(out, body, 0, body.length, new int[] {64}, false);
                writeLastChunk(out, null);
                out.flush();
            } catch (IOException expectedEarlyClose) {
                // 客户端写端先于 413 响应被关：继续读取并断言 413/响应体（不得放宽状态断言）。
            }
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).as("chunked 解码后 body 超 maxRequestBodySize → 413").isEqualTo(413);
            assertThat(resp.body).as("413 响应应带容器错误体（非空截断响应）").contains("413");
        }
        awaitSpillFilesEmpty(uploads);
    }

    @Test
    void chunkSizeLineExceedingMaxRequestBodySizeReturns413() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-413-size");
        startWithLimits("{\"maxRequestBodySize\":256}", ctx ->
                register(ctx, "limit2", "/chunked-limit2", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcChunkLimitT8";
        String ct = "multipart/form-data; boundary=" + boundary;
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-limit2", server.port(), ct, true, true));
            // 单个 chunk size 0x1000 = 4096 > 256 → 413（无需发送数据）
            out.write("1000\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).as("chunk size 超 maxRequestBodySize → 413").isEqualTo(413);
        }
        awaitSpillFilesEmpty(uploads);
    }

    // ==================================================================
    // 6) 普通 chunked 非 multipart 请求：R4 起走连接器流式请求体（非 multipart chunked 同样边到边解码），
    //    阻塞式读取 / getParameter 仍正常；无 Content-Length 的 chunked 请求 getContentLengthLong() 返回 -1
    //    （Servlet 规范：长度未知；不再回退已物化 body 长度）。
    // ==================================================================

    @Test
    void nonMultipartChunkedPostUsesStreamingBodyAndStillWorks() throws Exception {
        start(ctx -> {
            ctx.addServlet("raw", MultipartRawBodyServlet.class).addMapping("/chunked-raw");
            ctx.addServlet("form", ParameterProbeServlet.class).addMapping("/chunked-form");
        });
        String rawBody = "plain-chunked-body-0123456789";
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-raw", server.port(), "text/plain", true, true));
            byte[] bytes = rawBody.getBytes(StandardCharsets.UTF_8);
            writeChunks(out, bytes, 0, bytes.length, new int[] {1, 2, 5}, false);
            writeLastChunk(out, "X-T: ignored\r\n");
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            // R4：非 multipart 的 chunked 请求走流式请求体（ReadListener 事件驱动所需）；无 Content-Length → -1。
            assertThat(resp.body).isEqualTo("len=" + bytes.length + "\ncl=-1\nbody=" + rawBody);
        }

        String formBody = "a=1&b=two+words&c=%E4%B8%AD";
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            // R8 S-20：无 charset 的 application/x-www-form-urlencoded body 现按 Servlet 规范/Tomcat 默认
            // ISO-8859-1 解码；本用例验证 chunked 非 multipart 走流式请求体路径时 getParameter 仍按完整 body 解析，中文参数显式声明 UTF-8。
            out.write(requestHead("POST", "/chunked-form", server.port(),
                    "application/x-www-form-urlencoded; charset=UTF-8", true, true));
            byte[] bytes = formBody.getBytes(StandardCharsets.UTF_8);
            writeChunks(out, bytes, 0, bytes.length, new int[] {4}, false);
            writeLastChunk(out, null);
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("count=3").contains("a=[1]").contains("b=[two words]")
                    .contains("c=[中]");
        }
    }

    // ==================================================================
    // 7) chunked + Content-Transfer-Encoding（跨块边界；未知 / 7bit 透传）
    // ==================================================================

    @Test
    void chunkedMultipartDecodesBase64AndQuotedPrintableAcrossChunkBoundaries() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-cte");
        start(ctx -> register(ctx, "cte", "/chunked-cte", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcChunkCteT10";
        String b64Raw = "chunked-base64-decoded-content-0123456789-ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        String b64Encoded = Base64.getMimeEncoder(16, "\r\n".getBytes(StandardCharsets.ISO_8859_1))
                .encodeToString(b64Raw.getBytes(StandardCharsets.ISO_8859_1));
        String qpRaw = "hello QP\nline2=done end";
        String qpEncoded = "hello=20QP=0Aline2=3Ddone=20=\r\nend";
        String b64Part = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"b64\"; filename=\"b64.txt\"\r\n"
                + "Content-Type: text/plain\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                + b64Encoded + "\r\n";
        String qpPart = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"qp\"; filename=\"qp.txt\"\r\n"
                + "Content-Type: text/plain\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n"
                + qpEncoded + "\r\n";
        String unknownPart = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"unknown\"; filename=\"u.bin\"\r\n"
                + "Content-Transfer-Encoding: x-unknown\r\n\r\nunknown-cte-raw\r\n";
        String sevenBitPart = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"seven\"; filename=\"s.txt\"\r\n"
                + "Content-Transfer-Encoding: 7bit\r\n\r\nseven-bit-raw\r\n";
        byte[] body = (field(boundary, "title", "cte-title") + b64Part + qpPart + unknownPart + sevenBitPart
                + tail(boundary)).getBytes(StandardCharsets.ISO_8859_1);
        String ct = "multipart/form-data; boundary=" + boundary;

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-cte", server.port(), ct, true, true));
            // 3 字节小 chunk：base64 / quoted-printable 的转义与软换行均跨 chunk 边界
            writeChunks(out, body, 0, body.length, new int[] {3, 1, 5, 2}, false);
            writeLastChunk(out, null);
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("title=cte-title").contains("parts=5");
            assertThat(resp.body).contains("part:b64|file=b64.txt|size=" + b64Raw.length()
                    + "|ct=text/plain|content=" + b64Raw);
            assertThat(resp.body).contains("part:qp|file=qp.txt|size=" + qpRaw.length()
                    + "|ct=text/plain|content=" + qpRaw);
            // 未知 CTE / 7bit：保持原样（与既有整包路径一致）
            assertThat(resp.body).contains("part:unknown|file=u.bin|size=15|ct=null|content=unknown-cte-raw");
            assertThat(resp.body).contains("part:seven|file=s.txt|size=13|ct=null|content=seven-bit-raw");
        }
        assertThat(spillFiles(uploads)).isEmpty();
    }

    @Test
    void chunkedMultipartCteSpillAndMaxSpillBytesStillApply() throws Exception {
        setProperty(MultipartSettings.MAX_SPILL_BYTES_PROPERTY, "64");
        Path uploads = tempDir.resolve("uploads-chunked-cte-quota");
        start(ctx -> register(ctx, "cte2", "/chunked-cte2", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcChunkCteT11";
        String raw = "Q".repeat(300);
        String encoded = Base64.getMimeEncoder(40, "\r\n".getBytes(StandardCharsets.ISO_8859_1))
                .encodeToString(raw.getBytes(StandardCharsets.ISO_8859_1));
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"q.bin\"\r\n"
                + "Content-Transfer-Encoding: base64\r\n\r\n" + encoded + "\r\n--" + boundary + "--\r\n";
        String ct = "multipart/form-data; boundary=" + boundary;
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-cte2", server.port(), ct, true, true));
            byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
            writeChunks(out, bytes, 0, bytes.length, new int[] {29}, false);
            writeLastChunk(out, null);
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("ILLEGAL_STATE:").contains("maxSpillBytes 64");
        }
        assertThat(spillFiles(uploads)).as("chunked + CTE 配额超限后清理临时文件").isEmpty();
    }

    // ==================================================================
    // 8) chunked + x-uuencode（跨块边界；别名 / 未知透传）
    // ==================================================================

    /** 测试用 uuencode 编码器：首行 begin、每行 lineLen 字节、零值字符 zero（空格 / 反引号）、end 收尾。 */
    private static String uuEncodeText(String raw, String name, String eol, char zero, int lineLen) {
        byte[] data = raw.getBytes(StandardCharsets.ISO_8859_1);
        StringBuilder sb = new StringBuilder("begin 644 ").append(name).append(eol);
        for (int off = 0; off < data.length; off += lineLen) {
            int len = Math.min(lineLen, data.length - off);
            sb.append((char) (0x20 + len));
            for (int i = 0; i < len; i += 3) {
                int b0 = data[off + i] & 0xFF;
                int b1 = i + 1 < len ? data[off + i + 1] & 0xFF : 0;
                int b2 = i + 2 < len ? data[off + i + 2] & 0xFF : 0;
                int[] v = {b0 >> 2, ((b0 & 0x03) << 4) | (b1 >> 4),
                        ((b1 & 0x0F) << 2) | (b2 >> 6), b2 & 0x3F};
                for (int x : v) {
                    sb.append(x == 0 ? zero : (char) (0x20 + x));
                }
            }
            sb.append(eol);
        }
        sb.append(zero).append(eol).append("end").append(eol);
        return sb.toString();
    }

    @Test
    void chunkedMultipartDecodesUuencodeAcrossChunkBoundaries() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked-uu");
        start(ctx -> register(ctx, "uu", "/chunked-uu", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcChunkUuT12";
        String uuRaw = "chunked-uuencode-decoded-content-0123456789-ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        String aliasRaw = "chunked-uue-alias-decoded-0123456789";
        String unknownRaw = "unknown-cte-raw-uu";
        String body = field(boundary, "title", "uu-title")
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"uu\"; filename=\"uu.txt\"\r\n"
                + "Content-Type: text/plain\r\nContent-Transfer-Encoding: x-uuencode\r\n\r\n"
                + uuEncodeText(uuRaw, "uu.txt", "\n", ' ', 45) + "\r\n"
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"alias\"; filename=\"alias.txt\"\r\n"
                + "Content-Type: text/plain\r\nContent-Transfer-Encoding: X-UUE\r\n\r\n"
                + uuEncodeText(aliasRaw, "alias.txt", "\n", '`', 63) + "\r\n"
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"unknown\"; filename=\"u.bin\"\r\n"
                + "Content-Transfer-Encoding: x-unknown\r\n\r\n" + unknownRaw + "\r\n"
                + tail(boundary);
        byte[] bodyBytes = body.getBytes(StandardCharsets.ISO_8859_1);
        String ct = "multipart/form-data; boundary=" + boundary;
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/chunked-uu", server.port(), ct, true, true));
            // 3/1/5/2 字节小 chunk：uuencode 行 / begin / end 均跨 chunk 边界
            writeChunks(out, bodyBytes, 0, bodyBytes.length, new int[] {3, 1, 5, 2}, false);
            writeLastChunk(out, null);
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("title=uu-title").contains("parts=4");
            assertThat(resp.body).contains("part:uu|file=uu.txt|size=" + uuRaw.length()
                    + "|ct=text/plain|content=" + uuRaw);
            assertThat(resp.body).contains("part:alias|file=alias.txt|size=" + aliasRaw.length()
                    + "|ct=text/plain|content=" + aliasRaw);
            assertThat(resp.body).contains("part:unknown|file=u.bin|size=" + unknownRaw.length()
                    + "|ct=null|content=" + unknownRaw);
        }
        assertThat(spillFiles(uploads)).as("chunked + uuencode 解码后清理临时文件").isEmpty();
    }
}
