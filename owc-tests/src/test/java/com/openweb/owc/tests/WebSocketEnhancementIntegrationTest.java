package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import jakarta.websocket.CloseReason;
import jakarta.websocket.DecodeException;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Extension;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.PathParam;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.websocket.WsFrameEncoder;
import com.openweb.owc.websocket.WsServerContainer;

/**
 * Phase 7 WebSocket 增强端到端测试（原始 socket 客户端）：
 * RFC 7692 permessage-deflate、服务端主动心跳/idleTimeout、Encoder/Decoder、
 * MessageHandler.Partial 与 @OnMessage(partial, last)。
 */
class WebSocketEnhancementIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private final List<WsClient> clients = new ArrayList<>();

    // ------------------------------------------------------------------
    // 端点（测试夹具）
    // ------------------------------------------------------------------

    @ServerEndpoint("/echo")
    public static class EchoEndpoint {
        @OnMessage
        public String onText(String message) {
            return "echo:" + message;
        }

        @OnMessage
        public byte[] onBinary(byte[] data) {
            return data;
        }
    }

    /** 原样回显（便于验证空消息/压缩往返）。 */
    @ServerEndpoint("/raw")
    public static class RawEchoEndpoint {
        @OnMessage
        public String onText(String message) {
            return message;
        }

        @OnMessage
        public byte[] onBinary(byte[] data) {
            return data;
        }
    }

    @ServerEndpoint("/ext")
    public static class ExtInfoEndpoint {
        @OnMessage
        public String onText(String message, Session session) {
            StringBuilder sb = new StringBuilder("ext=");
            for (Extension extension : session.getNegotiatedExtensions()) {
                sb.append(extension.getName()).append('(');
                for (Extension.Parameter parameter : extension.getParameters()) {
                    sb.append(parameter.getName());
                    if (parameter.getValue() != null) {
                        sb.append('=').append(parameter.getValue());
                    }
                    sb.append(';');
                }
                sb.append(')');
            }
            return sb.toString();
        }
    }

    @ServerEndpoint("/partial")
    public static class PartialEndpoint {
        @OnMessage
        public String onText(String partial, boolean last) {
            return "p:" + partial + ":" + last;
        }

        @OnMessage
        public String onBinary(byte[] partial, boolean last) {
            return "b:" + partial.length + ":" + last;
        }
    }

    @ServerEndpoint("/ws/out-partial")
    public static class OutPartialEndpoint {
        @OnMessage
        public void onText(String message, Session session) throws IOException {
            session.getBasicRemote().sendText("par", false);
            session.getBasicRemote().sendText("tial", false);
            session.getBasicRemote().sendText("-" + message, true);
        }

        @OnMessage
        public void onBinary(byte[] message, Session session) throws IOException {
            session.getBasicRemote().sendBinary(ByteBuffer.wrap(new byte[] {1, 2}), false);
            session.getBasicRemote().sendBinary(ByteBuffer.wrap(new byte[] {3}), true);
        }
    }

    // ---- 心跳 ----

    static final AtomicLong IDLE_LAST_TIMEOUT = new AtomicLong(Long.MIN_VALUE);
    static final AtomicLong IDLE_DEFAULT_SEEN = new AtomicLong(Long.MIN_VALUE);

    @ServerEndpoint("/ws/idle/{ms}")
    public static class IdleEndpoint {
        @OnOpen
        public void onOpen(Session session, @PathParam("ms") String ms) {
            session.setMaxIdleTimeout(Long.parseLong(ms));
            IDLE_LAST_TIMEOUT.set(session.getMaxIdleTimeout());
        }

        @OnMessage
        public String onMessage(String message, Session session) {
            return "echo:" + message + ":" + session.getMaxIdleTimeout();
        }
    }

    @ServerEndpoint("/ws/idle-default")
    public static class IdleDefaultEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            IDLE_DEFAULT_SEEN.set(session.getMaxIdleTimeout());
        }

        @OnMessage
        public String onMessage(String message) {
            return "echo:" + message;
        }
    }

    /** R7 SR-2：只发不收的端点（出站活动也应刷新空闲计时；WSC-2.2.2 / Tomcat lastActiveWrite）。 */
    @ServerEndpoint("/ws/outbound-idle/{ms}")
    public static class OutboundIdleEndpoint {
        @OnOpen
        public void onOpen(Session session, @PathParam("ms") String ms) {
            session.setMaxIdleTimeout(Long.parseLong(ms));
            Thread sender = new Thread(() -> {
                for (int i = 0; i < 12; i++) {
                    try {
                        Thread.sleep(80);
                        session.getBasicRemote().sendText("beat:" + i);
                    } catch (Exception e) {
                        return;
                    }
                }
            }, "sr2-outbound-idle-sender");
            sender.setDaemon(true);
            sender.start();
        }

        @OnMessage
        public String onMessage(String message) {
            return "echo:" + message;
        }
    }

    // ---- Encoder/Decoder ----

    public static final class ChatMessage {
        public final String from;
        public final String text;

        public ChatMessage(String from, String text) {
            this.from = from;
            this.text = text;
        }

        @Override
        public String toString() {
            return "ChatMessage[" + from + ":" + text + "]";
        }
    }

    public static class ChatEncoder implements Encoder.Text<ChatMessage> {
        static final AtomicInteger INIT = new AtomicInteger();
        static final AtomicInteger DESTROY = new AtomicInteger();
        static final AtomicBoolean CONFIG_OK = new AtomicBoolean();

        @Override
        public void init(EndpointConfig config) {
            INIT.incrementAndGet();
            CONFIG_OK.set(config != null && config.getEncoders() != null
                    && config.getEncoders().contains(ChatEncoder.class));
        }

        @Override
        public String encode(ChatMessage message) {
            return message.from + "|" + message.text;
        }

        @Override
        public void destroy() {
            DESTROY.incrementAndGet();
        }
    }

    public static class ChatDecoder implements Decoder.Text<ChatMessage> {
        static final AtomicInteger INIT = new AtomicInteger();
        static final AtomicInteger DESTROY = new AtomicInteger();
        static final AtomicBoolean CONFIG_OK = new AtomicBoolean();

        @Override
        public void init(EndpointConfig config) {
            INIT.incrementAndGet();
            CONFIG_OK.set(config != null && config.getDecoders() != null
                    && config.getDecoders().contains(ChatDecoder.class));
        }

        @Override
        public boolean willDecode(String s) {
            return s != null && s.indexOf('|') > 0;
        }

        @Override
        public ChatMessage decode(String s) throws DecodeException {
            int idx = s.indexOf('|');
            if (idx <= 0) {
                throw new DecodeException(s, "missing separator");
            }
            return new ChatMessage(s.substring(0, idx), s.substring(idx + 1));
        }

        @Override
        public void destroy() {
            DESTROY.incrementAndGet();
        }
    }

    /** willDecode 恒 true，但 decode 对 "!..." 抛 DecodeException。 */
    public static class BoomDecoder implements Decoder.Text<ChatMessage> {
        @Override
        public boolean willDecode(String s) {
            return true;
        }

        @Override
        public ChatMessage decode(String s) throws DecodeException {
            if (s.startsWith("!")) {
                throw new DecodeException(s, "boom");
            }
            return new ChatMessage("x", s);
        }
    }

    @ServerEndpoint(value = "/ws/codec", encoders = {ChatEncoder.class}, decoders = {ChatDecoder.class})
    public static class CodecEndpoint {
        @OnMessage
        public void onMessage(Session session, ChatMessage message) throws IOException, EncodeException {
            session.getBasicRemote().sendObject(
                    new ChatMessage(message.from.toUpperCase(Locale.ROOT), message.text.toUpperCase(Locale.ROOT)));
        }
    }

    @ServerEndpoint(value = "/ws/codec-return", encoders = {ChatEncoder.class}, decoders = {ChatDecoder.class})
    public static class CodecReturnEndpoint {
        @OnMessage
        public ChatMessage onMessage(ChatMessage message) {
            return new ChatMessage(message.from, "ret:" + message.text);
        }
    }

    @ServerEndpoint(value = "/ws/codec-info", encoders = {ChatEncoder.class}, decoders = {ChatDecoder.class})
    public static class CodecInfoEndpoint {
        @OnOpen
        public void onOpen(Session session, EndpointConfig config) {
            String info = config.getEncoders().size() + ":" + config.getEncoders().get(0).getName()
                    + "|" + config.getDecoders().size() + ":" + config.getDecoders().get(0).getName();
            session.getUserProperties().put("info", info);
        }

        @OnMessage
        public String onMessage(String message, Session session) {
            return String.valueOf(session.getUserProperties().get("info"));
        }
    }

    @ServerEndpoint(value = "/ws/codec-boom", decoders = {BoomDecoder.class})
    public static class CodecBoomEndpoint {
        @OnMessage
        public String onMessage(ChatMessage message) {
            return "ok:" + message.from + ":" + message.text;
        }
    }

    public static final class BinaryNote {
        public final int id;
        public final String note;

        public BinaryNote(int id, String note) {
            this.id = id;
            this.note = note;
        }
    }

    public static class BinaryNoteEncoder implements Encoder.Binary<BinaryNote> {
        @Override
        public ByteBuffer encode(BinaryNote note) {
            return ByteBuffer.wrap((note.id + ":" + note.note).getBytes(StandardCharsets.UTF_8));
        }
    }

    public static class BinaryNoteDecoder implements Decoder.Binary<BinaryNote> {
        @Override
        public boolean willDecode(ByteBuffer buffer) {
            String s = asString(buffer);
            int idx = s.indexOf(':');
            if (idx <= 0) {
                return false;
            }
            for (int i = 0; i < idx; i++) {
                if (!Character.isDigit(s.charAt(i))) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public BinaryNote decode(ByteBuffer buffer) throws DecodeException {
            String s = asString(buffer);
            int idx = s.indexOf(':');
            if (idx <= 0) {
                throw new DecodeException(s, "bad note");
            }
            try {
                return new BinaryNote(Integer.parseInt(s.substring(0, idx)), s.substring(idx + 1));
            } catch (NumberFormatException e) {
                throw new DecodeException(s, "bad note id", e);
            }
        }

        private static String asString(ByteBuffer buffer) {
            ByteBuffer dup = buffer.duplicate();
            byte[] bytes = new byte[dup.remaining()];
            dup.get(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    @ServerEndpoint(value = "/ws/bin", encoders = {BinaryNoteEncoder.class}, decoders = {BinaryNoteDecoder.class})
    public static class BinaryCodecEndpoint {
        @OnMessage
        public void onMessage(BinaryNote note, Session session) throws IOException, EncodeException {
            session.getBasicRemote().sendObject(new BinaryNote(note.id + 1, note.note.toUpperCase(Locale.ROOT)));
        }
    }

    @ServerEndpoint("/ws/no-encoder")
    public static class NoEncoderEndpoint {
        @OnMessage
        public String onMessage(String message, Session session) {
            if ("basic".equals(message)) {
                try {
                    session.getBasicRemote().sendObject(new ChatMessage("a", "b"));
                    return "no-error";
                } catch (IOException | EncodeException e) {
                    return "ioe";
                }
            }
            if ("async".equals(message)) {
                Future<Void> future = session.getAsyncRemote().sendObject(new ChatMessage("a", "b"));
                try {
                    future.get(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                    return "async-no-error";
                } catch (java.util.concurrent.ExecutionException e) {
                    return "async-ioe";
                } catch (Exception e) {
                    return "async-other:" + e.getClass().getSimpleName();
                }
            }
            return "unknown";
        }
    }

    /** 无 @ServerEndpoint 注解，经程序化 ServerEndpointConfig 注册。 */
    public static class ProgCodecEndpoint {
        @OnMessage
        public String onMessage(ChatMessage message) {
            return "prog:" + message.from + ":" + message.text;
        }
    }

    // ---- MessageHandler ----

    @ServerEndpoint("/ws/handlers")
    public static class HandlerEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            List<String> partials = new CopyOnWriteArrayList<>();
            session.getUserProperties().put("partials", partials);
            session.addMessageHandler(String.class, (MessageHandler.Partial<String>) (partial, last) -> {
                partials.add(partial + ":" + last);
                send(session, "p:" + partial + ":" + last);
            });
            session.addMessageHandler(String.class, (MessageHandler.Whole<String>) whole ->
                    send(session, "w:" + whole + "|" + String.join(",", partials)));
            session.addMessageHandler(byte[].class, (MessageHandler.Partial<byte[]>) (partial, last) ->
                    send(session, "bp:" + new String(partial, StandardCharsets.UTF_8) + ":" + last));
            session.addMessageHandler(byte[].class, (MessageHandler.Whole<byte[]>) whole ->
                    send(session, "bw:" + new String(whole, StandardCharsets.UTF_8)));
        }

        private static void send(Session session, String text) {
            try {
                session.getBasicRemote().sendText(text);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @ServerEndpoint(value = "/ws/handlers-codec", encoders = {ChatEncoder.class}, decoders = {ChatDecoder.class})
    public static class HandlerCodecEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            session.addMessageHandler(ChatMessage.class, (MessageHandler.Whole<ChatMessage>) message -> {
                try {
                    session.getBasicRemote().sendObject(new ChatMessage(message.from, "got:" + message.text));
                } catch (IOException | EncodeException e) {
                    throw new UncheckedIOException(new IOException(e));
                }
            });
        }
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @AfterEach
    void tearDown() throws Exception {
        for (WsClient client : clients) {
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

    private OwcServer start(Consumer<WsServerContainer> websocketConfigurer) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> ctx.addServlet("plain", WebSocketIntegrationTest.PlainServlet.class)
                        .addMapping("/hello"))
                .websocket(websocketConfigurer)
                .start();
        return server;
    }

    private static Consumer<WsServerContainer> endpoints(Class<?>... classes) {
        return ws -> {
            for (Class<?> cls : classes) {
                try {
                    ws.addEndpoint(cls);
                } catch (DeploymentException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    private WsClient connect(String path, Map<String, String> headers) throws Exception {
        WsClient client = new WsClient(server.port(), path, headers);
        clients.add(client);
        return client;
    }

    private WsClient connect(String path) throws Exception {
        return connect(path, null);
    }

    // ------------------------------------------------------------------
    // 1) permessage-deflate
    // ------------------------------------------------------------------

    @Test
    void perMessageDeflateNegotiationAndPlainFallback() throws Exception {
        start(endpoints(RawEchoEndpoint.class));
        Map<String, String> offer = Map.of("Sec-WebSocket-Extensions", "permessage-deflate; client_max_window_bits");

        try (WsClient ws = connect("/raw", offer)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).isNotNull();
            assertThat(ext).contains("permessage-deflate");
            assertThat(ext).contains("server_no_context_takeover");
            assertThat(ext).contains("client_no_context_takeover");
            assertThat(ext).doesNotContain("client_max_window_bits");

            // 协商后客户端仍可发未压缩消息；服务端出站压缩（RSV1=1）
            ws.sendText("plain-in");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.fin).isTrue();
            assertThat(reply.rsv1).isTrue();
            assertThat(inflate(reply.payload)).isEqualTo("plain-in".getBytes(StandardCharsets.UTF_8));
        }

        // 未 offer → 不协商，保持现状（明文、RSV1=0、无响应头）
        try (WsClient ws = connect("/raw")) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            assertThat(ws.headers).doesNotContainKey("sec-websocket-extensions");
            ws.sendText("plain");
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isFalse();
            assertThat(reply.text()).isEqualTo("plain");
        }

        // 只 offer 其它扩展 → 忽略，不协商
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "x-webkit-deflate-frame"))) {
            assertThat(ws.headers).doesNotContainKey("sec-websocket-extensions");
            ws.sendText("other");
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isFalse();
            assertThat(reply.text()).isEqualTo("other");
        }

        // server_max_window_bits<15 被接受并回显：服务端改用 stored-block 合法 raw DEFLATE
        // （无 LZ77 回引 → 真窗口约束，任何 ≥8 位窗口的 inflater 可解）
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=10"))) {
            assertThat(ws.headers.get("sec-websocket-extensions"))
                    .isEqualTo("permessage-deflate; server_max_window_bits=10");
            ws.sendText("narrow");
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isTrue();
            assertThat(decodeStoredOnly(reply.payload)).isEqualTo("narrow".getBytes(StandardCharsets.UTF_8));
        }

        // 多个扩展 offer：忽略未知扩展，仍接受 permessage-deflate
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "x-custom-ext; foo=bar, permessage-deflate; server_no_context_takeover"))) {
            assertThat(ws.headers.get("sec-websocket-extensions")).contains("permessage-deflate");
        }
    }

    @Test
    void perMessageDeflateCompressesTextBinaryAndEmptyMessagesBidirectionally() throws Exception {
        start(endpoints(RawEchoEndpoint.class));
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            assertThat(ws.headers.get("sec-websocket-extensions")).contains("permessage-deflate");

            // 文本：可压缩内容，压缩后明显变短；服务端回显也是压缩帧
            String text = "hello deflate ".repeat(80);
            byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
            byte[] compressedText = deflate(textBytes);
            assertThat(compressedText.length).isLessThan(textBytes.length);
            ws.sendFrame(true, true, 1, compressedText);
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.rsv1).isTrue();
            assertThat(reply.fin).isTrue();
            assertThat(reply.payload.length).isLessThan(textBytes.length);
            assertThat(inflate(reply.payload)).isEqualTo(textBytes);

            // 二进制
            byte[] binary = new byte[4096];
            for (int i = 0; i < binary.length; i++) {
                binary[i] = (byte) (i % 7);
            }
            byte[] compressedBinary = deflate(binary);
            ws.sendFrame(true, true, 2, compressedBinary);
            WFrame binReply = ws.readFrame();
            assertThat(binReply.opcode).isEqualTo(2);
            assertThat(binReply.rsv1).isTrue();
            assertThat(binReply.fin).isTrue();
            assertThat(inflate(binReply.payload)).isEqualTo(binary);

            // 空文本消息（压缩载荷 1 字节 0x00）
            byte[] emptyCompressed = deflate(new byte[0]);
            assertThat(emptyCompressed.length).isLessThanOrEqualTo(1);
            ws.sendFrame(true, true, 1, emptyCompressed);
            WFrame emptyReply = ws.readFrame();
            assertThat(emptyReply.opcode).isEqualTo(1);
            assertThat(emptyReply.rsv1).isTrue();
            assertThat(inflate(emptyReply.payload)).isEmpty();

            // 空二进制消息
            ws.sendFrame(true, true, 2, emptyCompressed);
            WFrame emptyBinReply = ws.readFrame();
            assertThat(emptyBinReply.opcode).isEqualTo(2);
            assertThat(emptyBinReply.rsv1).isTrue();
            assertThat(inflate(emptyBinReply.payload)).isEmpty();

            // 第二条文本消息使用全新的 deflater（no_context_takeover）：独立压缩、可解
            String second = "second message after empty";
            ws.sendFrame(true, true, 1, deflate(second.getBytes(StandardCharsets.UTF_8)));
            WFrame secondReply = ws.readFrame();
            assertThat(secondReply.rsv1).isTrue();
            assertThat(inflate(secondReply.payload)).isEqualTo(second.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void perMessageDeflateFragmentedMessageRoundTrip() throws Exception {
        start(endpoints(RawEchoEndpoint.class));
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            String text = "fragmented permessage-deflate " + "abc".repeat(400);
            byte[] compressed = deflate(text.getBytes(StandardCharsets.UTF_8));
            int third = Math.max(1, compressed.length / 3);
            int second = Math.max(1, (compressed.length - third) / 2);
            byte[] part1 = Arrays.copyOfRange(compressed, 0, third);
            byte[] part2 = Arrays.copyOfRange(compressed, third, third + second);
            byte[] part3 = Arrays.copyOfRange(compressed, third + second, compressed.length);

            // 首帧 RSV1=1，续帧 RSV1=0；服务端累积完整消息后 inflate；控制帧可插队
            ws.sendFrame(false, true, 1, part1);
            ws.sendFrame(true, false, 9, new byte[] {7, 8});
            ws.sendFrame(false, false, 0, part2);
            ws.sendFrame(true, false, 0, part3);

            WFrame pong = ws.readFrame();
            assertThat(pong.opcode).isEqualTo(10);
            assertThat(pong.fin).isTrue();
            assertThat(pong.rsv1).isFalse();
            assertThat(pong.payload).containsExactly(7, 8);

            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.fin).isTrue();
            assertThat(reply.rsv1).isTrue();
            assertThat(inflate(reply.payload)).isEqualTo(text.getBytes(StandardCharsets.UTF_8));

            // 压缩的分片二进制消息
            byte[] binary = new byte[3000];
            for (int i = 0; i < binary.length; i++) {
                binary[i] = (byte) (i / 10);
            }
            byte[] cbin = deflate(binary);
            int half = cbin.length / 2;
            ws.sendFrame(false, true, 2, Arrays.copyOfRange(cbin, 0, half));
            ws.sendFrame(true, false, 0, Arrays.copyOfRange(cbin, half, cbin.length));
            WFrame binReply = ws.readFrame();
            assertThat(binReply.opcode).isEqualTo(2);
            assertThat(binReply.rsv1).isTrue();
            assertThat(inflate(binReply.payload)).isEqualTo(binary);

            // 已协商连接上的未压缩分片消息：入站按明文累积，出站仍压缩
            ws.sendFrame(false, false, 1, "pl".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(false, false, 0, "ain".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(true, false, 0, "-frag".getBytes(StandardCharsets.UTF_8));
            WFrame plainReply = ws.readFrame();
            assertThat(plainReply.opcode).isEqualTo(1);
            assertThat(plainReply.rsv1).isTrue();
            assertThat(inflate(plainReply.payload)).isEqualTo("plain-frag".getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void perMessageDeflateEnforcesMessageSizeLimitAndRejectsInvalidData() throws Exception {
        start(ws -> {
            ws.setMaxMessageSize(1024);
            try {
                ws.addEndpoint(RawEchoEndpoint.class);
            } catch (DeploymentException e) {
                throw new IllegalStateException(e);
            }
        });

        // 压缩炸弹：压缩后很小，解压后 100k > 1024 → 1009
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            byte[] bomb = deflate("A".repeat(100_000).getBytes(StandardCharsets.UTF_8));
            assertThat(bomb.length).isLessThan(1024);
            ws.sendFrame(true, true, 1, bomb);
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1009);
        }

        // 非法 DEFLATE 数据 → 1007
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            ws.sendFrame(true, true, 1, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1007);
        }

        // 压缩后的帧本身超过 maxMessageSize → 1009（原有解码上限仍生效）
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            byte[] random = new byte[2000];
            new Random(42).nextBytes(random);
            byte[] compressed = deflate(random);
            assertThat(compressed.length).isGreaterThan(1024);
            ws.sendFrame(true, true, 1, compressed);
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1009);
        }

        // 限额内的空压缩消息仍正常
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            ws.sendFrame(true, true, 1, deflate(new byte[0]));
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.rsv1).isTrue();
            assertThat(inflate(reply.payload)).isEmpty();
        }
    }

    @Test
    void rsv1IsRejectedWhenNotNegotiatedOrOnControlAndContinuationFrames() throws Exception {
        start(endpoints(RawEchoEndpoint.class));

        // 未协商扩展时 RSV1=1 → 1002
        try (WsClient ws = connect("/raw")) {
            assertThat(ws.headers).doesNotContainKey("sec-websocket-extensions");
            ws.sendFrame(true, true, 1, deflate("x".getBytes(StandardCharsets.UTF_8)));
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1002);
        }

        // 已协商：控制帧（PING）RSV1=1 → 1002
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            ws.sendFrame(true, true, 9, new byte[] {1, 2, 3});
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1002);
        }

        // 已协商：续帧（CONTINUATION）RSV1=1 → 1002
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            ws.sendFrame(false, false, 1, "he".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(true, true, 0, "llo".getBytes(StandardCharsets.UTF_8));
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1002);
        }

        // 已协商：RSV2 仍非法 → 1002
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            ws.sendRawFrameWithRsv(0x20, true, 1, "x".getBytes(StandardCharsets.UTF_8));
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1002);
        }
    }

    @Test
    void outboundPartialMessagesMergeIntoSingleCompressedFrame() throws Exception {
        start(endpoints(OutPartialEndpoint.class));

        // 未协商：保持逐帧 partial 发送语义
        try (WsClient ws = connect("/ws/out-partial")) {
            ws.sendText("x");
            WFrame first = ws.readFrame();
            assertThat(first.opcode).isEqualTo(1);
            assertThat(first.fin).isFalse();
            assertThat(first.rsv1).isFalse();
            assertThat(first.text()).isEqualTo("par");
            WFrame second = ws.readFrame();
            assertThat(second.opcode).isEqualTo(0);
            assertThat(second.fin).isFalse();
            assertThat(second.text()).isEqualTo("tial");
            WFrame third = ws.readFrame();
            assertThat(third.opcode).isEqualTo(0);
            assertThat(third.fin).isTrue();
            assertThat(third.text()).isEqualTo("-x");

            ws.sendFrame(true, false, 2, new byte[] {9});
            WFrame b1 = ws.readFrame();
            assertThat(b1.opcode).isEqualTo(2);
            assertThat(b1.fin).isFalse();
            assertThat(b1.payload).containsExactly(1, 2);
            WFrame b2 = ws.readFrame();
            assertThat(b2.opcode).isEqualTo(0);
            assertThat(b2.fin).isTrue();
            assertThat(b2.payload).containsExactly(3);
        }

        // 已协商：partial 序列在 last=true 时合并压缩为单个 FIN+RSV1 帧
        try (WsClient ws = connect("/ws/out-partial", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            ws.sendText("x");
            WFrame merged = ws.readFrame();
            assertThat(merged.opcode).isEqualTo(1);
            assertThat(merged.fin).isTrue();
            assertThat(merged.rsv1).isTrue();
            assertThat(inflate(merged.payload)).isEqualTo("partial-x".getBytes(StandardCharsets.UTF_8));

            ws.sendFrame(true, false, 2, new byte[] {9});
            WFrame mergedBin = ws.readFrame();
            assertThat(mergedBin.opcode).isEqualTo(2);
            assertThat(mergedBin.fin).isTrue();
            assertThat(mergedBin.rsv1).isTrue();
            assertThat(inflate(mergedBin.payload)).containsExactly(1, 2, 3);
        }
    }

    @Test
    void getNegotiatedExtensionsReflectsNegotiation() throws Exception {
        start(endpoints(ExtInfoEndpoint.class));

        try (WsClient ws = connect("/ext", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            ws.sendText("info");
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isTrue();
            String info = new String(inflate(reply.payload), StandardCharsets.UTF_8);
            assertThat(info).contains("permessage-deflate");
            assertThat(info).contains("server_no_context_takeover");
            assertThat(info).contains("client_no_context_takeover");
            // 参数无值（Extension.Parameter.getValue() == null），由格式 "name;" 体现
            assertThat(info).doesNotContain("=null");
        }

        try (WsClient ws = connect("/ext")) {
            ws.sendText("info");
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isFalse();
            assertThat(reply.text()).isEqualTo("ext=");
        }
    }

    // ------------------------------------------------------------------
    // 2) 心跳 / idleTimeout
    // ------------------------------------------------------------------

    @Test
    void idleConnectionClosesWith1001AfterTimeout() throws Exception {
        IDLE_LAST_TIMEOUT.set(Long.MIN_VALUE);
        start(endpoints(IdleEndpoint.class));
        try (WsClient ws = connect("/ws/idle/250")) {
            await(() -> IDLE_LAST_TIMEOUT.get() == 250L, "session.setMaxIdleTimeout(250)");
            assertThat(ws.status).startsWith("HTTP/1.1 101");

            // WSC-2.2.2 / TCK setTimeout2：服务端不在空闲时主动 PING，到点直接关闭（线上 1001）。
            WFrame close = ws.readFrame();
            assertThat(close).isNotNull();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1001);
            assertThat(close.closeReason()).contains("idle timeout");

            // 服务端已断开 TCP：随后读到 EOF
            ws.socket.setSoTimeout(2000);
            assertThat(ws.readFrame()).isNull();
        }
    }

    @Test
    void unsolicitedPongKeepsIdleConnectionAlive() throws Exception {
        // TCK sendPongDelaysTimoutOnServerTest / WSC-2.2.5-2：客户端主动发送的 PONG 是入站活动，
        // 会刷新服务端空闲计时（与 setTimeout2 兼容：服务端自己不发 PING → 无自动 PONG）。
        start(endpoints(IdleEndpoint.class));
        try (WsClient ws = connect("/ws/idle/250")) {
            long started = System.currentTimeMillis();
            while (System.currentTimeMillis() - started < 700) {
                ws.sendFrame(true, false, 10, "hb".getBytes(StandardCharsets.UTF_8));
                Thread.sleep(120);
            }
            ws.sendText("alive");
            WFrame echo = ws.readFrame();
            assertThat(echo.opcode).isEqualTo(1);
            assertThat(echo.text()).isEqualTo("echo:alive:250");
        }
    }

    @Test
    void inboundActivityResetsIdleTimer() throws Exception {
        start(endpoints(IdleEndpoint.class));
        try (WsClient ws = connect("/ws/idle/400")) {
            // 每 ~100ms 发一条消息，总时长 > 2×timeout；每次入站活动都应重置空闲计时
            for (int i = 0; i < 8; i++) {
                ws.sendText("tick" + i);
                WFrame reply = ws.readFrame();
                assertThat(reply.opcode).as("no PING/CLOSE expected while active").isEqualTo(1);
                assertThat(reply.text()).isEqualTo("echo:tick" + i + ":400");
                Thread.sleep(100);
            }
            // 最后仍能正常 echo
            ws.sendText("final");
            assertThat(ws.readFrame().text()).isEqualTo("echo:final:400");
        }
    }

    @Test
    void outboundActivityResetsIdleTimer() throws Exception {
        start(endpoints(OutboundIdleEndpoint.class));
        try (WsClient ws = connect("/ws/outbound-idle/300")) {
            // 300ms 空闲上限；服务端每 ~80ms 发一条、客户端不发送。WSC-2.2.2：空闲 = 既无发送也无接收，
            // 因此只发不收的连接不得被判定为空闲（Tomcat WsSession.lastActiveWrite 语义）。
            for (int i = 0; i < 6; i++) {
                WFrame frame = ws.readFrame();
                assertThat(frame.opcode).as("outbound activity must keep the session open (beat " + i + ")")
                        .isEqualTo(1);
                assertThat(frame.text()).isEqualTo("beat:" + i);
            }
            ws.sendText("still-here");
            assertThat(ws.readFrame().text()).isEqualTo("echo:still-here");
        }
    }

    @Test
    void idleTimeoutDisabledForNonPositiveValue() throws Exception {
        IDLE_LAST_TIMEOUT.set(Long.MIN_VALUE);
        start(endpoints(IdleEndpoint.class));
        try (WsClient ws = connect("/ws/idle/0")) {
            await(() -> IDLE_LAST_TIMEOUT.get() == 0L, "session.setMaxIdleTimeout(0)");
            ws.socket.setSoTimeout(700);
            assertThatThrownBy(ws::readFrame).isInstanceOf(SocketTimeoutException.class);
            ws.socket.setSoTimeout(5000);

            ws.sendText("still-here");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("echo:still-here:0");
        }
    }

    @Test
    void defaultIdleTimeoutFromContainerAppliesToSessions() throws Exception {
        IDLE_DEFAULT_SEEN.set(Long.MIN_VALUE);
        start(ws -> {
            ws.setDefaultMaxSessionIdleTimeout(300);
            try {
                ws.addEndpoint(IdleDefaultEndpoint.class);
            } catch (DeploymentException e) {
                throw new IllegalStateException(e);
            }
        });
        try (WsClient ws = connect("/ws/idle-default")) {
            await(() -> IDLE_DEFAULT_SEEN.get() == 300L, "default maxIdleTimeout observed in @OnOpen");
            ws.sendText("hi");
            WFrame echo = ws.readFrame();
            assertThat(echo.opcode).isEqualTo(1);
            assertThat(echo.text()).isEqualTo("echo:hi");

            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1001);
            assertThat(close.closeReason()).contains("idle timeout");
        }
    }

    // ------------------------------------------------------------------
    // 3) Encoder / Decoder
    // ------------------------------------------------------------------

    private static void resetChatCodecCounters() {
        ChatEncoder.INIT.set(0);
        ChatEncoder.DESTROY.set(0);
        ChatEncoder.CONFIG_OK.set(false);
        ChatDecoder.INIT.set(0);
        ChatDecoder.DESTROY.set(0);
        ChatDecoder.CONFIG_OK.set(false);
    }

    @Test
    void textEncoderDecoderRoundTripWithPerConnectionLifecycle() throws Exception {
        resetChatCodecCounters();
        start(endpoints(CodecEndpoint.class));
        try (WsClient ws = connect("/ws/codec")) {
            ws.sendText("bob|hello");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.rsv1).isFalse();
            assertThat(reply.text()).isEqualTo("BOB|HELLO");

            // 客户端主动关闭握手
            ws.sendClose(1000, "bye");
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1000);
        }
        await(() -> ChatEncoder.DESTROY.get() >= 1 && ChatDecoder.DESTROY.get() >= 1,
                "Encoder/Decoder destroy() after close");
        assertThat(ChatEncoder.INIT.get()).isEqualTo(1);
        assertThat(ChatDecoder.INIT.get()).isEqualTo(1);
        assertThat(ChatEncoder.DESTROY.get()).isEqualTo(1);
        assertThat(ChatDecoder.DESTROY.get()).isEqualTo(1);
        assertThat(ChatEncoder.CONFIG_OK).isTrue();
        assertThat(ChatDecoder.CONFIG_OK).isTrue();
    }

    @Test
    void onMessageReturnValueIsEncodedWithCustomType() throws Exception {
        start(endpoints(CodecReturnEndpoint.class));
        try (WsClient ws = connect("/ws/codec-return")) {
            ws.sendText("ann|hi");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.rsv1).isFalse();
            assertThat(reply.text()).isEqualTo("ann|ret:hi");
        }
    }

    @Test
    void endpointConfigExposesDeclaredEncodersAndDecoders() throws Exception {
        start(endpoints(CodecInfoEndpoint.class));
        try (WsClient ws = connect("/ws/codec-info")) {
            ws.sendText("x");
            WFrame reply = ws.readFrame();
            assertThat(reply.text()).isEqualTo("1:" + ChatEncoder.class.getName()
                    + "|1:" + ChatDecoder.class.getName());
        }
    }

    @Test
    void binaryEncoderDecoderRoundTrip() throws Exception {
        start(endpoints(BinaryCodecEndpoint.class));
        try (WsClient ws = connect("/ws/bin")) {
            ws.sendFrame(true, false, 2, "7:hello".getBytes(StandardCharsets.UTF_8));
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(2);
            assertThat(reply.fin).isTrue();
            assertThat(reply.rsv1).isFalse();
            assertThat(new String(reply.payload, StandardCharsets.UTF_8)).isEqualTo("8:HELLO");

            // Decoder.Binary.willDecode=false → 1007
            ws.sendFrame(true, false, 2, "not-a-note".getBytes(StandardCharsets.UTF_8));
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1007);
        }
    }

    @Test
    void sendObjectWithoutMatchingEncoderFailsWithIOException() throws Exception {
        start(endpoints(NoEncoderEndpoint.class));
        try (WsClient ws = connect("/ws/no-encoder")) {
            ws.sendText("basic");
            assertThat(ws.readFrame().text()).isEqualTo("ioe");

            ws.sendText("async");
            assertThat(ws.readFrame().text()).isEqualTo("async-ioe");
        }
    }

    @Test
    void textDecoderWillDecodeFalseAndDecodeFailureCloseWith1007() throws Exception {
        start(endpoints(CodecEndpoint.class, CodecBoomEndpoint.class));

        // willDecode=false
        try (WsClient ws = connect("/ws/codec")) {
            ws.sendText("no-separator");
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1007);
        }

        // decode 抛 DecodeException
        try (WsClient ws = connect("/ws/codec-boom")) {
            ws.sendText("!boom");
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1007);
        }
    }

    @Test
    void programmaticServerEndpointConfigCarriesEncodersAndDecoders() throws Exception {
        ServerEndpointConfig config = ServerEndpointConfig.Builder
                .create(ProgCodecEndpoint.class, "/ws/prog-codec")
                .encoders(List.of(ChatEncoder.class))
                .decoders(List.of(ChatDecoder.class))
                // 不显式传 configurator：由 OWC 的 META-INF/services 默认 Configurator provider 提供
                .build();
        assertThat(config.getConfigurator()).isNotNull();
        start(ws -> {
            try {
                ws.addEndpoint(config);
            } catch (DeploymentException e) {
                throw new IllegalStateException(e);
            }
        });

        WsServerContainer container = server.websocket();
        assertThat(container.registeredPaths()).contains("/ws/prog-codec");
        assertThat(container.endpoint("/ws/prog-codec").encoders()).containsExactly(ChatEncoder.class);
        assertThat(container.endpoint("/ws/prog-codec").decoders()).containsExactly(ChatDecoder.class);

        resetChatCodecCounters();
        try (WsClient ws = connect("/ws/prog-codec")) {
            ws.sendText("p|q");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("prog:p:q");
        }
        await(() -> ChatDecoder.DESTROY.get() >= 1, "programmatic decoder destroy()");
        assertThat(ChatDecoder.INIT.get()).isEqualTo(1);
        assertThat(ChatDecoder.DESTROY.get()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // 4) MessageHandler.Partial 与 @OnMessage partial
    // ------------------------------------------------------------------

    @Test
    void messageHandlerPartialAndWholeDispatchPerFrame() throws Exception {
        start(endpoints(HandlerEndpoint.class));
        try (WsClient ws = connect("/ws/handlers")) {
            // 文本 3 帧：Partial 每帧一次（last 仅末帧 true），Whole 末帧后一次完整消息
            ws.sendFrame(false, false, 1, "he".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(false, false, 0, "ll".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(true, false, 0, "o".getBytes(StandardCharsets.UTF_8));
            assertThat(ws.readFrame().text()).isEqualTo("p:he:false");
            assertThat(ws.readFrame().text()).isEqualTo("p:ll:false");
            assertThat(ws.readFrame().text()).isEqualTo("p:o:true");
            assertThat(ws.readFrame().text()).isEqualTo("w:hello|he:false,ll:false,o:true");

            // 二进制 2 帧：Partial<byte[]> 每帧一次，Whole<byte[]> 一次完整
            ws.sendFrame(false, false, 2, new byte[] {65, 66});
            ws.sendFrame(true, false, 0, new byte[] {67});
            assertThat(ws.readFrame().text()).isEqualTo("bp:AB:false");
            assertThat(ws.readFrame().text()).isEqualTo("bp:C:true");
            assertThat(ws.readFrame().text()).isEqualTo("bw:ABC");
        }
    }

    @Test
    void annotatedOnMessagePartialReceivesEachFrame() throws Exception {
        start(endpoints(PartialEndpoint.class));
        try (WsClient ws = connect("/partial")) {
            // 文本分片 3 帧 → 3 次 partial 回调（last 仅最后 true）
            ws.sendFrame(false, false, 1, "he".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(false, false, 0, "ll".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(true, false, 0, "o".getBytes(StandardCharsets.UTF_8));
            assertThat(ws.readFrame().text()).isEqualTo("p:he:false");
            assertThat(ws.readFrame().text()).isEqualTo("p:ll:false");
            assertThat(ws.readFrame().text()).isEqualTo("p:o:true");

            // 二进制分片 3 帧
            ws.sendFrame(false, false, 2, new byte[] {1, 2});
            ws.sendFrame(false, false, 0, new byte[] {3});
            ws.sendFrame(true, false, 0, new byte[] {4, 5, 6});
            assertThat(ws.readFrame().text()).isEqualTo("b:2:false");
            assertThat(ws.readFrame().text()).isEqualTo("b:1:false");
            assertThat(ws.readFrame().text()).isEqualTo("b:3:true");

            // 未分片的单帧消息也按 partial（last=true）投递一次
            ws.sendText("solo");
            assertThat(ws.readFrame().text()).isEqualTo("p:solo:true");
        }
    }

    @Test
    void fragmentedTextSplitsUtf8CodePointAcrossFramesWithoutReplacementChars() throws Exception {
        start(endpoints(PartialEndpoint.class));
        try (WsClient ws = connect("/partial")) {
            byte[] zhong = "中".getBytes(StandardCharsets.UTF_8);
            // 'a' + 中 的第 1 字节 / 中 的其余 2 字节 / 'b'：码点被分片拆开是合法的线上表示
            ws.sendFrame(false, false, 1, new byte[] {'a', zhong[0]});
            ws.sendFrame(false, false, 0, new byte[] {zhong[1], zhong[2]});
            ws.sendFrame(true, false, 0, new byte[] {'b'});
            assertThat(ws.readFrame().text()).isEqualTo("p:a:false");
            assertThat(ws.readFrame().text()).isEqualTo("p:中:false");
            assertThat(ws.readFrame().text()).isEqualTo("p:b:true");
        }
    }

    @Test
    void invalidUtf8FragmentClosesWith1007BeforePartialDelivery() throws Exception {
        start(endpoints(PartialEndpoint.class));
        try (WsClient ws = connect("/partial")) {
            // 非法 UTF-8 片段：必须在投递给 partial 处理器之前失败（不得先投递替换字符）。
            ws.sendFrame(false, false, 1, new byte[] {'a', (byte) 0xFF});
            WFrame first = ws.readFrame();
            assertThat(first.opcode).as("invalid UTF-8 must not be delivered to the partial handler")
                    .isEqualTo(8);
            assertThat(first.closeCode()).isEqualTo(1007);
        }
    }

    @Test
    void typedWholeMessageHandlerUsesDecoderAndEncoder() throws Exception {
        start(endpoints(HandlerCodecEndpoint.class));

        try (WsClient ws = connect("/ws/handlers-codec")) {
            ws.sendText("bob|hi");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.rsv1).isFalse();
            assertThat(reply.text()).isEqualTo("bob|got:hi");

            // 只有 Decoder.Text 的自定义类型 handler 不接收二进制消息，也不应因此断开
            ws.sendFrame(true, false, 2, new byte[] {1, 2, 3});
            ws.sendText("ann|yo");
            WFrame second = ws.readFrame();
            assertThat(second.opcode).isEqualTo(1);
            assertThat(second.text()).isEqualTo("ann|got:yo");
        }

        // 自定义类型解码失败（willDecode=false）→ 1007
        try (WsClient ws = connect("/ws/handlers-codec")) {
            ws.sendText("broken");
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1007);
        }
    }

    @Test
    void partialHandlerReceivesCompressedMessageOnceAtEnd() throws Exception {
        start(endpoints(PartialEndpoint.class));
        try (WsClient ws = connect("/partial", Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            String text = "compressed partial payload " + "xyz".repeat(200);
            byte[] compressed = deflate(text.getBytes(StandardCharsets.UTF_8));
            int half = compressed.length / 2;
            ws.sendFrame(false, true, 1, Arrays.copyOfRange(compressed, 0, half));
            ws.sendFrame(true, false, 0, Arrays.copyOfRange(compressed, half, compressed.length));

            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.rsv1).isTrue();
            assertThat(reply.fin).isTrue();
            // 压缩消息的 partial 语义：整条解压后投递一次，last=true
            assertThat(new String(inflate(reply.payload), StandardCharsets.UTF_8))
                    .isEqualTo("p:" + text + ":true");
        }
    }

    // ------------------------------------------------------------------
    // 4) 服务端语义（RemoteEndpoint / @OnError / path param / idle timeout）
    // ------------------------------------------------------------------

    @Test
    void userEncoderOverridesPrimitiveDefaultEncoderForSendObject() throws Exception {
        start(endpoints(UserEncoderEndpoint.class));
        try (WsClient ws = connect("/ws/user-encoder")) {
            ws.sendText("x");
            assertThat(ws.readFrame().text()).isEqualTo("ENC:true");
            assertThat(ws.readFrame().text()).isEqualTo("done");
        }
    }

    @Test
    void onMessageIOExceptionReachesOnErrorWithOriginalMessageAndPathParams() throws Exception {
        start(endpoints(IoeEndpoint.class));
        try (WsClient ws = connect("/ws/ioe/false")) {
            ws.sendText("boom");
            assertThat(ws.readFrame().text())
                    .isEqualTo("err:IOException:TCK INTENDED ERROR:false");
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1011);
        }
    }

    @Test
    void braceStylePathParamAnnotationResolvesTemplateVariable() throws Exception {
        start(endpoints(BraceParamEndpoint.class));
        try (WsClient ws = connect("/ws/brace/true")) {
            ws.sendText("true");
            assertThat(ws.readFrame().text()).isEqualTo("true:true");
        }
    }

    @Test
    void serverIdleTimeoutDelivers1006ToOnClose() throws Exception {
        IDLE_CLOSE_CODE.set(Integer.MIN_VALUE);
        start(endpoints(IdleCloseEndpoint.class));
        try (WsClient ws = connect("/ws/idle-close/150")) {
            WFrame close = ws.readFrame();
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1001);
            assertThat(close.closeReason()).contains("idle timeout");
        }
        await(() -> IDLE_CLOSE_CODE.get() == 1006, "server @OnClose reports 1006 for idle timeout");
    }

    @Test
    void sendFromInsideOnMessageIsFlushedBeforeHandlerReturns() throws Exception {
        // TCK setTimeout1：@OnMessage 在 poller 线程内先 sendText 再 Thread.sleep(40s)；
        // 入队的帧必须在回调返回前就写到对端（Poller 线程内同步冲刷），不能等 handler 返回。
        start(endpoints(FlushThenBlockEndpoint.class));
        try (WsClient ws = connect("/ws/flush-then-block")) {
            long started = System.currentTimeMillis();
            ws.sendText("x");
            assertThat(ws.readFrame().text()).isEqualTo("first");
            assertThat(ws.readFrame().text()).isEqualTo("second");
            assertThat(System.currentTimeMillis() - started)
                    .as("first two sends must reach the peer before @OnMessage returns")
                    .isLessThan(700L);
            assertThat(ws.readFrame().text()).isEqualTo("late");
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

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

    private static WFrame readTextSkippingPings(WsClient ws) throws IOException {
        while (true) {
            WFrame frame = ws.readFrame();
            assertThat(frame).isNotNull();
            if (frame.opcode == 9) {
                ws.sendFrame(true, false, 10, frame.payload);
                continue;
            }
            return frame;
        }
    }

    /** 客户端侧独立实现的 raw DEFLATE（permessage-deflate 消息压缩，剥离 4 字节尾巴）。 */
    static byte[] deflate(byte[] payload) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try {
            deflater.setInput(payload);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (true) {
                int n = deflater.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH);
                if (n > 0) {
                    out.write(buf, 0, n);
                }
                if (n == 0) {
                    break;
                }
                if (deflater.needsInput() && n < buf.length) {
                    break;
                }
            }
            byte[] raw = out.toByteArray();
            assertThat(raw.length).isGreaterThanOrEqualTo(4);
            assertThat(raw[raw.length - 4]).isZero();
            assertThat(raw[raw.length - 3]).isZero();
            assertThat(raw[raw.length - 2]).isEqualTo((byte) 0xFF);
            assertThat(raw[raw.length - 1]).isEqualTo((byte) 0xFF);
            return Arrays.copyOf(raw, raw.length - 4);
        } finally {
            deflater.end();
        }
    }

    /** 客户端侧独立实现的 raw INFLATE（补回 4 字节尾巴）。 */
    static byte[] inflate(byte[] compressed) {
        Inflater inflater = new Inflater(true);
        try {
            byte[] input = new byte[compressed.length + 4];
            System.arraycopy(compressed, 0, input, 0, compressed.length);
            input[compressed.length] = 0x00;
            input[compressed.length + 1] = 0x00;
            input[compressed.length + 2] = (byte) 0xFF;
            input[compressed.length + 3] = (byte) 0xFF;
            inflater.setInput(input);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inflater.finished()) {
                int n;
                try {
                    n = inflater.inflate(buf);
                } catch (DataFormatException e) {
                    throw new IllegalStateException("client inflate failed", e);
                }
                if (n > 0) {
                    out.write(buf, 0, n);
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break;
                } else {
                    break;
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    /**
     * 严格解析 RFC 1951 stored-block 流（补回 RFC 7692 的 4 字节尾巴）：断言每块
     * BFINAL=0、BTYPE=00、填充位 0、LEN/NLEN 互补，返回拼接输出。只允许 stored 块意味着
     * 没有 LZ77 回引/历史距离 → 对任意 ≥8 位窗口的解压器都合法（不需要真实窗口状态）。
     */
    static byte[] decodeStoredOnly(byte[] compressed) {
        byte[] in = Arrays.copyOf(compressed, compressed.length + 4);
        in[compressed.length] = 0x00;
        in[compressed.length + 1] = 0x00;
        in[compressed.length + 2] = (byte) 0xFF;
        in[compressed.length + 3] = (byte) 0xFF;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = 0;
        while (pos < in.length) {
            int header = in[pos++] & 0xFF;
            assertThat(header & 0b0000_0111)
                    .as("DEFLATE block must be BFINAL=0, BTYPE=00 (stored): 0x%02x", header)
                    .isZero();
            assertThat(header & 0b1111_1000)
                    .as("stored block padding bits must be zero: 0x%02x", header)
                    .isZero();
            assertThat(pos + 4).as("truncated stored block LEN/NLEN").isLessThanOrEqualTo(in.length);
            int len = (in[pos] & 0xFF) | ((in[pos + 1] & 0xFF) << 8);
            int nlen = (in[pos + 2] & 0xFF) | ((in[pos + 3] & 0xFF) << 8);
            pos += 4;
            assertThat(len).as("stored block length must be <= 65535").isLessThanOrEqualTo(65535);
            assertThat(nlen).as("NLEN must be one's complement of LEN").isEqualTo((~len) & 0xFFFF);
            assertThat(pos + len).as("truncated stored block data").isLessThanOrEqualTo(in.length);
            out.write(in, pos, len);
            pos += len;
        }
        return out.toByteArray();
    }

    /** 断言消息载荷是 stored-block 流（末尾保留空块头 0x00），并可还原为 expected。 */
    static void assertStoredBlocksDecodeTo(byte[] compressed, byte[] expected) {
        assertThat(compressed).isNotEmpty();
        assertThat(compressed[compressed.length - 1]).isZero();
        assertThat(decodeStoredOnly(compressed)).isEqualTo(expected);
    }

    // ---- 服务端 RemoteEndpoint / @OnError / 超时语义（TCK 服务端簇回归） ----

    /** 应用 Encoder.Text<Boolean>：按 WSC-4.7-2 覆盖容器默认 boolean 编码器。 */
    public static class BoolTextEncoder implements Encoder.Text<Boolean> {
        @Override
        public String encode(Boolean object) {
            return "ENC:" + object;
        }
    }

    @ServerEndpoint(value = "/ws/user-encoder", encoders = {BoolTextEncoder.class})
    public static class UserEncoderEndpoint {
        @OnMessage
        public String onMessage(String message, Session session) throws IOException, EncodeException {
            session.getBasicRemote().sendObject(Boolean.TRUE);
            return "done";
        }
    }

    @ServerEndpoint("/ws/ioe/{param}")
    public static class IoeEndpoint {
        @OnMessage
        public String onMessage(@PathParam("param") boolean param, String message) throws IOException {
            throw new IOException("TCK INTENDED ERROR");
        }

        @OnError
        public void onError(@PathParam("param") boolean param, Session session, Throwable t)
                throws IOException {
            session.getBasicRemote().sendText("err:" + t.getClass().getSimpleName() + ":"
                    + t.getMessage() + ":" + param);
        }
    }

    @ServerEndpoint("/ws/brace/{param}")
    public static class BraceParamEndpoint {
        @OnMessage
        public String echo(@PathParam("{param}") Boolean param, Boolean b, Session session) {
            return b + ":" + param;
        }
    }

    static final AtomicInteger IDLE_CLOSE_CODE = new AtomicInteger();

    @ServerEndpoint("/ws/idle-close/{ms}")
    public static class IdleCloseEndpoint {
        @OnOpen
        public void onOpen(Session session, @PathParam("ms") String ms) {
            session.setMaxIdleTimeout(Long.parseLong(ms));
        }

        @OnClose
        public void onClose(CloseReason reason) {
            IDLE_CLOSE_CODE.set(reason.getCloseCode().getCode());
        }
    }

    @ServerEndpoint("/ws/flush-then-block")
    public static class FlushThenBlockEndpoint {
        @OnMessage
        public void onMessage(String message, Session session) throws Exception {
            session.getBasicRemote().sendText("first");
            session.getBasicRemote().sendText("second");
            Thread.sleep(800);
            session.getBasicRemote().sendText("late");
        }
    }

    // ------------------------------------------------------------------
    // 原始 WebSocket 客户端（支持扩展头、RSV1 读取、压缩）
    // ------------------------------------------------------------------

    static final class WFrame {
        final boolean fin;
        final boolean rsv1;
        final int opcode;
        final byte[] payload;

        WFrame(boolean fin, boolean rsv1, int opcode, byte[] payload) {
            this.fin = fin;
            this.rsv1 = rsv1;
            this.opcode = opcode;
            this.payload = payload;
        }

        String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }

        int closeCode() {
            return payload.length >= 2 ? (((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF)) : -1;
        }

        String closeReason() {
            return payload.length > 2
                    ? new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8) : "";
        }
    }

    static final class WsClient implements AutoCloseable {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        final String key;
        final String status;
        final Map<String, String> headers;

        WsClient(int port, String path, Map<String, String> extraHeaders) throws Exception {
            this.socket = new Socket("127.0.0.1", port);
            this.socket.setSoTimeout(5000);
            this.socket.setTcpNoDelay(true);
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
            this.status = readLine();
            this.headers = readHeaders();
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
            Map<String, String> result = new LinkedHashMap<>();
            String line;
            while ((line = readLine()) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    result.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT),
                            line.substring(c + 1).trim());
                }
            }
            return result;
        }

        void sendFrame(boolean fin, boolean rsv1, int opcode, byte[] payload) throws IOException {
            out.write(WsFrameEncoder.encodeMasked(fin, rsv1, opcode, payload, null));
            out.flush();
        }

        /** 直接写原始帧头（用于构造 RSV2 等非法位）。 */
        void sendRawFrameWithRsv(int rsvBits, boolean fin, int opcode, byte[] payload) throws IOException {
            byte[] mask = WsFrameEncoder.randomMask();
            int headerLen = 2 + (payload.length < 126 ? 0 : payload.length <= 0xFFFF ? 2 : 8) + 4;
            byte[] frame = new byte[headerLen + payload.length];
            frame[0] = (byte) ((fin ? 0x80 : 0) | (rsvBits & 0x70) | (opcode & 0x0F));
            if (payload.length < 126) {
                frame[1] = (byte) (0x80 | payload.length);
            } else if (payload.length <= 0xFFFF) {
                frame[1] = (byte) (0x80 | 126);
                frame[2] = (byte) (payload.length >>> 8);
                frame[3] = (byte) payload.length;
            } else {
                frame[1] = (byte) (0x80 | 127);
                long len = payload.length;
                for (int i = 0; i < 8; i++) {
                    frame[2 + i] = (byte) (len >>> (56 - 8 * i));
                }
            }
            System.arraycopy(mask, 0, frame, headerLen - 4, 4);
            for (int i = 0; i < payload.length; i++) {
                frame[headerLen + i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            out.write(frame);
            out.flush();
        }

        void sendText(String text) throws IOException {
            sendFrame(true, false, 1, text.getBytes(StandardCharsets.UTF_8));
        }

        void sendClose(int code, String reason) throws IOException {
            byte[] reasonBytes = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
            byte[] payload = new byte[2 + reasonBytes.length];
            payload[0] = (byte) (code >>> 8);
            payload[1] = (byte) code;
            System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.length);
            sendFrame(true, false, 8, payload);
        }

        WFrame readFrame() throws IOException {
            int b0 = in.read();
            if (b0 < 0) {
                return null;
            }
            int b1 = in.read();
            if (b1 < 0) {
                return null;
            }
            boolean fin = (b0 & 0x80) != 0;
            boolean rsv1 = (b0 & 0x40) != 0;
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
            return new WFrame(fin, rsv1, opcode, payload);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
