package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.connector.ConnectorConfig;
import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * HTTP/2 P2-4 后续端到端测试（2026-12-26）：
 * <ul>
 *   <li><b>N7 h2 响应头严格化</b>：非法 name（空/空格/CRLF/NUL/非 ASCII）、非法 value（CRLF/NUL/其它 CTL/DEL）、
 *       非法 Server 配置 → 不发出任何非法头，流以 {@code RST_STREAM(INTERNAL_ERROR)} 结束，连接仍可服务后续请求；
 *       HTAB 值允许；整包与流式首帧两条路径均覆盖；</li>
 *   <li><b>Expect: 100-continue</b>：带请求体时先发 interim {@code :status=100}（无 END_STREAM），随后最终 200；
 *       无请求体（END_STREAM）不发 100；不支持的 Expect → 417（无 100），连接仍可用；</li>
 *   <li><b>响应体上限 + 写侧背压</b>：{@code owc.http2.maxResponseBodyBytes} 超限（整包/流式）→ RST；
 *       {@code owc.http2.writeQueueLimitBytes} + 小窗口且客户端不读 → 待发队列超限 → RST 并释放；
 *       正常读取的客户端大响应（小窗口、窗口更新）仍完整成功；</li>
 *   <li><b>声明 Content-Length 与实际字节一致性</b>：流式声明过长/过短 → RST（不发 END_STREAM 假装完成）；
 *       一致的流式响应仍成功；整包响应仍按实际体长重新生成 content-length；</li>
 *   <li><b>请求 trailers</b>：DATA 后带 END_STREAM 的尾随 HEADERS 被校验并接受（随请求体一起派发）；
 *       非法 trailers（伪头）→ 流错误；</li>
 *   <li><b>请求体仍全量缓冲</b>（非 multipart 普通请求；P2-4 未做项，见 http2-design.md §12.5）：既有行为回归。</li>
 *   <li><b>C m-4</b>：417 后已关闭流上的 DATA 仍归还连接级流控窗口，连接/后续大响应不受影响。</li>
 * </ul>
 */
class Http2FollowupIntegrationTest {

    private static final int INTERNAL_ERROR = 0x2;
    private static final int PROTOCOL_ERROR = 0x1;
    private static final String MAX_RESPONSE_BODY_PROPERTY = "owc.http2.maxResponseBodyBytes";
    private static final String WRITE_QUEUE_LIMIT_PROPERTY = "owc.http2.writeQueueLimitBytes";

    @TempDir
    Path tempDir;

    private OwcServer server;
    private final Map<String, String> savedProps = new HashMap<>();

    // ------------------------------------------------------------------
    // 测试 servlet
    // ------------------------------------------------------------------

