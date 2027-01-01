package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.CloseReason;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.PongMessage;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WFrame;
import com.openweb.owc.websocket.WsFrameEncoder;
import com.openweb.owc.websocket.WsUpgradeProtocol;

/**
 * RFC 8441 — WebSocket over HTTP/2 端到端测试（2026-12-26，task-12）：
 *
 * <ul>
 *   <li>服务端 SETTINGS 宣告 {@code SETTINGS_ENABLE_CONNECT_PROTOCOL(0x8)=1}；客户端该参数按 RFC 8441 §3
 *       解析/校验（非法值 → 连接错误 PROTOCOL_ERROR；1→0 违规 → PROTOCOL_ERROR；未发送不影响服务端）。</li>
 *   <li>扩展 CONNECT（{@code :method=CONNECT} + {@code :protocol=websocket} + {@code :scheme}/{@code :path}/
 *       {@code :authority}）：{@code :status 200} + {@code Sec-WebSocket-Accept}（客户端仍带 key 时）+
 *       子协议 + permessage-deflate；DATA 帧载荷即 WebSocket 帧（客户端→服务端掩码、服务端→客户端不掩码）。</li>
 *   <li>@ServerEndpoint 文本/二进制 echo、分片、ping→pong、close 握手、END_STREAM、RST_STREAM、
 *       路径参数、Session.getRequestURI/参数、@OnOpen/@OnClose、Configurator 三钩子、程序化
 *       ServerEndpointConfig。</li>
 *   <li>拒绝：普通 CONNECT → 501；未知 :protocol → 501；无端点 → 404；缺版本 → 426；非法 key → 400；
 *       非法伪头 → RST_STREAM(PROTOCOL_ERROR)/400；握手前 END_STREAM → 400。</li>
 *   <li>流控：大消息按 peer MAX_FRAME_SIZE 切 DATA 帧，受连接/流窗口约束并在 WINDOW_UPDATE 后续发；
 *       同一 HTTP/2 连接上多条 WS 隧道 + 普通 GET 多路复用。</li>
 * </ul>
 */
class WebSocketHttp2IntegrationTest {

    private static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZg==";

    @TempDir
    Path tempDir;

    private OwcServer server;
    private final List<H2TestClient> clients = new ArrayList<>();

    // ==================================================================
    // 夹具
    // ==================================================================

