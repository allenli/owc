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
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * Servlet 4.0 trailers 端到端测试（2026-12-26 第三轮 E）：
 * <ul>
 *   <li><b>请求 trailers 暴露</b>：h2 trailing HEADERS（END_STREAM）→ {@code HttpServletRequest.getTrailerFields()}
 *       返回不可变 Map；{@code isTrailerFieldsReady()} 流式请求体在 END_STREAM 前为 false（此时 getTrailerFields
 *       抛 IllegalStateException），END_STREAM / 尾随 HEADERS 后为 true；全量缓冲请求派发时已就绪；无 trailers → 空 map；
 *       同名多值按到达顺序以 {@code ", "} 连接；</li>
 *   <li><b>响应 trailers 发送</b>：{@code HttpServletResponse.setTrailerFields(Supplier)} → h2 整包 / 流式 / 文件体 /
 *       无 body 响应均在 END_STREAM 前发 trailing HEADERS（无 {@code :status}）；客户端收到字段且 body 完整；
 *       HEADERS / DATA 之后无 END_STREAM 的 DATA 与 END_STREAM 归属正确；</li>
 *   <li><b>非法 / 生命周期</b>：非法 trailer name / value / 禁字段 → 不发出任何帧，RST_STREAM(INTERNAL_ERROR)；
 *       提交后 setTrailerFields → IllegalStateException；setTrailerFields(null) 清除；supplier 抛异常 → 忽略 trailers 正常收尾。</li>
 * </ul>
 */
class Http2TrailersIntegrationTest {

    private static final int INTERNAL_ERROR = 0x2;

    @TempDir
    Path tempDir;

    private OwcServer server;

    // ------------------------------------------------------------------
    // 测试 servlet：请求 trailer 探针
    // ------------------------------------------------------------------

