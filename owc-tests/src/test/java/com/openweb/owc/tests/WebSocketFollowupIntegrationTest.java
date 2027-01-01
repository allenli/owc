package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import jakarta.websocket.DecodeException;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.MessageHandler;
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
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.BinaryNote;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.BinaryNoteDecoder;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.BinaryNoteEncoder;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.ChatDecoder;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.ChatEncoder;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.ChatMessage;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.ExtInfoEndpoint;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.RawEchoEndpoint;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WFrame;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WsClient;
import com.openweb.owc.websocket.WsServerContainer;

/**
 * WebSocket 后续增强端到端测试（原始 socket 客户端，复用既有 WS 测试夹具）：
 *
 * <ul>
 *   <li>Encoder/Decoder Stream 变体（TextStream / BinaryStream，@ServerEndpoint 与 ServerEndpointConfig）</li>
 *   <li>permessage-deflate 显式协商（no_context_takeover / 窗口位）与双向 context takeover 状态复用</li>
 *   <li>自定义 Configurator（checkOrigin / modifyHandshake / getEndpointInstance）</li>
 *   <li>@OnMessage PongMessage 与 MessageHandler.Whole&lt;PongMessage&gt;</li>
 *   <li>自定义类型 MessageHandler.Partial&lt;T&gt; 与 @OnMessage 自定义类型 + last</li>
 *   <li>@OnMessage Reader / InputStream 与 MessageHandler.Whole&lt;Reader/InputStream&gt;</li>
 * </ul>
 */
class WebSocketFollowupIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private final List<WsClient> clients = new ArrayList<>();

    // ==================================================================
    // 夹具：Stream Encoder / Decoder
    // ==================================================================

    public static final class StreamNote {
        public final String channel;
        public final String body;

        public StreamNote(String channel, String body) {
            this.channel = channel;
            this.body = body;
        }
    }

    public static final class StreamTextEncoder implements Encoder.TextStream<StreamNote> {
        @Override
        public void encode(StreamNote note, Writer writer) throws IOException {
            writer.write(note.channel + "|" + note.body);
        }
    }

    public static final class StreamTextDecoder implements Decoder.TextStream<StreamNote> {
        @Override
        public StreamNote decode(Reader reader) throws IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = reader.read()) != -1) {
                sb.append((char) c);
            }
            String value = sb.toString();
            int idx = value.indexOf('|');
            return new StreamNote(idx < 0 ? "?" : value.substring(0, idx),
                    idx < 0 ? value : value.substring(idx + 1));
        }
    }

    public static final class StreamBinaryEncoder implements Encoder.BinaryStream<StreamNote> {
        @Override
        public void encode(StreamNote note, OutputStream os) throws IOException {
            byte[] channel = note.channel.getBytes(StandardCharsets.UTF_8);
            os.write(channel.length);
            os.write(channel);
            os.write(note.body.getBytes(StandardCharsets.UTF_8));
        }
    }

    public static final class StreamBinaryDecoder implements Decoder.BinaryStream<StreamNote> {
        @Override
        public StreamNote decode(InputStream in) throws IOException {
            int length = in.read();
            if (length < 0) {
                return new StreamNote("", "");
            }
            byte[] channel = in.readNBytes(length);
            byte[] body = in.readAllBytes();
            return new StreamNote(new String(channel, StandardCharsets.UTF_8),
                    new String(body, StandardCharsets.UTF_8));
        }
    }

    @ServerEndpoint(value = "/followup/stream/text",
            encoders = {StreamTextEncoder.class}, decoders = {StreamTextDecoder.class})
    public static class StreamTextEndpoint {
        @OnMessage
        public StreamNote onMessage(StreamNote note) {
            return new StreamNote("echo", note.channel + ":" + note.body);
        }
    }

    @ServerEndpoint(value = "/followup/stream/binary",
            encoders = {StreamBinaryEncoder.class}, decoders = {StreamBinaryDecoder.class})
    public static class StreamBinaryEndpoint {
        @OnMessage
        public StreamNote onMessage(StreamNote note) {
            return new StreamNote("echo", note.channel + ":" + note.body);
        }
    }

    @ServerEndpoint(value = "/followup/stream/send-text", encoders = {StreamTextEncoder.class})
    public static class StreamSendTextEndpoint {
        @OnMessage
        public void onMessage(String command, Session session) throws IOException, EncodeException {
            session.getBasicRemote().sendObject(new StreamNote("srv", command));
        }
    }

    @ServerEndpoint(value = "/followup/stream/send-binary", encoders = {StreamBinaryEncoder.class})
    public static class StreamSendBinaryEndpoint {
        @OnMessage
        public void onMessage(String command, Session session) {
            // AsyncRemote.sendObject 同样走 Stream Encoder（OWC 的 async 发送为同步完成）
            session.getAsyncRemote().sendObject(new StreamNote("srv", command));
        }
    }

    /** 无 @ServerEndpoint 注解，经程序化 ServerEndpointConfig 注册（Stream 编解码器）。 */
    public static class ProgStreamEndpoint {
        @OnMessage
        public StreamNote onMessage(StreamNote note) {
            return new StreamNote("prog", note.channel + ":" + note.body);
        }
    }

    // ==================================================================
    // 夹具：PongMessage
    // ==================================================================

    @ServerEndpoint("/followup/pong/annotated")
    public static class PongAnnotatedEndpoint {
        @OnMessage
        public void onPong(PongMessage pong, Session session) throws IOException {
            session.getBasicRemote().sendText("ann-pong:" + pongText(pong));
        }

        @OnMessage
        public String onText(String message) {
            return "text:" + message;
        }
    }

    @ServerEndpoint("/followup/pong/handler")
    public static class PongHandlerEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            session.addMessageHandler(PongMessage.class,
                    (MessageHandler.Whole<PongMessage>) pong -> send(session, "handler-pong:" + pongText(pong)));
            session.addMessageHandler(String.class, (MessageHandler.Whole<String>) message -> {
                if (message.startsWith("count:")) {
                    send(session, "handler-count:" + session.getMessageHandlers().size());
                } else {
                    send(session, "handler-text:" + message);
                }
            });
        }
    }

    private static String pongText(PongMessage pong) {
        ByteBuffer buffer = pong.getApplicationData();
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    // ==================================================================
    // 夹具：自定义类型 Partial
    // ==================================================================

    @ServerEndpoint(value = "/followup/partial/custom",
            encoders = {ChatEncoder.class}, decoders = {ChatDecoder.class})
    public static class CustomPartialEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            session.addMessageHandler(ChatMessage.class,
                    (MessageHandler.Partial<ChatMessage>) (message, last) -> {
                        try {
                            session.getBasicRemote().sendObject(
                                    new ChatMessage("p", message.text + ":" + last));
                        } catch (IOException | EncodeException e) {
                            throw new UncheckedIOException(new IOException(e));
                        }
                    });
        }
    }

    @ServerEndpoint(value = "/followup/partial/custom-binary",
            encoders = {BinaryNoteEncoder.class}, decoders = {BinaryNoteDecoder.class})
    public static class CustomBinaryPartialEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            session.addMessageHandler(BinaryNote.class,
                    (MessageHandler.Partial<BinaryNote>) (note, last) -> {
                        try {
                            session.getBasicRemote().sendObject(new BinaryNote(note.id, note.note + ":" + last));
                        } catch (IOException | EncodeException e) {
                            throw new UncheckedIOException(new IOException(e));
                        }
                    });
        }
    }

    @ServerEndpoint(value = "/followup/partial/annotated",
            encoders = {ChatEncoder.class}, decoders = {ChatDecoder.class})
    public static class AnnotatedCustomPartialEndpoint {
        @OnMessage
        public void onMessage(Session session, ChatMessage message, boolean last)
                throws IOException, EncodeException {
            session.getBasicRemote().sendObject(new ChatMessage("a", message.text + ":" + last));
        }
    }

    /** 未显式传 Class 的匿名 MessageHandler.Partial<ChatMessage>（验证泛型/桥接方法推断）。 */
    @ServerEndpoint(value = "/followup/partial/untyped",
            encoders = {ChatEncoder.class}, decoders = {ChatDecoder.class})
    public static class UntypedCustomPartialEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            session.addMessageHandler(new MessageHandler.Partial<ChatMessage>() {
                @Override
                public void onMessage(ChatMessage message, boolean last) {
                    try {
                        session.getBasicRemote().sendObject(new ChatMessage("u", message.text + ":" + last));
                    } catch (IOException | EncodeException e) {
                        throw new UncheckedIOException(new IOException(e));
                    }
                }
            });
        }
    }

    // ==================================================================
    // 夹具：Reader / InputStream
    // ==================================================================

    @ServerEndpoint("/followup/stream/reader")
    public static class ReaderEndpoint {
        @OnMessage
        public String onMessage(Reader reader) throws IOException {
            StringBuilder sb = new StringBuilder();
            char[] buffer = new char[16];
            int n;
            while ((n = reader.read(buffer)) != -1) {
                sb.append(buffer, 0, n);
            }
            return "reader:" + sb;
        }
    }

    @ServerEndpoint("/followup/stream/input")
    public static class InputStreamEndpoint {
        @OnMessage
        public String onMessage(InputStream in) throws IOException {
            return "input:" + HexFormat.of().formatHex(in.readAllBytes());
        }
    }

    @ServerEndpoint("/followup/stream/handlers")
    public static class StreamHandlerEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            session.addMessageHandler(Reader.class, (MessageHandler.Whole<Reader>) reader -> {
                StringBuilder sb = new StringBuilder();
                char[] buffer = new char[16];
                try {
                    int n;
                    while ((n = reader.read(buffer)) != -1) {
                        sb.append(buffer, 0, n);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                send(session, "hreader:" + sb);
            });
            session.addMessageHandler(InputStream.class, (MessageHandler.Whole<InputStream>) in -> {
                try {
                    send(session, "hinput:" + HexFormat.of().formatHex(in.readAllBytes()));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    // ==================================================================
    // 夹具：自定义 Configurator（注解端点）
    // ==================================================================

    static final class ConfigState {
        static final AtomicReference<String> DENY_ORIGIN = new AtomicReference<>("http://evil.example");
        static final AtomicInteger INSTANCES = new AtomicInteger();
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();

        static void reset() {
            DENY_ORIGIN.set("http://evil.example");
            INSTANCES.set(0);
            EVENTS.clear();
        }
    }

    public static class AnnotationConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public boolean checkOrigin(String originHeaderValue) {
            ConfigState.EVENTS.add("origin=" + originHeaderValue);
            return !ConfigState.DENY_ORIGIN.get().equals(originHeaderValue);
        }

        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request,
                                    HandshakeResponse response) {
            ConfigState.EVENTS.add("modify=" + request.getRequestURI().getPath());
            List<String> tokens = request.getParameterMap().get("token");
            sec.getUserProperties().put("token",
                    tokens == null || tokens.isEmpty() ? "none" : tokens.get(0));
            List<String> clientHeaders = request.getHeaders().get("X-Client");
            String clientHeader = clientHeaders == null || clientHeaders.isEmpty()
                    ? "missing" : clientHeaders.get(0);
            sec.getUserProperties().put("clientHeader", clientHeader);
            response.getHeaders().put("X-Configurator", List.of("annotation"));
            response.getHeaders().put("X-Client-Echo", List.of(clientHeader));
            // 关键握手头不能被 Configurator 覆盖
            response.getHeaders().put("Sec-WebSocket-Protocol", List.of("hijack"));
        }

        @Override
        public <T> T getEndpointInstance(Class<T> endpointClass) throws InstantiationException {
            ConfigState.INSTANCES.incrementAndGet();
            ConfigState.EVENTS.add("instance=" + endpointClass.getSimpleName());
            try {
                T instance = endpointClass.getDeclaredConstructor().newInstance();
                if (instance instanceof ConfigEndpoint endpoint) {
                    endpoint.constructedBy = "configurator";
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

    @ServerEndpoint(value = "/followup/config/annotated", configurator = AnnotationConfigurator.class)
    public static class ConfigEndpoint {
        public String constructedBy = "reflection";

        @OnOpen
        public void onOpen(Session session, EndpointConfig config) throws IOException {
            session.getBasicRemote().sendText("open:" + constructedBy + ":"
                    + config.getUserProperties().get("token") + ":"
                    + config.getUserProperties().get("clientHeader"));
        }

        @OnMessage
        public String onMessage(String message, Session session) {
            return "msg:" + message + ":" + session.getUserProperties().get("token");
        }
    }

    // ==================================================================
    // 夹具：自定义 Configurator（程序化 ServerEndpointConfig）
    // ==================================================================

    public static class ProgConfigEndpoint {
        public String tag = "unset";

        @OnOpen
        public void onOpen(Session session, EndpointConfig config) throws IOException {
            session.getBasicRemote().sendText("popen:" + tag + ":" + config.getUserProperties().get("k"));
        }

        @OnMessage
        public String onMessage(String message, Session session) {
            return "pmsg:" + message + ":" + tag + ":" + session.getUserProperties().get("k");
        }
    }

    static final class ProgrammaticConfigurator extends ServerEndpointConfig.Configurator {
        final AtomicInteger instances = new AtomicInteger();
        final AtomicInteger originChecks = new AtomicInteger();
        final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        public boolean checkOrigin(String originHeaderValue) {
            originChecks.incrementAndGet();
            events.add("origin=" + originHeaderValue);
            return !"http://deny.example".equals(originHeaderValue);
        }

        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request,
                                    HandshakeResponse response) {
            events.add("modify=" + request.getQueryString());
            List<String> values = request.getParameterMap().get("p");
            sec.getUserProperties().put("k", values == null || values.isEmpty() ? "none" : values.get(0));
            response.getHeaders().put("X-Prog-Configurator", List.of("yes"));
        }

        @Override
        public <T> T getEndpointInstance(Class<T> endpointClass) throws InstantiationException {
            try {
                T instance = endpointClass.getDeclaredConstructor().newInstance();
                if (instance instanceof ProgConfigEndpoint endpoint) {
                    endpoint.tag = "prog-" + instances.incrementAndGet();
                }
                events.add("instance=" + endpointClass.getSimpleName());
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
    // 生命周期 / 启动辅助
    // ==================================================================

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

    private static void send(Session session, String text) {
        try {
            session.getBasicRemote().sendText(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static byte[] encodeStreamNoteBinary(String channel, String body) {
        byte[] ch = channel.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(ch.length);
        out.writeBytes(ch);
        out.writeBytes(body.getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    static String decodeStreamNoteBinary(byte[] payload) {
        ByteBuffer buffer = ByteBuffer.wrap(payload);
        int length = buffer.get() & 0xFF;
        byte[] ch = new byte[length];
        buffer.get(ch);
        byte[] body = new byte[buffer.remaining()];
        buffer.get(body);
        return new String(ch, StandardCharsets.UTF_8) + "|" + new String(body, StandardCharsets.UTF_8);
    }

    // ==================================================================
    // 1) Encoder / Decoder Stream 变体
    // ==================================================================

    @Test
    void streamEncoderDecoderVariantsRoundTrip() throws Exception {
        start(endpoints(StreamTextEndpoint.class, StreamBinaryEndpoint.class,
                StreamSendTextEndpoint.class, StreamSendBinaryEndpoint.class));

        // Encoder.TextStream + Decoder.TextStream：入站 @OnMessage 自定义类型、返回值自动编码回发
        try (WsClient ws = connect("/followup/stream/text")) {
            ws.sendText("in|hello-stream");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.rsv1).isFalse();
            assertThat(reply.text()).isEqualTo("echo|in:hello-stream");
        }

        // Encoder.BinaryStream + Decoder.BinaryStream
        try (WsClient ws = connect("/followup/stream/binary")) {
            ws.sendFrame(true, false, 2, encodeStreamNoteBinary("in", "hello-binary"));
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(2);
            assertThat(decodeStreamNoteBinary(reply.payload)).isEqualTo("echo|in:hello-binary");
        }

        // BasicRemote.sendObject 经 Encoder.TextStream
        try (WsClient ws = connect("/followup/stream/send-text")) {
            ws.sendText("obj-text");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("srv|obj-text");
        }

        // AsyncRemote.sendObject 经 Encoder.BinaryStream
        try (WsClient ws = connect("/followup/stream/send-binary")) {
            ws.sendText("obj-binary");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(2);
            assertThat(decodeStreamNoteBinary(reply.payload)).isEqualTo("srv|obj-binary");
        }
    }

    @Test
    void streamCodecsWithProgrammaticServerEndpointConfig() throws Exception {
        start(ws -> {
            try {
                ws.addEndpoint(ServerEndpointConfig.Builder
                        .create(ProgStreamEndpoint.class, "/followup/stream/prog")
                        .encoders(List.of(StreamTextEncoder.class))
                        .decoders(List.of(StreamTextDecoder.class))
                        .build());
            } catch (DeploymentException e) {
                throw new IllegalStateException(e);
            }
        });

        try (WsClient ws = connect("/followup/stream/prog")) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("p|prog");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("prog|p:prog");
        }
    }

    // ==================================================================
    // 2) permessage-deflate：显式协商 + context takeover
    // ==================================================================

    @Test
    void deflateExplicitNegotiationAndWindowBitsMatrix() throws Exception {
        start(endpoints(RawEchoEndpoint.class, ExtInfoEndpoint.class));

        // 显式 server_no_context_takeover：只回显该参数，不强制 client_no_context_takeover
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_no_context_takeover"))) {
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).isEqualTo("permessage-deflate; server_no_context_takeover");
        }

        // 显式 client_no_context_takeover：只回显该参数（server 侧启用 context takeover）
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; client_no_context_takeover"))) {
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).isEqualTo("permessage-deflate; client_no_context_takeover");
        }

        // 两个都请求 → 两个都回显
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_no_context_takeover; client_no_context_takeover"))) {
            assertThat(ws.headers.get("sec-websocket-extensions"))
                    .isEqualTo("permessage-deflate; server_no_context_takeover; client_no_context_takeover");
        }

        // 窗口位协商：server_max_window_bits=15 可接受并回显；client_max_window_bits=10 回显 10
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=15; client_max_window_bits=10"))) {
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).contains("permessage-deflate");
            assertThat(ext).contains("server_max_window_bits=15");
            assertThat(ext).contains("client_max_window_bits=10");
            assertThat(ext).doesNotContain("no_context_takeover");
        }

        // 无值 client_max_window_bits 单独出现 → 兼容模式（回显两个 no_context_takeover，不回显窗口位）
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; client_max_window_bits"))) {
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).isEqualTo(
                    "permessage-deflate; server_no_context_takeover; client_no_context_takeover");
        }

        // 第一个 offer 的 server_max_window_bits=7 非法（<8）→ 回退到第二个 offer
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=7, permessage-deflate; client_max_window_bits=10"))) {
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).contains("permessage-deflate");
            assertThat(ext).contains("client_max_window_bits=10");
            assertThat(ext).doesNotContain("server_max_window_bits");
        }

        // 会话 getNegotiatedExtensions 反映真实协商参数
        try (WsClient ws = connect("/ext", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=15; client_max_window_bits=10"))) {
            ws.sendText("info");
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isTrue();
            String info = new String(freshInflate(reply.payload), StandardCharsets.UTF_8);
            assertThat(info).contains("permessage-deflate");
            assertThat(info).contains("server_max_window_bits=15");
            assertThat(info).contains("client_max_window_bits=10");
            assertThat(info).doesNotContain("no_context_takeover");
        }

        // 非法 offer 一律拒绝（不协商扩展 → 明文回退）
        List<String> invalidOffers = List.of(
                "permessage-deflate; server_max_window_bits=7",
                "permessage-deflate; server_max_window_bits=16",
                "permessage-deflate; server_max_window_bits=abc",
                "permessage-deflate; server_max_window_bits=09",
                "permessage-deflate; server_max_window_bits",
                "permessage-deflate; client_max_window_bits=7",
                "permessage-deflate; client_max_window_bits=16",
                "permessage-deflate; client_max_window_bits=abc",
                "permessage-deflate; client_max_window_bits=08",
                "permessage-deflate; server_no_context_takeover=1",
                "permessage-deflate; client_no_context_takeover=yes",
                "permessage-deflate; client_max_window_bits=15; client_max_window_bits=15",
                "permessage-deflate; unknown_param=1",
                "permessage-deflate; server_max_window_bits=15; server_max_window_bits=15");
        for (String offer : invalidOffers) {
            try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions", offer))) {
                assertThat(ws.status).startsWith("HTTP/1.1 101");
                assertThat(ws.headers).as("invalid offer must be declined: " + offer)
                        .doesNotContainKey("sec-websocket-extensions");
                ws.sendText("plain");
                WFrame reply = ws.readFrame();
                assertThat(reply.rsv1).isFalse();
                assertThat(reply.text()).isEqualTo("plain");
            }
        }
    }

    @Test
    void serverContextTakeoverReusesLz77WindowAcrossMessages() throws Exception {
        start(endpoints(RawEchoEndpoint.class));
        String payload = "context-takeover-" + "abcdefghij".repeat(120);
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);

        // 显式 server_max_window_bits=15 → 不回显 server_no_context_takeover → 服务端可复用压缩上下文
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=15"));
             PersistentInflater inflater = new PersistentInflater()) {
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).contains("permessage-deflate");
            assertThat(ext).contains("server_max_window_bits=15");
            assertThat(ext).doesNotContain("server_no_context_takeover");
            assertThat(ext).doesNotContain("client_no_context_takeover");

            // 客户端以明文发送（RSV1=0），服务端回显时压缩
            ws.sendText(payload);
            WFrame first = ws.readFrame();
            assertThat(first.opcode).isEqualTo(1);
            assertThat(first.rsv1).isTrue();
            assertThat(inflater.inflate(first.payload)).isEqualTo(payloadBytes);

            ws.sendText(payload);
            WFrame second = ws.readFrame();
            assertThat(second.opcode).isEqualTo(1);
            assertThat(second.rsv1).isTrue();
            // 复用同一 Inflater 状态才能还原第二条（引用上一条消息的 LZ77 历史）
            assertThat(inflater.inflate(second.payload)).isEqualTo(payloadBytes);

            // 第二条（复用窗口）明显短于第一条（全新窗口）
            assertThat(second.payload.length).isLessThan(first.payload.length);

            // 无历史的独立 Inflater 无法还原第二条消息 → 证明确实跨消息复用了压缩上下文
            byte[] independent;
            try {
                independent = freshInflate(second.payload);
            } catch (RuntimeException e) {
                independent = null;
            }
            assertThat(independent).isNotEqualTo(payloadBytes);
        }
    }

    @Test
    void clientContextTakeoverReusesLz77WindowAcrossMessages() throws Exception {
        start(endpoints(RawEchoEndpoint.class));
        String payload = "client-takeover-" + "0123456789".repeat(120);
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);

        // 显式 server_no_context_takeover（未请求 client_no_context_takeover）→ 客户端可复用压缩上下文
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_no_context_takeover"));
             PersistentDeflater deflater = new PersistentDeflater()) {
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).contains("permessage-deflate");
            assertThat(ext).contains("server_no_context_takeover");
            assertThat(ext).doesNotContain("client_no_context_takeover");

            byte[] firstCompressed = deflater.deflate(payloadBytes);
            ws.sendFrame(true, true, 1, firstCompressed);
            WFrame firstReply = ws.readFrame();
            assertThat(firstReply.rsv1).isTrue();
            // 服务端每条消息重置 Inflater（server_no_context_takeover）→ 客户端可独立解压
            assertThat(freshInflate(firstReply.payload)).isEqualTo(payloadBytes);

            // 同一 Deflater 继续压缩：引用上一条消息的 LZ77 历史，载荷更短
            byte[] secondCompressed = deflater.deflate(payloadBytes);
            assertThat(secondCompressed.length).isLessThan(firstCompressed.length);
            ws.sendFrame(true, true, 1, secondCompressed);
            WFrame secondReply = ws.readFrame();
            assertThat(secondReply.rsv1).isTrue();
            // 服务端复用 Inflater 状态才能正确解压第二条
            assertThat(freshInflate(secondReply.payload)).isEqualTo(payloadBytes);
        }

        // 显式 client_no_context_takeover → 服务端每条消息重置 Inflater；客户端每条消息全新压缩也能解
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_no_context_takeover; client_no_context_takeover"))) {
            String ext = ws.headers.get("sec-websocket-extensions");
            assertThat(ext).contains("server_no_context_takeover");
            assertThat(ext).contains("client_no_context_takeover");
            for (int i = 0; i < 2; i++) {
                String text = payload + "#" + i;
                byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
                ws.sendFrame(true, true, 1, freshDeflate(textBytes));
                WFrame reply = ws.readFrame();
                assertThat(reply.rsv1).isTrue();
                assertThat(freshInflate(reply.payload)).isEqualTo(textBytes);
            }
        }
    }

    // ==================================================================
    // 2b) server_max_window_bits 8–14：stored-block 真窗口（无 LZ77 回引）
    // ==================================================================

    @Test
    void serverMaxWindowBitsBelow15NegotiatesAndEmitsStoredBlockFrames() throws Exception {
        start(endpoints(RawEchoEndpoint.class, ExtInfoEndpoint.class));

        // 8/9/10/14：接受 offer、回显实际所选值、出站帧 RSV1=1 且仅含 stored block
        for (int bits : new int[] {8, 9, 10, 14}) {
            try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                    "permessage-deflate; server_max_window_bits=" + bits))) {
                assertThat(ws.status).startsWith("HTTP/1.1 101");
                String ext = ws.headers.get("sec-websocket-extensions");
                assertThat(ext).as("bits=" + bits)
                        .isEqualTo("permessage-deflate; server_max_window_bits=" + bits);
                assertThat(ext).doesNotContain("no_context_takeover");

                String text = "small-window-" + bits + "-" + "abc".repeat(400);
                byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
                ws.sendText(text);
                WFrame reply = ws.readFrame();
                assertThat(reply.opcode).isEqualTo(1);
                assertThat(reply.fin).isTrue();
                assertThat(reply.rsv1).isTrue();
                // 1:1 stored：payload + 每 65535 字节块 5 字节头 + 1 保留空块头；不是 15 位 LZ77 压缩
                assertThat(reply.payload.length).as("bits=" + bits)
                        .isEqualTo(textBytes.length + 6);
                WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(
                        reply.payload, textBytes);
                assertThat(freshInflate(reply.payload)).isEqualTo(textBytes);
            }
        }

        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=9"))) {
            assertThat(ws.headers.get("sec-websocket-extensions"))
                    .isEqualTo("permessage-deflate; server_max_window_bits=9");

            // 空文本 / 空二进制：仅保留被剥离 4 字节的空 stored 块头 0x00
            ws.sendText("");
            WFrame emptyText = ws.readFrame();
            assertThat(emptyText.opcode).isEqualTo(1);
            assertThat(emptyText.rsv1).isTrue();
            assertThat(emptyText.payload).containsExactly(0x00);
            assertThat(WebSocketEnhancementIntegrationTest.decodeStoredOnly(emptyText.payload)).isEmpty();

            ws.sendFrame(true, false, 2, new byte[0]);
            WFrame emptyBinary = ws.readFrame();
            assertThat(emptyBinary.opcode).isEqualTo(2);
            assertThat(emptyBinary.rsv1).isTrue();
            assertThat(emptyBinary.payload).containsExactly(0x00);

            // 二进制
            byte[] binary = new byte[300];
            for (int i = 0; i < binary.length; i++) {
                binary[i] = (byte) (i * 7 + 3);
            }
            ws.sendFrame(true, false, 2, binary);
            WFrame binaryReply = ws.readFrame();
            assertThat(binaryReply.opcode).isEqualTo(2);
            assertThat(binaryReply.rsv1).isTrue();
            assertThat(binaryReply.payload.length).isEqualTo(binary.length + 6);
            WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(
                    binaryReply.payload, binary);

            // 大消息 >65535 → 多个 stored 块（每块 LEN ≤ 65535）：70000 = 65535 + 4465
            byte[] large = new byte[70_000];
            for (int i = 0; i < large.length; i++) {
                large[i] = (byte) (i * 13 + (i >>> 8) + (i >>> 16));
            }
            ws.sendFrame(true, false, 2, large);
            WFrame largeReply = ws.readFrame();
            assertThat(largeReply.opcode).isEqualTo(2);
            assertThat(largeReply.rsv1).isTrue();
            assertThat(largeReply.payload.length).isEqualTo(70_000 + 2 * 5 + 1);
            WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(largeReply.payload, large);
            assertThat(freshInflate(largeReply.payload)).isEqualTo(large);

            // 分片入站：RSV1 仅首帧，续帧 RSV1=0（客户端用合法 deflate 压缩整条消息）
            String fragmented = "fragmented-window-9-" + "0123456789".repeat(200);
            byte[] fragmentedBytes = fragmented.getBytes(StandardCharsets.UTF_8);
            byte[] compressed = freshDeflate(fragmentedBytes);
            int third = Math.max(1, compressed.length / 3);
            int second = Math.max(1, (compressed.length - third) / 2);
            ws.sendFrame(false, true, 1, Arrays.copyOfRange(compressed, 0, third));
            ws.sendFrame(false, false, 0, Arrays.copyOfRange(compressed, third, third + second));
            ws.sendFrame(true, false, 0,
                    Arrays.copyOfRange(compressed, third + second, compressed.length));
            WFrame fragmentedReply = ws.readFrame();
            assertThat(fragmentedReply.opcode).isEqualTo(1);
            assertThat(fragmentedReply.fin).isTrue();
            assertThat(fragmentedReply.rsv1).isTrue();
            WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(
                    fragmentedReply.payload, fragmentedBytes);

            // 大文本 (>65535，合法 UTF-8)：72,000 = 65535 + 6465 → 2 块
            String largeText = "0123456789abcdef".repeat(4500);
            byte[] largeTextBytes = largeText.getBytes(StandardCharsets.UTF_8);
            ws.sendText(largeText);
            WFrame largeTextReply = ws.readFrame();
            assertThat(largeTextReply.opcode).isEqualTo(1);
            assertThat(largeTextReply.rsv1).isTrue();
            assertThat(largeTextReply.payload.length)
                    .isEqualTo(largeTextBytes.length + 2 * 5 + 1);
            WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(
                    largeTextReply.payload, largeTextBytes);
        }

        // server_no_context_takeover + 窗口 9：回显二者；每条消息可独立解压
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_no_context_takeover; server_max_window_bits=9"))) {
            assertThat(ws.headers.get("sec-websocket-extensions")).isEqualTo(
                    "permessage-deflate; server_no_context_takeover; server_max_window_bits=9");
            for (int i = 0; i < 2; i++) {
                byte[] expected = ("no-context-" + i + "-" + "xyz".repeat(500))
                        .getBytes(StandardCharsets.UTF_8);
                ws.sendText(new String(expected, StandardCharsets.UTF_8));
                WFrame reply = ws.readFrame();
                assertThat(reply.rsv1).isTrue();
                WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(
                        reply.payload, expected);
            }
        }

        // 服务端 context takeover（未请求 server_no_context_takeover）：stored 块无历史 →
        // 用同一个持久 Inflater 连续解码仍正确
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=9"));
             PersistentInflater inflater = new PersistentInflater()) {
            assertThat(ws.headers.get("sec-websocket-extensions"))
                    .isEqualTo("permessage-deflate; server_max_window_bits=9");
            for (int i = 0; i < 2; i++) {
                byte[] expected = ("takeover-" + i + "-" + "lmn".repeat(500))
                        .getBytes(StandardCharsets.UTF_8);
                ws.sendText(new String(expected, StandardCharsets.UTF_8));
                WFrame reply = ws.readFrame();
                assertThat(reply.rsv1).isTrue();
                WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(
                        reply.payload, expected);
                assertThat(inflater.inflate(reply.payload)).isEqualTo(expected);
            }
        }

        // 客户端 context takeover 入站（未请求 client_no_context_takeover）：客户端复用 Deflater，
        // 服务端持久 Inflater 解压（既有 15 位解压路径不变），回显仍为 stored 块
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=9"));
             PersistentDeflater deflater = new PersistentDeflater()) {
            byte[] expected = ("client-takeover-" + "qrs".repeat(400))
                    .getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 2; i++) {
                byte[] compressed = deflater.deflate(expected);
                ws.sendFrame(true, true, 1, compressed);
                WFrame reply = ws.readFrame();
                assertThat(reply.rsv1).isTrue();
                WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(
                        reply.payload, expected);
            }
        }

        // client_max_window_bits 行为不变：回显 10，服务端入站仍用 15 位 inflater 解压
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=9; client_max_window_bits=10"))) {
            assertThat(ws.headers.get("sec-websocket-extensions"))
                    .isEqualTo("permessage-deflate; server_max_window_bits=9; client_max_window_bits=10");
            byte[] expected = "client-window-hint-".repeat(20).getBytes(StandardCharsets.UTF_8);
            ws.sendFrame(true, true, 1, freshDeflate(expected));
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isTrue();
            WebSocketEnhancementIntegrationTest.assertStoredBlocksDecodeTo(reply.payload, expected);
        }

        // 会话 getNegotiatedExtensions 反映 server_max_window_bits=9（不是 15）
        try (WsClient ws = connect("/ext", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=9"))) {
            ws.sendText("info");
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isTrue();
            String info = new String(WebSocketEnhancementIntegrationTest.decodeStoredOnly(reply.payload),
                    StandardCharsets.UTF_8);
            assertThat(info).contains("server_max_window_bits=9");
            assertThat(info).doesNotContain("server_max_window_bits=15");
        }

        // 对比：server_max_window_bits=15 仍走 JDK Deflater（可重复文本显著短于明文）
        try (WsClient ws = connect("/raw", Map.of("Sec-WebSocket-Extensions",
                "permessage-deflate; server_max_window_bits=15"))) {
            assertThat(ws.headers.get("sec-websocket-extensions"))
                    .isEqualTo("permessage-deflate; server_max_window_bits=15");
            byte[] expected = "jdk-window-15-".repeat(400).getBytes(StandardCharsets.UTF_8);
            ws.sendText(new String(expected, StandardCharsets.UTF_8));
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isTrue();
            assertThat(reply.payload.length).isLessThan(expected.length / 4);
            assertThat(freshInflate(reply.payload)).isEqualTo(expected);
        }
    }

    // ==================================================================
    // 3) 自定义 Configurator
    // ==================================================================

    @Test
    void customConfiguratorForAnnotatedEndpoint() throws Exception {
        ConfigState.reset();
        start(endpoints(ConfigEndpoint.class));

        try (WsClient ws = connect("/followup/config/annotated?token=tok-1",
                Map.of("Origin", "http://good.example", "X-Client", "client-1"))) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            assertThat(ws.headers.get("x-configurator")).isEqualTo("annotation");
            assertThat(ws.headers.get("x-client-echo")).isEqualTo("client-1");
            // Configurator 不能覆盖握手关键头
            assertThat(ws.headers).doesNotContainKey("sec-websocket-protocol");

            // modifyHandshake 写入的 userProperties 在 EndpointConfig 与 Session 中可见
            WFrame open = ws.readFrame();
            assertThat(open.text()).isEqualTo("open:configurator:tok-1:client-1");
            ws.sendText("hi");
            WFrame reply = ws.readFrame();
            assertThat(reply.text()).isEqualTo("msg:hi:tok-1");
        }
        assertThat(ConfigState.INSTANCES.get()).isEqualTo(1);
        assertThat(ConfigState.EVENTS).contains(
                "origin=http://good.example",
                "modify=/followup/config/annotated",
                "instance=ConfigEndpoint");

        // checkOrigin 返回 false → 403，握手失败，不调用 getEndpointInstance
        try (WsClient denied = connect("/followup/config/annotated?token=tok-1",
                Map.of("Origin", "http://evil.example"))) {
            assertThat(denied.status).startsWith("HTTP/1.1 403");
        }
        assertThat(ConfigState.INSTANCES.get()).isEqualTo(1);
        assertThat(ConfigState.EVENTS).contains("origin=http://evil.example");
    }

    @Test
    void customConfiguratorForProgrammaticEndpointConfig() throws Exception {
        ProgrammaticConfigurator configurator = new ProgrammaticConfigurator();
        start(ws -> {
            try {
                ws.addEndpoint(ServerEndpointConfig.Builder
                        .create(ProgConfigEndpoint.class, "/followup/config/prog")
                        .configurator(configurator)
                        .build());
            } catch (DeploymentException e) {
                throw new IllegalStateException(e);
            }
        });

        try (WsClient ws = connect("/followup/config/prog?p=v1",
                Map.of("Origin", "http://ok.example", "X-Client", "prog-client"))) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            assertThat(ws.headers.get("x-prog-configurator")).isEqualTo("yes");
            WFrame open = ws.readFrame();
            assertThat(open.text()).isEqualTo("popen:prog-1:v1");
            ws.sendText("hello");
            WFrame reply = ws.readFrame();
            assertThat(reply.text()).isEqualTo("pmsg:hello:prog-1:v1");
        }
        assertThat(configurator.instances.get()).isEqualTo(1);
        assertThat(configurator.originChecks.get()).isEqualTo(1);
        assertThat(configurator.events).contains(
                "origin=http://ok.example",
                "modify=p=v1",
                "instance=ProgConfigEndpoint");

        // checkOrigin 拒绝 → 403
        try (WsClient denied = connect("/followup/config/prog?p=denied",
                Map.of("Origin", "http://deny.example"))) {
            assertThat(denied.status).startsWith("HTTP/1.1 403");
        }
        assertThat(configurator.instances.get()).isEqualTo(1);
        assertThat(configurator.originChecks.get()).isEqualTo(2);
    }

    // ==================================================================
    // 4) PongMessage
    // ==================================================================

    @Test
    void pongMessageAnnotatedAndTypedMessageHandler() throws Exception {
        start(endpoints(PongAnnotatedEndpoint.class, PongHandlerEndpoint.class));

        try (WsClient ws = connect("/followup/pong/annotated")) {
            // PING 仍自动回 PONG，PONG 应用数据原样带回
            ws.sendFrame(true, false, 9, new byte[] {1, 2, 3});
            WFrame pong = ws.readFrame();
            assertThat(pong.opcode).isEqualTo(10);
            assertThat(pong.fin).isTrue();
            assertThat(pong.payload).containsExactly(1, 2, 3);

            // 收到 PONG 帧 → 触发 @OnMessage(PongMessage)
            ws.sendFrame(true, false, 10, "abc".getBytes(StandardCharsets.UTF_8));
            WFrame annotatedReply = ws.readFrame();
            assertThat(annotatedReply.opcode).isEqualTo(1);
            assertThat(annotatedReply.text()).isEqualTo("ann-pong:abc");

            // 普通文本回调不受影响
            ws.sendText("hello");
            assertThat(ws.readFrame().text()).isEqualTo("text:hello");
        }

        try (WsClient ws = connect("/followup/pong/handler")) {
            // MessageHandler.Whole<PongMessage>（typed 注册）收到 PONG 帧
            ws.sendFrame(true, false, 10, "xyz".getBytes(StandardCharsets.UTF_8));
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("handler-pong:xyz");

            // 两个 typed handler 均已注册（PongMessage + String）
            ws.sendText("count:1");
            assertThat(ws.readFrame().text()).isEqualTo("handler-count:2");
        }
    }

    // ==================================================================
    // 5) 自定义类型 Partial
    // ==================================================================

    @Test
    void customTypePartialHandlersAndAnnotatedPartial() throws Exception {
        start(endpoints(CustomPartialEndpoint.class, CustomBinaryPartialEndpoint.class,
                AnnotatedCustomPartialEndpoint.class, UntypedCustomPartialEndpoint.class));

        // MessageHandler.Partial<ChatMessage>：未压缩消息逐帧解码 + last
        try (WsClient ws = connect("/followup/partial/custom")) {
            ws.sendFrame(false, false, 1, "a|one".getBytes(StandardCharsets.UTF_8));
            WFrame first = ws.readFrame();
            assertThat(first.text()).isEqualTo("p|one:false");

            ws.sendFrame(true, false, 0, "b|two".getBytes(StandardCharsets.UTF_8));
            WFrame second = ws.readFrame();
            assertThat(second.text()).isEqualTo("p|two:true");
        }

        // 压缩消息：自定义类型 Partial 整条解压后投递一次 last=true
        try (WsClient ws = connect("/followup/partial/custom",
                Map.of("Sec-WebSocket-Extensions", "permessage-deflate"))) {
            ws.sendFrame(true, true, 1,
                    freshDeflate("c|whole".getBytes(StandardCharsets.UTF_8)));
            WFrame reply = ws.readFrame();
            assertThat(reply.rsv1).isTrue();
            String text = new String(freshInflate(reply.payload), StandardCharsets.UTF_8);
            assertThat(text).isEqualTo("p|whole:true");
        }

        // 二进制自定义类型 BinaryNote 的 Partial 逐帧解码
        try (WsClient ws = connect("/followup/partial/custom-binary")) {
            ws.sendFrame(false, false, 2, "7:one".getBytes(StandardCharsets.UTF_8));
            WFrame first = ws.readFrame();
            assertThat(first.opcode).isEqualTo(2);
            assertThat(new String(first.payload, StandardCharsets.UTF_8)).isEqualTo("7:one:false");

            ws.sendFrame(true, false, 0, "8:two".getBytes(StandardCharsets.UTF_8));
            WFrame second = ws.readFrame();
            assertThat(second.opcode).isEqualTo(2);
            assertThat(new String(second.payload, StandardCharsets.UTF_8)).isEqualTo("8:two:true");
        }

        // 未显式传 Class 的匿名 MessageHandler.Partial<ChatMessage>：泛型推断 + 桥接方法调用
        try (WsClient ws = connect("/followup/partial/untyped")) {
            ws.sendFrame(false, false, 1, "q|one".getBytes(StandardCharsets.UTF_8));
            assertThat(ws.readFrame().text()).isEqualTo("u|one:false");

            ws.sendFrame(true, false, 0, "r|two".getBytes(StandardCharsets.UTF_8));
            assertThat(ws.readFrame().text()).isEqualTo("u|two:true");
        }

        // @OnMessage(ChatMessage, boolean last)：未压缩分片逐帧解码，末帧 last=true
        try (WsClient ws = connect("/followup/partial/annotated")) {
            ws.sendFrame(false, false, 1, "x|frag1".getBytes(StandardCharsets.UTF_8));
            assertThat(ws.readFrame().text()).isEqualTo("a|frag1:false");

            ws.sendFrame(false, false, 0, "y|frag2".getBytes(StandardCharsets.UTF_8));
            assertThat(ws.readFrame().text()).isEqualTo("a|frag2:false");

            ws.sendFrame(true, false, 0, "z|frag3".getBytes(StandardCharsets.UTF_8));
            assertThat(ws.readFrame().text()).isEqualTo("a|frag3:true");
        }
    }

    // ==================================================================
    // 6) Reader / InputStream 流式消息
    // ==================================================================

    @Test
    void readerAndInputStreamStreamingMessages() throws Exception {
        start(endpoints(ReaderEndpoint.class, InputStreamEndpoint.class, StreamHandlerEndpoint.class));

        try (WsClient ws = connect("/followup/stream/reader")) {
            ws.sendText("hello reader");
            assertThat(ws.readFrame().text()).isEqualTo("reader:hello reader");

            // 分片文本聚合成整条 Reader
            ws.sendFrame(false, false, 1, "frag-".getBytes(StandardCharsets.UTF_8));
            ws.sendFrame(true, false, 0, "reader".getBytes(StandardCharsets.UTF_8));
            assertThat(ws.readFrame().text()).isEqualTo("reader:frag-reader");
        }

        try (WsClient ws = connect("/followup/stream/input")) {
            ws.sendFrame(true, false, 2, new byte[] {1, 2, 3, 4});
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("input:01020304");

            // 分片二进制聚合成整条 InputStream
            ws.sendFrame(false, false, 2, new byte[] {0x0a, 0x0b});
            ws.sendFrame(true, false, 0, new byte[] {0x0c});
            assertThat(ws.readFrame().text()).isEqualTo("input:0a0b0c");
        }

        try (WsClient ws = connect("/followup/stream/handlers")) {
            ws.sendText("abc");
            assertThat(ws.readFrame().text()).isEqualTo("hreader:abc");

            ws.sendFrame(true, false, 2, new byte[] {0x0a, 0x0b});
            assertThat(ws.readFrame().text()).isEqualTo("hinput:0a0b");
        }
    }

    // ==================================================================
    // 客户端侧持久 Deflater / Inflater（context takeover 验证用）
    // ==================================================================

    private static byte[] freshDeflate(byte[] payload) {
        return WebSocketEnhancementIntegrationTest.deflate(payload);
    }

    private static byte[] freshInflate(byte[] compressed) {
        return WebSocketEnhancementIntegrationTest.inflate(compressed);
    }

    /** 跨消息复用 LZ77 窗口的客户端 raw DEFLATE（permessage-deflate 压缩）。 */
    static final class PersistentDeflater implements AutoCloseable {
        private final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);

        byte[] deflate(byte[] payload) {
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
        }

        @Override
        public void close() {
            deflater.end();
        }
    }

    /** 跨消息复用 LZ77 窗口的客户端 raw INFLATE（permessage-deflate 解压）。 */
    static final class PersistentInflater implements AutoCloseable {
        private final Inflater inflater = new Inflater(true);

        byte[] inflate(byte[] compressed) {
            byte[] input = new byte[compressed.length + 4];
            System.arraycopy(compressed, 0, input, 0, compressed.length);
            input[compressed.length] = 0x00;
            input[compressed.length + 1] = 0x00;
            input[compressed.length + 2] = (byte) 0xFF;
            input[compressed.length + 3] = (byte) 0xFF;
            inflater.setInput(input);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (true) {
                int n;
                try {
                    n = inflater.inflate(buf);
                } catch (DataFormatException e) {
                    throw new IllegalStateException("client persistent inflate failed", e);
                }
                if (n > 0) {
                    out.write(buf, 0, n);
                    continue;
                }
                if (inflater.finished() || inflater.needsInput()) {
                    break;
                }
                break;
            }
            return out.toByteArray();
        }

        @Override
        public void close() {
            inflater.end();
        }
    }
}