    public static class FollowupServlet extends HttpServlet {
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
            String mode = query(req, "mode", "ok");
            int n = Integer.parseInt(query(req, "n", "500"));
            resp.setContentType("text/plain;charset=UTF-8");
            switch (mode) {
                case "ok" -> resp.getWriter().write("ok");
                case "echo" -> {
                    byte[] body = req.getInputStream().readAllBytes();
                    resp.getWriter().write("bodyLen=" + body.length + ";body="
                            + new String(body, StandardCharsets.UTF_8) + ";expect=" + req.getHeader("Expect"));
                }
                // ---- N7：非法响应头 name ----
                case "bad-name" -> {
                    resp.setHeader("X-Bad Name", "v");
                    resp.getWriter().write("ok");
                }
                case "bad-name-crlf" -> {
                    resp.setHeader("X-Bad\r\nInjected", "v");
                    resp.getWriter().write("ok");
                }
                case "bad-name-empty" -> {
                    resp.setHeader("", "v");
                    resp.getWriter().write("ok");
                }
                case "bad-name-nul" -> {
                    resp.setHeader("X-Bad\0Name", "v");
                    resp.getWriter().write("ok");
                }
                case "bad-name-nonascii" -> {
                    resp.setHeader("X-B\u00e4d", "v");
                    resp.getWriter().write("ok");
                }
                // ---- N7：非法响应头 value ----
                case "bad-value-crlf" -> {
                    resp.setHeader("X-Test", "ok\r\nX-Injected: 1");
                    resp.getWriter().write("ok");
                }
                case "bad-value-nul" -> {
                    resp.setHeader("X-Test", "a\0b");
                    resp.getWriter().write("ok");
                }
                case "bad-value-ctl" -> {
                    resp.setHeader("X-Test", "a\u0001b");
                    resp.getWriter().write("ok");
                }
                case "bad-value-del" -> {
                    resp.setHeader("X-Test", "a\u007fb");
                    resp.getWriter().write("ok");
                }
                case "htab-value" -> {
                    resp.setHeader("X-Test", "a\tb");
                    resp.getWriter().write("ok");
                }
                // ---- N7：流式首帧路径 ----
                case "stream-bad-name" -> {
                    resp.setHeader("X-Bad Name", "v");
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("first".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                case "stream-bad-value" -> {
                    resp.setHeader("X-Test", "ok\r\nX-Injected: 1");
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("first".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                // ---- 响应体上限 / 背压 ----
                case "big" -> {
                    resp.setContentLengthLong(n);
                    resp.getOutputStream().write(pattern(n));
                }
                case "stream-over-limit" -> {
                    resp.setContentLengthLong(n);
                    ServletOutputStream out = resp.getOutputStream();
                    out.write(pattern(n));
                    out.flush();
                }
                case "stream-big" -> {
                    resp.setContentLengthLong(n);
                    ServletOutputStream out = resp.getOutputStream();
                    out.write(pattern(n));
                    out.flush();
                }
                // ---- 声明 Content-Length 与实际字节一致性 ----
                case "stream-cl-short" -> {
                    resp.setContentLengthLong(100);
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("0123456789".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                case "stream-cl-long" -> {
                    resp.setContentLengthLong(10);
                    ServletOutputStream out = resp.getOutputStream();
                    out.write(pattern(20));
                    out.flush();
                }
                case "stream-cl-ok" -> {
                    resp.setContentLengthLong(18);
                    ServletOutputStream out = resp.getOutputStream();
                    out.write("first;".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    sleep(120);
                    out.write("second;third".getBytes(StandardCharsets.UTF_8));
                }
                case "bad-cl-nonstream" -> {
                    // 整包响应：应用声明错误的 Content-Length，h2 仍按实际体长重新生成（不信任声明值）
                    resp.setHeader("Content-Length", "999");
                    resp.getOutputStream().write("ok".getBytes(StandardCharsets.UTF_8));
                }
                default -> resp.sendError(400, "unknown mode");
            }
        }

        private static void sleep(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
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

    // ------------------------------------------------------------------
    // 启动 / 清理
    // ------------------------------------------------------------------

    private void setProperty(String key, String value) {
        if (!savedProps.containsKey(key)) {
            savedProps.put(key, System.getProperty(key));
        }
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private void startServer() throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .webapp(ctx -> ctx.addServlet("followup", FollowupServlet.class).addMapping("/h2/followup"))
                .start();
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
            for (Map.Entry<String, String> e : savedProps.entrySet()) {
                if (e.getValue() == null) {
                    System.clearProperty(e.getKey());
                } else {
                    System.setProperty(e.getKey(), e.getValue());
                }
            }
            savedProps.clear();
        }
    }

    /** 直接改 ConnectorConfig.serverHeader（server.json / builder 均未暴露该字符串，仅能通过单测注入非法值）。 */
    private void setServerHeaderForTest(String value) throws Exception {
        Field connectorField = OwcServer.class.getDeclaredField("connector");
        connectorField.setAccessible(true);
        Object connector = connectorField.get(server);
        Method endpointMethod = connector.getClass().getMethod("endpoint");
        Object endpoint = endpointMethod.invoke(connector);
        Method configMethod = endpoint.getClass().getMethod("config");
        ConnectorConfig config = (ConnectorConfig) configMethod.invoke(endpoint);
        Field serverHeaderField = ConnectorConfig.class.getDeclaredField("serverHeader");
        serverHeaderField.setAccessible(true);
        serverHeaderField.set(config, value);
    }

    // ------------------------------------------------------------------
    // 请求辅助
    // ------------------------------------------------------------------

    private static List<Hpack.Header> baseHeaders(String method, String path) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", method));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        return hs;
    }

    private static List<Hpack.Header> postHeaders(String path, String expect, String contentType,
                                                  String contentLength) {
        List<Hpack.Header> hs = baseHeaders("POST", path);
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

    /** 断言响应为「未发任何 HEADERS/DATA」的流错误 RST_STREAM(INTERNAL_ERROR)。 */
    private static void assertResetWithoutHeaders(H2TestClient.Response r) {
        assertThat(r).isNotNull();
        assertThat(r.rstError).as("非法响应头/超限 → RST_STREAM(INTERNAL_ERROR=2)").isEqualTo(INTERNAL_ERROR);
        assertThat(r.statusHistory).as("不得发出任何响应 HEADERS（无非法头泄漏）").isEmpty();
        assertThat(r.headers).as("不得发出任何响应头").isEmpty();
        assertThat(r.body.size()).as("不得发出任何响应体").isZero();
        assertThat(r.endStream).isTrue();
    }

    private static void assertNextRequestStillWorks(H2TestClient client, int streamId) throws IOException {
        client.sendGet(streamId, "/h2/followup?mode=ok");
        H2TestClient.Response ok = client.await(streamId);
        assertThat(ok.status).as("被中止的流之后，同连接上的新请求仍应正常").isEqualTo(200);
        assertThat(ok.bodyText()).isEqualTo("ok");
        assertThat(ok.rstError).isEqualTo(-1);
    }

    // ==================================================================
    // 1) N7 h2 响应头校验
    // ==================================================================

    @Test
    void invalidResponseHeaderNamesAreRejectedWithoutLeakingHeaders() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            int streamId = 1;
            for (String mode : List.of("bad-name", "bad-name-crlf", "bad-name-empty",
                    "bad-name-nul", "bad-name-nonascii")) {
                client.sendGet(streamId, "/h2/followup?mode=" + mode);
                H2TestClient.Response r = client.awaitEnd(streamId, 5_000);
                assertThat(r).as("mode=" + mode).isNotNull();
                assertResetWithoutHeaders(r);
                // 不泄漏 X-Injected / 非法名：没有任何 HEADERS 帧
                assertThat(r.headerFrames).as("mode=" + mode + " 不得发出 HEADERS").isZero();
                streamId += 2;
            }
            // 连接与流状态机未受影响：后续正常请求成功
            assertNextRequestStillWorks(client, streamId);
        }
    }

    @Test
    void invalidResponseHeaderValuesAreRejectedButHtabIsAllowed() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            int streamId = 1;
            for (String mode : List.of("bad-value-crlf", "bad-value-nul", "bad-value-ctl", "bad-value-del")) {
                client.sendGet(streamId, "/h2/followup?mode=" + mode);
                H2TestClient.Response r = client.awaitEnd(streamId, 5_000);
                assertThat(r).as("mode=" + mode).isNotNull();
                assertResetWithoutHeaders(r);
                assertThat(r.headerFrames).as("mode=" + mode + " 不得发出 HEADERS").isZero();
                streamId += 2;
            }
            // HTAB（0x09）是 RFC 9110 field-value 允许的空白：必须可发出且原样到达
            client.sendGet(streamId, "/h2/followup?mode=htab-value");
            H2TestClient.Response htab = client.await(streamId);
            assertThat(htab.status).isEqualTo(200);
            assertThat(htab.header("x-test")).isEqualTo("a\tb");
            assertThat(htab.bodyText()).isEqualTo("ok");
            assertNextRequestStillWorks(client, streamId + 2);
        }
    }

    @Test
    void invalidServerHeaderConfigIsRejectedWithoutLeakingHeaders() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // 1) CRLF 注入型 Server → 不发出 server / X-Injected，流 RST(INTERNAL_ERROR)
            setServerHeaderForTest("OWC\r\nX-Injected: 1");
            client.sendGet(1, "/h2/followup?mode=ok");
            H2TestClient.Response r1 = client.awaitEnd(1, 5_000);
            assertResetWithoutHeaders(r1);
            assertThat(r1.header("server")).isNull();
            assertThat(r1.header("x-injected")).isNull();

            // 2) NUL 型 Server → 同样 RST
            setServerHeaderForTest("OWC\0X");
            client.sendGet(3, "/h2/followup?mode=ok");
            H2TestClient.Response r3 = client.awaitEnd(3, 5_000);
            assertResetWithoutHeaders(r3);

            // 3) 合法 Server 恢复：正常响应带 server 头
            setServerHeaderForTest("OWC-test");
            client.sendGet(5, "/h2/followup?mode=ok");
            H2TestClient.Response ok = client.await(5);
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.header("server")).isEqualTo("OWC-test");
            assertThat(ok.bodyText()).isEqualTo("ok");
        }
    }