    public static class H2HelloServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("h2-hello-ok");
        }
    }

    @ServerEndpoint(value = "/h2ws/echo/{room}", subprotocols = {"chat", "superchat"})
    public static class H2EchoEndpoint {
        static final AtomicReference<String> OPEN_INFO = new AtomicReference<>();
        static final AtomicReference<String> CLOSED_INFO = new AtomicReference<>();
        static final List<String> CLOSED_EVENTS = new CopyOnWriteArrayList<>();
        static final AtomicInteger OPEN_COUNT = new AtomicInteger();
        static final AtomicReference<String> PONG_INFO = new AtomicReference<>();

        private String room;
        private Session session;

        @OnOpen
        public void onOpen(Session session, EndpointConfig config) {
            this.session = session;
            this.room = session.getPathParameters().get("room");
            OPEN_COUNT.incrementAndGet();
            OPEN_INFO.set("room=" + room
                    + "|query=" + session.getQueryString()
                    + "|sub=" + session.getNegotiatedSubprotocol()
                    + "|uri=" + session.getRequestURI()
                    + "|pathParams=" + session.getPathParameters()
                    + "|params=" + session.getRequestParameterMap()
                    + "|exts=" + session.getNegotiatedExtensions());
            try {
                // 服务端在 @OnOpen 内主动发消息：验证 200 响应头 → DATA 顺序与 Poller 线程 @OnOpen
                session.getBasicRemote().sendText("open:" + room);
            } catch (IOException e) {
                throw new IllegalStateException("send greeting failed", e);
            }
        }

        @OnMessage
        public void onText(String message, Session session) throws IOException {
            if ("server-close".equals(message)) {
                session.close(new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, "server-by"));
                return;
            }
            session.getBasicRemote().sendText("text:" + room + ":" + message);
        }

        @OnMessage
        public void onBinary(byte[] data, Session session) throws IOException {
            byte[] reply = new byte[data.length + 1];
            reply[0] = 5;
            System.arraycopy(data, 0, reply, 1, data.length);
            session.getBasicRemote().sendBinary(ByteBuffer.wrap(reply));
        }

        @OnMessage
        public void onPong(PongMessage pong) {
            ByteBuffer buffer = pong.getApplicationData();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            PONG_INFO.set("pong:" + new String(bytes, StandardCharsets.UTF_8));
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            String info = reason.getCloseCode().getCode() + ":" + reason.getReasonPhrase();
            CLOSED_INFO.set(info);
            CLOSED_EVENTS.add(info);
        }
    }

    /** 程序化 ServerEndpointConfig 端点（不带 @ServerEndpoint 注解；路径模板 /h2prog/{room}）。 */
    public static class H2ProgEndpoint {
        static final AtomicReference<String> OPEN_INFO = new AtomicReference<>();
        String createdBy = "default";

        @OnOpen
        public void onOpen(Session session, EndpointConfig config) {
            OPEN_INFO.set("room=" + session.getPathParameters().get("room")
                    + "|token=" + config.getUserProperties().get("token")
                    + "|createdBy=" + createdBy
                    + "|sub=" + session.getNegotiatedSubprotocol()
                    + "|uri=" + session.getRequestURI());
        }

        @OnMessage
        public String onText(String message, Session session) {
            return "prog:" + session.getPathParameters().get("room") + ":"
                    + session.getUserProperties().get("token") + ":" + message;
        }
    }

    public static final class H2Configurator extends ServerEndpointConfig.Configurator {
        static final AtomicInteger ORIGIN_CHECKS = new AtomicInteger();
        static final AtomicInteger INSTANCES = new AtomicInteger();
        static final AtomicReference<String> MODIFY_INFO = new AtomicReference<>();

        @Override
        public boolean checkOrigin(String originHeaderValue) {
            ORIGIN_CHECKS.incrementAndGet();
            return !"http://denied.example".equals(originHeaderValue);
        }

        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request,
                                    HandshakeResponse response) {
            List<String> client = request.getHeaders().get("X-Client");
            MODIFY_INFO.set("uri=" + request.getRequestURI()
                    + "|query=" + request.getQueryString()
                    + "|client=" + (client == null || client.isEmpty() ? "missing" : client.get(0))
                    + "|token=" + request.getParameterMap().get("token"));
            sec.getUserProperties().put("token", "tok-from-h1or2");
            response.getHeaders().put("X-H2-Hook", List.of("yes"));
            // 握手关键头不能被 Configurator 覆盖（与 HTTP/1.1 101 相同规则）
            response.getHeaders().put("Sec-WebSocket-Accept", List.of("hijack"));
            response.getHeaders().put("Sec-WebSocket-Protocol", List.of("hijack"));
        }

        @Override
        public <T> T getEndpointInstance(Class<T> endpointClass) throws InstantiationException {
            INSTANCES.incrementAndGet();
            try {
                T instance = endpointClass.getDeclaredConstructor().newInstance();
                if (instance instanceof H2ProgEndpoint endpoint) {
                    endpoint.createdBy = "configurator";
                }
                return instance;
            } catch (ReflectiveOperationException e) {
                InstantiationException failure = new InstantiationException(
                        "Cannot instantiate " + endpointClass.getName());
                failure.initCause(e);
                throw failure;
            }
        }
    }

    // ==================================================================
    // 生命周期 / 辅助
    // ==================================================================

    @AfterEach
    void tearDown() throws Exception {
        for (H2TestClient client : clients) {
            try {
                client.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
        clients.clear();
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

    private static void resetState() {
        H2EchoEndpoint.OPEN_INFO.set(null);
        H2EchoEndpoint.CLOSED_INFO.set(null);
        H2EchoEndpoint.CLOSED_EVENTS.clear();
        H2EchoEndpoint.OPEN_COUNT.set(0);
        H2EchoEndpoint.PONG_INFO.set(null);
        H2ProgEndpoint.OPEN_INFO.set(null);
        H2Configurator.ORIGIN_CHECKS.set(0);
        H2Configurator.INSTANCES.set(0);
        H2Configurator.MODIFY_INFO.set(null);
    }

    private OwcServer startWebSocketServer() throws Exception {
        resetState();
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .websocket(H2EchoEndpoint.class)
                .webapp(ctx -> ctx.addServlet("h2-hello", H2HelloServlet.class).addMapping("/h2/hello"))
                .start();
        return server;
    }

    private H2TestClient connect() throws IOException {
        H2TestClient h2 = new H2TestClient(server.port());
        clients.add(h2);
        return h2;
    }

    private static H2TestClient.Response connectOk(H2TestClient h2, int streamId, String path,
                                                   Map<String, String> headers) throws IOException {
        h2.sendConnect(streamId, "websocket", path, headers);
        H2TestClient.Response r = h2.awaitHeaders(streamId, 8000);
        assertThat(r).as("response headers on stream " + streamId).isNotNull();
        assertThat(r.status).as(":status on stream " + streamId).isEqualTo(200);
        assertThat(r.endStream).as("200 handshake must not END_STREAM").isFalse();
        return r;
    }

    private static byte[] closePayload(int code, String reason) {
        byte[] r = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[2 + r.length];
        p[0] = (byte) (code >>> 8);
        p[1] = (byte) code;
        System.arraycopy(r, 0, p, 2, r.length);
        return p;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        fail("Timed out waiting for " + what);
    }

    // ==================================================================
    // WebSocket-over-HTTP/2 测试客户端：把流上累计的 DATA 字节解析为 WS 帧
    // ==================================================================

    private static final class Parsed {
        final WFrame frame;
        final int next;
        final boolean masked;

        Parsed(WFrame frame, int next, boolean masked) {
            this.frame = frame;
            this.next = next;
            this.masked = masked;
        }
    }

    private static final class H2Ws {
        final H2TestClient h2;
        final int streamId;
        int cursor;

        H2Ws(H2TestClient h2, int streamId) {
            this.h2 = h2;
            this.streamId = streamId;
        }

        /** 读取下一枚完整 WS 帧（跨 DATA 帧聚合；服务端帧必须不掩码）。 */
        WFrame next() throws IOException {
            long deadline = System.currentTimeMillis() + 8000;
            while (true) {
                H2TestClient.Response r = h2.response(streamId);
                byte[] all = r == null ? new byte[0] : r.body.toByteArray();
                Parsed p = tryParse(all, cursor);
                if (p != null) {
                    assertThat(p.masked).as("server→client WebSocket frame must not be masked").isFalse();
                    cursor = p.next;
                    return p.frame;
                }
                if (r != null && (r.endStream || r.rstError >= 0)) {
                    throw new AssertionError("h2 stream " + streamId + " ended before a complete WS frame (cursor="
                            + cursor + ", body=" + all.length + ", rst=" + r.rstError + ")");
                }
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError("timed out waiting for WS frame on stream " + streamId
                            + " (cursor=" + cursor + ", body=" + all.length + ")");
                }
                h2.awaitBody(streamId, all.length + 1, 150);
            }
        }

        /** 读取下一枚数据消息帧；若 RSV1（permessage-deflate）则解压载荷后返回。 */
        WFrame nextMessage() throws IOException {
            WFrame f = next();
            if (!f.rsv1) {
                return f;
            }
            byte[] inflated = WebSocketEnhancementIntegrationTest.inflate(f.payload);
            return new WFrame(f.fin, true, f.opcode, inflated);
        }

        void assertFullyConsumed() throws IOException {
            H2TestClient.Response r = h2.response(streamId);
            byte[] all = r == null ? new byte[0] : r.body.toByteArray();
            assertThat(cursor).as("all WS bytes on stream " + streamId + " consumed").isEqualTo(all.length);
        }

        void sendText(String text) throws IOException {
            sendRawFrame(true, false, 1, text.getBytes(StandardCharsets.UTF_8), false);
        }

        void sendBinary(byte[] data) throws IOException {
            sendRawFrame(true, false, 2, data, false);
        }

        void sendRawFrame(boolean fin, boolean rsv1, int opcode, byte[] payload, boolean endStream)
                throws IOException {
            byte[] ws = WsFrameEncoder.encodeMasked(fin, rsv1, opcode, payload, null);
            sendWsBytes(ws, endStream);
        }

        /** WS 字节按 ≤8KB 切成多个 DATA 帧（客户端不实现发送流控；单帧不得超过服务端默认 MAX_FRAME_SIZE=16384）。 */
        void sendWsBytes(byte[] wsBytes, boolean endStream) throws IOException {
            if (wsBytes.length == 0) {
                h2.sendData(streamId, new byte[0], endStream);
                return;
            }
            int chunk = 8192;
            for (int off = 0; off < wsBytes.length; off += chunk) {
                int n = Math.min(chunk, wsBytes.length - off);
                byte[] part = new byte[n];
                System.arraycopy(wsBytes, off, part, 0, n);
                boolean last = off + n >= wsBytes.length;
                h2.sendData(streamId, part, endStream && last);
            }
        }

        void sendClose(int code, String reason, boolean endStream) throws IOException {
            sendRawFrame(true, false, 8, closePayload(code, reason), endStream);
        }
    }

    private static Parsed tryParse(byte[] all, int off) {
        if (all.length - off < 2) {
            return null;
        }
        int b0 = all[off] & 0xff;
        int b1 = all[off + 1] & 0xff;
        boolean fin = (b0 & 0x80) != 0;
        boolean rsv1 = (b0 & 0x40) != 0;
        int opcode = b0 & 0x0f;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7f;
        int p = off + 2;
        if (len == 126) {
            if (all.length - p < 2) {
                return null;
            }
            len = ((all[p] & 0xff) << 8) | (all[p + 1] & 0xff);
            p += 2;
        } else if (len == 127) {
            if (all.length - p < 8) {
                return null;
            }
            len = 0;
            for (int i = 0; i < 8; i++) {
                len = (len << 8) | (all[p + i] & 0xff);
            }
            p += 8;
        }
        byte[] mask = null;
        if (masked) {
            if (all.length - p < 4) {
                return null;
            }
            mask = new byte[] {all[p], all[p + 1], all[p + 2], all[p + 3]};
            p += 4;
        }
        if (len > 64L * 1024 * 1024 || all.length - p < len) {
            return null;
        }
        byte[] payload = new byte[(int) len];
        System.arraycopy(all, p, payload, 0, (int) len);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        return new Parsed(new WFrame(fin, rsv1, opcode, payload), p + (int) len, masked);
    }

    // ==================================================================
    // 1) SETTINGS_ENABLE_CONNECT_PROTOCOL
    // ==================================================================

    @Test
    void serverSettingsAdvertiseEnableConnectProtocol() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge();
            h2.sendGet(1, "/h2/hello");
            H2TestClient.Response r = h2.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText()).isEqualTo("h2-hello-ok");
            assertThat(h2.serverSetting(0x8)).as("SETTINGS_ENABLE_CONNECT_PROTOCOL").isEqualTo(1L);
            assertThat(h2.serverSetting(0x3)).as("SETTINGS_MAX_CONCURRENT_STREAMS").isNotNull();
        }
    }

    @Test
    void enableConnectProtocolSettingSemantics() throws Exception {
        startWebSocketServer();

        // (1) 客户端未发送 SETTINGS_ENABLE_CONNECT_PROTOCOL：RFC 8441 §3「Receipt of this parameter by a
        //     server does not have any impact」→ 服务端仍接受扩展 CONNECT（服务端已在自己的 SETTINGS 宣告 =1）。
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge();
            h2.sendConnect(1, "websocket", "/h2ws/echo/nosetting",
                    Map.of("sec-websocket-version", "13"));
            H2TestClient.Response r = h2.awaitHeaders(1, 8000);
            assertThat(r.status).isEqualTo(200);
            H2Ws ws = new H2Ws(h2, 1);
            assertThat(ws.next().text()).isEqualTo("open:nosetting");
            ws.sendText("accepted");
            assertThat(ws.next().text()).isEqualTo("text:nosetting:accepted");
            ws.sendClose(1000, "bye", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
        }

        // (2) 客户端 SETTINGS_ENABLE_CONNECT_PROTOCOL 值非法（2）：值必须为 0/1 → 连接错误 PROTOCOL_ERROR。
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            h2.sendGet(1, "/h2/hello");
            assertThat(h2.await(1).status).isEqualTo(200);
            h2.sendSettings(0x8, 2);
            List<String> goaways = h2.awaitGoaway(5000);
            assertThat(goaways).isNotEmpty();
            assertThat(goaways).anySatisfy(g -> assertThat(g).endsWith("error=1"));
        }

        // (3) 先前发过 1 又发 0（RFC 8441 §3 禁止）→ 连接错误 PROTOCOL_ERROR。
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            h2.sendGet(1, "/h2/hello");
            assertThat(h2.await(1).status).isEqualTo(200);
            h2.sendSettings(0x8, 0);
            List<String> goaways = h2.awaitGoaway(5000);
            assertThat(goaways).isNotEmpty();
            assertThat(goaways).anySatisfy(g -> assertThat(g).endsWith("error=1"));
        }
    }

    // ==================================================================
    // 2) 扩展 CONNECT 握手 + 文本 echo + 路径参数/子协议/Session
    // ==================================================================

    @Test
    void extendedConnectEchoesTextWithPathParamsSubprotocolAndSessionInfo() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("sec-websocket-version", "13");
            headers.put("sec-websocket-key", KEY);
            headers.put("sec-websocket-protocol", "chat, superchat");
            headers.put("origin", "http://ok.example");
            headers.put("x-probe", "p1");
            h2.sendConnect(1, "websocket", "/h2ws/echo/roomA?token=t1&x=2", headers);

            H2TestClient.Response r = h2.awaitHeaders(1, 8000);
            assertThat(r).isNotNull();
            assertThat(r.status).isEqualTo(200);
            assertThat(r.endStream).isFalse();
            assertThat(r.rstError).isEqualTo(-1);
            assertThat(r.header("sec-websocket-accept")).isEqualTo(WsUpgradeProtocol.acceptKey(KEY));
            assertThat(r.header("sec-websocket-protocol")).isEqualTo("chat");
            assertThat(r.header("sec-websocket-extensions")).isNull();
            assertThat(r.headers).doesNotContainKey("content-length");
            assertThat(r.headers).doesNotContainKey("upgrade");
            assertThat(r.headers).doesNotContainKey("connection");

            H2Ws ws = new H2Ws(h2, 1);
            WFrame greeting = ws.next();
            assertThat(greeting.opcode).isEqualTo(1);
            assertThat(greeting.fin).isTrue();
            assertThat(greeting.text()).isEqualTo("open:roomA");

            await(() -> H2EchoEndpoint.OPEN_INFO.get() != null, "@OnOpen");
            assertThat(H2EchoEndpoint.OPEN_INFO.get())
                    .contains("room=roomA")
                    .contains("query=token=t1&x=2")
                    .contains("sub=chat")
                    .contains("uri=ws://127.0.0.1:" + server.port()
                            + "/h2ws/echo/roomA?token=t1&x=2")
                    .contains("pathParams={room=roomA}")
                    .contains("token=[t1]")
                    .contains("room=[roomA]");
            assertThat(server.websocket().openSessions()).hasSize(1);

            ws.sendText("hello");
            WFrame echo = ws.next();
            assertThat(echo.opcode).isEqualTo(1);
            assertThat(echo.fin).isTrue();
            assertThat(echo.rsv1).isFalse();
            assertThat(echo.text()).isEqualTo("text:roomA:hello");

            // 关闭握手：客户端 close 帧 + END_STREAM → 服务端 close 帧 + END_STREAM、会话清理
            ws.sendClose(1000, "bye", true);
            WFrame close = ws.next();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1000);
            h2.awaitEnd(1, 5000);
            assertThat(h2.response(1).endStream).isTrue();
            assertThat(h2.response(1).rstError).isEqualTo(-1);
            ws.assertFullyConsumed();
            await(() -> server.websocket().openSessions().isEmpty(), "sessions cleaned after WS close");
            assertThat(H2EchoEndpoint.CLOSED_EVENTS).contains("1000:bye");
            assertThat(H2EchoEndpoint.CLOSED_INFO.get()).isEqualTo("1000:bye");
        }
    }

    @Test
    void extendedConnectWithoutKeySucceedsAsRfc8441Client() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            // RFC 8441 §5：Sec-WebSocket-Key/Accept 不再处理 → 不带 key 也应 200，且无 Sec-WebSocket-Accept。
            H2TestClient.Response r = connectOk(h2, 1, "/h2ws/echo/nokey",
                    Map.of("sec-websocket-version", "13"));
            assertThat(r.header("sec-websocket-accept")).isNull();
            H2Ws ws = new H2Ws(h2, 1);
            assertThat(ws.next().text()).isEqualTo("open:nokey");
            ws.sendText("nokey");
            assertThat(ws.next().text()).isEqualTo("text:nokey:nokey");
            ws.sendClose(1000, "done", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
            await(() -> server.websocket().openSessions().isEmpty(), "session cleaned");
        }
    }

    @Test
    void clientFrameSentRightAfterHeadersIsBufferedUntilHandshakeCompletes() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            // 真实客户端常在发出 CONNECT HEADERS 后立即发首枚 WS 帧，不等 200：
            // 服务端在 Worker 完成握手前先缓冲 DATA，attach 后先 @OnOpen（greeting）再按序投递。
            h2.sendConnect(1, "websocket", "/h2ws/echo/early", Map.of("sec-websocket-version", "13"));
            H2Ws ws = new H2Ws(h2, 1);
            ws.sendText("early");
            H2TestClient.Response r = h2.awaitHeaders(1, 8000);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.endStream).isFalse();
            assertThat(ws.next().text()).isEqualTo("open:early");
            assertThat(ws.next().text()).isEqualTo("text:early:early");
            ws.sendClose(1000, "bye", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
            await(() -> server.websocket().openSessions().isEmpty(), "session cleaned");
        }
    }

    // ==================================================================
    // 3) 二进制 / 分片 / ping-pong / 控制帧
    // ==================================================================

    @Test
    void binaryFragmentationPingPongOverH2Stream() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            connectOk(h2, 1, "/h2ws/echo/f1", Map.of("sec-websocket-version", "13"));
            H2Ws ws = new H2Ws(h2, 1);
            assertThat(ws.next().text()).isEqualTo("open:f1");

            // 二进制 echo（@OnMessage byte[] → sendBinary 前缀 0x05）
            ws.sendBinary(new byte[] {1, 2, 3, 4});
            WFrame bin = ws.next();
            assertThat(bin.opcode).isEqualTo(2);
            assertThat(bin.fin).isTrue();
            assertThat(bin.payload).containsExactly(5, 1, 2, 3, 4);

            // 分片文本：TEXT(FIN=0) + CONTINUATION(FIN=0) + CONTINUATION(FIN=1) → 聚合成整条消息
            ws.sendRawFrame(false, false, 1, "frag-".getBytes(StandardCharsets.UTF_8), false);
            ws.sendRawFrame(false, false, 0, "men".getBytes(StandardCharsets.UTF_8), false);
            ws.sendRawFrame(true, false, 0, "t".getBytes(StandardCharsets.UTF_8), false);
            assertThat(ws.next().text()).isEqualTo("text:f1:frag-ment");

            // ping → pong（控制帧插队；载荷原样）
            ws.sendRawFrame(true, false, 9, "pp".getBytes(StandardCharsets.UTF_8), false);
            WFrame pong = ws.next();
            assertThat(pong.opcode).isEqualTo(10);
            assertThat(pong.fin).isTrue();
            assertThat(pong.text()).isEqualTo("pp");

            // 客户端 pong → @OnMessage PongMessage
            ws.sendRawFrame(true, false, 10, "cp".getBytes(StandardCharsets.UTF_8), false);
            await(() -> H2EchoEndpoint.PONG_INFO.get() != null, "@OnMessage PongMessage");
            assertThat(H2EchoEndpoint.PONG_INFO.get()).isEqualTo("pong:cp");

            ws.sendClose(1000, "fin", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
        }
    }

    @Test
    void permessageDeflateNegotiatedAndAppliedOverH2() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("sec-websocket-version", "13");
            headers.put("sec-websocket-extensions", "permessage-deflate");
            H2TestClient.Response r = connectOk(h2, 1, "/h2ws/echo/zip", headers);
            assertThat(r.header("sec-websocket-extensions")).contains("permessage-deflate");

            H2Ws ws = new H2Ws(h2, 1);
            // @OnOpen 首条消息也走压缩（RSV1=1）→ 解压后为 open:zip
            WFrame greeting = ws.next();
            assertThat(greeting.rsv1).isTrue();
            assertThat(greeting.opcode).isEqualTo(1);
            assertThat(new String(WebSocketEnhancementIntegrationTest.inflate(greeting.payload),
                    StandardCharsets.UTF_8)).isEqualTo("open:zip");

            await(() -> H2EchoEndpoint.OPEN_INFO.get() != null, "@OnOpen");
            assertThat(H2EchoEndpoint.OPEN_INFO.get()).contains("permessage-deflate");

            // 客户端压缩文本帧（RSV1=1）→ 服务端解压 → echo → 服务端压缩（RSV1=1）
            byte[] compressed = WebSocketEnhancementIntegrationTest.deflate(
                    "zip".getBytes(StandardCharsets.UTF_8));
            ws.sendRawFrame(true, true, 1, compressed, false);
            WFrame reply = ws.next();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.rsv1).isTrue();
            assertThat(new String(WebSocketEnhancementIntegrationTest.inflate(reply.payload),
                    StandardCharsets.UTF_8)).isEqualTo("text:zip:zip");

            ws.sendClose(1000, "done", true);
            WFrame close = ws.next();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.rsv1).isFalse();
            assertThat(close.closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
        }
    }

    // ==================================================================
    // 4) 程序化 ServerEndpointConfig + Configurator 三钩子
    // ==================================================================

    @Test
    void programmaticEndpointConfigAndConfiguratorHooksOverH2() throws Exception {
        resetState();
        ServerEndpointConfig config = ServerEndpointConfig.Builder
                .create(H2ProgEndpoint.class, "/h2prog/{room}")
                .subprotocols(List.of("p1", "p2"))
                .configurator(new H2Configurator())
                .build();
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .websocket(ws -> {
                    try {
                        ws.addEndpoint(config);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                })
                .webapp(ctx -> ctx.addServlet("h2-hello", H2HelloServlet.class).addMapping("/h2/hello"))
                .start();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("sec-websocket-version", "13");
            headers.put("sec-websocket-key", KEY);
            headers.put("sec-websocket-protocol", "p2, p1");
            headers.put("origin", "http://ok.example");
            headers.put("x-client", "cli-1");
            h2.sendConnect(1, "websocket", "/h2prog/room9?token=tok-q", headers);
            H2TestClient.Response r = h2.awaitHeaders(1, 8000);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.header("sec-websocket-protocol")).isEqualTo("p2");
            assertThat(r.header("x-h2-hook")).isEqualTo("yes");
            assertThat(r.header("sec-websocket-accept")).isEqualTo(WsUpgradeProtocol.acceptKey(KEY));

            H2Ws ws = new H2Ws(h2, 1);
            ws.sendText("hi");
            assertThat(ws.next().text()).isEqualTo("prog:room9:tok-from-h1or2:hi");

            await(() -> H2ProgEndpoint.OPEN_INFO.get() != null, "@OnOpen");
            assertThat(H2ProgEndpoint.OPEN_INFO.get())
                    .contains("room=room9")
                    .contains("token=tok-from-h1or2")
                    .contains("createdBy=configurator")
                    .contains("sub=p2")
                    .contains("uri=ws://127.0.0.1:" + server.port() + "/h2prog/room9?token=tok-q");
            assertThat(H2Configurator.INSTANCES.get()).isEqualTo(1);
            assertThat(H2Configurator.ORIGIN_CHECKS.get()).isEqualTo(1);
            assertThat(H2Configurator.MODIFY_INFO.get())
                    .contains("uri=ws://127.0.0.1:" + server.port() + "/h2prog/room9?token=tok-q")
                    .contains("query=token=tok-q")
                    .contains("client=cli-1")
                    .contains("token=[tok-q]");

            ws.sendClose(1000, "bye", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
            await(() -> server.websocket().openSessions().isEmpty(), "session closed");

            // checkOrigin 拒绝 → 403；不创建端点实例、不建会话
            Map<String, String> denied = new LinkedHashMap<>();
            denied.put("sec-websocket-version", "13");
            denied.put("origin", "http://denied.example");
            h2.sendConnect(3, "websocket", "/h2prog/room9?token=tok-q", denied);
            H2TestClient.Response rejected = h2.awaitEnd(3, 5000);
            assertThat(rejected.status).isEqualTo(403);
            assertThat(rejected.endStream).isTrue();
            assertThat(rejected.bodyText()).contains("Origin rejected");
            assertThat(H2Configurator.INSTANCES.get()).isEqualTo(1);
            assertThat(H2Configurator.ORIGIN_CHECKS.get()).isEqualTo(2);
            assertThat(server.websocket().openSessions()).isEmpty();
        }
    }

    // ==================================================================
    // 5) 拒绝路径
    // ==================================================================

    @Test
    void rejectsPlainConnectUnknownProtocolAndInvalidHandshakeHeaders() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);

            // 普通 CONNECT（无 :protocol）→ 501
            h2.sendConnect(1, null, "/h2ws/echo/a", Map.of());
            H2TestClient.Response plain = h2.awaitEnd(1, 5000);
            assertThat(plain.status).isEqualTo(501);
            assertThat(plain.endStream).isTrue();

            // 不支持的 :protocol → 501
            h2.sendConnect(3, "not-a-protocol", "/h2ws/echo/a", Map.of());
            H2TestClient.Response unknownProto = h2.awaitEnd(3, 5000);
            assertThat(unknownProto.status).isEqualTo(501);
            assertThat(unknownProto.bodyText()).contains("unsupported :protocol");

            // 无匹配端点 → 404
            h2.sendConnect(5, "websocket", "/h2ws/nope", Map.of("sec-websocket-version", "13"));
            H2TestClient.Response noPath = h2.awaitEnd(5, 5000);
            assertThat(noPath.status).isEqualTo(404);
            assertThat(noPath.bodyText()).contains("No WebSocket endpoint");

            // 缺 Sec-WebSocket-Version → 426 + Sec-WebSocket-Version: 13
            h2.sendConnect(7, "websocket", "/h2ws/echo/a", Map.of());
            H2TestClient.Response badVersion = h2.awaitEnd(7, 5000);
            assertThat(badVersion.status).isEqualTo(426);
            assertThat(badVersion.header("sec-websocket-version")).isEqualTo("13");

            // 非法 Sec-WebSocket-Key → 400
            h2.sendConnect(9, "websocket", "/h2ws/echo/a",
                    Map.of("sec-websocket-version", "13", "sec-websocket-key", "short"));
            H2TestClient.Response badKey = h2.awaitEnd(9, 5000);
            assertThat(badKey.status).isEqualTo(400);
            assertThat(badKey.bodyText()).contains("Sec-WebSocket-Key");

            // 以上拒绝都不影响连接：普通 h2 GET 仍 200；未创建任何会话/端点实例
            h2.sendGet(11, "/h2/hello");
            H2TestClient.Response hello = h2.await(11);
            assertThat(hello.status).isEqualTo(200);
            assertThat(hello.bodyText()).isEqualTo("h2-hello-ok");
            assertThat(H2EchoEndpoint.OPEN_COUNT.get()).isZero();
            assertThat(server.websocket().openSessions()).isEmpty();

            // 同一连接上仍可建立合法 WS
            connectOk(h2, 13, "/h2ws/echo/alive", Map.of("sec-websocket-version", "13"));
            H2Ws ws = new H2Ws(h2, 13);
            assertThat(ws.next().text()).isEqualTo("open:alive");
            ws.sendClose(1000, "bye", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(13, 5000).endStream).isTrue();
        }
    }

    @Test
    void rejectsMalformedExtendedConnectPseudoHeaders() throws Exception {
        startWebSocketServer();
        String authority = "127.0.0.1:" + server.port();
        Map<String, String> base = Map.of("sec-websocket-version", "13");
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);

            // 缺 :path → RST_STREAM(PROTOCOL_ERROR=1)
            h2.sendConnect(1, "CONNECT", "websocket", "http", null, authority, base, false);
            assertThat(h2.awaitHeaders(1, 5000).rstError).isEqualTo(1);

            // 缺 :scheme → RST_STREAM(PROTOCOL_ERROR)
            h2.sendConnect(3, "CONNECT", "websocket", null, "/h2ws/echo/a", authority, base, false);
            assertThat(h2.awaitHeaders(3, 5000).rstError).isEqualTo(1);

            // :scheme=https 但连接是明文 h2c → 400（RFC 8441 §5：ws→http、wss→https）
            h2.sendConnect(5, "CONNECT", "websocket", "https", "/h2ws/echo/a", authority, base, false);
            H2TestClient.Response badScheme = h2.awaitEnd(5, 5000);
            assertThat(badScheme.status).isEqualTo(400);
            assertThat(badScheme.bodyText()).contains(":scheme");

            // 缺 :authority → 400
            h2.sendConnect(7, "CONNECT", "websocket", "http", "/h2ws/echo/a", null, base, false);
            assertThat(h2.awaitEnd(7, 5000).status).isEqualTo(400);

            // 非 CONNECT 带 :protocol → RST_STREAM(PROTOCOL_ERROR)
            h2.sendConnect(9, "GET", "websocket", "http", "/h2ws/echo/a", authority, base, false);
            assertThat(h2.awaitHeaders(9, 5000).rstError).isEqualTo(1);

            // 扩展 CONNECT 带 HTTP/1.1 的 upgrade 头（连接级头，RFC 8441 §5 MUST NOT）→ PROTOCOL_ERROR
            h2.sendConnect(11, "CONNECT", "websocket", "http", "/h2ws/echo/a", authority,
                    Map.of("sec-websocket-version", "13", "upgrade", "websocket"), false);
            assertThat(h2.awaitHeaders(11, 5000).rstError).isEqualTo(1);

            // 握手前 END_STREAM → 400
            h2.sendConnect(13, "CONNECT", "websocket", "http", "/h2ws/echo/a", authority, base, true);
            assertThat(h2.awaitEnd(13, 5000).status).isEqualTo(400);

            // 以上畸形流均不影响同一连接：普通 GET 200，随后仍可建立 WS
            h2.sendGet(15, "/h2/hello");
            assertThat(h2.await(15).status).isEqualTo(200);
            assertThat(server.websocket().openSessions()).isEmpty();
            assertThat(H2EchoEndpoint.OPEN_COUNT.get()).isZero();

            connectOk(h2, 17, "/h2ws/echo/after", Map.of("sec-websocket-version", "13"));
            H2Ws ws = new H2Ws(h2, 17);
            assertThat(ws.next().text()).isEqualTo("open:after");
            ws.sendText("still-works");
            assertThat(ws.next().text()).isEqualTo("text:after:still-works");
            ws.sendClose(1000, "bye", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(17, 5000).endStream).isTrue();
        }
    }

    @Test
    void extendedConnectWithoutRegisteredUpgradeProtocolGets501() throws Exception {
        resetState();
        // 未配置 websocket(...) 且无 Servlet 容器 → 连接器未注册 Http2UpgradeProtocol（WebSocket 未启用）
        // → 扩展 CONNECT 明确 501（而非挂起/误当普通请求），同一连接普通 h2 请求不受影响。
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).start();
        assertThat(server.websocket()).isNull();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            h2.sendConnect(1, "websocket", "/h2ws/echo/a", Map.of("sec-websocket-version", "13"));
            H2TestClient.Response r = h2.awaitEnd(1, 5000);
            assertThat(r.status).isEqualTo(501);
            assertThat(r.endStream).isTrue();
            assertThat(r.bodyText()).contains("unsupported :protocol websocket");
            assertThat(server.websocket()).isNull();
        }
    }

    // ==================================================================
    // 6) RST_STREAM / END_STREAM / 服务端主动关闭
    // ==================================================================

    @Test
    void resetStreamCleansUpSessionAndConnectionRemainsUsable() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            connectOk(h2, 1, "/h2ws/echo/rst", Map.of("sec-websocket-version", "13"));
            H2Ws ws = new H2Ws(h2, 1);
            assertThat(ws.next().text()).isEqualTo("open:rst");
            ws.sendText("before-reset");
            assertThat(ws.next().text()).isEqualTo("text:rst:before-reset");
            assertThat(server.websocket().openSessions()).hasSize(1);

            h2.sendRstStream(1, 8); // CANCEL
            await(() -> server.websocket().openSessions().isEmpty(), "session cleaned after RST_STREAM");
            assertThat(H2EchoEndpoint.CLOSED_EVENTS)
                    .anySatisfy(e -> assertThat(e).startsWith("1006:"));

            // 同一连接上普通 h2 请求与新的 WS 流均正常
            h2.sendGet(3, "/h2/hello");
            assertThat(h2.await(3).bodyText()).isEqualTo("h2-hello-ok");

            connectOk(h2, 5, "/h2ws/echo/rst2", Map.of("sec-websocket-version", "13"));
            H2Ws ws2 = new H2Ws(h2, 5);
            assertThat(ws2.next().text()).isEqualTo("open:rst2");
            ws2.sendText("after");
            assertThat(ws2.next().text()).isEqualTo("text:rst2:after");
            ws2.sendClose(1000, "bye", true);
            assertThat(ws2.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(5, 5000).endStream).isTrue();
            await(() -> server.websocket().openSessions().isEmpty(), "session cleaned after close");
        }
    }

    @Test
    void endStreamWithoutCloseFrameReportsAbnormalClose() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            connectOk(h2, 1, "/h2ws/echo/eof", Map.of("sec-websocket-version", "13"));
            H2Ws ws = new H2Ws(h2, 1);
            assertThat(ws.next().text()).isEqualTo("open:eof");

            // 客户端发 END_STREAM（无 WS close 帧）→ 服务端按对端关闭处理（1006）并回 END_STREAM 结束本流
            h2.sendData(1, new byte[0], true);
            H2TestClient.Response end = h2.awaitEnd(1, 5000);
            assertThat(end.endStream).isTrue();
            assertThat(end.rstError).isEqualTo(-1);
            await(() -> server.websocket().openSessions().isEmpty(), "session cleaned after END_STREAM");
            assertThat(H2EchoEndpoint.CLOSED_EVENTS)
                    .anySatisfy(e -> assertThat(e).startsWith("1006:"));
            ws.assertFullyConsumed();
        }
    }

    @Test
    void sessionCloseFromEndpointSendsCloseFrameThenEndStream() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            connectOk(h2, 1, "/h2ws/echo/sclose", Map.of("sec-websocket-version", "13"));
            H2Ws ws = new H2Ws(h2, 1);
            assertThat(ws.next().text()).isEqualTo("open:sclose");

            ws.sendText("server-close");
            WFrame close = ws.next();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1000);
            H2TestClient.Response end = h2.awaitEnd(1, 5000);
            assertThat(end.endStream).isTrue();
            assertThat(end.rstError).isEqualTo(-1);
            ws.assertFullyConsumed();
            await(() -> server.websocket().openSessions().isEmpty(), "session cleaned after server close");
            assertThat(H2EchoEndpoint.CLOSED_EVENTS).contains("1000:server-by");
        }
    }

    // ==================================================================
    // 7) 流控 + 多路复用
    // ==================================================================

    @Test
    void largeEchoIsSplitAcrossDataFramesAndResumesOnWindowUpdate() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            connectOk(h2, 1, "/h2ws/echo/big", Map.of("sec-websocket-version", "13"));
            H2Ws ws = new H2Ws(h2, 1);
            assertThat(ws.next().text()).isEqualTo("open:big");

            String body = "x".repeat(100_000);
            ws.sendText(body);
            WFrame echo = ws.next();
            assertThat(echo.opcode).isEqualTo(1);
            assertThat(echo.text()).isEqualTo("text:big:" + body);

            H2TestClient.Response r = h2.response(1);
            // 单 DATA 帧不超过 peer MAX_FRAME_SIZE（客户端默认 16384）；100KB 消息必须拆成多帧
            assertThat(r.maxDataFrameLength).isLessThanOrEqualTo(16384);
            assertThat(r.dataFrames).isGreaterThanOrEqualTo(7);

            ws.sendClose(1000, "big-done", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
        }
    }

    @Test
    void multiplexesWebSocketTunnelsWithRegularH2Requests() throws Exception {
        startWebSocketServer();
        try (H2TestClient h2 = connect()) {
            h2.connectPriorKnowledge(0x8, 1);
            connectOk(h2, 1, "/h2ws/echo/m1", Map.of("sec-websocket-version", "13"));
            H2Ws ws1 = new H2Ws(h2, 1);
            assertThat(ws1.next().text()).isEqualTo("open:m1");

            // 普通 GET（stream 3）与第二条 WS 隧道（stream 5）在同一连接上交错
            h2.sendGet(3, "/h2/hello");
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("sec-websocket-version", "13");
            headers.put("sec-websocket-protocol", "chat");
            connectOk(h2, 5, "/h2ws/echo/m2?tag=two", headers);
            assertThat(h2.response(5).header("sec-websocket-protocol")).isEqualTo("chat");
            H2Ws ws2 = new H2Ws(h2, 5);
            assertThat(ws2.next().text()).isEqualTo("open:m2");

            H2TestClient.Response hello = h2.await(3);
            assertThat(hello.status).isEqualTo(200);
            assertThat(hello.bodyText()).isEqualTo("h2-hello-ok");

            ws1.sendText("one");
            ws2.sendText("two");
            WFrame e1 = ws1.next();
            WFrame e2 = ws2.next();
            assertThat(e1.text()).isEqualTo("text:m1:one");
            assertThat(e2.text()).isEqualTo("text:m2:two");

            // 关闭 stream 1 不影响 stream 5
            ws1.sendClose(1000, "bye", true);
            assertThat(ws1.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
            ws2.sendText("still-open");
            assertThat(ws2.next().text()).isEqualTo("text:m2:still-open");
            assertThat(server.websocket().openSessions()).hasSize(1);

            ws2.sendClose(1000, "bye", true);
            assertThat(ws2.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(5, 5000).endStream).isTrue();
            await(() -> server.websocket().openSessions().isEmpty(), "both sessions closed");
        }
    }

    // ==================================================================
    // 8) TLS ALPN "h2"：wss over HTTP/2（:scheme=https，Session URI wss://）
    // ==================================================================

    @Test
    void extendedConnectWorksOverTlsAlpnH2WithHttpsScheme() throws Exception {
        String password = "S3cure-Passw0rd!";
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Path keystore = conf.resolve("keystore.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        ProcessBuilder pb = new ProcessBuilder(keytool, "-genkeypair", "-alias", "owc", "-keyalg", "RSA",
                "-keysize", "2048", "-validity", "365", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", password, "-keypass", password, "-noprompt");
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as("keytool: " + output).isZero();

        Path config = tempDir.resolve("server-tls-h2ws.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1",
                      "tls": { "keyStore": "conf/keystore.p12", "keyStoreType": "PKCS12",
                               "keyStorePassword": "%s",
                               "protocols": ["TLSv1.2", "TLSv1.3"] } }
                  ]
                }
                """.formatted(password), StandardCharsets.UTF_8);
        resetState();
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(config).port(0)
                .websocket(H2EchoEndpoint.class)
                .webapp(ctx -> ctx.addServlet("h2-hello", H2HelloServlet.class).addMapping("/h2/hello"))
                .start();
        assertThat(server.connector().config().tlsEnabled()).isTrue();

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, new SecureRandom());
        try (SSLSocket socket = (SSLSocket) sslContext.getSocketFactory()
                .createSocket("127.0.0.1", server.port())) {
            socket.setSoTimeout(8000);
            SSLParameters params = socket.getSSLParameters();
            params.setApplicationProtocols(new String[] {"h2"});
            socket.setSSLParameters(params);
            socket.startHandshake();
            assertThat(socket.getApplicationProtocol()).isEqualTo("h2");

            H2TestClient h2 = new H2TestClient(socket);
            clients.add(h2);
            h2.connectPriorKnowledge(0x8, 1);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("sec-websocket-version", "13");
            headers.put("sec-websocket-key", KEY);
            // wss → :scheme 必须是 https（TLS 连接）；用 https 建立扩展 CONNECT
            h2.sendConnect(1, "CONNECT", "websocket", "https", "/h2ws/echo/tls?x=1",
                    "127.0.0.1:" + server.port(), headers, false);
            H2TestClient.Response r = h2.awaitHeaders(1, 8000);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.header("sec-websocket-accept")).isEqualTo(WsUpgradeProtocol.acceptKey(KEY));

            H2Ws ws = new H2Ws(h2, 1);
            assertThat(ws.next().text()).isEqualTo("open:tls");
            await(() -> H2EchoEndpoint.OPEN_INFO.get() != null, "@OnOpen over TLS");
            assertThat(H2EchoEndpoint.OPEN_INFO.get())
                    .contains("room=tls")
                    .contains("uri=wss://127.0.0.1:" + server.port() + "/h2ws/echo/tls?x=1");
            ws.sendText("secure");
            assertThat(ws.next().text()).isEqualTo("text:tls:secure");
            ws.sendClose(1000, "bye", true);
            assertThat(ws.next().closeCode()).isEqualTo(1000);
            assertThat(h2.awaitEnd(1, 5000).endStream).isTrue();
            await(() -> server.websocket().openSessions().isEmpty(), "TLS session cleaned");
        }
    }
}
