package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.websocket.ClientEndpoint;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.DecodeException;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.PongMessage;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.PathParam;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.websocket.WsServerContainer;

/**
 * WebSocket 2.1 client end-to-end tests: ContainerProvider → connectToServer → real OWC
 * {@code @ServerEndpoint} over RFC 6455 (masked client frames, handshake, annotated and
 * programmatic endpoints, Encoder/Decoder, message handlers, subprotocol, ping/pong, close).
 */
class WebSocketClientIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private int port;

    static final BlockingQueue<String> SERVER_EVENTS = new LinkedBlockingQueue<>();

    // ------------------------------------------------------------------
    // Server endpoints
    // ------------------------------------------------------------------

    @ServerEndpoint("/echo")
    public static class EchoEndpoint {
        @OnOpen
        public void onOpen(Session session) {
            SERVER_EVENTS.add("open");
        }

        @OnMessage
        public String onText(String message) {
            return "echo:" + message;
        }

        @OnMessage
        public byte[] onBinary(byte[] data) {
            return data;
        }

        @OnMessage
        public String onPong(PongMessage pong) {
            ByteBuffer data = pong.getApplicationData();
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            return "pong:" + new String(bytes, StandardCharsets.UTF_8);
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            SERVER_EVENTS.add("close:" + reason.getCloseCode().getCode() + ":" + reason.getReasonPhrase());
        }

        @OnError
        public void onError(Session session, Throwable error) {
            SERVER_EVENTS.add("error:" + error);
        }
    }

    @ServerEndpoint(value = "/sub", subprotocols = {"chat", "v2"})
    public static class SubprotocolEndpoint {
        @OnMessage
        public String onText(String message, Session session) {
            return session.getNegotiatedSubprotocol() + "|" + message;
        }
    }

    @ServerEndpoint(value = "/headers", configurator = HeaderConfigurator.class)
    public static class HeaderEndpoint {
        @OnMessage
        public String onText(String message, Session session) {
            return session.getUserProperties().get("clientHeader") + "|" + message;
        }
    }

    public static class HeaderConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request,
                                    HandshakeResponse response) {
            List<String> values = request.getHeaders().get("X-Client-Test");
            sec.getUserProperties().put("clientHeader", values == null ? "none" : String.join(",", values));
            response.getHeaders().put("X-Server-Test", List.of("srv"));
        }
    }

    @ServerEndpoint("/greet")
    public static class GreetEndpoint {
        @OnOpen
        public void onOpen(Session session) throws IOException {
            session.getBasicRemote().sendText("hello-from-server");
        }

        @OnMessage
        public String onText(String message) {
            return "reply:" + message;
        }
    }

    public static class Bean {
        public String value;

        public Bean() {
        }

        public Bean(String value) {
            this.value = value;
        }
    }

    public static class BeanDecoder implements Decoder.Text<Bean> {
        @Override
        public Bean decode(String s) {
            return new Bean(s);
        }

        @Override
        public boolean willDecode(String s) {
            return s != null;
        }

        @Override
        public void init(EndpointConfig config) {
        }

        @Override
        public void destroy() {
        }
    }

    public static class BeanEncoder implements Encoder.Text<Bean> {
        @Override
        public String encode(Bean bean) {
            return bean.value;
        }

        @Override
        public void init(EndpointConfig config) {
        }

        @Override
        public void destroy() {
        }
    }

    @ServerEndpoint(value = "/bean", decoders = BeanDecoder.class, encoders = BeanEncoder.class)
    public static class BeanEndpoint {
        @OnMessage
        public Bean onBean(Bean bean) {
            return new Bean("echo:" + bean.value);
        }
    }

    @ServerEndpoint("/serverclose")
    public static class ServerCloseEndpoint {
        @OnMessage
        public void onText(String message, Session session) throws IOException {
            session.close(new CloseReason(CloseReason.CloseCodes.GOING_AWAY, "server-bye"));
        }
    }

    @ServerEndpoint("/binecho")
    public static class BinaryEchoEndpoint {
        @OnMessage
        public byte[] onBinary(byte[] data) {
            return data;
        }
    }

    @ServerEndpoint("/raw")
    public static class RawEchoEndpoint {
        @OnMessage
        public String onText(String message) {
            return message;
        }
    }

    @ServerEndpoint("/prim/{n}")
    public static class PrimitivePathEndpoint {
        @OnMessage
        public String onText(int value, @PathParam("n") int n) {
            return "prim:" + value + ":" + n;
        }
    }

    @ServerEndpoint("/srvmax")
    public static class ServerMaxLengthEndpoint {
        @OnMessage(maxMessageSize = 5L)
        public String onText(String message) {
            return "ok:" + message;
        }
    }

    @ServerEndpoint("/primreturn")
    public static class PrimitiveReturnEndpoint {
        @OnMessage
        public int onText(int value) {
            return value + 1;
        }
    }

    @ServerEndpoint("/fragmented")
    public static class FragmentedEndpoint {
        @OnMessage
        public void onText(String message, Session session) throws IOException {
            session.getBasicRemote().sendText(message.substring(0, 2), false);
            session.getBasicRemote().sendText(message.substring(2), true);
        }
    }

    @ServerEndpoint("/capture")
    public static class CaptureEndpoint {
        static final BlockingQueue<String> CAPTURED = new LinkedBlockingQueue<>();

        @OnOpen
        public void onOpen(Session session) throws IOException {
            session.getBasicRemote().sendText("41");
        }

        @OnMessage
        public String onText(String message) {
            CAPTURED.add(message);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Client endpoints
    // ------------------------------------------------------------------

    @ClientEndpoint
    public static class AnnotatedClient {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicReference<CloseReason> closeReason = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();

        @OnOpen
        public void onOpen(Session session) throws IOException {
            session.getBasicRemote().sendText("annot-hello");
        }

        @OnMessage
        public void onMessage(String message) {
            received.add(message);
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            closeReason.set(reason);
            closed.countDown();
        }

        @OnError
        public void onError(Session session, Throwable throwable) {
            error.set(throwable);
        }
    }

    @ClientEndpoint
    public static class GreetClient {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        final CountDownLatch closed = new CountDownLatch(1);

        @OnOpen
        public void onOpen(Session session) {
        }

        @OnMessage
        public void onMessage(String message) {
            received.add(message);
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            closed.countDown();
        }

        @OnError
        public void onError(Session session, Throwable throwable) {
            received.add("ERROR:" + throwable);
        }
    }

    @ClientEndpoint(decoders = BeanDecoder.class, encoders = BeanEncoder.class)
    public static class BeanClient {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();

        @OnOpen
        public void onOpen(Session session) throws IOException, EncodeException {
            session.getBasicRemote().sendObject(new Bean("from-client"));
        }

        @OnMessage
        public void onMessage(Bean bean) {
            received.add(bean.value);
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            received.add("CLOSE");
        }

        @OnError
        public void onError(Session session, Throwable throwable) {
            received.add("ERROR:" + throwable);
        }
    }

    @ClientEndpoint
    public static class IntClient {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        final CountDownLatch closed = new CountDownLatch(1);

        @OnOpen
        public void onOpen(Session session) throws IOException, EncodeException {
            session.getBasicRemote().sendObject(123);
        }

        @OnMessage
        public void onMessage(int value) {
            received.add("int:" + value);
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            closed.countDown();
        }

        @OnError
        public void onError(Session session, Throwable throwable) {
            received.add("ERROR:" + throwable);
        }
    }

    @ClientEndpoint
    public static class BooleanClient {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();

        @OnOpen
        public void onOpen(Session session) throws IOException, EncodeException {
            session.getBasicRemote().sendObject(Boolean.TRUE);
        }

        @OnMessage
        public void onMessage(Boolean value) {
            received.add("bool:" + value);
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            received.add("CLOSE");
        }

        @OnError
        public void onError(Session session, Throwable throwable) {
            received.add("ERROR:" + throwable);
        }
    }

    @ClientEndpoint
    public static class ReturnPrimitiveClient {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();

        @OnMessage
        public int onMessage(String text) {
            received.add("got:" + text);
            return Integer.parseInt(text) + 1;
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            received.add("CLOSE:" + reason.getCloseCode().getCode());
        }

        @OnError
        public void onError(Session session, Throwable throwable) {
            received.add("ERROR:" + throwable);
        }
    }

    @ClientEndpoint
    public static class MaxLengthClient {
        static final String SHORT = "12345";
        static final String LONG = "123456";
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicReference<CloseReason> closeReason = new AtomicReference<>();
        final AtomicReference<String> messageToSend = new AtomicReference<>(LONG);

        @OnOpen
        public void onOpen(Session session) throws IOException {
            session.getBasicRemote().sendText(messageToSend.get());
        }

        @OnMessage(maxMessageSize = 5L)
        public void onMessage(String text) {
            received.add(text);
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            closeReason.set(reason);
            closed.countDown();
        }

        @OnError
        public void onError(Session session, Throwable throwable) {
            received.add("ERROR:" + throwable);
        }
    }

    @ClientEndpoint
    public static class DuplicateOnMessageClient {
        @OnMessage
        public void a(String s) {
        }

        @OnMessage
        public void b(String s) {
        }
    }

    @ClientEndpoint
    public static class NoDecoderClient {
        @OnMessage
        public void a(java.math.BigDecimal d) {
        }
    }

    @ClientEndpoint
    public static class InvalidPartialClient {
        @OnMessage
        public void a(Reader reader, boolean last) {
        }
    }

    /** Mirrors the TCK's generic {@code ClientEndpoint<T> implements MessageHandler.Whole<T>} shape. */
    public static class GenericByteBufferClient extends Endpoint implements MessageHandler.Whole<ByteBuffer> {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            session.addMessageHandler(this);
            try {
                session.getBasicRemote().sendBinary(ByteBuffer.wrap("bin".getBytes(StandardCharsets.UTF_8)));
            } catch (IOException e) {
                received.add("ERROR:" + e);
            }
        }

        @Override
        public void onMessage(ByteBuffer message) {
            byte[] data = new byte[message.remaining()];
            message.duplicate().get(data);
            received.add("binary:" + new String(data, StandardCharsets.UTF_8));
        }
    }

    @ClientEndpoint
    public static class FragmentedClient {
        final List<String> parts = new ArrayList<>();
        final List<Boolean> lasts = new ArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);

        @OnOpen
        public void onOpen(Session session) throws IOException {
            session.getBasicRemote().sendText("abcdef");
        }

        @OnMessage
        public void onMessage(String part, boolean last) {
            synchronized (parts) {
                parts.add(part);
                lasts.add(last);
            }
            if (last) {
                done.countDown();
            }
        }
    }

    @ClientEndpoint
    public static class IdleTimeoutClient {
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicReference<CloseReason> closeReason = new AtomicReference<>();

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            closeReason.set(reason);
            closed.countDown();
        }
    }

    @ClientEndpoint
    public static class CloseCallbackClient {
        final CountDownLatch closed = new CountDownLatch(1);
        final List<String> events = new ArrayList<>();

        @OnOpen
        public void onOpen(Session session) throws IOException {
            session.getBasicRemote().sendText("close-me");
        }

        @OnClose
        public void onClose(Session session, CloseReason reason) {
            synchronized (events) {
                events.add("OnClose:" + reason.getCloseCode().getCode());
            }
            closed.countDown();
        }

        @OnError
        public void onError(Session session, Throwable error) {
            synchronized (events) {
                events.add("OnError:" + error);
            }
        }
    }

    /** R6-AUDIT-02：程序化 Endpoint（用于 ServerContainer.connectToServer 两个 Endpoint 重载）。 */
    public static class ProgrammaticClient extends Endpoint {
        public ProgrammaticClient() {
        }

        @Override
        public void onOpen(Session session, EndpointConfig config) {
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @BeforeEach
    void setUp() throws Exception {
        SERVER_EVENTS.clear();
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).websocket(ws -> {
            try {
                ws.addEndpoint(EchoEndpoint.class);
                ws.addEndpoint(SubprotocolEndpoint.class);
                ws.addEndpoint(HeaderEndpoint.class);
                ws.addEndpoint(GreetEndpoint.class);
                ws.addEndpoint(BeanEndpoint.class);
                ws.addEndpoint(ServerCloseEndpoint.class);
                ws.addEndpoint(BinaryEchoEndpoint.class);
                ws.addEndpoint(RawEchoEndpoint.class);
                ws.addEndpoint(CaptureEndpoint.class);
                ws.addEndpoint(PrimitivePathEndpoint.class);
                ws.addEndpoint(PrimitiveReturnEndpoint.class);
                ws.addEndpoint(ServerMaxLengthEndpoint.class);
                ws.addEndpoint(FragmentedEndpoint.class);
            } catch (DeploymentException e) {
                throw new IllegalStateException(e);
            }
        }).start();
        port = server.httpPort();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.stop();
            server.destroy();
        }
    }

    private URI uri(String path) throws Exception {
        return new URI("ws://127.0.0.1:" + port + path);
    }

    private static String poll(BlockingQueue<String> queue, long millis) throws InterruptedException {
        return queue.poll(millis, TimeUnit.MILLISECONDS);
    }

    /** 等待 Session.isOpen 收敛为 false：onClose 回调可能先于状态标志翻转（R9.0 硬化，5s 上限）。 */
    private static void awaitClosed(Session session) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (session.isOpen() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
    }

    // ------------------------------------------------------------------
    // Tests
    // ------------------------------------------------------------------

    @Test
    void containerProviderReturnsSingletonClientContainer() {
        WebSocketContainer first = ContainerProvider.getWebSocketContainer();
        WebSocketContainer second = ContainerProvider.getWebSocketContainer();
        assertThat(first).isNotNull();
        assertThat(first).isSameAs(second);
        assertThat(first.getInstalledExtensions()).isNotNull();
        assertThat(first.getDefaultMaxTextMessageBufferSize()).isPositive();
        assertThat(first.getDefaultMaxBinaryMessageBufferSize()).isPositive();
        first.setAsyncSendTimeout(4321L);
        assertThat(first.getDefaultAsyncSendTimeout()).isEqualTo(4321L);
        first.setDefaultMaxSessionIdleTimeout(4321L);
        assertThat(first.getDefaultMaxSessionIdleTimeout()).isEqualTo(4321L);
    }

    @Test
    void programmaticEndpointSendsTextBinaryPartialAsyncAndPing() throws Exception {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        List<String> closeEvents = new ArrayList<>();
        CountDownLatch closed = new CountDownLatch(1);
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                session.addMessageHandler(String.class, new MessageHandler.Whole<String>() {
                    @Override
                    public void onMessage(String message) {
                        received.add(message);
                    }
                });
                session.addMessageHandler(ByteBuffer.class, new MessageHandler.Whole<ByteBuffer>() {
                    @Override
                    public void onMessage(ByteBuffer data) {
                        byte[] bytes = new byte[data.remaining()];
                        data.get(bytes);
                        received.add("BIN:" + new String(bytes, StandardCharsets.UTF_8));
                    }
                });
                session.addMessageHandler(PongMessage.class, new MessageHandler.Whole<PongMessage>() {
                    @Override
                    public void onMessage(PongMessage pong) {
                        ByteBuffer data = pong.getApplicationData();
                        byte[] bytes = new byte[data.remaining()];
                        data.get(bytes);
                        received.add("PONG:" + new String(bytes, StandardCharsets.UTF_8));
                    }
                });
                try {
                    assertThat(session.getBasicRemote().getBatchingAllowed()).isFalse();
                    session.getBasicRemote().setBatchingAllowed(true);
                    assertThat(session.getBasicRemote().getBatchingAllowed()).isTrue();
                    session.getBasicRemote().flushBatch();
                    session.getBasicRemote().sendText("hello");
                    session.getBasicRemote().sendText("part1-", false);
                    session.getBasicRemote().sendText("part2", true);
                    session.getBasicRemote().sendBinary(ByteBuffer.wrap("bin".getBytes(StandardCharsets.UTF_8)));
                    session.getBasicRemote().sendPing(ByteBuffer.wrap("pingdata".getBytes(StandardCharsets.UTF_8)));
                    Future<Void> future = session.getAsyncRemote().sendText("async");
                    future.get(5, TimeUnit.SECONDS);
                    AtomicReference<SendResult> result = new AtomicReference<>();
                    CountDownLatch sent = new CountDownLatch(1);
                    session.getAsyncRemote().sendText("async2", new SendHandler() {
                        @Override
                        public void onResult(SendResult sendResult) {
                            result.set(sendResult);
                            sent.countDown();
                        }
                    });
                    assertThat(sent.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(result.get().isOK()).isTrue();
                } catch (Exception e) {
                    received.add("ERROR:" + e);
                }
            }

            @Override
            public void onClose(Session session, CloseReason reason) {
                closeEvents.add(reason.getCloseCode().getCode() + ":" + reason.getReasonPhrase());
                closed.countDown();
            }

            @Override
            public void onError(Session session, Throwable thr) {
                received.add("ERROR:" + thr);
            }
        };
        Session session = ContainerProvider.getWebSocketContainer()
                .connectToServer(endpoint, ClientEndpointConfig.Builder.create().build(), uri("/echo?x=1&y=two"));

        assertThat(session.isOpen()).isTrue();
        assertThat(session.getProtocolVersion()).isEqualTo("13");
        assertThat(session.getQueryString()).isEqualTo("x=1&y=two");
        assertThat(session.getRequestParameterMap().get("x")).containsExactly("1");
        assertThat(session.getPathParameters()).isEmpty();
        assertThat(session.getRequestURI().getPath()).isEqualTo("/echo");
        assertThat(session.getContainer()).isSameAs(ContainerProvider.getWebSocketContainer());
        assertThat(session.getOpenSessions()).contains(session);
        assertThat(session.getUserPrincipal()).isNull();
        assertThat(session.getNegotiatedSubprotocol()).isEmpty();
        assertThat(session.getNegotiatedExtensions()).isEmpty();
        assertThat(session.isSecure()).isFalse();
        assertThat(session.getId()).isNotBlank();

        assertThat(poll(received, 5000)).isEqualTo("echo:hello");
        assertThat(poll(received, 5000)).isEqualTo("echo:part1-part2");
        assertThat(poll(received, 5000)).isEqualTo("BIN:bin");
        assertThat(poll(received, 5000)).isEqualTo("PONG:pingdata");
        assertThat(poll(received, 5000)).isEqualTo("echo:async");
        assertThat(poll(received, 5000)).isEqualTo("echo:async2");

        session.close(new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, "bye"));
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
        // The peer echoes the close code; the reason phrase of the echoed close frame may be empty.
        assertThat(closeEvents).hasSize(1);
        assertThat(closeEvents.get(0)).startsWith("1000:");
        assertThat(SERVER_EVENTS.poll(5, TimeUnit.SECONDS)).isEqualTo("open");
        String serverClose = SERVER_EVENTS.poll(5, TimeUnit.SECONDS);
        if (serverClose != null) {
            assertThat(serverClose).startsWith("close:1000:");
        }
        awaitClosed(session);
        assertThat(session.isOpen()).isFalse();
        assertThat(session.getOpenSessions()).doesNotContain(session);
    }

    @Test
    void annotatedEndpointClassAndInstanceWork() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        AnnotatedClient client = new AnnotatedClient();
        Session session = container.connectToServer(client, uri("/echo"));
        assertThat(poll(client.received, 5000)).isEqualTo("echo:annot-hello");
        session.close();
        assertThat(client.closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(client.closeReason.get().getCloseCode().getCode()).isEqualTo(1000);
        assertThat(client.error.get()).isNull();

        // class overload instantiates a new endpoint instance
        Session classSession = container.connectToServer(AnnotatedClient.class, uri("/echo"));
        assertThat(classSession.isOpen()).isTrue();
        classSession.close();
    }

    /**
     * R6-AUDIT-02：ServerContainer（WebSocketContainer 子接口）的 4 个 connectToServer 重载必须
     * 委托统一客户端容器，不得再抛 UnsupportedOperationException。
     */
    @Test
    void serverContainerConnectToServerDelegatesToClientContainer() throws Exception {
        WsServerContainer serverContainer = new WsServerContainer();
        AnnotatedClient annotated = new AnnotatedClient();
        Session s1 = serverContainer.connectToServer(annotated, uri("/echo"));
        assertThat(poll(annotated.received, 5000)).isEqualTo("echo:annot-hello");
        s1.close();

        Session s2 = serverContainer.connectToServer(AnnotatedClient.class, uri("/echo"));
        assertThat(s2.isOpen()).isTrue();
        s2.close();

        Endpoint endpoint = new ProgrammaticClient();
        Session s3 = serverContainer.connectToServer(endpoint,
                ClientEndpointConfig.Builder.create().build(), uri("/echo"));
        assertThat(s3.isOpen()).isTrue();
        s3.close();

        Session s4 = serverContainer.connectToServer(ProgrammaticClient.class,
                ClientEndpointConfig.Builder.create().build(), uri("/echo"));
        assertThat(s4.isOpen()).isTrue();
        s4.close();
    }

    @Test
    void annotatedEndpointDecodersAndEncodersAreInvoked() throws Exception {
        BeanClient client = new BeanClient();
        Session session = ContainerProvider.getWebSocketContainer().connectToServer(client, uri("/bean"));
        assertThat(poll(client.received, 5000)).isEqualTo("echo:from-client");
        session.close();
        assertThat(poll(client.received, 5000)).isEqualTo("CLOSE");
    }

    @Test
    void subprotocolAndConfiguratorHooksAreInvoked() throws Exception {
        List<String> beforeSeen = new ArrayList<>();
        List<String> afterSeen = new ArrayList<>();
        ClientEndpointConfig.Configurator configurator = new ClientEndpointConfig.Configurator() {
            @Override
            public void beforeRequest(Map<String, List<String>> headers) {
                beforeSeen.addAll(headers.keySet());
                headers.put("X-Client-Test", List.of("from-client"));
            }

            @Override
            public void afterResponse(HandshakeResponse hr) {
                afterSeen.addAll(hr.getHeaders().keySet());
                assertThat(hr.getHeaders().get("X-Server-Test")).contains("srv");
            }
        };
        ClientEndpointConfig config = ClientEndpointConfig.Builder.create()
                .preferredSubprotocols(List.of("chat", "v2"))
                .configurator(configurator)
                .build();
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig endpointConfig) {
                session.addMessageHandler(String.class, received::add);
                try {
                    session.getBasicRemote().sendText("msg");
                } catch (IOException e) {
                    received.add("ERROR:" + e);
                }
            }
        };
        Session session = ContainerProvider.getWebSocketContainer()
                .connectToServer(endpoint, config, uri("/headers"));
        assertThat(poll(received, 5000)).isEqualTo("from-client|msg");
        assertThat(beforeSeen).contains("Sec-WebSocket-Key", "Sec-WebSocket-Version", "Upgrade",
                "Connection", "Host", "Sec-WebSocket-Protocol");
        assertThat(afterSeen).contains("X-Server-Test");
        assertThat(session.getNegotiatedSubprotocol()).isEmpty();
        session.close();

        // subprotocol negotiation
        ClientEndpointConfig subConfig = ClientEndpointConfig.Builder.create()
                .preferredSubprotocols(List.of("chat", "v2")).build();
        BlockingQueue<String> subReceived = new LinkedBlockingQueue<>();
        Endpoint subEndpoint = new Endpoint() {
            @Override
            public void onOpen(Session s, EndpointConfig c) {
                s.addMessageHandler(String.class, subReceived::add);
                try {
                    s.getBasicRemote().sendText("hi");
                } catch (IOException e) {
                    subReceived.add("ERROR:" + e);
                }
            }
        };
        Session subSession = ContainerProvider.getWebSocketContainer()
                .connectToServer(subEndpoint, subConfig, uri("/sub"));
        assertThat(subSession.getNegotiatedSubprotocol()).isEqualTo("chat");
        assertThat(poll(subReceived, 5000)).isEqualTo("chat|hi");
        subSession.close();
    }

    @Test
    void messageHandlersForReaderInputStreamPartialAndPongWork() throws Exception {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        CountDownLatch open = new CountDownLatch(1);
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                session.addMessageHandler(Reader.class, new MessageHandler.Whole<Reader>() {
                    @Override
                    public void onMessage(Reader reader) {
                        try {
                            StringBuilder sb = new StringBuilder();
                            int c;
                            while ((c = reader.read()) >= 0) {
                                sb.append((char) c);
                            }
                            received.add("READER:" + sb);
                        } catch (IOException e) {
                            received.add("ERROR:" + e);
                        }
                    }
                });
                session.addMessageHandler(InputStream.class, new MessageHandler.Whole<InputStream>() {
                    @Override
                    public void onMessage(InputStream in) {
                        try {
                            received.add("STREAM:" + new String(in.readAllBytes(), StandardCharsets.UTF_8));
                        } catch (IOException e) {
                            received.add("ERROR:" + e);
                        }
                    }
                });
                session.addMessageHandler(String.class, new MessageHandler.Partial<String>() {
                    @Override
                    public void onMessage(String partial, boolean last) {
                        received.add("PARTIAL:" + partial + ":" + last);
                    }
                });
                session.addMessageHandler(PongMessage.class, new MessageHandler.Whole<PongMessage>() {
                    @Override
                    public void onMessage(PongMessage pong) {
                        received.add("PONG:" + pong.getApplicationData().remaining());
                    }
                });
                try {
                    assertThatThrownBy(() -> session.addMessageHandler(String.class,
                            new MessageHandler.Partial<String>() {
                                @Override
                                public void onMessage(String partial, boolean last) {
                                }
                            }))
                            .isInstanceOf(IllegalStateException.class);
                } catch (AssertionError e) {
                    received.add("ERROR:" + e);
                }
                session.getUserProperties().put("open", true);
                open.countDown();
                try {
                    session.getBasicRemote().sendText("whole");
                } catch (IOException e) {
                    received.add("ERROR:" + e);
                }
            }
        };
        Session session = ContainerProvider.getWebSocketContainer()
                .connectToServer(endpoint, ClientEndpointConfig.Builder.create().build(), uri("/echo"));
        assertThat(open.await(5, TimeUnit.SECONDS)).isTrue();
        // the text echo is seen by both the Reader handler and the partial String handler
        List<String> wholeBatch = new ArrayList<>();
        wholeBatch.add(poll(received, 5000));
        wholeBatch.add(poll(received, 5000));
        assertThat(wholeBatch).contains("READER:echo:whole", "PARTIAL:echo:whole:true");
        session.getBasicRemote().sendText("reader");
        List<String> readerBatch = new ArrayList<>();
        readerBatch.add(poll(received, 5000));
        readerBatch.add(poll(received, 5000));
        assertThat(readerBatch).contains("READER:echo:reader", "PARTIAL:echo:reader:true");
        // InputStream handler receives binary echo
        session.getBasicRemote().sendBinary(ByteBuffer.wrap("streaming".getBytes(StandardCharsets.UTF_8)));
        assertThat(poll(received, 5000)).isEqualTo("STREAM:streaming");
        // A PING is answered by the server with a PONG frame → the client PongMessage handler fires.
        session.getBasicRemote().sendPing(ByteBuffer.wrap("p".getBytes(StandardCharsets.UTF_8)));
        assertThat(poll(received, 5000)).isEqualTo("PONG:1");
        // A client PONG reaches the server @OnMessage(PongMessage), which replies with a text message.
        session.getBasicRemote().sendPong(ByteBuffer.wrap("q".getBytes(StandardCharsets.UTF_8)));
        assertThat(poll(received, 5000)).isEqualTo("PARTIAL:pong:q:true");
        session.close();
    }

    @Test
    void serverInitiatedCloseDeliversReasonToClient() throws Exception {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<CloseReason> reasonRef = new AtomicReference<>();
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                try {
                    session.getBasicRemote().sendText("trigger-close");
                } catch (IOException e) {
                    received.add("ERROR:" + e);
                }
            }

            @Override
            public void onClose(Session session, CloseReason reason) {
                reasonRef.set(reason);
                closed.countDown();
            }

            @Override
            public void onError(Session session, Throwable thr) {
                received.add("ERROR:" + thr);
            }
        };
        Session session = ContainerProvider.getWebSocketContainer()
                .connectToServer(endpoint, ClientEndpointConfig.Builder.create().build(), uri("/serverclose"));
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(reasonRef.get().getCloseCode().getCode()).isEqualTo(1001);
        assertThat(reasonRef.get().getReasonPhrase()).isEqualTo("server-bye");
        awaitClosed(session);
        assertThat(session.isOpen()).isFalse();
        assertThat(received).isEmpty();
    }

    @Test
    void missingEndpointAndInvalidClientAnnotationsThrowDeploymentException() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        ClientEndpointConfig config = ClientEndpointConfig.Builder.create().build();
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig c) {
            }
        };
        assertThatThrownBy(() -> container.connectToServer(endpoint, config, uri("/does-not-exist")))
                .isInstanceOf(DeploymentException.class);
        assertThatThrownBy(() -> container.connectToServer(new NoDecoderClient(), uri("/echo")))
                .isInstanceOf(DeploymentException.class);
        assertThatThrownBy(() -> container.connectToServer(new InvalidPartialClient(), uri("/echo")))
                .isInstanceOf(DeploymentException.class);
        assertThatThrownBy(() -> container.connectToServer(new DuplicateOnMessageClient(), uri("/echo")))
                .isInstanceOf(DeploymentException.class);
        assertThatThrownBy(() -> container.connectToServer(new Object(), uri("/echo")))
                .isInstanceOf(DeploymentException.class);
        assertThatThrownBy(() -> container.connectToServer(endpoint, config,
                URI.create("http://127.0.0.1:" + port + "/echo")))
                .isInstanceOf(DeploymentException.class);
    }

    @Test
    void sendValidationAndEncodeFailuresMatchJakartaContract() throws Exception {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                received.add("open");
            }
        };
        Session session = ContainerProvider.getWebSocketContainer()
                .connectToServer(endpoint, ClientEndpointConfig.Builder.create().build(), uri("/echo"));
        assertThat(poll(received, 5000)).isEqualTo("open");
        assertThatThrownBy(() -> session.getBasicRemote().sendText(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> session.getBasicRemote().sendBinary(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> session.getBasicRemote().sendObject(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> session.getBasicRemote().sendPing(ByteBuffer.allocate(126)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> session.getAsyncRemote().sendText(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> session.getAsyncRemote().sendText("x", null))
                .isInstanceOf(IllegalArgumentException.class);
        // no encoder for this object → EncodeException (sync) / ExecutionException cause (async)
        assertThatThrownBy(() -> session.getBasicRemote().sendObject(new Object()))
                .isInstanceOf(EncodeException.class);
        Future<Void> failed = session.getAsyncRemote().sendObject(new Object());
        assertThatThrownBy(() -> failed.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(EncodeException.class);
        session.close();
    }

    @Test
    void primitiveDefaultEncodersAndDecodersAreSupported() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        IntClient intClient = new IntClient();
        Session intSession = container.connectToServer(intClient, uri("/raw"));
        assertThat(poll(intClient.received, 5000)).isEqualTo("int:123");
        intSession.close();
        assertThat(intClient.closed.await(5, TimeUnit.SECONDS)).isTrue();

        BooleanClient boolClient = new BooleanClient();
        Session boolSession = container.connectToServer(boolClient, uri("/raw"));
        assertThat(poll(boolClient.received, 5000)).isEqualTo("bool:true");
        boolSession.close();
        assertThat(poll(boolClient.received, 5000)).isEqualTo("CLOSE");

        CaptureEndpoint.CAPTURED.clear();
        ReturnPrimitiveClient returnClient = new ReturnPrimitiveClient();
        Session returnSession = container.connectToServer(returnClient, uri("/capture"));
        assertThat(poll(returnClient.received, 5000)).isEqualTo("got:41");
        // The @OnMessage return value (a primitive int) was encoded with the built-in default encoder.
        assertThat(CaptureEndpoint.CAPTURED.poll(5, TimeUnit.SECONDS)).isEqualTo("42");
        returnSession.close();
        assertThat(poll(returnClient.received, 5000)).isEqualTo("CLOSE:1000");
    }

    @Test
    void onMessageMaxMessageSizeClosesWith1009() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        MaxLengthClient longClient = new MaxLengthClient();
        longClient.messageToSend.set(MaxLengthClient.LONG);
        Session longSession = container.connectToServer(longClient, uri("/raw"));
        assertThat(longClient.closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(longClient.closeReason.get().getCloseCode().getCode()).isEqualTo(1009);
        awaitClosed(longSession);
        assertThat(longSession.isOpen()).isFalse();

        MaxLengthClient shortClient = new MaxLengthClient();
        shortClient.messageToSend.set(MaxLengthClient.SHORT);
        Session shortSession = container.connectToServer(shortClient, uri("/raw"));
        assertThat(poll(shortClient.received, 5000)).isEqualTo(MaxLengthClient.SHORT);
        assertThat(shortClient.closed.getCount()).isEqualTo(1L);
        shortSession.close();
        assertThat(shortClient.closed.await(5, TimeUnit.SECONDS)).isTrue();
    }


    @Test
    void serverSidePrimitiveParamsPathParamsAndReturnTypesWork() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                session.addMessageHandler(String.class, received::add);
                try {
                    session.getBasicRemote().sendText("41");
                } catch (IOException e) {
                    received.add("ERROR:" + e);
                }
            }
        };
        Session session = container.connectToServer(endpoint, ClientEndpointConfig.Builder.create().build(),
                uri("/prim/7"));
        assertThat(poll(received, 5000)).isEqualTo("prim:41:7");
        session.close();

        BlockingQueue<String> returned = new LinkedBlockingQueue<>();
        Endpoint returnEndpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                session.addMessageHandler(String.class, returned::add);
                try {
                    session.getBasicRemote().sendText("41");
                } catch (IOException e) {
                    returned.add("ERROR:" + e);
                }
            }
        };
        Session returnSession = container.connectToServer(returnEndpoint,
                ClientEndpointConfig.Builder.create().build(), uri("/primreturn"));
        assertThat(poll(returned, 5000)).isEqualTo("42");
        returnSession.close();
    }


    @Test
    void serverOnMessageMaxMessageSizeClosesWith1009() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<CloseReason> closeReason = new AtomicReference<>();
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                session.addMessageHandler(String.class, received::add);
                try {
                    session.getBasicRemote().sendText("12345");
                } catch (IOException e) {
                    received.add("ERROR:" + e);
                }
            }

            @Override
            public void onClose(Session session, CloseReason reason) {
                closeReason.set(reason);
                closed.countDown();
            }
        };
        Session shortSession = container.connectToServer(endpoint,
                ClientEndpointConfig.Builder.create().build(), uri("/srvmax"));
        assertThat(poll(received, 5000)).isEqualTo("ok:12345");
        shortSession.close();
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();

        BlockingQueue<String> ignored = new LinkedBlockingQueue<>();
        CountDownLatch closed2 = new CountDownLatch(1);
        AtomicReference<CloseReason> closeReason2 = new AtomicReference<>();
        Endpoint tooLong = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                session.addMessageHandler(String.class, ignored::add);
                try {
                    session.getBasicRemote().sendText("123456");
                } catch (IOException e) {
                    ignored.add("ERROR:" + e);
                }
            }

            @Override
            public void onClose(Session session, CloseReason reason) {
                closeReason2.set(reason);
                closed2.countDown();
            }
        };
        Session longSession = container.connectToServer(tooLong,
                ClientEndpointConfig.Builder.create().build(), uri("/srvmax"));
        assertThat(closed2.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(closeReason2.get().getCloseCode().getCode()).isEqualTo(1009);
        awaitClosed(longSession);
        assertThat(longSession.isOpen()).isFalse();
    }


    @Test
    void genericWholeHandlerReceivesDecodedByteBufferInsteadOfRawBytes() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        GenericByteBufferClient client = new GenericByteBufferClient();
        Session genericSession = container.connectToServer(client,
                ClientEndpointConfig.Builder.create().build(), uri("/binecho"));
        assertThat(poll(client.received, 5000)).isEqualTo("binary:bin");
        genericSession.close();
    }

    @Test
    void partialMessageHandlerReceivesEachFragmentExactlyOnce() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        FragmentedClient client = new FragmentedClient();
        Session fragmentSession = container.connectToServer(client, uri("/fragmented"));
        assertThat(client.done.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(250); // give a duplicate delivery a chance to show up
        synchronized (client.parts) {
            assertThat(client.parts).containsExactly("ab", "cdef");
            assertThat(client.lasts).containsExactly(false, true);
        }
        fragmentSession.close();
    }

    @Test
    void closeBlocksUntilOnCloseHasBeenDelivered() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        CloseCallbackClient client = new CloseCallbackClient();
        Session closeSession = container.connectToServer(client, uri("/echo"));
        closeSession.close();
        synchronized (client.events) {
            assertThat(client.events).anyMatch(event -> event.startsWith("OnClose:"));
        }
    }

    @Test
    void peerInitiatedCloseDeliversOnCloseBeforeIsOpenBecomesFalse() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        CloseCallbackClient client = new CloseCallbackClient();
        Session closeSession = container.connectToServer(client, uri("/serverclose"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (closeSession.isOpen() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(closeSession.isOpen()).isFalse();
        synchronized (client.events) {
            assertThat(client.events).anyMatch(event -> event.startsWith("OnClose:"));
        }
    }


    @Test
    void idleTimeoutClosesClientSessionLocallyWith1006() throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        IdleTimeoutClient client = new IdleTimeoutClient();
        Session idleSession = container.connectToServer(client, uri("/echo"));
        idleSession.setMaxIdleTimeout(300);
        assertThat(client.closed.await(5, TimeUnit.SECONDS)).isTrue();
        // R9.0 硬化：onClose 回调可能先于 Session.isOpen 标志翻转；等状态收敛后再断言（原单跑 5/5，
        // 全量高负载下曾 1 次 isOpen=true 的时序 flake）。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (idleSession.isOpen() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(idleSession.isOpen()).isFalse();
        assertThat(client.closeReason.get().getCloseCode().getCode()).isEqualTo(1006);
    }

}