    @Test
    void invalidStreamingResponseHeadersAreRejectedWithRstWithoutHeaders() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/followup?mode=stream-bad-name");
            H2TestClient.Response r1 = client.awaitEnd(1, 5_000);
            assertThat(r1).isNotNull();
            assertResetWithoutHeaders(r1);
            assertThat(r1.headerFrames).isZero();

            client.sendGet(3, "/h2/followup?mode=stream-bad-value");
            H2TestClient.Response r3 = client.awaitEnd(3, 5_000);
            assertThat(r3).isNotNull();
            assertResetWithoutHeaders(r3);
            assertThat(r3.headerFrames).isZero();

            // 流式路径被中止后连接仍可服务后续普通请求
            assertNextRequestStillWorks(client, 5);
        }
    }

    // ==================================================================
    // 2) Expect: 100-continue
    // ==================================================================

    @Test
    void expect100ContinueSendsInterim100BeforeBodyThenFinalResponse() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            String payload = "hello world";
            client.sendHeaders(1, postHeaders("/h2/followup?mode=echo", "100-continue",
                    "text/plain", Integer.toString(payload.length())), false);

            // 未发请求体：服务端先回 interim 100（无 END_STREAM），不提前派发
            H2TestClient.Response interim = client.awaitStatus(1, 100, 3_000);
            assertThat(interim).isNotNull();
            assertThat(interim.statusHistory).containsExactly(100);
            assertThat(interim.headerFrames).isEqualTo(1);
            assertThat(interim.endStream).as("interim 100 绝不能带 END_STREAM").isFalse();
            assertThat(interim.status).as("final 响应尚未发出").isEqualTo(-1);

            // 客户端收到 100 后再发请求体（END_STREAM）→ 最终 200 正常
            client.sendData(1, payload.getBytes(StandardCharsets.UTF_8), true);
            H2TestClient.Response fin = client.await(1);
            assertThat(fin.status).isEqualTo(200);
            assertThat(fin.endStream).isTrue();
            assertThat(fin.bodyText()).isEqualTo("bodyLen=11;body=hello world;expect=100-continue");
            assertThat(fin.statusHistory).as("100 之后才是最终 200（不冲突）").containsExactly(100, 200);
            assertThat(fin.headerFrames).isEqualTo(2);
        }
    }

    @Test
    void expect100ContinueOnBodylessRequestSendsNoInterim100() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // GET 带 END_STREAM + Expect: 100-continue：没有请求体，无需 100
            client.sendGet(1, "/h2/followup?mode=ok", Map.of("expect", "100-continue"));
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.statusHistory).containsExactly(200);
            assertThat(r.headerFrames).isEqualTo(1);
            assertThat(r.endStream).isTrue();
        }
    }

    @Test
    void unsupportedExpectValuesGet417WithoutInterim100() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();

            client.sendHeaders(1, postHeaders("/h2/followup?mode=echo", "something-else",
                    "text/plain", "3"), false);
            H2TestClient.Response r1 = client.awaitEnd(1, 5_000);
            assertThat(r1).isNotNull();
            assertThat(r1.status).as("不支持的 Expect → 417").isEqualTo(417);
            assertThat(r1.statusHistory).containsExactly(417);
            assertThat(r1.endStream).isTrue();
            assertThat(r1.bodyText()).contains("417");

            // 混合值（含 100-continue 但还有未知 token）也不受支持 → 417
            client.sendHeaders(3, postHeaders("/h2/followup?mode=echo", "100-continue, foo",
                    "text/plain", "3"), false);
            H2TestClient.Response r3 = client.awaitEnd(3, 5_000);
            assertThat(r3).isNotNull();
            assertThat(r3.status).isEqualTo(417);
            assertThat(r3.statusHistory).containsExactly(417);

            // 被 417 拒绝的流随后仍可发 DATA（服务端忽略未知流）；连接与后续正常请求不受影响
            client.sendData(1, "abc".getBytes(StandardCharsets.UTF_8), true);
            client.sendData(3, "abc".getBytes(StandardCharsets.UTF_8), true);
            assertNextRequestStillWorks(client, 5);
        }
    }

    // ==================================================================
    // 3) 响应体上限 + 写侧背压
    // ==================================================================

    @Test
    void responseBodyOverLimitIsResetForWholeAndStreamingResponses() throws Exception {
        setProperty(MAX_RESPONSE_BODY_PROPERTY, "100");
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();

            // 整包路径（500 字节 < 默认 8 KiB 缓冲 → 不流式）：500 > 100 → RST，未发任何 HEADERS
            client.sendGet(1, "/h2/followup?mode=big&n=500");
            H2TestClient.Response r1 = client.awaitEnd(1, 5_000);
            assertThat(r1).isNotNull();
            assertResetWithoutHeaders(r1);
            assertThat(r1.headerFrames).isZero();

            // 流式路径（显式 flush）：先发 200 HEADERS，写入 2000 > 100 → RST(INTERNAL_ERROR)，体不发出
            client.sendGet(3, "/h2/followup?mode=stream-over-limit&n=2000");
            H2TestClient.Response r3 = client.awaitEnd(3, 5_000);
            assertThat(r3).isNotNull();
            assertThat(r3.status).isEqualTo(200);
            assertThat(r3.rstError).isEqualTo(INTERNAL_ERROR);
            assertThat(r3.endStream).isTrue();
            assertThat(r3.body.size()).as("超限响应体不得发出").isZero();

            // 未超限的小响应仍正常（整包）
            client.sendGet(5, "/h2/followup?mode=ok");
            H2TestClient.Response ok = client.await(5);
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.bodyText()).isEqualTo("ok");
            assertThat(ok.rstError).isEqualTo(-1);

            // 未超限的流式响应仍正常（完整发出并 END_STREAM）
            client.sendGet(7, "/h2/followup?mode=stream-cl-ok");
            H2TestClient.Response streamed = client.await(7);
            assertThat(streamed.status).isEqualTo(200);
            assertThat(streamed.rstError).isEqualTo(-1);
            assertThat(streamed.endStream).isTrue();
            assertThat(streamed.bodyText()).isEqualTo("first;second;third");
        }
    }

    @Test
    void writeQueueLimitResetsStreamWhenClientStopsReading() throws Exception {
        setProperty(MAX_RESPONSE_BODY_PROPERTY, "0"); // 关闭响应体上限，单独验证写侧队列上限
        setProperty(WRITE_QUEUE_LIMIT_PROPERTY, "8192");
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            // 小初始流窗口 1024 + 客户端不归还窗口（不读）
            client.connectPriorKnowledge(0x4, 1024);
            client.setAutoWindowUpdate(false);
            client.sendGet(1, "/h2/followup?mode=stream-big&n=64000");
            H2TestClient.Response r = client.awaitEnd(1, 5_000);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.rstError).as("窗口不足且待发队列 > writeQueueLimitBytes → RST_STREAM(INTERNAL_ERROR)")
                    .isEqualTo(INTERNAL_ERROR);
            assertThat(r.endStream).isTrue();
            assertThat(r.body.size()).as("仅窗口允许的字节被发出，其余被释放").isLessThanOrEqualTo(1024);

            // 流被中止后连接仍可用：恢复窗口更新，新请求成功
            client.setAutoWindowUpdate(true);
            assertNextRequestStillWorks(client, 3);
        }
    }

    @Test
    void largeResponseForReadingClientStillSucceedsWithSmallInitialWindow() throws Exception {
        setProperty(MAX_RESPONSE_BODY_PROPERTY, "0");
        startServer(); // 默认 writeQueueLimitBytes=4 MiB
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge(0x4, 1024); // 小流窗口 + 自动 WINDOW_UPDATE（正常读取的客户端）
            client.sendGet(1, "/h2/followup?mode=stream-big&n=100000");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.rstError).as("正常读取的客户端不应触发队列上限").isEqualTo(-1);
            assertThat(r.endStream).isTrue();
            assertThat(r.body.toByteArray()).isEqualTo(pattern(100_000));
            assertThat(r.dataFrames).isGreaterThan(1);
            assertThat(r.maxDataFrameLength).isLessThanOrEqualTo(1024);
        }
    }

    // ==================================================================
    // 声明 Content-Length 与实际字节一致性
    // ==================================================================

    @Test
    void streamingDeclaredContentLengthMismatchIsReset() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();

            // 声明 100、实际只写 10 并 flush：不能发 END_STREAM 假装完成 → RST(INTERNAL_ERROR)
            client.sendGet(1, "/h2/followup?mode=stream-cl-short");
            H2TestClient.Response r1 = client.awaitEnd(1, 5_000);
            assertThat(r1).isNotNull();
            assertThat(r1.status).as("HEADERS 已先发出").isEqualTo(200);
            assertThat(r1.rstError).as("实际字节少于声明 Content-Length → RST").isEqualTo(INTERNAL_ERROR);
            assertThat(r1.endStream).isTrue();
            assertThat(r1.header("content-length")).isEqualTo("100");
            assertThat(r1.body.toByteArray()).isEqualTo("0123456789".getBytes(StandardCharsets.UTF_8));

            // 声明 10、实际写 20：超过声明值的 DATA 不会发出 → RST
            client.sendGet(3, "/h2/followup?mode=stream-cl-long");
            H2TestClient.Response r3 = client.awaitEnd(3, 5_000);
            assertThat(r3).isNotNull();
            assertThat(r3.status).isEqualTo(200);
            assertThat(r3.rstError).isEqualTo(INTERNAL_ERROR);
            assertThat(r3.endStream).isTrue();
            assertThat(r3.body.size()).as("超过声明 Content-Length 的字节不得发出").isZero();

            // 声明 18、实际写 18（分两块）→ 仍正常成功
            client.sendGet(5, "/h2/followup?mode=stream-cl-ok");
            H2TestClient.Response ok = client.await(5);
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.rstError).isEqualTo(-1);
            assertThat(ok.endStream).isTrue();
            assertThat(ok.header("content-length")).isEqualTo("18");
            assertThat(ok.bodyText()).isEqualTo("first;second;third");
        }
    }

    @Test
    void nonStreamingContentLengthIsRegeneratedFromActualBody() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // 应用声明 Content-Length: 999 但实际只写 2 字节（整包路径）→ h2 重新生成 content-length: 2
            client.sendGet(1, "/h2/followup?mode=bad-cl-nonstream");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.rstError).isEqualTo(-1);
            assertThat(r.header("content-length")).isEqualTo("2");
            assertThat(r.bodyText()).isEqualTo("ok");
            assertThat(r.endStream).isTrue();
        }
    }

    // ==================================================================
    // 请求 trailers
    // ==================================================================

    @Test
    void requestTrailersAreValidatedAndAcceptedWithEndStream() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            List<Hpack.Header> hs = postHeaders("/h2/followup?mode=echo", null, "text/plain", "3");
            hs.add(new Hpack.Header("te", "trailers"));
            client.sendHeaders(1, hs, false);
            client.sendData(1, "abc".getBytes(StandardCharsets.UTF_8), false);
            // DATA 之后带 END_STREAM 的尾随 HEADERS（trailers）：接受并随 END_STREAM 派发
            List<Hpack.Header> trailers = new ArrayList<>();
            trailers.add(new Hpack.Header("x-checksum", "123"));
            trailers.add(new Hpack.Header("x-trailer-note", "ok"));
            client.sendHeaders(1, trailers, true);
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.rstError).isEqualTo(-1);
            assertThat(r.bodyText()).isEqualTo("bodyLen=3;body=abc;expect=null");
            assertThat(r.endStream).isTrue();

            // 非法 trailers（伪头）→ 流错误 PROTOCOL_ERROR，连接仍可服务后续请求
            List<Hpack.Header> hs3 = postHeaders("/h2/followup?mode=echo", null, "text/plain", "1");
            client.sendHeaders(3, hs3, false);
            client.sendData(3, "x".getBytes(StandardCharsets.UTF_8), false);
            List<Hpack.Header> bad = new ArrayList<>();
            bad.add(new Hpack.Header(":path", "/evil"));
            client.sendHeaders(3, bad, true);
            H2TestClient.Response badR = client.awaitEnd(3, 5_000);
            assertThat(badR).isNotNull();
            assertThat(badR.rstError).as("trailers 中带伪头 → 流错误 PROTOCOL_ERROR").isEqualTo(PROTOCOL_ERROR);
            assertThat(badR.endStream).isTrue();

            assertNextRequestStillWorks(client, 5);
        }
    }

    @Test
    void requestTrailersWithIllegalValueCharactersAreRejected() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // CR/LF in trailer value → PROTOCOL_ERROR（RFC 9113 §8.2.1 / RFC 9110 field-value）
            List<Hpack.Header> hs = postHeaders("/h2/followup?mode=echo", null, "text/plain", "1");
            client.sendHeaders(1, hs, false);
            client.sendData(1, "x".getBytes(StandardCharsets.UTF_8), false);
            List<Hpack.Header> bad = new ArrayList<>();
            bad.add(new Hpack.Header("x-note", "a\r\nb"));
            client.sendHeaders(1, bad, true);
            H2TestClient.Response r = client.awaitEnd(1, 5_000);
            assertThat(r).isNotNull();
            assertThat(r.rstError).as("trailer value 含 CR/LF → PROTOCOL_ERROR").isEqualTo(PROTOCOL_ERROR);
            assertThat(r.endStream).isTrue();

            // NUL 同样拒绝
            List<Hpack.Header> hs3 = postHeaders("/h2/followup?mode=echo", null, "text/plain", "1");
            client.sendHeaders(3, hs3, false);
            client.sendData(3, "y".getBytes(StandardCharsets.UTF_8), false);
            List<Hpack.Header> bad3 = new ArrayList<>();
            bad3.add(new Hpack.Header("x-note", "a\u0000b"));
            client.sendHeaders(3, bad3, true);
            H2TestClient.Response r3 = client.awaitEnd(3, 5_000);
            assertThat(r3).isNotNull();
            assertThat(r3.rstError).as("trailer value 含 NUL → PROTOCOL_ERROR").isEqualTo(PROTOCOL_ERROR);

            assertNextRequestStillWorks(client, 5);
        }
    }

    @Test
    void requestTrailersWithoutEndStreamAreRejected() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            List<Hpack.Header> hs = postHeaders("/h2/followup?mode=echo", null, "text/plain", "1");
            client.sendHeaders(1, hs, false);
            client.sendData(1, "x".getBytes(StandardCharsets.UTF_8), false);
            client.sendHeaders(1, List.of(new Hpack.Header("x-checksum", "1")), false); // 无 END_STREAM
            H2TestClient.Response r = client.awaitEnd(1, 5_000);
            assertThat(r).isNotNull();
            assertThat(r.rstError).as("trailers 必须带 END_STREAM → PROTOCOL_ERROR").isEqualTo(PROTOCOL_ERROR);
            assertThat(r.endStream).isTrue();

            // 连接仍可用
            assertNextRequestStillWorks(client, 3);
        }
    }

    // ==================================================================
    // 既有行为回归：请求体仍全量缓冲（P2-4 未做项）
    // ==================================================================

    @Test
    void requestBodyIsStillFullyBufferedBeforeDispatch() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            List<Hpack.Header> hs = postHeaders("/h2/followup?mode=echo", null, "text/plain", "6");
            client.sendHeaders(1, hs, false);
            client.sendData(1, "abc".getBytes(StandardCharsets.UTF_8), false);
            // 未 END_STREAM 前不得派发（应用未执行；无响应头）
            Thread.sleep(150);
            H2TestClient.Response before = client.awaitHeaders(1, 120);
            assertThat(before == null || before.status == -1).isTrue();
            client.sendData(1, "def".getBytes(StandardCharsets.UTF_8), true);
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText()).isEqualTo("bodyLen=6;body=abcdef;expect=null");
        }
    }

    // ==================================================================
    // C m-4：417 后 DATA 仍须计入并归还连接级流控窗口（RFC 9113 §6.9.1）
    // ==================================================================

    @Test
    void dataAfter417ReturnsConnectionWindowAndConnectionStaysUsable() throws Exception {
        startServer();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // 不支持的 Expect → 417 最终响应、不建流、不派发（流已关闭）；客户端随后继续发在途请求体 DATA
            client.sendHeaders(1, postHeaders("/h2/followup?mode=echo", "something-else", "text/plain", "100000"),
                    false);
            H2TestClient.Response r1 = client.awaitEnd(1, 5_000);
            assertThat(r1).isNotNull();
            assertThat(r1.status).isEqualTo(417);
            assertThat(r1.endStream).isTrue();

            long before = client.connectionWindowUpdates;
            // 5 × 16384 = 81920 > 默认连接窗口 65535：若不为已关闭流上的 DATA 归还连接窗口，窗口会被耗尽
            byte[] chunk = new byte[16_384];
            for (int i = 0; i < 5; i++) {
                client.sendData(1, chunk, i == 4);
            }
            // 后续正常请求：其响应帧之前会先读到服务端归还的连接级 WINDOW_UPDATE
            client.sendGet(3, "/h2/followup?mode=ok");
            H2TestClient.Response ok = client.await(3);
            assertThat(ok).isNotNull();
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.bodyText()).isEqualTo("ok");
            assertThat(client.connectionWindowUpdates - before)
                    .as("417 后已关闭流上收到的 DATA 字节必须计入并归还连接级流控窗口（RFC 9113 §6.9.1）")
                    .isGreaterThanOrEqualTo(5L * 16_384);
            assertThat(client.streamWindowUpdates.getOrDefault(1, 0L))
                    .as("已关闭流无需归还流级窗口").isZero();

            // 连接窗口未被泄漏：再来一次大响应（> 65535）仍能完整传输
            client.sendGet(5, "/h2/followup?mode=big&n=100000");
            H2TestClient.Response big = client.await(5);
            assertThat(big).isNotNull();
            assertThat(big.status).isEqualTo(200);
            assertThat(big.rstError).isEqualTo(-1);
            assertThat(big.endStream).isTrue();
            assertThat(big.body.toByteArray()).isEqualTo(pattern(100_000));
        }
    }
}
