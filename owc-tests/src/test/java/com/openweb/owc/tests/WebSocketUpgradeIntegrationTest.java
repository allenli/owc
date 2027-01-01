package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpUpgradeHandler;
import jakarta.servlet.http.WebConnection;
import jakarta.websocket.CloseReason;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.PathParam;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.ServletContainer;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WFrame;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WsClient;
import com.openweb.owc.websocket.WsFrameEncoder;
import com.openweb.owc.websocket.WsServerContainer;
import com.openweb.owc.websocket.WsUpgradeProtocol;

/**
 * Servlet 程序化升级 + HTTP upgrade 端到端测试（2026-12-26，task-3）：
 *
 * <ul>
 *   <li>{@code ServerContainer} 暴露在 ServletContext 规范属性
 *       {@code jakarta.websocket.server.ServerContainer}；未显式配置 WebSocket 端点也可用；</li>
 *   <li>{@code ServerContainer.upgradeHttpToWebSocket}：Servlet 在 {@code doGet} 中程序化升级
 *       为 WebSocket（101 + 子协议/deflate 协商 + 文本/二进制/分片/ping/pong/close），
 *       {@code pathParameters} 注入 {@code @PathParam}/{@code Session.getPathParameters()}，
 *       Configurator 三钩子（checkOrigin/modifyHandshake/getEndpointInstance）复用；</li>
 *   <li>{@code HttpServletRequest.upgrade(Class)} 自定义 {@code HttpUpgradeHandler}：经
 *       {@code WebConnection} 读写原始字节（含已缓冲的请求后剩余字节）、正常 HTTP 响应被抑制；</li>
 *   <li>非法握手（缺头/版本错误/key 非法）→ 正常 HTTP 400/426，不写 101；无匹配端点回退 404；</li>
 *   <li>已提交响应 / 已升级请求 → 明确错误；close 帧关闭连接；容器 stop 清理会话。</li>
 * </ul>
 */
class WebSocketUpgradeIntegrationTest {

    private static final String WS_CONTAINER_ATTR = "jakarta.websocket.server.ServerContainer";
    private static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZg==";

    @TempDir
    Path tempDir;

    private OwcServer server;
    private final List<WsClient> clients = new ArrayList<>();

    // ==================================================================
    // 夹具 1：程序化升级端点（@ServerEndpoint 注解端点）与 Servlet
    // ==================================================================

    @ServerEndpoint("/prog-mount/{room}")
    public static final class ProgrammaticEchoEndpoint {
        static final AtomicReference<String> OPEN_INFO = new AtomicReference<>();
        static final AtomicReference<String> CLOSED_INFO = new AtomicReference<>();
        static final List<String> CLOSED_EVENTS = new CopyOnWriteArrayList<>();

        @OnOpen
        public void onOpen(Session session, EndpointConfig config) {
            OPEN_INFO.set("room=" + session.getPathParameters().get("room")
                    + "|query=" + session.getQueryString()
                    + "|sub=" + session.getNegotiatedSubprotocol()
                    + "|uri=" + session.getRequestURI()
                    + "|proto=" + session.getProtocolVersion()
                    + "|token=" + config.getUserProperties().get("token"));
        }

        @OnMessage
        public String onText(String message, @PathParam("room") String room) {
            return "text:" + room + ":" + message;
        }

        @OnMessage
        public byte[] onBinary(byte[] data, @PathParam("room") String room) {
            byte[] reply = new byte[1 + data.length];
            reply[0] = (byte) room.length();
            System.arraycopy(data, 0, reply, 1, data.length);
            return reply;
        }

        @OnClose
        public void onClose(CloseReason reason) {
            CLOSED_INFO.set(reason.getCloseCode().getCode() + ":" + reason.getReasonPhrase());
            CLOSED_EVENTS.add(reason.getCloseCode().getCode() + ":" + reason.getReasonPhrase());
        }
    }

