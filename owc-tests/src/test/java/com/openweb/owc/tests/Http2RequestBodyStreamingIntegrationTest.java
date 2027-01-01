package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.MultipartProgressListener;

import owctest.web.MultipartEchoServlet;

/**
 * HTTP/2 请求体流式（2026-12-26 第三轮 D）端到端测试：
 * <ul>
 *   <li><b>真流式</b>：multipart/form-data over h2 大 body（&gt; 流窗口 64 KiB / 读缓冲）——仅发前段 DATA、body 未结束
 *       时应用已收到 file part 进度（{@link MultipartProgressListener} latch）；应用消费进度驱动流级
 *       WINDOW_UPDATE（客户端按服务端归还的流级窗口发送 DATA，验证背压 + 窗口归还）；END_STREAM 收尾后 200；</li>
 *   <li><b>Expect: 100-continue + 流式</b>：interim 100 后边收边喂；</li>
 *   <li><b>未声明 Content-Length</b> 的 multipart（h2 以 END_STREAM 定界）同样流式；</li>
 *   <li><b>maxRequestBodySize 超限</b> → 413（保持既有语义）且连接可用；</li>
 *   <li><b>RST_STREAM 取消上传</b> → 唤醒阻塞读者、清理流，连接仍可服务后续请求；</li>
 *   <li><b>流级读超时</b>（streamReadTimeoutMs）对流式派发后仍在上传的流生效 → RST_STREAM(CANCEL)，连接可用。</li>
 * </ul>
 */
class Http2RequestBodyStreamingIntegrationTest {

    private static final int CANCEL = 0x8;

    @TempDir
    Path tempDir;

    private OwcServer server;

