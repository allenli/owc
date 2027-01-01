package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.Servlet;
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

import owctest.web.MultipartEchoServlet;
import owctest.web.MultipartNestedServlet;
import owctest.web.MultipartRawBodyServlet;
import owctest.web.MultipartSpillServlet;

/**
 * Multipart 流式上传端到端测试（2026-12-26，OWC-DESIGN-012 §8）。
 *
 * <p>覆盖：HTTP/1.1 真流式（请求头到达即派发、body 未发完进度已回调）、keep-alive / 管线化、
 * {@code getInputStream()} 流式读取、进度回调、嵌套 multipart/mixed、CTE、落盘配额、chunked / 关闭开关回退、
 * 过期临时文件清扫。</p>
 */
class MultipartStreamingIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private final java.util.ArrayList<Runnable> restores = new java.util.ArrayList<>();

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
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp("", configurer).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> postMultipart(String path, String boundary, byte[] body) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                HttpResponse.BodyHandlers.ofString());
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
    // 原生 socket 客户端（用于证明「body 未发完已派发」/ keep-alive / 管线化）
    // ------------------------------------------------------------------

    private Socket connect() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", server.port()), 5000);
        s.setSoTimeout(15_000);
        return s;
    }

    private static byte[] requestHead(String method, String path, int port, String contentType,
                                      long contentLength, boolean close) {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: 127.0.0.1:").append(port).append("\r\n");
        if (contentType != null) {
            sb.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if (contentLength >= 0) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n");
        }
        sb.append("Connection: ").append(close ? "close" : "keep-alive").append("\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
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
        String line;
        while (true) {
            line = readLine(in);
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

    // ==================================================================
    // 1) 真流式：请求头/部分 body 到达即派发并触发进度（body 尚未发完）
    // ==================================================================

    @Test
    void streamingMultipartDispatchesBeforeBodyCompletes() throws Exception {
        Path uploads = tempDir.resolve("uploads-stream");
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        listener.fileProgressLatch = new CountDownLatch(1);
        start(ctx -> {
            ctx.setAttribute(MultipartProgressListener.CONTEXT_ATTRIBUTE, listener);
            register(ctx, "stream", "/stream", MultipartEchoServlet.class, uploads, 0);
        });
        String boundary = "----owcStreamT1";
        String fileContent = "STREAM-PAYLOAD-" + "0123456789".repeat(4);
        byte[] body = (field(boundary, "title", "stream-title")
                + filePart(boundary, "file", "hello.txt", "text/plain", fileContent)
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
        String marker = "STREAM-PAYLOAD";
        // prefix 含 part 头 + 35 字节文件内容（> 解析器 boundary 窗口保留的约 20 字节 → 会触发一次进度回调）
        int split = indexOf(body, marker.getBytes(StandardCharsets.US_ASCII)) + 35;
        assertThat(split).isGreaterThan(0).isLessThan(body.length);

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/stream", server.port(),
                    "multipart/form-data; boundary=" + boundary, body.length, true));
            out.write(body, 0, split);
            out.flush();
            // 关键断言：body 尚未发完（suffix 还没写），进度回调已收到 file part 的字节；
            // 只有「请求头到达即派发 + 边读边解析」才可能在此刻触发。
            boolean progressed = listener.fileProgressLatch.await(5, TimeUnit.SECONDS);
            assertThat(progressed)
                    .as("body 未发完时已派发并解析出 file part 进度（真流式；整包缓冲路径不会触发）")
                    .isTrue();
            out.write(body, split, body.length - split);
            out.flush();
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("title=stream-title").contains("parts=2");
            assertThat(resp.body).contains("part:file|file=hello.txt|size=" + fileContent.length()
                    + "|ct=text/plain|content=" + fileContent);
            assertThat(resp.body).contains("named=hello.txt");
        }
        assertThat(listener.error).isNull();
        assertThat(spillFiles(uploads)).isEmpty();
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
    // 2) 进度回调：递增、最终 bytes == part 大小、汇总
    // ==================================================================

    @Test
    void progressListenerReportsIncrementalProgressAndTotals() throws Exception {
        Path uploads = tempDir.resolve("uploads-progress");
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        start(ctx -> {
            ctx.setAttribute(MultipartProgressListener.CONTEXT_ATTRIBUTE, listener);
            register(ctx, "prog", "/prog", MultipartEchoServlet.class, uploads, 1024);
        });
        String boundary = "----owcProgressT2";
        String title = "progress-title";
        String content = "P".repeat(30_000);
        byte[] body = (field(boundary, "title", title)
                + filePart(boundary, "file", "big.txt", "text/plain", content)
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> res = postMultipart("/prog", boundary, body);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("parts=2").contains("content=" + content);

        assertThat(listener.requestStarted).isEqualTo(body.length);
        assertThat(listener.startedNames).containsExactly("title", "file");
        List<Long> titleProgress = listener.progress.get("title");
        assertThat(titleProgress).isNotEmpty();
        assertThat(titleProgress.get(titleProgress.size() - 1)).isEqualTo((long) title.length());
        List<Long> fileProgress = listener.progress.get("file");
        assertThat(fileProgress.size()).as("大文件按块多次回调").isGreaterThan(1);
        for (int i = 1; i < fileProgress.size(); i++) {
            assertThat(fileProgress.get(i)).isGreaterThan(fileProgress.get(i - 1));
        }
        assertThat(fileProgress.get(fileProgress.size() - 1)).as("最终 bytes == part 大小")
                .isEqualTo((long) content.length());
        assertThat(listener.completedOrder).containsExactly("title", "file");
        assertThat(listener.completed).containsEntry("title", (long) title.length());
        assertThat(listener.completed).containsEntry("file", (long) content.length());
        assertThat(listener.requestTotal).isEqualTo(title.length() + content.length());
        assertThat(listener.requestParts).isEqualTo(2);
        assertThat(listener.error).isNull();
        assertThat(spillFiles(uploads)).as("请求结束后清理落盘临时文件").isEmpty();
    }

    // ==================================================================
    // 3) 流式请求体下的 getInputStream()（直接读取原始 body，不物化整包）
    // ==================================================================

    @Test
    void rawBodyInputStreamReadsStreamedMultipartBody() throws Exception {
        start(ctx -> {
            ServletRegistration.Dynamic reg = ctx.addServlet("raw", MultipartRawBodyServlet.class);
            reg.addMapping("/raw");
        });
        String boundary = "----owcRawT3";
        String body = field(boundary, "title", "raw-read") + tail(boundary);
        HttpResponse<String> res = postMultipart("/raw", boundary, body.getBytes(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("len=" + body.length() + "\ncl=" + body.length() + "\nbody=" + body);
    }

    // ==================================================================
    // 4) keep-alive：流式请求后连接可复用；管线化下一请求可解析
    // ==================================================================

    @Test
    void keepAliveConnectionIsReusableAfterStreamedMultipart() throws Exception {
        Path uploads = tempDir.resolve("uploads-keepalive");
        start(ctx -> register(ctx, "ka", "/ka", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcKaT4";
        String body1 = field(boundary, "title", "ka-one")
                + filePart(boundary, "file", "one.txt", "text/plain", "content-one") + tail(boundary);
        String body2 = field(boundary, "title", "ka-two")
                + filePart(boundary, "file", "two.txt", "text/plain", "content-two") + tail(boundary);
        byte[] b1 = body1.getBytes(StandardCharsets.UTF_8);
        byte[] b2 = body2.getBytes(StandardCharsets.UTF_8);
        String ct = "multipart/form-data; boundary=" + boundary;

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());

            out.write(requestHead("POST", "/ka", server.port(), ct, b1.length, false));
            out.write(b1);
            out.flush();
            RawResponse r1 = readResponse(in);
            assertThat(r1.status).isEqualTo(200);
            assertThat(r1.body).contains("title=ka-one").contains("content=content-one");

            // 同一 socket 上第二个流式 multipart 请求：连接应可复用
            out.write(requestHead("POST", "/ka", server.port(), ct, b2.length, false));
            out.write(b2);
            out.flush();
            RawResponse r2 = readResponse(in);
            assertThat(r2.status).isEqualTo(200);
            assertThat(r2.body).contains("title=ka-two").contains("content=content-two");
        }
        assertThat(spillFiles(uploads)).isEmpty();
    }

    @Test
    void pipelinedRequestAfterStreamedBodyIsParsed() throws Exception {
        Path uploads = tempDir.resolve("uploads-pipeline");
        start(ctx -> register(ctx, "pipe", "/pipe", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcPipeT5";
        String body1 = field(boundary, "title", "pipe-one") + tail(boundary);
        String body2 = field(boundary, "title", "pipe-two") + tail(boundary);
        byte[] b1 = body1.getBytes(StandardCharsets.UTF_8);
        byte[] b2 = body2.getBytes(StandardCharsets.UTF_8);
        String ct = "multipart/form-data; boundary=" + boundary;
        byte[] head1 = requestHead("POST", "/pipe", server.port(), ct, b1.length, false);
        byte[] head2 = requestHead("POST", "/pipe", server.port(), ct, b2.length, true);

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            all.write(head1);
            all.write(b1);
            all.write(head2);
            all.write(b2);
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
    // 5) 嵌套 multipart/mixed（遍历 + 清理 + 深度限额）
    // ==================================================================

    @Test
    void nestedMultipartMixedPartsAreParsedRecursively() throws Exception {
        Path uploads = tempDir.resolve("uploads-nested");
        start(ctx -> register(ctx, "nested", "/nested", MultipartNestedServlet.class, uploads, 8));
        String boundary = "----owcNestedT6";
        String mix = "----owcMixT6";
        String note = "nested-note";
        String alpha = "alpha-content";
        String bravo = "bravo-bravo-bravo-bravo";
        String inner = "--" + mix + "\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\n" + note + "\r\n"
                + "--" + mix + "\r\nContent-Disposition: form-data; name=\"a\"; filename=\"a.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n" + alpha + "\r\n"
                + "--" + mix + "\r\nContent-Disposition: form-data; name=\"b\"; filename=\"b.bin\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n" + bravo + "\r\n"
                + "--" + mix + "--\r\n";
        String body = field(boundary, "title", "top-title")
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"files\"\r\n"
                + "Content-Type: multipart/mixed; boundary=" + mix + "\r\n\r\n" + inner + "\r\n"
                + "--" + boundary + "--\r\n";

        HttpResponse<String> res = postMultipart("/nested", boundary, body.getBytes(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        String b = res.body();
        assertThat(b).contains("param=top-title");
        assertThat(b).contains("paramNote=null").as("嵌套字段不并入 getParameter").doesNotContain("paramNote=nested-note");
        assertThat(b).contains("parts=2");
        assertThat(b).contains("part:files|file=null|size=" + inner.length()
                + "|ct=multipart/mixed; boundary=" + mix + "|nested=true");
        assertThat(b).contains("child:note|file=null|size=" + note.length() + "|ct=null|content=" + note);
        assertThat(b).contains("child:a|file=a.txt|size=" + alpha.length() + "|ct=text/plain|content=" + alpha);
        assertThat(b).contains("child:b|file=b.bin|size=" + bravo.length()
                + "|ct=application/octet-stream|content=" + bravo);
        assertThat(spillFiles(uploads)).as("嵌套 part 的临时文件随请求结束递归清理").isEmpty();
    }

    @Test
    void nestedDepthLimitRejectsRequestAndCleansTempFiles() throws Exception {
        setProperty(MultipartSettings.MAX_NESTING_DEPTH_PROPERTY, "1");
        Path uploads = tempDir.resolve("uploads-depth");
        start(ctx -> register(ctx, "depth", "/depth", MultipartNestedServlet.class, uploads, 0));
        String boundary = "----owcDepthT7";
        String mix = "----owcMixT7";
        String inner = "----owcMixInnerT7";
        String deep = "--" + inner + "\r\nContent-Disposition: form-data; name=\"deep\"\r\n\r\n"
                + "deep-content\r\n--" + inner + "--\r\n";
        String level1 = "--" + mix + "\r\nContent-Disposition: form-data; name=\"inner\"\r\n"
                + "Content-Type: multipart/mixed; boundary=" + inner + "\r\n\r\n" + deep + "--" + mix + "--\r\n";
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"files\"\r\n"
                + "Content-Type: multipart/mixed; boundary=" + mix + "\r\n\r\n" + level1 + "\r\n"
                + "--" + boundary + "--\r\n";

        HttpResponse<String> res = postMultipart("/depth", boundary, body.getBytes(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("ERROR:IllegalStateException")
                .contains("maxNestingDepth 1");
        assertThat(spillFiles(uploads)).as("深度超限失败后清理落盘临时文件").isEmpty();
    }

    // ==================================================================
    // 6) 落盘总配额
    // ==================================================================

    @Test
    void spillQuotaRejectsUploadAndCleansTempFiles() throws Exception {
        setProperty(MultipartSettings.MAX_SPILL_BYTES_PROPERTY, "64");
        Path uploads = tempDir.resolve("uploads-quota");
        start(ctx -> register(ctx, "quota", "/quota", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcQuotaT8";
        String big = "Q".repeat(200);
        String body = filePart(boundary, "file", "q.bin", "application/octet-stream", big) + tail(boundary);
        HttpResponse<String> res = postMultipart("/quota", boundary, body.getBytes(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("ILLEGAL_STATE:").contains("maxSpillBytes 64");
        assertThat(spillFiles(uploads)).as("配额超限后清理临时文件").isEmpty();
    }

    // ==================================================================
    // 7) 回退：chunked 仍全量缓冲；系统属性可关闭流式
    // ==================================================================

    @Test
    void chunkedMultipartFallsBackToBufferedPath() throws Exception {
        Path uploads = tempDir.resolve("uploads-chunked");
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        start(ctx -> {
            ctx.setAttribute(MultipartProgressListener.CONTEXT_ATTRIBUTE, listener);
            register(ctx, "chunked", "/chunked", MultipartEchoServlet.class, uploads, 0);
        });
        String boundary = "----owcChunkedT9";
        String content = "chunked-fallback-content";
        String body = field(boundary, "title", "chunked-title")
                + filePart(boundary, "file", "c.txt", "text/plain", content) + tail(boundary);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        // ofInputStream：长度未知 → Java HttpClient 使用 Transfer-Encoding: chunked
        HttpRequest req = HttpRequest.newBuilder(uri("/chunked")).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes)))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("title=chunked-title").contains("parts=2").contains("content=" + content);
        // 全量缓冲回退路径同样触发进度回调
        assertThat(listener.requestParts).isEqualTo(2);
        assertThat(listener.completed).containsEntry("file", (long) content.length());
        assertThat(listener.error).isNull();
        assertThat(spillFiles(uploads)).isEmpty();
    }

    @Test
    void streamingCanBeDisabledBySystemProperty() throws Exception {
        Path uploads = tempDir.resolve("uploads-disabled");
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        listener.fileProgressLatch = new CountDownLatch(1);
        start(ctx -> {
            ctx.setAttribute(MultipartProgressListener.CONTEXT_ATTRIBUTE, listener);
            register(ctx, "off", "/off", MultipartEchoServlet.class, uploads, 0);
        });
        setProperty(MultipartSettings.STREAMING_PROPERTY, "false");
        String boundary = "----owcDisabledT10";
        String fileContent = "DISABLED-PAYLOAD-0123456789";
        byte[] body = (field(boundary, "title", "disabled-title")
                + filePart(boundary, "file", "d.txt", "text/plain", fileContent) + tail(boundary))
                .getBytes(StandardCharsets.UTF_8);
        String marker = "DISABLED-PAYLOAD";
        int split = indexOf(body, marker.getBytes(StandardCharsets.US_ASCII)) + marker.length() - 2;

        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(requestHead("POST", "/off", server.port(),
                    "multipart/form-data; boundary=" + boundary, body.length, true));
            out.write(body, 0, split);
            out.flush();
            // 关闭流式后：整包缓冲，body 未发完前不会派发、也不会有进度
            boolean early = listener.fileProgressLatch.await(500, TimeUnit.MILLISECONDS);
            assertThat(early).as("owc.multipart.streaming=false → 回退全量缓冲（body 未发完不派发）").isFalse();
            out.write(body, split, body.length - split);
            out.flush();
            RawResponse resp = readResponse(new BufferedInputStream(socket.getInputStream()));
            assertThat(resp.status).isEqualTo(200);
            assertThat(resp.body).contains("title=disabled-title").contains("content=" + fileContent);
            assertThat(listener.fileProgressLatch.await(2, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(spillFiles(uploads)).isEmpty();
    }

    // ==================================================================
    // 7b) 背压：超大上传（> 队列容量）与客户端中途断开
    // ==================================================================

    @Test
    void largeStreamingUploadBeyondQueueCapacityIsAccepted() throws Exception {
        Path uploads = tempDir.resolve("uploads-large");
        start(ctx -> register(ctx, "large", "/large", MultipartSpillServlet.class, uploads, 64 * 1024));
        String boundary = "----owcLargeT13";
        // 1 MiB：远超流式请求体队列容量（256KB）→ 触发 OP_READ 暂停/恢复的背压路径
        String content = "Z".repeat(1024 * 1024);
        String body = field(boundary, "title", "large-title")
                + filePart(boundary, "file", "large.bin", "application/octet-stream", content) + tail(boundary);
        HttpResponse<String> res = postMultipart("/large", boundary, body.getBytes(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("param=large-title").contains("spillCount=1")
                .contains("size=" + content.length())
                .contains("part:file|size=" + content.length() + "|content=" + content);
        assertThat(spillFiles(uploads)).as("请求结束后清理 1MiB 落盘临时文件").isEmpty();
    }

    @Test
    void clientDisconnectMidBodyDoesNotHangOrLeakTempFiles() throws Exception {
        Path uploads = tempDir.resolve("uploads-abort");
        start(ctx -> register(ctx, "abort", "/abort", MultipartEchoServlet.class, uploads, 0));
        String boundary = "----owcAbortT14";
        String content = "A".repeat(5000);
        byte[] body = (field(boundary, "title", "abort-title")
                + filePart(boundary, "file", "a.bin", "application/octet-stream", content) + tail(boundary))
                .getBytes(StandardCharsets.UTF_8);
        int split = indexOf(body, "AAAA".getBytes(StandardCharsets.US_ASCII)) + 600;
        Socket socket = connect();
        OutputStream out = socket.getOutputStream();
        out.write(requestHead("POST", "/abort", server.port(),
                "multipart/form-data; boundary=" + boundary, body.length, true));
        out.write(body, 0, split);
        out.flush();
        // 等待服务端读到部分 body（已产生落盘临时文件）→ 直接关闭客户端（模拟上传中断）
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && spillFiles(uploads).isEmpty()) {
            Thread.sleep(20);
        }
        assertThat(spillFiles(uploads)).as("中断前已产生落盘临时文件").isNotEmpty();
        socket.close();
        // 服务端应尽快结束该请求并清理临时文件（不残留 worker / 临时文件）
        long deadline2 = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline2 && !spillFiles(uploads).isEmpty()) {
            Thread.sleep(20);
        }
        assertThat(spillFiles(uploads)).as("客户端中断后清理临时文件").isEmpty();
        // 服务端仍可正常处理新请求
        HttpResponse<String> res = postMultipart("/abort", boundary,
                (field(boundary, "title", "after-abort") + tail(boundary)).getBytes(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("title=after-abort");
    }

    // ==================================================================
    // 8) 过期临时文件清扫（location 首次使用 / 启动时默认 tmpdir）
    // ==================================================================

    @Test
    void staleTempFilesInLocationAreSweptOnFirstUse() throws Exception {
        Path uploads = tempDir.resolve("uploads-sweep");
        Files.createDirectories(uploads);
        long now = System.currentTimeMillis();
        Path old = Files.writeString(uploads.resolve("owc_mp_stale.tmp"), "stale");
        Path fresh = Files.writeString(uploads.resolve("owc_mp_fresh.tmp"), "fresh");
        Path other = Files.writeString(uploads.resolve("keep.txt"), "keep");
        Files.setLastModifiedTime(old, FileTime.fromMillis(now - 2 * 3600_000L));
        Files.setLastModifiedTime(other, FileTime.fromMillis(now - 2 * 3600_000L));

        start(ctx -> register(ctx, "sweep", "/sweep", MultipartEchoServlet.class, uploads, 0));
        // 启动时先不扫自定义 location（只扫 java.io.tmpdir）；首次 multipart 请求使用该 location 时兜底清扫
        String boundary = "----owcSweepT11";
        String body = field(boundary, "title", "sweep-ok") + tail(boundary);
        HttpResponse<String> res = postMultipart("/sweep", boundary, body.getBytes(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("title=sweep-ok");
        assertThat(old).as("过期 owc_mp_* 被清扫").doesNotExist();
        assertThat(fresh).as("新临时文件不删").exists();
        assertThat(other).as("非 owc_mp_* 文件不删").exists();
    }

    @Test
    void startupSweepsStaleTempFilesInDefaultTempDir() throws Exception {
        Path customTmp = tempDir.resolve("custom-tmpdir");
        Files.createDirectories(customTmp);
        long now = System.currentTimeMillis();
        Path old = Files.writeString(customTmp.resolve("owc_mp_startup_old.tmp"), "old");
        Path fresh = Files.writeString(customTmp.resolve("owc_mp_startup_fresh.tmp"), "fresh");
        Files.setLastModifiedTime(old, FileTime.fromMillis(now - 2 * 3600_000L));
        setProperty("java.io.tmpdir", customTmp.toString());

        Path uploads = tempDir.resolve("uploads-startup");
        start(ctx -> register(ctx, "startup", "/startup", MultipartEchoServlet.class, uploads, 0));
        assertThat(old).as("容器启动时清扫默认临时目录中过期的 owc_mp_* 文件").doesNotExist();
        assertThat(fresh).as("未过期的临时文件保留").exists();
    }
}
