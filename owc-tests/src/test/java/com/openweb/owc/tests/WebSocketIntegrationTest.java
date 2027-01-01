package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.CloseReason;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.PathParam;
import jakarta.websocket.server.ServerEndpoint;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.websocket.WsFrameEncoder;
import com.openweb.owc.websocket.WsServerContainer;
import com.openweb.owc.websocket.WsUpgradeProtocol;

/**
 * Phase 6：WebSocket（RFC 6455 + jakarta.websocket 服务端）端到端测试（原始 socket 客户端）。
 */
class WebSocketIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    // 记录端点回调（测试断言）
    static final AtomicInteger ECHO_OPENED = new AtomicInteger();
    static final AtomicInteger ECHO_CLOSED = new AtomicInteger();
    static final AtomicReference<String> LAST_CLOSE_REASON = new AtomicReference<>();

    public static class PlainServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("plain-http-ok");
        }
    }

    @ServerEndpoint("/echo")
    public static class EchoEndpoint {
        @OnOpen
        public void onOpen(Session session, EndpointConfig config) {
            ECHO_OPENED.incrementAndGet();
            session.getUserProperties().put("opened", "yes");
        }

        @OnMessage
        public String onText(String message) {
            return "echo:" + message;
        }

        @OnMessage
        public byte[] onBinary(byte[] data) {
            return data;
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            ECHO_CLOSED.incrementAndGet();
            LAST_CLOSE_REASON.set(reason.getCloseCode().getCode() + ":" + reason.getReasonPhrase());
        }

        @OnError
        public void onError(Session session, Throwable error) {
            // 记录即可
        }
    }

    @ServerEndpoint("/chat/{room}")
    public static class ChatEndpoint {
        @OnOpen
        public void onOpen(Session session, @PathParam("room") String room) {
            session.getUserProperties().put("room", room);
        }

        @OnMessage
        public String onMessage(@PathParam("room") String room, String message, Session session) {
            Object users = session.getRequestParameterMap().get("u");
            return room + ":" + message + ":" + users + ":" + session.getUserProperties().get("room");
        }
    }

    @ServerEndpoint(value = "/sub", subprotocols = {"chat", "v2"})
    public static class SubprotocolEndpoint {
        @OnMessage
        public String onMessage(String message, Session session) {
            return session.getNegotiatedSubprotocol() + "|" + message;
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

    private OwcServer start(boolean withMaxMessageLimit) throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> ctx.addServlet("plain", PlainServlet.class).addMapping("/hello"));
        if (withMaxMessageLimit) {
            builder.websocket(ws -> {
                ws.setMaxMessageSize(64);
                try {
                    ws.addEndpoint(EchoEndpoint.class);
                } catch (jakarta.websocket.DeploymentException e) {
                    throw new IllegalStateException(e);
                }
            });
        } else {
            builder.websocket(EchoEndpoint.class, ChatEndpoint.class, SubprotocolEndpoint.class);
        }
        server = builder.start();
        return server;
    }

    // ------------------------------------------------------------------
    // 原始 WebSocket 客户端
    // ------------------------------------------------------------------

    static final class Frame {
        final boolean fin;
        final int opcode;
        final byte[] payload;

        Frame(boolean fin, int opcode, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.payload = payload;
        }

        String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }

        int closeCode() {
            return ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
        }
    }

    static final class RawWs implements AutoCloseable {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        final String key;

        RawWs(int port, String path, Map<String, String> extraHeaders) throws Exception {
            this.socket = new Socket("127.0.0.1", port);
            this.socket.setSoTimeout(5000);
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
            this.key = Base64.getEncoder().encodeToString("0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: 127.0.0.1:").append(port).append("\r\n");
            req.append("Upgrade: websocket\r\nConnection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (extraHeaders != null) {
                extraHeaders.forEach((k, v) -> req.append(k).append(": ").append(v).append("\r\n"));
            }
            req.append("\r\n");
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }

        String readLine() throws IOException {
            StringBuilder sb = new StringBuilder();
            int prev = -1;
            while (true) {
                int b = in.read();
                if (b < 0) {
                    return sb.length() == 0 ? null : sb.toString();
                }
                if (b == '\n') {
                    if (prev == '\r') {
                        sb.setLength(sb.length() - 1);
                    }
                    return sb.toString();
                }
                sb.append((char) b);
                prev = b;
            }
        }

        Map<String, String> readHeaders() throws IOException {
            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine()) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    headers.put(line.substring(0, c).trim().toLowerCase(), line.substring(c + 1).trim());
                }
            }
            return headers;
        }

        void sendFrame(boolean fin, int opcode, byte[] payload) throws IOException {
            out.write(WsFrameEncoder.encodeMasked(fin, opcode, payload, null));
            out.flush();
        }

        void sendText(String text) throws IOException {
            sendFrame(true, 1, text.getBytes(StandardCharsets.UTF_8));
        }

        Frame readFrame() throws IOException {
            int b0 = in.read();
            if (b0 < 0) {
                return null;
            }
            int b1 = in.read();
            if (b1 < 0) {
                return null;
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long length = b1 & 0x7F;
            if (length == 126) {
                length = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
            } else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) {
                    length = (length << 8) | (in.read() & 0xFF);
                }
            }
            byte[] mask = null;
            if (masked) {
                mask = in.readNBytes(4);
            }
            byte[] payload = in.readNBytes((int) length);
            if (mask != null) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i & 3];
                }
            }
            return new Frame(fin, opcode, payload);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private RawWs handshake(String path, Map<String, String> extraHeaders) throws Exception {
        return new RawWs(server.port(), path, extraHeaders);
    }

    private static void assertUpgraded(RawWs ws) throws IOException {
        String status = ws.readLine();
        assertThat(status).startsWith("HTTP/1.1 101");
        Map<String, String> headers = ws.readHeaders();
        assertThat(headers.get("upgrade")).isEqualToIgnoringCase("websocket");
        assertThat(headers.get("connection")).isEqualToIgnoringCase("Upgrade");
        assertThat(headers.get("sec-websocket-accept")).isEqualTo(WsUpgradeProtocol.acceptKey(ws.key));
    }

    // ------------------------------------------------------------------
    // 测试
    // ------------------------------------------------------------------

    @Test
    void echoHandshakeTextPingPongAndClose() throws Exception {
        start(false);
        ECHO_OPENED.set(0);
        ECHO_CLOSED.set(0);
        try (RawWs ws = handshake("/echo", null)) {
            assertUpgraded(ws);

            ws.sendText("hello");
            Frame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.fin).isTrue();
            assertThat(reply.text()).isEqualTo("echo:hello");

            ws.sendFrame(true, 9, new byte[] {1, 2, 3}); // ping
            Frame pong = ws.readFrame();
            assertThat(pong.opcode).isEqualTo(10);
            assertThat(pong.payload).containsExactly(1, 2, 3);

            ws.sendFrame(true, 8, new byte[] {(byte) 0x03, (byte) 0xE8, 'b', 'y', 'e'}); // close 1000 "bye"
            Frame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1000);
        }
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && ECHO_CLOSED.get() == 0) {
            Thread.sleep(20);
        }
        assertThat(ECHO_OPENED.get()).isEqualTo(1);
        assertThat(ECHO_CLOSED.get()).isGreaterThanOrEqualTo(1);
        assertThat(LAST_CLOSE_REASON.get()).startsWith("1000");
    }

    @Test
    void binaryAndFragmentedTextMessages() throws Exception {
        start(false);
        try (RawWs ws = handshake("/echo", null)) {
            assertUpgraded(ws);

            ws.sendFrame(true, 2, new byte[] {9, 8, 7});
            Frame binary = ws.readFrame();
            assertThat(binary.opcode).isEqualTo(2);
            assertThat(binary.payload).containsExactly(9, 8, 7);

            // 分片文本：TEXT(fin=false) + CONT + CONT(fin=true)
            ws.sendFrame(false, 1, "he".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(false, 0, "ll".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(true, 0, "o".getBytes(StandardCharsets.UTF_8));
            Frame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("echo:hello");
        }
    }

    @Test
    void pathParametersAndQueryStringAreAvailable() throws Exception {
        start(false);
        try (RawWs ws = handshake("/chat/alpha?u=bob", null)) {
            assertUpgraded(ws);
            ws.sendText("hi");
            Frame reply = ws.readFrame();
            assertThat(reply.text()).isEqualTo("alpha:hi:[bob]:alpha");
        }
    }

    @Test
    void subprotocolNegotiationSelectsClientPreferredSupported() throws Exception {
        start(false);
        try (RawWs ws = handshake("/sub", Map.of("Sec-WebSocket-Protocol", "v2, chat"))) {
            String status = ws.readLine();
            assertThat(status).startsWith("HTTP/1.1 101");
            Map<String, String> headers = ws.readHeaders();
            assertThat(headers.get("sec-websocket-protocol")).isEqualTo("v2");
            ws.sendText("x");
            assertThat(ws.readFrame().text()).isEqualTo("v2|x");
        }
        // 未请求子协议 → 不返回 Sec-WebSocket-Protocol
        try (RawWs ws = handshake("/sub", null)) {
            assertUpgraded(ws);
            ws.sendText("y");
            assertThat(ws.readFrame().text()).isEqualTo("|y");
        }
    }

    @Test
    void invalidVersionReturns426AndUnknownPathFallsBackToHttp404() throws Exception {
        start(false);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            out.write(("GET /echo HTTP/1.1\r\nHost: h\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString("0123456789abcdef".getBytes()) + "\r\n"
                    + "Sec-WebSocket-Version: 8\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String status = new String(in.readNBytes(40), StandardCharsets.ISO_8859_1);
            assertThat(status).contains("426");
            // 读取剩余响应头
            byte[] rest = in.readNBytes(200);
            String headers = status + new String(rest, StandardCharsets.ISO_8859_1);
            assertThat(headers.toLowerCase()).contains("sec-websocket-version: 13");
        }

        // 未知路径 + Upgrade 头 → 回退普通 HTTP（Servlet 容器 404）
        try (RawWs ws = handshake("/nope", null)) {
            String status = ws.readLine();
            assertThat(status).contains("404");
            ws.readHeaders();
        }
    }

    @Test
    void unmaskedClientFrameClosesWith1002() throws Exception {
        start(false);
        try (RawWs ws = handshake("/echo", null)) {
            assertUpgraded(ws);
            // 未掩码的文本帧（违规）
            ws.out.write(WsFrameEncoder.encode(true, 1, "bad".getBytes(StandardCharsets.UTF_8)));
            ws.out.flush();
            Frame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1002);
        }
    }

    @Test
    void oversizedMessageClosesWith1009() throws Exception {
        start(true); // maxMessageSize = 64
        try (RawWs ws = handshake("/echo", null)) {
            assertUpgraded(ws);
            ws.sendText("x".repeat(100));
            Frame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1009);
        }
    }

    @Test
    void invalidUtf8TextClosesWith1007() throws Exception {
        start(false);
        try (RawWs ws = handshake("/echo", null)) {
            assertUpgraded(ws);
            ws.sendFrame(true, 1, new byte[] {(byte) 0xC3, (byte) 0x28});
            Frame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1007);
        }
    }

    @Test
    void plainHttpStillWorksWhenWebsocketEndpointsRegistered() throws Exception {
        start(false);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/hello"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("plain-http-ok");
        assertThat(server.websocket()).isNotNull();
        assertThat(server.websocket().registeredPaths()).contains("/echo", "/chat/{room}", "/sub");
    }
}