    public static class TrailerProbeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            handle(req, resp);
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            handle(req, resp);
        }

        private void handle(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            Object latch = getServletContext().getAttribute("test.trailerStarted");
            if (latch instanceof CountDownLatch started) {
                started.countDown();
            }
            StringBuilder sb = new StringBuilder();
            sb.append("readyBefore=").append(req.isTrailerFieldsReady()).append('\n');
            Map<String, String> before = null;
            String beforeResult;
            try {
                before = req.getTrailerFields();
                beforeResult = "ok";
            } catch (IllegalStateException e) {
                beforeResult = "ise";
            }
            sb.append("before=").append(beforeResult).append('\n');
            if (before != null) {
                sb.append("beforeTrailers=").append(new TreeMap<>(before)).append('\n');
            }
            byte[] body = req.getInputStream().readAllBytes();
            sb.append("body=").append(new String(body, StandardCharsets.UTF_8)).append('\n');
            sb.append("len=").append(body.length).append('\n');
            sb.append("readyAfter=").append(req.isTrailerFieldsReady()).append('\n');
            Map<String, String> after = req.getTrailerFields();
            sb.append("trailers=").append(new TreeMap<>(after)).append('\n');
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write(sb.toString());
        }
    }

    // ------------------------------------------------------------------
    // 测试 servlet：响应 trailers 各路径
    // ------------------------------------------------------------------

    public static class TrailerResponseServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            handle(req, resp);
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            handle(req, resp);
        }

        private void handle(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String mode = query(req, "mode", "whole");
            resp.setContentType("text/plain;charset=UTF-8");
            switch (mode) {
                case "whole" -> {
                    resp.setTrailerFields(() -> Map.of("x-checksum", "abc", "x-note", "done"));
                    resp.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
                }
                case "empty-body" -> resp.setTrailerFields(() -> Map.of("x-checksum", "abc"));
                case "stream" -> {
                    resp.setTrailerFields(() -> Map.of("x-checksum", "abc"));
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("first;".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    sleep(30);
                    out.write("second".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                case "stream-timing" -> {
                    // 2026-12-26 第三轮审查 B-4：流式响应 trailer supplier 在首帧 flush 前求值并缓存（非收尾时）。
                    java.util.concurrent.atomic.AtomicReference<String> timing =
                            new java.util.concurrent.atomic.AtomicReference<>("early");
                    resp.setTrailerFields(() -> Map.of("x-timing", timing.get()));
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("first;".getBytes(StandardCharsets.UTF_8));
                    out.flush(); // 首帧前求值 → "early"
                    timing.set("late");
                    out.write("second".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                case "file" -> {
                    byte[] data = pattern(20_000);
                    Path file = Files.createTempFile("owc-h2-trailer-", ".bin");
                    Files.write(file, data);
                    file.toFile().deleteOnExit();
                    resp.setTrailerFields(() -> Map.of("x-file-checksum", "ok"));
                    responseImpl(resp).setFileBody(file, 0, data.length);
                }
                case "bad-name" -> {
                    resp.setTrailerFields(() -> Map.of("X-Bad Name", "v"));
                    resp.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
                }
                case "bad-value" -> {
                    resp.setTrailerFields(() -> Map.of("x-note", "a\r\nb"));
                    resp.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
                }
                case "forbidden" -> {
                    resp.setTrailerFields(() -> Map.of("content-length", "5"));
                    resp.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
                }
                case "stream-bad" -> {
                    resp.setTrailerFields(() -> Map.of("x-note", "a\r\nb"));
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("first".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                case "after-commit" -> {
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("committed".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    String result;
                    try {
                        resp.setTrailerFields(() -> Map.of("x-late", "1"));
                        result = "no-ise";
                    } catch (IllegalStateException e) {
                        result = "ise";
                    }
                    sink(req).set(result);
                }
                case "cleared" -> {
                    resp.setTrailerFields(() -> Map.of("x-gone", "1"));
                    resp.setTrailerFields(null);
                    resp.getOutputStream().write("cleared".getBytes(StandardCharsets.UTF_8));
                }
                case "supplier-throws" -> {
                    resp.setTrailerFields(() -> {
                        throw new IllegalStateException("boom");
                    });
                    resp.getOutputStream().write("still-ok".getBytes(StandardCharsets.UTF_8));
                }
                case "null-map" -> {
                    resp.setTrailerFields(() -> null);
                    resp.getOutputStream().write("null-map".getBytes(StandardCharsets.UTF_8));
                }
                default -> resp.sendError(400, "unknown mode");
            }
        }

        @SuppressWarnings("unchecked")
        private static AtomicReference<String> sink(HttpServletRequest req) {
            return (AtomicReference<String>) req.getServletContext().getAttribute("test.trailerSink");
        }

        private static void sleep(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ------------------------------------------------------------------
    // 启动 / 清理
    // ------------------------------------------------------------------

    private void start(AtomicReference<String> sink) throws Exception {
        start(sink, null);
    }

    private void start(AtomicReference<String> sink, CountDownLatch started) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp(ctx -> {
            if (sink != null) {
                ctx.setAttribute("test.trailerSink", sink);
            }
            if (started != null) {
                ctx.setAttribute("test.trailerStarted", started);
            }
            ctx.addServlet("probe", TrailerProbeServlet.class).addMapping("/h2/trailer-probe");
            ctx.addServlet("trailer", TrailerResponseServlet.class).addMapping("/h2/trailer");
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
    // 辅助
    // ------------------------------------------------------------------

    private static byte[] pattern(int n) {
        byte[] data = new byte[n];
        for (int i = 0; i < n; i++) {
            data[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        return data;
    }

    private static String query(HttpServletRequest req, String name, String def) {
        String q = req.getQueryString();
        if (q == null) {
            return def;
        }
        for (String kv : q.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0 && kv.substring(0, eq).equals(name)) {
                return kv.substring(eq + 1);
            }
        }
        return def;
    }

    private static ResponseImpl responseImpl(HttpServletResponse resp) {
        HttpServletResponse cur = resp;
        while (cur instanceof HttpServletResponseWrapper w) {
            cur = (HttpServletResponse) w.getResponse();
        }
        return (ResponseImpl) cur;
    }

    private static List<Hpack.Header> postHeaders(String path, String contentType, String contentLength) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", "POST"));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        hs.add(new Hpack.Header("content-type", contentType));
        hs.add(new Hpack.Header("content-length", contentLength));
        return hs;
    }

    private static byte[] multipartBody(String boundary, String fileContent) {
        String s = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"f.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n" + fileContent + "\r\n--" + boundary + "--\r\n";
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ==================================================================
    // 1) 请求 trailers：流式请求体下 END_STREAM 后才 ready + 暴露字段
    // ==================================================================

    @Test
    void streamingRequestTrailersAreExposedOnlyAfterEndStream() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        start(null, started);
        String boundary = "----owcH2TrailerStream";
        String fileContent = "stream-trailer-body-" + "9".repeat(200);
        byte[] body = multipartBody(boundary, fileContent);
        String ct = "multipart/form-data; boundary=" + boundary;
        int half = body.length / 2;

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/trailer-probe", ct, Integer.toString(body.length)), false);
            // 先发一半 body（未 END_STREAM）→ 等 servlet 已开始执行：
            // 此时 trailers 尚未到达 → isTrailerFieldsReady()=false、getTrailerFields() 抛 ISE
            client.sendData(1, Arrays.copyOfRange(body, 0, half), false);
            assertThat(started.await(5, TimeUnit.SECONDS)).as("流式派发：body 未发完应用已开始执行").isTrue();
            // 剩余 body 发完（仍非 END_STREAM）再发 trailing HEADERS + END_STREAM
            client.sendData(1, Arrays.copyOfRange(body, half, body.length), false);
            client.sendTrailers(1, Map.of("x-checksum", "abc", "x-note", "one"), true);
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            String text = r.bodyText();
            assertThat(text)
                    .as("流式派发时 trailers 未就绪 → getTrailerFields() 抛 ISE")
                    .contains("readyBefore=false")
                    .contains("before=ise");
            assertThat(text)
                    .as("读完 body（END_STREAM/trailers 到达）后就绪并暴露字段")
                    .contains("readyAfter=true")
                    .contains("trailers={x-checksum=abc, x-note=one}")
                    .contains("len=" + body.length)
                    .contains("body=" + new String(body, StandardCharsets.UTF_8));

            // 同名多值按到达顺序以 ", " 连接（非法伪头等仍为流错误：见 Http2FollowupIntegrationTest）
            client.sendHeaders(3, postHeaders("/h2/trailer-probe", ct, Integer.toString(body.length)), false);
            client.sendData(3, body, false);
            List<Hpack.Header> dup = List.of(new Hpack.Header("x-tag", "a"), new Hpack.Header("x-tag", "b"));
            client.sendHeaders(3, dup, true);
            H2TestClient.Response r3 = client.await(3);
            assertThat(r3).isNotNull();
            assertThat(r3.status).isEqualTo(200);
            assertThat(r3.bodyText()).contains("trailers={x-tag=a, b}");
        }
    }

    // ==================================================================
    // 2) 请求 trailers：全量缓冲请求派发时已 ready（含 map）
    // ==================================================================

    @Test
    void bufferedRequestTrailersAreReadyAtDispatch() throws Exception {
        start(null);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/trailer-probe", "text/plain", "3"), false);
            client.sendData(1, "abc".getBytes(StandardCharsets.UTF_8), false);
            client.sendTrailers(1, Map.of("x-checksum", "123"), true);
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText())
                    .as("全量缓冲：派发时已 END_STREAM → trailers 已就绪（读 body 前即可取）")
                    .contains("readyBefore=true")
                    .contains("before=ok")
                    .contains("beforeTrailers={x-checksum=123}")
                    .contains("body=abc")
                    .contains("readyAfter=true")
                    .contains("trailers={x-checksum=123}");
        }
    }

    // ==================================================================
    // 3) 请求 trailers：无 trailers / 无 body → ready 且空 map
    // ==================================================================

    @Test
    void requestWithoutTrailersIsReadyWithEmptyMap() throws Exception {
        start(null);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/trailer-probe");
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText())
                    .contains("readyBefore=true")
                    .contains("before=ok")
                    .contains("beforeTrailers={}")
                    .contains("len=0")
                    .contains("readyAfter=true")
                    .contains("trailers={}");
        }
    }

    // ==================================================================
    // 4) 响应 trailers：整包 / 流式 / 无 body
    // ==================================================================

    @Test
    void responseTrailersAreSentForWholeStreamingAndEmptyBodyResponses() throws Exception {
        start(null);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();

            // 整包路径（小 body、无 flush）：DATA 后 trailing HEADERS(END_STREAM)
            client.sendGet(1, "/h2/trailer?mode=whole");
            H2TestClient.Response whole = client.await(1);
            assertThat(whole).isNotNull();
            assertThat(whole.status).isEqualTo(200);
            assertThat(whole.bodyText()).isEqualTo("hello");
            assertThat(whole.endStream).isTrue();
            assertThat(whole.trailerFrames).as("整包响应：1 帧 trailing HEADERS").isEqualTo(1);
            assertThat(whole.trailer("x-checksum")).isEqualTo("abc");
            assertThat(whole.trailer("x-note")).isEqualTo("done");
            assertThat(whole.headers).as("trailers 不并入响应头").doesNotContainKey("x-checksum");
            assertThat(whole.statusHistory).containsExactly(200);
            assertThat(whole.dataFrames).isEqualTo(1);

            // 流式响应（首次 flush 发 HEADERS，最后一个 DATA 不带 END_STREAM，随后 trailing HEADERS）
            client.sendGet(3, "/h2/trailer?mode=stream");
            H2TestClient.Response streamed = client.await(3);
            assertThat(streamed).isNotNull();
            assertThat(streamed.status).isEqualTo(200);
            assertThat(streamed.bodyText()).isEqualTo("first;second");
            assertThat(streamed.endStream).isTrue();
            assertThat(streamed.trailerFrames).isEqualTo(1);
            assertThat(streamed.trailer("x-checksum")).isEqualTo("abc");
            assertThat(streamed.headers).doesNotContainKey("x-checksum");
            assertThat(streamed.dataFrames).as("流式：至少 2 个 DATA 帧（不含 END_STREAM 的末尾 DATA）").isGreaterThanOrEqualTo(2);
            assertThat(streamed.header("content-length")).isNull();

            // 无 body 的 GET 200：HEADERS（无 END_STREAM）→ trailing HEADERS(END_STREAM)
            client.sendGet(5, "/h2/trailer?mode=empty-body");
            H2TestClient.Response empty = client.await(5);
            assertThat(empty).isNotNull();
            assertThat(empty.status).isEqualTo(200);
            assertThat(empty.body.size()).isZero();
            assertThat(empty.endStream).isTrue();
            assertThat(empty.trailerFrames).isEqualTo(1);
            assertThat(empty.trailer("x-checksum")).isEqualTo("abc");
            assertThat(empty.dataFrames).isZero();
            assertThat(empty.headerFrames).as("无 body：初始 HEADERS + trailing HEADERS").isEqualTo(2);
        }
    }

    // ==================================================================
    // 4b) 流式响应 trailer supplier 求值时机（2026-12-26 第三轮审查 B-4）：首帧前求值并缓存
    // ==================================================================

    @Test
    void streamingResponseTrailerSupplierIsEvaluatedBeforeFirstFrame() throws Exception {
        start(null);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/trailer?mode=stream-timing");
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText()).isEqualTo("first;second");
            assertThat(r.endStream).isTrue();
            assertThat(r.trailerFrames).isEqualTo(1);
            // 文档锁定：流式响应在首帧（首次 flush）前求值并缓存 → 之后修改源值不生效（"early" 而非 "late"）
            assertThat(r.trailer("x-timing")).isEqualTo("early");
        }
    }

    // ==================================================================
    // 5) 响应 trailers：文件体（sendfile）路径
    // ==================================================================

    @Test
    void responseTrailersAreSentForFileBodyResponses() throws Exception {
        start(null);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/trailer?mode=file");
            H2TestClient.Response r = client.await(1);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.rstError).isEqualTo(-1);
            assertThat(r.body.toByteArray()).isEqualTo(pattern(20_000));
            assertThat(r.endStream).isTrue();
            assertThat(r.trailerFrames).isEqualTo(1);
            assertThat(r.trailer("x-file-checksum")).isEqualTo("ok");
            assertThat(r.headers).doesNotContainKey("x-file-checksum");
            assertThat(r.header("content-length")).isEqualTo("20000");
        }
    }

    // ==================================================================
    // 6) 非法响应 trailers → 不发出任何帧，RST_STREAM(INTERNAL_ERROR)
    // ==================================================================

    @Test
    void invalidResponseTrailersAreNotSentAndResetStream() throws Exception {
        start(null);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            int streamId = 1;
            for (String mode : List.of("bad-name", "bad-value", "forbidden", "stream-bad")) {
                client.sendGet(streamId, "/h2/trailer?mode=" + mode);
                H2TestClient.Response r = client.awaitEnd(streamId, 5_000);
                assertThat(r).as("mode=" + mode).isNotNull();
                assertThat(r.rstError).as("mode=" + mode + " → RST_STREAM(INTERNAL_ERROR)").isEqualTo(INTERNAL_ERROR);
                assertThat(r.headerFrames).as("mode=" + mode + "：不得发出非法 trailer / 任何 HEADERS").isZero();
                assertThat(r.statusHistory).isEmpty();
                assertThat(r.body.size()).isZero();
                assertThat(r.endStream).isTrue();
                streamId += 2;
            }
            // 连接仍可用：随后正常带 trailers 的响应成功
            client.sendGet(streamId, "/h2/trailer?mode=whole");
            H2TestClient.Response ok = client.await(streamId);
            assertThat(ok).isNotNull();
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.trailer("x-checksum")).isEqualTo("abc");
            assertThat(ok.endStream).isTrue();
        }
    }

    // ==================================================================
    // 7) 响应 trailers 生命周期语义：提交后 ISE / null 清除 / supplier 抛异常
    // ==================================================================

    @Test
    void responseTrailerLifecycleSemantics() throws Exception {
        AtomicReference<String> sink = new AtomicReference<>();
        start(sink);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();

            // 提交（首帧 flush）后 setTrailerFields → IllegalStateException；不再发送 trailers
            client.sendGet(1, "/h2/trailer?mode=after-commit");
            H2TestClient.Response committed = client.await(1);
            assertThat(committed).isNotNull();
            assertThat(committed.status).isEqualTo(200);
            assertThat(committed.bodyText()).isEqualTo("committed");
            assertThat(committed.trailerFrames).isZero();
            assertThat(committed.endStream).isTrue();
            assertThat(sink.get()).as("提交后 setTrailerFields 抛 IllegalStateException").isEqualTo("ise");

            // setTrailerFields(null) 清除已声明的 trailers → 不发 trailing HEADERS
            client.sendGet(3, "/h2/trailer?mode=cleared");
            H2TestClient.Response cleared = client.await(3);
            assertThat(cleared).isNotNull();
            assertThat(cleared.status).isEqualTo(200);
            assertThat(cleared.bodyText()).isEqualTo("cleared");
            assertThat(cleared.trailerFrames).isZero();
            assertThat(cleared.endStream).isTrue();

            // supplier 抛运行时异常 → 记录 warn、视为无 trailers，响应仍正常收尾
            client.sendGet(5, "/h2/trailer?mode=supplier-throws");
            H2TestClient.Response thrown = client.await(5);
            assertThat(thrown).isNotNull();
            assertThat(thrown.status).isEqualTo(200);
            assertThat(thrown.bodyText()).isEqualTo("still-ok");
            assertThat(thrown.trailerFrames).isZero();
            assertThat(thrown.endStream).isTrue();

            // supplier 返回 null → 无 trailers，正常 END_STREAM
            client.sendGet(7, "/h2/trailer?mode=null-map");
            H2TestClient.Response nullMap = client.await(7);
            assertThat(nullMap).isNotNull();
            assertThat(nullMap.status).isEqualTo(200);
            assertThat(nullMap.bodyText()).isEqualTo("null-map");
            assertThat(nullMap.trailerFrames).isZero();
            assertThat(nullMap.endStream).isTrue();
        }
    }
}