    /**
     * 在 doGet 中程序化升级为 WebSocket：从 ServletContext 取 ServerContainer；pathParameters 由
     * {@code getPathInfo()} 构造（如 /ws-programmatic/alpha → room=alpha）；子协议 chat/superchat。
     */
    public static final class ProgrammaticUpgradeServlet extends HttpServlet {
        static final AtomicReference<String> ATTRIBUTE_INFO = new AtomicReference<>();
        static final AtomicReference<ServerContainer> FROM_ATTRIBUTE = new AtomicReference<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            Object attr = getServletContext().getAttribute(WS_CONTAINER_ATTR);
            ATTRIBUTE_INFO.set(attr == null ? "null"
                    : attr.getClass().getName() + "|serverContainer=" + (attr instanceof ServerContainer));
            if (attr instanceof ServerContainer container) {
                FROM_ATTRIBUTE.set(container);
            }
            if (!(attr instanceof ServerContainer sc)) {
                resp.sendError(500, "ServerContainer attribute missing");
                return;
            }
            String pathInfo = req.getPathInfo();
            String room = pathInfo == null || pathInfo.length() <= 1 ? "default" : pathInfo.substring(1);
            ServerEndpointConfig config = ServerEndpointConfig.Builder
                    .create(ProgrammaticEchoEndpoint.class, "/prog-mount/{room}")
                    .subprotocols(List.of("chat", "superchat"))
                    .build();
            try {
                sc.upgradeHttpToWebSocket(req, resp, config, Map.of("room", room));
            } catch (Exception e) {
                throw new ServletException("Programmatic upgrade failed: " + e, e);
            }
        }
    }

    // ==================================================================
    // 夹具 2：Configurator 三钩子（checkOrigin / modifyHandshake / getEndpointInstance）
    // ==================================================================

    @ServerEndpoint("/hooked/{room}")
    public static final class HookedEndpoint {
        static final AtomicReference<String> OPEN_INFO = new AtomicReference<>();
        String createdBy = "default";

        @OnOpen
        public void onOpen(Session session, EndpointConfig config) {
            OPEN_INFO.set("room=" + session.getPathParameters().get("room")
                    + "|token=" + config.getUserProperties().get("token")
                    + "|sessionToken=" + session.getUserProperties().get("token")
                    + "|createdBy=" + createdBy);
        }

        @OnMessage
        public String onText(String message, Session session) {
            return createdBy + ":" + session.getUserProperties().get("token") + ":" + message;
        }
    }

    public static final class HookConfigurator extends ServerEndpointConfig.Configurator {
        final AtomicInteger originChecks = new AtomicInteger();
        final AtomicInteger instances = new AtomicInteger();
        final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        public String getNegotiatedSubprotocol(List<String> supported, List<String> requested) {
            events.add("subprotocols supported=" + supported + " requested=" + requested);
            // R7 SR-2：upgradeHttpToWebSocket 也必须走 Configurator 协商（而非客户端偏好默认协商）。
            return supported.contains("v2") && requested.contains("v2") ? "v2" : "";
        }

        @Override
        public boolean checkOrigin(String originHeaderValue) {
            originChecks.incrementAndGet();
            events.add("origin=" + originHeaderValue);
            return !"http://deny.example".equals(originHeaderValue);
        }

        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request,
                                    HandshakeResponse response) {
            List<String> clientHeaders = request.getHeaders().get("X-Client");
            String clientHeader = clientHeaders == null || clientHeaders.isEmpty()
                    ? "missing" : clientHeaders.get(0);
            events.add("modify=" + request.getRequestURI().getPath()
                    + "|q=" + request.getQueryString()
                    + "|client=" + clientHeader
                    + "|room=" + request.getParameterMap().get("room"));
            sec.getUserProperties().put("token", "tok-from-handshake");
            response.getHeaders().put("X-Hook", List.of("yes"));
            // 握手关键头不能被 Configurator 覆盖
            response.getHeaders().put("Sec-WebSocket-Accept", List.of("hijack"));
        }

        @Override
        public <T> T getEndpointInstance(Class<T> endpointClass) throws InstantiationException {
            instances.incrementAndGet();
            try {
                T instance = endpointClass.getDeclaredConstructor().newInstance();
                if (instance instanceof HookedEndpoint endpoint) {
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

    public static final class HookedUpgradeServlet extends HttpServlet {
        static final AtomicReference<HookConfigurator> CONFIGURATOR = new AtomicReference<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            Object attr = getServletContext().getAttribute(WS_CONTAINER_ATTR);
            if (!(attr instanceof ServerContainer sc)) {
                resp.sendError(500, "ServerContainer attribute missing");
                return;
            }
            String pathInfo = req.getPathInfo();
            String room = pathInfo == null || pathInfo.length() <= 1 ? "default" : pathInfo.substring(1);
            ServerEndpointConfig config = ServerEndpointConfig.Builder
                    .create(HookedEndpoint.class, "/hooked/{room}")
                    .subprotocols(List.of("v1", "v2"))
                    .configurator(CONFIGURATOR.get())
                    .build();
            try {
                sc.upgradeHttpToWebSocket(req, resp, config, Map.of("room", room));
            } catch (Exception e) {
                throw new ServletException("Programmatic upgrade failed: " + e, e);
            }
        }
    }

    // ==================================================================
    // 夹具 3：自定义 HttpUpgradeHandler（原始字节 echo）与 Servlet
    // ==================================================================

    public static final class RawEchoHandler implements HttpUpgradeHandler {
        static final AtomicReference<RawEchoHandler> LAST = new AtomicReference<>();
        static final AtomicBoolean INIT_CALLED = new AtomicBoolean();
        static final AtomicBoolean DESTROYED = new AtomicBoolean();
        static final AtomicReference<String> ERROR = new AtomicReference<>();
        static final AtomicBoolean STREAMS_OK = new AtomicBoolean();

        @Override
        public void init(WebConnection connection) {
            INIT_CALLED.set(true);
            LAST.set(this);
            try {
                STREAMS_OK.set(connection.getInputStream() != null && connection.getOutputStream() != null);
            } catch (IOException e) {
                ERROR.set(e.toString());
            }
            Thread reader = new Thread(() -> {
                try {
                    InputStream in = connection.getInputStream();
                    OutputStream out = connection.getOutputStream();
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (n == 0) {
                            continue;
                        }
                        out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (IOException e) {
                    ERROR.set(e.toString());
                } finally {
                    try {
                        connection.close();
                    } catch (Exception ignored) {
                        // best effort
                    }
                }
            }, "test-raw-upgrade-echo");
            reader.setDaemon(true);
            reader.start();
        }

        @Override
        public void destroy() {
            DESTROYED.set(true);
        }
    }

    public static final class RawUpgradeServlet extends HttpServlet {
        static final AtomicReference<String> BEFORE = new AtomicReference<>();
        static final AtomicReference<String> AFTER = new AtomicReference<>();
        static final AtomicReference<Boolean> SAME_HANDLER = new AtomicReference<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            BEFORE.set(req.getHeader("X-Probe") + "|" + req.getPathInfo() + "|"
                    + req.getParameter("q") + "|" + req.getMethod());
            RawEchoHandler handler = req.upgrade(RawEchoHandler.class);
            // 升级后 HttpServletRequest 其它方法仍可用
            AFTER.set(req.getHeader("X-Probe") + "|" + req.getParameter("q") + "|" + req.getPathInfo());
            SAME_HANDLER.set(handler == RawEchoHandler.LAST.get());
            // 升级后写正常 HTTP 响应必须被忽略（客户端只收到 handler 写的原始字节）
            resp.setStatus(201);
            resp.getWriter().write("NORMAL-RESPONSE-MUST-NOT-APPEAR");
            resp.flushBuffer();
        }
    }

    // ==================================================================
    // 夹具 4：状态错误 / 属性探针 / 普通 Servlet
    // ==================================================================

    public static final class DoubleUpgradeServlet extends HttpServlet {
        static final AtomicReference<String> SECOND_UPGRADE_ERROR = new AtomicReference<>();
        static final AtomicReference<String> REQUEST_UPGRADE_ERROR = new AtomicReference<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            Object attr = getServletContext().getAttribute(WS_CONTAINER_ATTR);
            if (!(attr instanceof ServerContainer sc)) {
                resp.sendError(500, "ServerContainer attribute missing");
                return;
            }
            ServerEndpointConfig config = ServerEndpointConfig.Builder
                    .create(ProgrammaticEchoEndpoint.class, "/prog-mount/{room}")
                    .build();
            try {
                sc.upgradeHttpToWebSocket(req, resp, config, Map.of("room", "d1"));
            } catch (Exception e) {
                SECOND_UPGRADE_ERROR.set("first:" + e);
                return;
            }
            try {
                sc.upgradeHttpToWebSocket(req, resp, config, Map.of("room", "d2"));
            } catch (IllegalStateException e) {
                SECOND_UPGRADE_ERROR.set(e.getMessage());
            } catch (Exception e) {
                SECOND_UPGRADE_ERROR.set("unexpected:" + e);
            }
            try {
                req.upgrade(RawEchoHandler.class);
            } catch (ServletException e) {
                REQUEST_UPGRADE_ERROR.set(e.getMessage());
            } catch (Exception e) {
                REQUEST_UPGRADE_ERROR.set("unexpected:" + e);
            }
        }
    }

    public static final class CommittedUpgradeServlet extends HttpServlet {
        static final AtomicReference<String> ERROR = new AtomicReference<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            resp.setContentType("text/plain; charset=utf-8");
            resp.getWriter().write("committed-before");
            resp.flushBuffer();
            Object attr = getServletContext().getAttribute(WS_CONTAINER_ATTR);
            if (!(attr instanceof ServerContainer sc)) {
                resp.getWriter().write("|no-container");
                return;
            }
            ServerEndpointConfig config = ServerEndpointConfig.Builder
                    .create(ProgrammaticEchoEndpoint.class, "/prog-mount/{room}")
                    .build();
            try {
                sc.upgradeHttpToWebSocket(req, resp, config, Map.of("room", "c1"));
            } catch (IllegalStateException e) {
                ERROR.set(e.getMessage());
            } catch (Exception e) {
                ERROR.set("unexpected:" + e);
            }
            resp.getWriter().write("|after");
        }
    }

    public static final class ServletContextAttributeServlet extends HttpServlet {
        static final AtomicReference<Object> ATTRIBUTE = new AtomicReference<>();
        static final AtomicReference<Boolean> IS_SERVER_CONTAINER = new AtomicReference<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            Object attr = getServletContext().getAttribute(WS_CONTAINER_ATTR);
            ATTRIBUTE.set(attr);
            IS_SERVER_CONTAINER.set(attr instanceof ServerContainer);
            resp.setContentType("text/plain; charset=utf-8");
            resp.getWriter().write("attr=" + (attr instanceof ServerContainer ? "yes" : "no"));
        }
    }

    public static final class PlainHelloServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain; charset=utf-8");
            resp.getWriter().write("plain-http-ok");
        }
    }

    // ==================================================================
    // 生命周期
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

    private OwcServer start(Consumer<ApplicationContextImpl> webapp) throws Exception {
        resetState();
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp(webapp).start();
        return server;
    }

    private static void resetState() {
        ProgrammaticEchoEndpoint.OPEN_INFO.set(null);
        ProgrammaticEchoEndpoint.CLOSED_INFO.set(null);
        ProgrammaticEchoEndpoint.CLOSED_EVENTS.clear();
        ProgrammaticUpgradeServlet.ATTRIBUTE_INFO.set(null);
        ProgrammaticUpgradeServlet.FROM_ATTRIBUTE.set(null);
        HookedEndpoint.OPEN_INFO.set(null);
        RawEchoHandler.LAST.set(null);
        RawEchoHandler.INIT_CALLED.set(false);
        RawEchoHandler.DESTROYED.set(false);
        RawEchoHandler.ERROR.set(null);
        RawEchoHandler.STREAMS_OK.set(false);
        RawUpgradeServlet.BEFORE.set(null);
        RawUpgradeServlet.AFTER.set(null);
        RawUpgradeServlet.SAME_HANDLER.set(null);
        DoubleUpgradeServlet.SECOND_UPGRADE_ERROR.set(null);
        DoubleUpgradeServlet.REQUEST_UPGRADE_ERROR.set(null);
        CommittedUpgradeServlet.ERROR.set(null);
        ServletContextAttributeServlet.ATTRIBUTE.set(null);
        ServletContextAttributeServlet.IS_SERVER_CONTAINER.set(null);
    }

    private WsClient connect(String path, Map<String, String> headers) throws Exception {
        WsClient client = new WsClient(server.port(), path, headers);
        clients.add(client);
        return client;
    }

    private WsClient connect(String path) throws Exception {
        return connect(path, null);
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
    // 1) ServletContext 规范属性 + 已提交响应拒绝
    // ==================================================================

    @Test
    void servletContextExposesServerContainerAndCommittedUpgradeIsRejected() throws Exception {
        // 仅配置 Servlet 应用（不调用 OwcServerBuilder.websocket(...)）：ServerContainer 仍自动创建并暴露
        start(ctx -> {
            ctx.addServlet("sc-probe", ServletContextAttributeServlet.class).addMapping("/sc-probe");
            ctx.addServlet("committed", CommittedUpgradeServlet.class).addMapping("/ws-committed/*");
            ctx.addServlet("plain", PlainHelloServlet.class).addMapping("/hello");
        });

        assertThat(server.websocket()).isNotNull();
        RawHttpReply probe = rawHttp("/sc-probe", null);
        assertThat(probe.status).isEqualTo(200);
        assertThat(probe.bodyText()).isEqualTo("attr=yes");
        assertThat(ServletContextAttributeServlet.ATTRIBUTE.get()).isSameAs(server.websocket());
        assertThat(ServletContextAttributeServlet.IS_SERVER_CONTAINER.get()).isTrue();

        // 响应已提交（flushBuffer）后 upgradeHttpToWebSocket → IllegalStateException，不写 101
        RawHttpReply committed = rawHttp("/ws-committed/c1", Map.of(
                "Upgrade", "websocket", "Connection", "Upgrade",
                "Sec-WebSocket-Key", KEY, "Sec-WebSocket-Version", "13"));
        assertThat(committed.status).isEqualTo(200);
        assertThat(committed.bodyText()).isEqualTo("committed-before|after");
        assertThat(CommittedUpgradeServlet.ERROR.get()).contains("already committed");
        assertThat(server.websocket().openSessions()).isEmpty();

        // 普通 Servlet 不受影响
        RawHttpReply plain = rawHttp("/hello", null);
        assertThat(plain.status).isEqualTo(200);
        assertThat(plain.bodyText()).isEqualTo("plain-http-ok");
    }

    // ==================================================================
    // 2) 程序化升级：握手 + 子协议 + pathParameters + 文本/二进制/分片/ping/pong/close + deflate
    // ==================================================================

    @Test
    void programmaticUpgradeFromServletEchoesAllFrameKindsWithPathParamsAndSubprotocol() throws Exception {
        start(ctx -> ctx.addServlet("prog-ws", ProgrammaticUpgradeServlet.class)
                .addMapping("/ws-programmatic/*"));

        WsClient ws = connect("/ws-programmatic/alpha?token=t1",
                Map.of("Sec-WebSocket-Protocol", "chat, superchat"));
        assertThat(ws.status).startsWith("HTTP/1.1 101");
        assertThat(ws.headers.get("upgrade")).isEqualTo("websocket");
        assertThat(ws.headers.get("connection")).isEqualTo("Upgrade");
        assertThat(ws.headers.get("sec-websocket-accept")).isEqualTo(WsUpgradeProtocol.acceptKey(ws.key));
        assertThat(ws.headers.get("sec-websocket-protocol")).isEqualTo("chat");
        assertThat(ws.headers).doesNotContainKey("content-length");

        assertThat(ProgrammaticUpgradeServlet.ATTRIBUTE_INFO.get())
                .contains("WsServerContainer")
                .contains("serverContainer=true");
        assertThat(ProgrammaticUpgradeServlet.FROM_ATTRIBUTE.get()).isSameAs(server.websocket());

        await(() -> ProgrammaticEchoEndpoint.OPEN_INFO.get() != null, "endpoint @OnOpen");
        assertThat(ProgrammaticEchoEndpoint.OPEN_INFO.get())
                .contains("room=alpha")
                .contains("query=token=t1")
                .contains("sub=chat")
                .contains("uri=ws://127.0.0.1:" + server.port() + "/ws-programmatic/alpha?token=t1");

        // 文本 echo（@PathParam 注入）
        ws.sendText("hello");
        assertThat(ws.readFrame().text()).isEqualTo("text:alpha:hello");

        // 二进制 echo（@PathParam 注入）
        ws.sendFrame(true, false, 2, new byte[] {1, 2, 3, 4});
        WFrame binary = ws.readFrame();
        assertThat(binary.opcode).isEqualTo(2);
        assertThat(binary.payload).containsExactly(5, 1, 2, 3, 4);

        // 分片文本（FIN=false + continuation）聚合成整条消息后回复
        ws.sendFrame(false, false, 1, "frag-".getBytes(StandardCharsets.UTF_8));
        ws.sendFrame(false, false, 0, "men".getBytes(StandardCharsets.UTF_8));
        ws.sendFrame(true, false, 0, "t".getBytes(StandardCharsets.UTF_8));
        assertThat(ws.readFrame().text()).isEqualTo("text:alpha:frag-ment");

        // ping → pong（控制帧插队）
        ws.sendFrame(true, false, 9, "pp".getBytes(StandardCharsets.UTF_8));
        WFrame pong = ws.readFrame();
        assertThat(pong.opcode).isEqualTo(10);
        assertThat(pong.text()).isEqualTo("pp");

        // close 帧 → 镜像 close 帧 → 连接关闭、会话清理、@OnClose 回调
        ws.sendClose(1000, "bye");
        WFrame close = ws.readFrame();
        assertThat(close.opcode).isEqualTo(8);
        assertThat(close.closeCode()).isEqualTo(1000);
        await(() -> server.websocket().openSessions().isEmpty(), "open sessions empty after close");
        assertThat(ProgrammaticEchoEndpoint.CLOSED_EVENTS).contains("1000:bye");

        // permessage-deflate 经 upgradeHttpToWebSocket 同样协商 + 双向压缩
        WsClient deflated = connect("/ws-programmatic/alpha?token=t1", Map.of(
                "Sec-WebSocket-Protocol", "chat",
                "Sec-WebSocket-Extensions", "permessage-deflate"));
        assertThat(deflated.status).startsWith("HTTP/1.1 101");
        assertThat(deflated.headers.get("sec-websocket-extensions")).contains("permessage-deflate");
        assertThat(deflated.headers.get("sec-websocket-protocol")).isEqualTo("chat");
        deflated.sendFrame(true, true, 1,
                WebSocketEnhancementIntegrationTest.deflate("zip".getBytes(StandardCharsets.UTF_8)));
        WFrame compressed = deflated.readFrame();
        assertThat(compressed.rsv1).isTrue();
        assertThat(new String(WebSocketEnhancementIntegrationTest.inflate(compressed.payload),
                StandardCharsets.UTF_8)).isEqualTo("text:alpha:zip");
        deflated.sendClose(1000, "done");
        assertThat(deflated.readFrame().opcode).isEqualTo(8);
    }

    // ==================================================================
    // 3) Configurator 三钩子 + pathParameters / HandshakeRequest 视图
    // ==================================================================

    @Test
    void programmaticUpgradeReusesConfiguratorHooksAndHandshakeRequest() throws Exception {
        HookConfigurator configurator = new HookConfigurator();
        HookedUpgradeServlet.CONFIGURATOR.set(configurator);
        start(ctx -> ctx.addServlet("hooked-ws", HookedUpgradeServlet.class)
                .addMapping("/ws-hooked/*"));

        try (WsClient ws = connect("/ws-hooked/r9?token=q1", Map.of(
                "Origin", "http://ok.example",
                "X-Client", "cli-1",
                "Sec-WebSocket-Protocol", "v1, v2"))) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            // Configurator.getNegotiatedSubprotocol 选择 "v2"（默认客户端偏好协商会选 "v1"）。
            assertThat(ws.headers.get("sec-websocket-protocol")).isEqualTo("v2");
            // modifyHandshake 追加响应头生效；握手关键头（Sec-WebSocket-Accept）不可被覆盖
            assertThat(ws.headers.get("x-hook")).isEqualTo("yes");
            assertThat(ws.headers.get("sec-websocket-accept")).isEqualTo(WsUpgradeProtocol.acceptKey(ws.key));

            await(() -> HookedEndpoint.OPEN_INFO.get() != null, "hooked endpoint @OnOpen");
            assertThat(HookedEndpoint.OPEN_INFO.get())
                    .contains("room=r9")
                    .contains("token=tok-from-handshake")
                    .contains("sessionToken=tok-from-handshake")
                    .contains("createdBy=configurator");

            ws.sendText("hi");
            assertThat(ws.readFrame().text()).isEqualTo("configurator:tok-from-handshake:hi");

            assertThat(configurator.originChecks.get()).isEqualTo(1);
            assertThat(configurator.instances.get()).isEqualTo(1);
            assertThat(configurator.events).anySatisfy(e -> assertThat(e)
                    .contains("origin=http://ok.example"));
            assertThat(configurator.events).anySatisfy(e -> assertThat(e)
                    .contains("modify=/ws-hooked/r9")
                    .contains("q=token=q1")
                    .contains("client=cli-1")
                    .contains("room=[r9]"));
        }

        // checkOrigin false → 403（正常 HTTP 错误响应，不写 101、不创建端点）
        RawHttpReply denied = rawHttp("/ws-hooked/r9", Map.of(
                "Origin", "http://deny.example",
                "Upgrade", "websocket", "Connection", "Upgrade",
                "Sec-WebSocket-Key", KEY, "Sec-WebSocket-Version", "13"));
        assertThat(denied.status).isEqualTo(403);
        assertThat(denied.isSwitchingProtocols()).isFalse();
        assertThat(denied.bodyText()).contains("Invalid WebSocket handshake");
        assertThat(configurator.originChecks.get()).isEqualTo(2);
        assertThat(configurator.instances.get()).isEqualTo(1);
        assertThat(server.websocket().openSessions()).isEmpty();
    }

    // ==================================================================
    // 4) request.upgrade(HttpUpgradeHandler)：WebConnection 原始字节 + 禁止正常 HTTP 响应
    // ==================================================================

    @Test
    void requestUpgradeWithCustomHandlerTakesOverRawBytesAndSuppressesHttpResponse() throws Exception {
        start(ctx -> ctx.addServlet("raw-upgrade", RawUpgradeServlet.class)
                .addMapping("/raw-upgrade/*"));

        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            // 请求头与升级后的第一批字节一起发送：验证已读缓冲剩余字节（initialData）交给 handler
            String request = "GET /raw-upgrade/seg?q=7 HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + server.port() + "\r\n"
                    + "X-Probe: probe-value\r\n"
                    + "\r\n"
                    + "hello\n";
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            // 只收到 handler 写的原始字节：没有 HTTP 状态行、没有普通响应的 body
            assertThat(new String(in.readNBytes(6), StandardCharsets.US_ASCII)).isEqualTo("hello\n");

            out.write("world\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(new String(in.readNBytes(6), StandardCharsets.US_ASCII)).isEqualTo("world\n");

            await(() -> RawEchoHandler.LAST.get() != null, "handler init");
            await(() -> RawUpgradeServlet.SAME_HANDLER.get() != null, "servlet continued after upgrade");
            assertThat(RawEchoHandler.INIT_CALLED.get()).isTrue();
            assertThat(RawEchoHandler.STREAMS_OK.get()).isTrue();
            assertThat(RawEchoHandler.ERROR.get()).isNull();
            assertThat(RawUpgradeServlet.SAME_HANDLER.get()).isTrue();
            // 升级前 HttpServletRequest 方法可用
            assertThat(RawUpgradeServlet.BEFORE.get()).isEqualTo("probe-value|/seg|7|GET");
            // 升级后 getHeader/getParameter/getPathInfo 仍可用
            assertThat(RawUpgradeServlet.AFTER.get()).isEqualTo("probe-value|7|/seg");

            // 客户端半关闭 → 服务端读 EOF 并关闭连接；handler.destroy() 被调用
            socket.shutdownOutput();
            assertThat(in.read()).isEqualTo(-1);
        }
        await(RawEchoHandler.DESTROYED::get, "handler destroy after connection close");
        assertThat(server.websocket().openSessions()).isEmpty();
    }

    // ==================================================================
    // 5) 非法握手回退正常 HTTP 400/426；未知路径回退 404
    // ==================================================================

    @Test
    void invalidHandshakeHeadersFallBackToNormalHttpErrors() throws Exception {
        start(ctx -> {
            ctx.addServlet("prog-ws", ProgrammaticUpgradeServlet.class).addMapping("/ws-programmatic/*");
            ctx.addServlet("plain", PlainHelloServlet.class).addMapping("/hello");
        });

        // 缺 Upgrade/Connection → 400，不写 101
        RawHttpReply plain = rawHttp("/ws-programmatic/r1", null);
        assertThat(plain.status).isEqualTo(400);
        assertThat(plain.isSwitchingProtocols()).isFalse();
        assertThat(plain.bodyText()).contains("Invalid WebSocket handshake");
        assertThat(ProgrammaticEchoEndpoint.OPEN_INFO.get()).isNull();

        // 版本非 13 → 426 + Sec-WebSocket-Version: 13，不写 101
        RawHttpReply badVersion = rawHttp("/ws-programmatic/r1", Map.of(
                "Upgrade", "websocket", "Connection", "Upgrade",
                "Sec-WebSocket-Key", KEY, "Sec-WebSocket-Version", "8"));
        assertThat(badVersion.status).isEqualTo(426);
        assertThat(badVersion.headers.get("sec-websocket-version")).isEqualTo("13");
        assertThat(badVersion.isSwitchingProtocols()).isFalse();

        // key 非法 → 400
        RawHttpReply badKey = rawHttp("/ws-programmatic/r1", Map.of(
                "Upgrade", "websocket", "Connection", "keep-alive, Upgrade",
                "Sec-WebSocket-Key", "short", "Sec-WebSocket-Version", "13"));
        assertThat(badKey.status).isEqualTo(400);
        assertThat(badKey.isSwitchingProtocols()).isFalse();

        // Connection 不含 upgrade token → 400
        RawHttpReply badConnection = rawHttp("/ws-programmatic/r1", Map.of(
                "Upgrade", "websocket", "Connection", "keep-alive",
                "Sec-WebSocket-Key", KEY, "Sec-WebSocket-Version", "13"));
        assertThat(badConnection.status).isEqualTo(400);
        assertThat(badConnection.isSwitchingProtocols()).isFalse();

        // 未知路径 + Upgrade 头 → 无匹配端点，回退普通 HTTP 404
        RawHttpReply unknown = rawHttp("/no-such-endpoint", Map.of(
                "Upgrade", "websocket", "Connection", "Upgrade",
                "Sec-WebSocket-Key", KEY, "Sec-WebSocket-Version", "13"));
        assertThat(unknown.status).isEqualTo(404);

        // 未升级的普通 HTTP 请求正常 200
        RawHttpReply hello = rawHttp("/hello", null);
        assertThat(hello.status).isEqualTo(200);
        assertThat(hello.bodyText()).isEqualTo("plain-http-ok");

        // 以上非法握手均未创建会话/端点实例
        assertThat(server.websocket().openSessions()).isEmpty();
        assertThat(ProgrammaticEchoEndpoint.OPEN_INFO.get()).isNull();
    }

    // ==================================================================
    // 6) 已升级请求再次升级 → 明确错误（不写第二个 101）
    // ==================================================================

    @Test
    void secondUpgradeAttemptReportsClearError() throws Exception {
        start(ctx -> {
            ctx.addServlet("double", DoubleUpgradeServlet.class).addMapping("/ws-double/*");
            ctx.addServlet("raw-upgrade", RawUpgradeServlet.class).addMapping("/raw-upgrade/*");
            ctx.addServlet("dup-handler", DoubleHandlerServlet.class).addMapping("/raw-double/*");
        });

        try (WsClient ws = connect("/ws-double/r1")) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            assertThat(ws.headers.get("sec-websocket-accept")).isEqualTo(WsUpgradeProtocol.acceptKey(ws.key));
            ws.sendText("after-double-attempt");
            // 第一次升级仍正常工作（没有被第二次尝试破坏）
            assertThat(ws.readFrame().text()).isEqualTo("text:d1:after-double-attempt");
            await(() -> DoubleUpgradeServlet.SECOND_UPGRADE_ERROR.get() != null, "second upgrade error");
            assertThat(DoubleUpgradeServlet.SECOND_UPGRADE_ERROR.get()).contains("already been upgraded");
            assertThat(DoubleUpgradeServlet.REQUEST_UPGRADE_ERROR.get()).contains("no longer be upgraded");
            ws.sendClose(1000, "bye");
            assertThat(ws.readFrame().opcode).isEqualTo(8);
        }

        // 同一请求先 request.upgrade() 再 upgradeHttpToWebSocket：第二次明确报“已升级”
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            InputStream in = new BufferedInputStream(socket.getInputStream());
            out.write(("GET /raw-double/x HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                    + "\r\n\r\nping\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            // 第一次 request.upgrade 的 handler 已接管连接：回显原始字节
            assertThat(new String(in.readNBytes(5), StandardCharsets.US_ASCII)).isEqualTo("ping\n");
            await(() -> DoubleHandlerServlet.WS_ERROR.get() != null,
                    "upgradeHttpToWebSocket after request.upgrade error");
            assertThat(DoubleHandlerServlet.WS_ERROR.get()).contains("already been upgraded");
        }
    }

    // ==================================================================
    // 7) 容器 stop 清理：close 帧关闭连接；stop 后会话清空、@OnClose 回调
    // ==================================================================

    @Test
    void closeFrameClosesConnectionAndContainerStopCleansUpSessions() throws Exception {
        start(ctx -> ctx.addServlet("prog-ws", ProgrammaticUpgradeServlet.class)
                .addMapping("/ws-programmatic/*"));

        // 客户端 close 帧 → 镜像 close → 连接关闭
        WsClient first = connect("/ws-programmatic/c1");
        assertThat(first.status).startsWith("HTTP/1.1 101");
        first.sendClose(1000, "bye");
        WFrame close = first.readFrame();
        assertThat(close.opcode).isEqualTo(8);
        assertThat(close.closeCode()).isEqualTo(1000);
        await(() -> server.websocket().openSessions().isEmpty(), "session removed after close");
        assertThat(ProgrammaticEchoEndpoint.CLOSED_EVENTS).contains("1000:bye");

        // 另一条连接：容器 stop → 清理（发送 1001 关闭、会话清空、@OnClose 回调）
        WsClient second = connect("/ws-programmatic/c2");
        assertThat(second.status).startsWith("HTTP/1.1 101");
        second.sendText("alive");
        assertThat(second.readFrame().text()).isEqualTo("text:c2:alive");
        assertThat(server.websocket().openSessions()).hasSize(1);

        server.stop();
        await(() -> server.websocket().openSessions().isEmpty(), "sessions cleaned on container stop");
        assertThat(ProgrammaticEchoEndpoint.CLOSED_EVENTS)
                .anySatisfy(e -> assertThat(e).contains("1001"));
        assertThat(server.getState()).isEqualTo(LifecycleState.STOPPED);
    }

    // ==================================================================
    // 8) TLS（wss）：程序化升级复用 NioChannel/UpgradeConnection 的 TLS 写路径
    // ==================================================================

    @Test
    void programmaticUpgradeWorksOverTls() throws Exception {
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

        Path config = tempDir.resolve("server.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "https", "port": 0, "bind": "127.0.0.1", "protocol": "HTTP/1.1",
                      "tls": { "keyStore": "conf/keystore.p12", "keyStoreType": "PKCS12",
                               "keyStorePassword": "%s",
                               "protocols": ["TLSv1.2", "TLSv1.3"] } }
                  ]
                }
                """.formatted(password), StandardCharsets.UTF_8);

        resetState();
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(config).port(0)
                .webapp(ctx -> ctx.addServlet("prog-ws", ProgrammaticUpgradeServlet.class)
                        .addMapping("/ws-programmatic/*"))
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
            socket.startHandshake();
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String request = "GET /ws-programmatic/tls1 HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + server.port() + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + KEY + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            assertThat(readLine(in)).startsWith("HTTP/1.1 101");
            Map<String, String> headers = readHeaderMap(in);
            assertThat(headers.get("sec-websocket-accept")).isEqualTo(WsUpgradeProtocol.acceptKey(KEY));

            out.write(WsFrameEncoder.encodeMasked(true, 1, "tls".getBytes(StandardCharsets.UTF_8), null));
            out.flush();
            WFrame reply = readServerFrame(in);
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("text:tls1:tls");

            // close 握手在 TLS 上同样正常
            out.write(WsFrameEncoder.encodeMasked(true, 8, closePayload(1000, "bye"), null));
            out.flush();
            WFrame close = readServerFrame(in);
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1000);
        }
        await(() -> server.websocket().openSessions().isEmpty(), "tls session removed after close");
        assertThat(ProgrammaticEchoEndpoint.CLOSED_EVENTS).contains("1000:bye");
    }

    // ==================================================================
    // 9) ServletContainer 属性钩子：已存在与之后新增的 Context 均生效
    // ==================================================================

    @Test
    void servletContainerContextAttributeAppliesToExistingAndLaterContexts() {
        ServletContainer container = new ServletContainer("/one");
        Object marker = new Object();
        container.setContextAttribute(WS_CONTAINER_ATTR, marker);
        assertThat(container.context("/one").servletContext().getAttribute(WS_CONTAINER_ATTR))
                .isSameAs(marker);

        StandardContext later = container.addContext("/two");
        assertThat(later.servletContext().getAttribute(WS_CONTAINER_ATTR)).isSameAs(marker);

        container.setContextAttribute(WS_CONTAINER_ATTR, null);
        assertThat(container.context("/one").servletContext().getAttribute(WS_CONTAINER_ATTR)).isNull();
        assertThat(later.servletContext().getAttribute(WS_CONTAINER_ATTR)).isNull();
    }

    // ==================================================================
    // 额外夹具：request.upgrade() 后再 upgradeHttpToWebSocket
    // ==================================================================

    public static final class DoubleHandlerServlet extends HttpServlet {
        static final AtomicReference<String> WS_ERROR = new AtomicReference<>();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            Object attr = getServletContext().getAttribute(WS_CONTAINER_ATTR);
            if (!(attr instanceof ServerContainer sc)) {
                resp.sendError(500, "ServerContainer attribute missing");
                return;
            }
            req.upgrade(RawEchoHandler.class);
            ServerEndpointConfig config = ServerEndpointConfig.Builder
                    .create(ProgrammaticEchoEndpoint.class, "/prog-mount/{room}")
                    .build();
            try {
                sc.upgradeHttpToWebSocket(req, resp, config, Map.of("room", "x1"));
            } catch (IllegalStateException e) {
                WS_ERROR.set(e.getMessage());
            } catch (Exception e) {
                WS_ERROR.set("unexpected:" + e);
            }
        }
    }

    // ==================================================================
    // 原始 HTTP 客户端（非法握手 / 普通请求）
    // ==================================================================

    private static Map<String, String> readHeaderMap(InputStream in) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
            }
        }
        return headers;
    }

    /** 读取一帧服务端→客户端（未掩码）WebSocket 帧（TLS 等自定义 socket 测试用）。 */
    private static WFrame readServerFrame(InputStream in) throws IOException {
        int b0 = in.read();
        int b1 = in.read();
        if (b0 < 0 || b1 < 0) {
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
        byte[] mask = masked ? in.readNBytes(4) : null;
        byte[] payload = in.readNBytes((int) length);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        return new WFrame(fin, rsv1, opcode, payload);
    }

    private static byte[] closePayload(int code, String reason) {
        byte[] reasonBytes = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[2 + reasonBytes.length];
        payload[0] = (byte) (code >>> 8);
        payload[1] = (byte) code;
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.length);
        return payload;
    }

    static final class RawHttpReply {
        final String statusLine;
        final int status;
        final Map<String, String> headers;
        final byte[] body;

        RawHttpReply(String statusLine, Map<String, String> headers, byte[] body) {
            this.statusLine = statusLine;
            int parsed = -1;
            if (statusLine != null) {
                String[] parts = statusLine.split(" ");
                if (parts.length >= 2) {
                    try {
                        parsed = Integer.parseInt(parts[1]);
                    } catch (NumberFormatException ignored) {
                        // keep -1
                    }
                }
            }
            this.status = parsed;
            this.headers = headers;
            this.body = body;
        }

        String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }

        boolean isSwitchingProtocols() {
            return statusLine != null && statusLine.startsWith("HTTP/1.1 101");
        }
    }

    private RawHttpReply rawHttp(String path, Map<String, String> headers) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("GET ").append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: 127.0.0.1:").append(server.port()).append("\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return readHttpReply(new BufferedInputStream(socket.getInputStream()));
        }
    }

    private static RawHttpReply readHttpReply(InputStream in) throws IOException {
        String statusLine = readLine(in);
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
            }
        }
        byte[] body;
        String contentLength = headers.get("content-length");
        String transferEncoding = headers.get("transfer-encoding");
        if (contentLength != null) {
            body = in.readNBytes(Integer.parseInt(contentLength.trim()));
        } else if (transferEncoding != null
                && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            // R4：flushBuffer()/缓冲写满后的 HTTP/1.1 流式响应使用标准 chunked 定界（无 Content-Length），
            // 客户端夹具需按 chunked 解码后读取到终止块（而不是等连接关闭）。
            body = readChunkedBody(in);
        } else {
            body = in.readAllBytes();
        }
        return new RawHttpReply(statusLine, headers, body);
    }

    /** 读取 chunked 编码的消息体（忽略 chunk 扩展；终止块后停止；不吞 trailers 之外的数据）。 */
    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) {
                break;
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int size;
            try {
                size = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                break;
            }
            if (size == 0) {
                // 终止块：跳过可选 trailer 行，直到空行
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    // ignore trailer fields
                }
                break;
            }
            byte[] chunk = in.readNBytes(size);
            out.write(chunk, 0, chunk.length);
            readLine(in); // chunk 末尾 CRLF
        }
        return out.toByteArray();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            sb.append((char) b);
        }
        return sb.length() == 0 ? null : sb.toString();
    }
}