    /** 简单 200 "ok"（连接/后续请求可用性断言用）。 */
    public static class OkServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok");
        }
    }

    // ------------------------------------------------------------------
    // 启动 / 清理
    // ------------------------------------------------------------------

    private void startDefault(MultipartReaderTest.RecordingListener listener) throws Exception {
        startWithConfig(null, listener, false);
    }

    /**
     * @param configJson 非 null → 写入 {@code baseDir/conf/server.json}
     * @param listener   非 null → 注册为 ServletContext 级 multipart 进度监听器
     */
    private void startWithConfig(String configJson, MultipartReaderTest.RecordingListener listener,
                                 boolean writeConfigFile) throws Exception {
        Path uploads = tempDir.resolve("uploads");
        Files.createDirectories(uploads);
        if (configJson != null && writeConfigFile) {
            Files.writeString(tempDir.resolve("server.json"), configJson, StandardCharsets.UTF_8);
        }
        if (configJson != null && !writeConfigFile) {
            Path conf = tempDir.resolve("conf");
            Files.createDirectories(conf);
            Files.writeString(conf.resolve("server.json"), configJson, StandardCharsets.UTF_8);
        }
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir).port(0);
        if (configJson != null && writeConfigFile) {
            builder.configFile(tempDir.resolve("server.json"));
        }
        server = builder.webapp(ctx -> {
            if (listener != null) {
                ctx.setAttribute(MultipartProgressListener.CONTEXT_ATTRIBUTE, listener);
            }
            ServletRegistration.Dynamic upload = ctx.addServlet("upload", MultipartEchoServlet.class);
            upload.addMapping("/h2/upload");
            upload.setMultipartConfig(new MultipartConfigElement(uploads.toString(), -1, -1, 0));
            ctx.addServlet("ok", OkServlet.class).addMapping("/h2/ok");
        }).start();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (server != null) {
                if (server.getState() == LifecycleState.STARTED) {
                    server.stop();
                }
                if (server.getState() != LifecycleState.DESTROYED) {
                    server.destroy();
                }
            }
        } finally {
            server = null;
        }
    }

    // ------------------------------------------------------------------
    // 请求 / multipart 辅助
    // ------------------------------------------------------------------

    private static List<Hpack.Header> postHeaders(String path, String contentType, String contentLength,
                                                  String expect) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", "POST"));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        if (contentType != null) {
            hs.add(new Hpack.Header("content-type", contentType));
        }
        if (contentLength != null) {
            hs.add(new Hpack.Header("content-length", contentLength));
        }
        if (expect != null) {
            hs.add(new Hpack.Header("expect", expect));
        }
        return hs;
    }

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

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static byte[] multipartBody(String boundary, String title, String fileName, String fileContent) {
        return (field(boundary, "title", title)
                + filePart(boundary, "file", fileName, "text/plain", fileContent)
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
    }

    /** 发送一段 DATA（≤ 16 KiB 分帧）；endStream 只挂在最后一帧上。 */
    private static void sendDataRange(H2TestClient client, int streamId, byte[] body, int offset, int length,
                                      int frameSize, boolean endStream) throws IOException {
        int off = offset;
        int end = offset + length;
        while (off < end) {
            int n = Math.min(frameSize, end - off);
            boolean last = off + n >= end;
            client.sendData(streamId, Arrays.copyOfRange(body, off, off + n), last && endStream);
            off += n;
        }
    }

    /**
     * 按 HTTP/2 流级发送窗口发送 DATA（初始窗口 65535；服务端按消费进度归还 → 客户端据此续发）：
     * 窗口不足时等待服务端 WINDOW_UPDATE，验证流式请求体的流控/背压链路真实生效。
     */
    private static void sendFlowControlled(H2TestClient client, int streamId, byte[] body, int offset,
                                           int frameSize, boolean endStream) throws IOException {
        int off = offset;
        if (off >= body.length) {
            if (endStream) {
                client.sendData(streamId, new byte[0], true);
            }
            return;
        }
        while (off < body.length) {
            long acked = client.streamWindowUpdates.getOrDefault(streamId, 0L);
            long allowed = 65535L + acked - off;
            if (allowed <= 0) {
                client.awaitStreamWindowUpdates(streamId, acked + 1, 5_000);
                continue;
            }
            int n = (int) Math.min(Math.min(frameSize, allowed), body.length - off);
            boolean last = off + n >= body.length;
            client.sendData(streamId, Arrays.copyOfRange(body, off, off + n), last && endStream);
            off += n;
        }
    }

    // ==================================================================
    // 1) 真流式：body 未发完即已派发 + 应用收到 file part 进度
    // ==================================================================

    @Test
    void h2MultipartIsStreamedIncrementallyBeforeBodyCompletes() throws Exception {
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        listener.fileProgressLatch = new CountDownLatch(1);
        startDefault(listener);
        String boundary = "----owcH2StreamT1";
        String fileContent = "H2-STREAM-PAYLOAD-" + "0123456789".repeat(20_000); // ~200 KB > 64 KiB 流窗口
        byte[] body = multipartBody(boundary, "h2-title", "hello.txt", fileContent);
        byte[] marker = "H2-STREAM-PAYLOAD".getBytes(StandardCharsets.US_ASCII);
        int split = indexOf(body, marker) + 80; // 预留 > boundary 窗口（scanTo 最多滞后 boundary.length+1 字节才回调进度）
        assertThat(split).isGreaterThan(0).isLessThan(body.length);
        String ct = "multipart/form-data; boundary=" + boundary;

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/upload", ct, Integer.toString(body.length), null), false);
            // 先发前缀（未发完 body、无 END_STREAM）
            sendDataRange(client, 1, body, 0, split, 16_384, false);
            boolean progressed = listener.fileProgressLatch.await(5, TimeUnit.SECONDS);
            assertThat(progressed)
                    .as("h2 body 未发完时已派发并解析出 file part 进度（真流式；整包缓冲路径不会触发）")
                    .isTrue();
            // 剩余字节按服务端归还的流级窗口发送（200 KB > 初始 65535 → 必须边消费边归还窗口）
            sendFlowControlled(client, 1, body, split, 16_384, true);
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.rstError).isEqualTo(-1);
            assertThat(r.endStream).isTrue();
            assertThat(r.bodyText())
                    .contains("title=h2-title")
                    .contains("parts=2")
                    .contains("part:file|file=hello.txt|size=" + fileContent.length() + "|ct=text/plain|content="
                            + fileContent)
                    .contains("named=hello.txt");
            assertThat(client.streamWindowUpdates.getOrDefault(1, 0L))
                    .as("服务端按应用消费进度归还流级窗口（200 KB > 65535 初始窗口）")
                    .isGreaterThan(0L);
        }
        assertThat(listener.error).isNull();
        assertThat(listener.requestParts).isEqualTo(2);
        assertThat(listener.completed).containsEntry("file", (long) fileContent.length());
    }

    // ==================================================================
    // 1b) 2026-12-26 第三轮审查 B-2：padded DATA 的 padding 字节也须归还流级窗口（RFC 9113 §6.9.1）
    // ==================================================================

    @Test
    void paddedStreamingDataReplenishesPaddingStreamWindowWithoutDeadlock() throws Exception {
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        startDefault(listener);
        String boundary = "----owcH2PadT1";
        String fileContent = "PADDED-PAYLOAD-" + "0123456789".repeat(2_550); // ~25.5 KB 数据
        byte[] body = multipartBody(boundary, "pad-title", "pad.txt", fileContent);
        String ct = "multipart/form-data; boundary=" + boundary;
        int dataFrame = 64;
        int padding = 250; // Pad Length 1 字节（≤255）；每帧 payload = 1 + n + 250；padding 总量 ≈ 81 KB > 64 KiB 流窗口
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/upload", ct, Integer.toString(body.length), null), false);
            long sentPayload = 0;
            int off = 0;
            while (off < body.length) {
                int n = Math.min(dataFrame, body.length - off);
                int payloadLen = 1 + n + padding;
                long acked = client.streamWindowUpdates.getOrDefault(1, 0L);
                long allowed = 65535L + acked - sentPayload;
                if (allowed < payloadLen) {
                    client.awaitStreamWindowUpdates(1, acked + (payloadLen - allowed), 5_000);
                    if (client.streamWindowUpdates.getOrDefault(1, 0L) == acked) {
                        throw new AssertionError("padded DATA 流级窗口未归还（padding 未计入/未归还）→ 客户端死锁:"
                                + " sentPayload=" + sentPayload + " acked=" + acked);
                    }
                    continue;
                }
                boolean last = off + n >= body.length;
                client.sendPaddedData(1, Arrays.copyOfRange(body, off, off + n), padding, last);
                off += n;
                sentPayload += payloadLen;
            }
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.rstError).isEqualTo(-1);
            assertThat(r.bodyText())
                    .contains("title=pad-title")
                    .contains("parts=2")
                    .contains("part:file|file=pad.txt|size=" + fileContent.length()
                            + "|ct=text/plain|content=" + fileContent);
            assertThat(client.streamWindowUpdates.getOrDefault(1, 0L))
                    .as("padding 字节的流级 WINDOW_UPDATE 已归还（padded 客户端不死锁）")
                    .isGreaterThanOrEqualTo(sentPayload - 65535L);
        }
        assertThat(listener.error).isNull();
        assertThat(listener.requestParts).isEqualTo(2);
    }

    // ==================================================================
    // 1c) 2026-12-26 第三轮审查 B-3：trailing HEADERS 结束的流式请求体也须满足声明 Content-Length
    // ==================================================================

    @Test
    void streamingBodyEndedByTrailersEnforcesDeclaredContentLength() throws Exception {
        startDefault(null);
        String boundary = "----owcH2ClTrailT1";
        byte[] body = multipartBody(boundary, "cl-title", "cl.txt", "small-body");
        String ct = "multipart/form-data; boundary=" + boundary;
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // 声明 CL 比实际多 100 字节；body 之后用 trailing HEADERS(END_STREAM) 结束（不走 DATA END_STREAM）
            client.sendHeaders(1, postHeaders("/h2/upload", ct, Integer.toString(body.length + 100), null), false);
            client.sendData(1, body, false);
            client.sendTrailers(1, Map.of("x-checksum", "bad"), true);
            H2TestClient.Response r = client.awaitEnd(1, 5_000);
            assertThat(r).isNotNull();
            assertThat(r.rstError)
                    .as("trailing HEADERS 结束的流式请求体：声明 Content-Length 不足 → RST(PROTOCOL_ERROR)")
                    .isEqualTo(0x1);
        }
    }

    // ==================================================================
    // 2) Expect: 100-continue + 流式
    // ==================================================================

    @Test
    void h2MultipartWithExpect100ContinueStreamsAfterInterim100() throws Exception {
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        listener.fileProgressLatch = new CountDownLatch(1);
        startDefault(listener);
        String boundary = "----owcH2ExpectT2";
        String fileContent = "H2-EXPECT-PAYLOAD-" + "abcdefghij".repeat(8_000); // ~80 KB
        byte[] body = multipartBody(boundary, "expect-title", "e.txt", fileContent);
        byte[] marker = "H2-EXPECT-PAYLOAD".getBytes(StandardCharsets.US_ASCII);
        int split = indexOf(body, marker) + 80; // 预留 > boundary 窗口（scanTo 最多滞后 boundary.length+1 字节才回调进度）
        String ct = "multipart/form-data; boundary=" + boundary;

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/upload", ct, Integer.toString(body.length), "100-continue"),
                    false);
            H2TestClient.Response interim = client.awaitStatus(1, 100, 5_000);
            assertThat(interim).isNotNull();
            assertThat(interim.statusHistory).as("Expect: 100-continue → 先 interim 100").contains(100);
            assertThat(interim.status).as("interim 100 尚未是最终响应").isEqualTo(-1);
            // 收到 100 后再发前缀 DATA → body 未发完时应用已开始解析（真流式）
            sendDataRange(client, 1, body, 0, split, 16_384, false);
            assertThat(listener.fileProgressLatch.await(5, TimeUnit.SECONDS))
                    .as("interim 100 后边收边喂（body 未发完已见 file progress）").isTrue();
            sendFlowControlled(client, 1, body, split, 16_384, true);
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.statusHistory).as("100 → 200").containsExactly(100, 200);
            assertThat(r.bodyText())
                    .contains("title=expect-title")
                    .contains("parts=2")
                    .contains("content=" + fileContent);
            assertThat(r.endStream).isTrue();
        }
        assertThat(listener.error).isNull();
        assertThat(listener.completed).containsEntry("file", (long) fileContent.length());
    }

    // ==================================================================
    // 3) 未声明 Content-Length 的 h2 multipart 也流式
    // ==================================================================

    @Test
    void h2MultipartWithoutContentLengthIsStreamed() throws Exception {
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        listener.fileProgressLatch = new CountDownLatch(1);
        startDefault(listener);
        String boundary = "----owcH2NoClT3";
        String fileContent = "H2-NOCL-PAYLOAD-" + "xyzxyzxyz0".repeat(9_000); // ~90 KB
        byte[] body = multipartBody(boundary, "nocl-title", "n.bin", fileContent);
        byte[] marker = "H2-NOCL-PAYLOAD".getBytes(StandardCharsets.US_ASCII);
        int split = indexOf(body, marker) + 80; // 预留 > boundary 窗口（scanTo 最多滞后 boundary.length+1 字节才回调进度）
        String ct = "multipart/form-data; boundary=" + boundary;

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // h2 无 Content-Length（body 以 END_STREAM 定界）
            client.sendHeaders(1, postHeaders("/h2/upload", ct, null, null), false);
            sendDataRange(client, 1, body, 0, split, 16_384, false);
            assertThat(listener.fileProgressLatch.await(5, TimeUnit.SECONDS))
                    .as("无 Content-Length 的 h2 multipart 同样真流式（body 未发完已见 file progress）").isTrue();
            sendFlowControlled(client, 1, body, split, 16_384, true);
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText())
                    .contains("title=nocl-title")
                    .contains("parts=2")
                    .contains("content=" + fileContent);
            assertThat(r.endStream).isTrue();
        }
        assertThat(listener.error).isNull();
        assertThat(listener.completed).containsEntry("file", (long) fileContent.length());
    }

    // ==================================================================
    // 4) maxRequestBodySize 超限 → 413，连接仍可用
    // ==================================================================

    @Test
    void oversizeStreamingRequestBodyReturns413AndConnectionStaysUsable() throws Exception {
        startWithConfig("{\"limits\": {\"maxRequestBodySize\": 512}}", null, false);
        String boundary = "----owcH2LimitT4";
        String fileContent = "L".repeat(5_000);
        byte[] body = multipartBody(boundary, "limit-title", "big.txt", fileContent);
        String ct = "multipart/form-data; boundary=" + boundary;

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/upload", ct, Integer.toString(body.length), null), false);
            // 首个 DATA 就超过 512 → 服务端回 413 并放弃该流；读者被唤醒（IOException）
            client.sendData(1, Arrays.copyOfRange(body, 0, 1024), false);
            H2TestClient.Response r = client.awaitEnd(1, 5_000);
            assertThat(r).isNotNull();
            assertThat(r.status).as("流式请求体超 maxRequestBodySize → 413").isEqualTo(413);
            assertThat(r.bodyText()).contains("413");
            assertThat(r.endStream).isTrue();
            // 被拒绝的流后续 DATA 仍被忽略（并归还连接窗口）；同连接新请求正常
            client.sendData(1, new byte[16], true);
            client.sendGet(3, "/h2/ok");
            H2TestClient.Response ok = client.await(3);
            assertThat(ok).isNotNull();
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.bodyText()).isEqualTo("ok");
            assertThat(client.connectionWindowUpdates).as("413 后已关闭流上的 DATA 也归还连接窗口")
                    .isGreaterThanOrEqualTo(1024L + 16L);
        }
    }

    // ==================================================================
    // 5) RST_STREAM 取消上传 → 唤醒读者、清理流，连接仍可用
    // ==================================================================

    @Test
    void resetStreamDuringUploadUnblocksWorkerAndConnectionStaysUsable() throws Exception {
        MultipartReaderTest.RecordingListener listener = new MultipartReaderTest.RecordingListener();
        listener.fileProgressLatch = new CountDownLatch(1);
        startDefault(listener);
        String boundary = "----owcH2RstT5";
        String fileContent = "H2-RST-PAYLOAD-" + "rstdata123".repeat(10_000); // ~130 KB（远大于已发前缀）
        byte[] body = multipartBody(boundary, "rst-title", "r.txt", fileContent);
        byte[] marker = "H2-RST-PAYLOAD".getBytes(StandardCharsets.US_ASCII);
        int split = indexOf(body, marker) + 80; // 预留 > boundary 窗口（scanTo 最多滞后 boundary.length+1 字节才回调进度）
        String ct = "multipart/form-data; boundary=" + boundary;

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/upload", ct, Integer.toString(body.length), null), false);
            sendDataRange(client, 1, body, 0, split, 16_384, false);
            assertThat(listener.fileProgressLatch.await(5, TimeUnit.SECONDS))
                    .as("上传已开始并进入应用读取").isTrue();
            // 客户端取消上传（RST_STREAM CANCEL）：服务端应唤醒阻塞在 InputStream.read 的 Worker、清理流
            client.sendRstStream(1, CANCEL);
            Thread.sleep(200);
            // 同连接后续请求正常（Worker 未被卡死、连接/流控未被污染）
            client.sendGet(3, "/h2/ok");
            H2TestClient.Response ok = client.await(3);
            assertThat(ok).isNotNull();
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.bodyText()).isEqualTo("ok");
            // 被 RST 的流不产生响应
            H2TestClient.Response cancelled = client.response(1);
            assertThat(cancelled == null || cancelled.status == -1).isTrue();
            assertThat(cancelled == null || cancelled.rstError == -1).isTrue();

            // 同连接再来一次完整小上传（复用流控/窗口/队列）→ 200
            String boundary2 = "----owcH2RstAfterT5";
            byte[] small = multipartBody(boundary2, "after-rst", "s.txt", "small-ok");
            client.sendHeaders(5, postHeaders("/h2/upload", "multipart/form-data; boundary=" + boundary2,
                    Integer.toString(small.length), null), false);
            sendDataRange(client, 5, small, 0, small.length, 16_384, true);
            H2TestClient.Response again = client.await(5);
            assertThat(again).isNotNull();
            assertThat(again.status).isEqualTo(200);
            assertThat(again.bodyText()).contains("title=after-rst").contains("content=small-ok");
        }
        // 取消后应用侧阻塞读被唤醒（收到 IOException：onError 被回调），Worker 不挂起
        long deadline = System.currentTimeMillis() + 3_000;
        while (listener.error == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(listener.error).as("RST_STREAM 取消上传后，阻塞在 InputStream.read 的应用侧收到读取异常")
                .isNotNull();
    }

    // ==================================================================
    // 6) 流级读超时对流式派发后仍在收体的流生效
    // ==================================================================

    @Test
    void streamingRequestBodyReadTimeoutResetsStreamAndUnblocksWorker() throws Exception {
        String cfg = """
                {
                  "connectors": [
                    { "name": "http", "port": 0, "bind": "127.0.0.1",
                      "http2": { "maxHeaderListSize": 16384, "maxConcurrentStreams": 128,
                                 "streamReadTimeoutMs": 250 } }
                  ],
                  "limits": { "sweepIntervalMs": 40 }
                }
                """;
        startWithConfig(cfg, null, true);
        String ct = "multipart/form-data; boundary=----owcH2TimeoutT6";
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/upload", ct, "100000", null), false);
            // 发一小段 DATA 触发派发/建立入站活动，但不再发后续（客户端停住）
            client.sendData(1, "--x\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\n".getBytes(
                    StandardCharsets.UTF_8), false);
            long started = System.currentTimeMillis();
            H2TestClient.Response r = client.awaitEnd(1, 5_000);
            long elapsed = System.currentTimeMillis() - started;
            assertThat(r).isNotNull();
            assertThat(r.rstError).as("流式请求体长时间无 DATA → 流级读超时 RST_STREAM(CANCEL)").isEqualTo(CANCEL);
            assertThat(r.endStream).isTrue();
            assertThat(elapsed).as("应在配置的 streamReadTimeoutMs=250ms 之后被回收").isGreaterThanOrEqualTo(180L);
            // 被回收的流之后连接仍可用
            client.sendGet(3, "/h2/ok");
            H2TestClient.Response ok = client.await(3);
            assertThat(ok).isNotNull();
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.bodyText()).isEqualTo("ok");
        }
    }
}
