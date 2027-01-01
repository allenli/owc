package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.LoginConfig;
import com.openweb.owc.container.SecurityConstraint;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WFrame;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WsClient;
import com.openweb.owc.websocket.WsFrameEncoder;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.OnMessage;
import jakarta.websocket.server.ServerEndpoint;

/**
 * R6-B 安全复评（独立）→ R6B-WS-01 方案 A 回归：{@code @ServerEndpoint} 升级与 Servlet 安全约束。
 *
 * <p>背景：RFC 6455 升级由连接器层 {@code WsUpgradeProtocol}（{@code UpgradeProtocol} SPI）在进入容器
 * Servlet 管线<b>之前</b>处理；修复前匿名 {@code @ServerEndpoint("/ws/echo")} 直接 101，绕过
 * {@code /ws/*} 的 {@code <security-constraint>}，偏离 Tomcat 10.1.63（匿名 401 / bob 403 / alice 101）。</p>
 *
 * <p>R6B-WS-01 方案 A（2026-12-27）在端点匹配之后、写 101/200 之前插入容器鉴权门
 * （{@code WsHandshakeAuthorizer} → {@code ContainerAdapter.authorizeUpgrade}）：按目标 Context 的
 * security-constraint 执行身份建立 + URL 约束。本测试覆盖：</p>
 * <ul>
 *   <li>同 Context 下映射在 {@code /ws/plain} 的普通 Servlet 仍受约束：匿名 401，alice 200（对照组）；</li>
 *   <li>H1：{@code /ws/echo} 匿名 → <b>401</b> + {@code WWW-Authenticate: Basic realm="R6B"}；bob(user) →
 *       <b>403</b>；alice(admin) → <b>101</b> 且可完成 echo；</li>
 *   <li>H2 RFC 8441 扩展 CONNECT（{@code :protocol=websocket}）同一门：匿名 → 401 + WWW-Authenticate；
 *       bob → 403；alice → 200 且可完成 echo。</li>
 *   <li>FORM 认证方式：匿名握手 → 302 + {@code Location: .../login.jsp} + {@code Set-Cookie: JSESSIONID=...}
 *       （临时 Response 的 Location / Set-Cookie 经拒绝响应透传）。</li>
 * </ul>
 *
 * <p>夹具：本类内部 {@code HelloServlet}/{@code EchoEndpoint}；仅 loopback + 随机端口。</p>
 */
class R6SecurityWebSocketAuthTest {

    private static final String WS_KEY = "MDEyMzQ1Njc4OWFiY2RlZg==";

    @TempDir
    Path tempDir;

    private OwcServer server;

    public static class HelloServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws java.io.IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("plain\n");
        }
    }

    @ServerEndpoint("/ws/echo")
    public static class EchoEndpoint {
        @OnMessage
        public String onMessage(String message) {
            return "echo:" + message;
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

    private void start() throws Exception {
        Path base = tempDir.resolve("base-ws-sec");
        Files.createDirectories(base.resolve("conf"));
        // alice=admin；bob=普通 user → 通过认证但角色不足（403）。
        Files.writeString(base.resolve("conf").resolve("realm.properties"), "alice=secret,admin\nbob=secret,user\n");
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .webapp("", ctx -> {
                    ctx.addServlet("wsplain", HelloServlet.class).addMapping("/ws/plain");
                    ctx.addServlet("hello", HelloServlet.class).addMapping("/hello");
                })
                .context(ctx -> {
                    // web.xml 等价：/ws/* 需 BASIC + admin 角色
                    ctx.addSecurityConstraint(new SecurityConstraint(List.of("/ws/*"), Set.of(), Set.of(),
                            true, Set.of("admin"), SecurityConstraint.TransportGuarantee.NONE));
                    ctx.setLoginConfig(new LoginConfig("BASIC", "R6B", null, null));
                })
                .websocket(EchoEndpoint.class)
                .start();
    }

    /** FORM 登录配置 + 同一 /ws/* 约束：匿名握手应得 302 登录页（Location）+ 会话 Cookie（Set-Cookie）。 */
    private void startForm() throws Exception {
        Path base = tempDir.resolve("base-ws-form");
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("realm.properties"), "alice=secret,admin\nbob=secret,user\n");
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .webapp("", ctx -> ctx.addServlet("hello", HelloServlet.class).addMapping("/hello"))
                .context(ctx -> {
                    ctx.addSecurityConstraint(new SecurityConstraint(List.of("/ws/*"), Set.of(), Set.of(),
                            true, Set.of("admin"), SecurityConstraint.TransportGuarantee.NONE));
                    ctx.setLoginConfig(new LoginConfig("FORM", "R6F", "/login.jsp", "/error.jsp"));
                })
                .websocket(EchoEndpoint.class)
                .start();
    }

    private static String basic(String userPass) {
        return "Basic " + Base64.getEncoder().encodeToString(userPass.getBytes(StandardCharsets.UTF_8));
    }

    private String httpGet(String path, String... headers) throws Exception {
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(5000);
            StringBuilder req = new StringBuilder("GET ").append(path)
                    .append(" HTTP/1.1\r\nHost: 127.0.0.1:").append(server.port())
                    .append("\r\nConnection: close\r\n");
            for (int i = 0; i + 1 < headers.length; i += 2) {
                req.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
            }
            req.append("\r\n");
            s.getOutputStream().write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            return readHead(s.getInputStream());
        }
    }

    private static String readHead(InputStream in) throws Exception {
        // FLAKY-02 硬化：原始 socket 单次 read 可能只读到部分响应头（TCP 分段/调度）；
        // 循环累计直到 \r\n\r\n（或 EOF/上限），避免偶发返回截断 header 导致误判。
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        String s;
        while (true) {
            int n = in.read(chunk);
            if (n < 0) {
                break;
            }
            buf.write(chunk, 0, n);
            s = new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
            if (s.contains("\r\n\r\n") || buf.size() >= 65536) {
                break;
            }
        }
        if (buf.size() == 0) {
            return "<EOF>";
        }
        s = new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
        int idx = s.indexOf("\r\n\r\n");
        return idx > 0 ? s.substring(0, idx).replace("\r\n", " | ") : s;
    }

    private static String statusLine(String head) {
        int eol = head.indexOf(" | ");
        return eol < 0 ? head : head.substring(0, eol);
    }

    /** 对照：同 Context 普通 Servlet 映射在 /ws/* 下，匿名访问被 BASIC 约束拦截（401）。 */
    @Test
    void servletUnderConstrainedPathRequiresAuthentication() throws Exception {
        start();
        String anon = httpGet("/ws/plain");
        assertThat(statusLine(anon)).as("anonymous GET /ws/plain").contains("401");
        String alice = httpGet("/ws/plain", "Authorization", basic("alice:secret"));
        assertThat(statusLine(alice)).as("admin GET /ws/plain").contains("200");
    }

    /**
     * R6B-WS-01（P1，阻断；Tomcat 10.1.63 对照确认）回归：{@code @ServerEndpoint("/ws/echo")} 位于同一受约束
     * /ws/* 下，握手前必须执行目标 Context 的 security-constraint。
     *
     * <p>Tomcat 10.1.63 同形探针：匿名 → <b>401</b> + {@code WWW-Authenticate: Basic realm="probe"}；
     * bob(user) → <b>403</b>；alice(admin) → <b>101</b>。修复后 OWC 对齐：匿名 401（带挑战头）、bob 403、
     * alice 101 且 echo 正常。</p>
     */
    @Test
    void websocketUpgradeWithoutCredentialsMustBeRejectedBySecurityConstraint() throws Exception {
        start();

        // 匿名：401 + BASIC challenge（不得 101，不得带 Sec-WebSocket-Accept）
        try (WsClient anon = new WsClient(server.port(), "/ws/echo", null)) {
            assertThat(anon.status).as("anonymous WS upgrade status")
                    .contains(" 401");
            assertThat(anon.headers.get("www-authenticate")).as("anonymous WS upgrade challenge header")
                    .isNotNull().contains("Basic").contains("R6B");
            assertThat(anon.headers).as("anonymous WS upgrade must not accept").doesNotContainKey("sec-websocket-accept");
        }

        // 已认证但角色不足（bob=user，约束要求 admin）：403
        try (WsClient bob = new WsClient(server.port(), "/ws/echo",
                Map.of("Authorization", basic("bob:secret")))) {
            assertThat(bob.status).as("bob(user) WS upgrade status").contains(" 403");
            assertThat(bob.headers).as("bob WS upgrade must not accept").doesNotContainKey("sec-websocket-accept");
        }

        // 已认证且角色满足（alice=admin）：101 + 可完成 echo
        try (WsClient alice = new WsClient(server.port(), "/ws/echo",
                Map.of("Authorization", basic("alice:secret")))) {
            assertThat(alice.status).as("alice(admin) WS upgrade status").contains(" 101");
            assertThat(alice.headers.get("sec-websocket-accept")).isNotBlank();
            alice.sendText("ping");
            WFrame echo = alice.readFrame();
            assertThat(echo).as("echo frame after authorized WS upgrade").isNotNull();
            assertThat(echo.opcode).as("echo frame opcode (text)").isEqualTo(1);
            assertThat(echo.text()).isEqualTo("echo:ping");
        }
    }

    /**
     * R6B-WS-01 方案 A H2 断言（RFC 8441 扩展 CONNECT）：H2 预升级路径与 H1 共用同一容器鉴权门。
     * 匿名 → 401 + {@code WWW-Authenticate}；bob → 403；alice → 200 且 echo 正常。
     */
    @Test
    void http2ExtendedConnectUpgradeIsGatedBySecurityConstraint() throws Exception {
        start();
        Map<String, String> anonHeaders = h2HandshakeHeaders(null);
        try (H2TestClient h2 = new H2TestClient(server.port())) {
            h2.connectPriorKnowledge(0x8, 1);
            h2.sendConnect(1, "websocket", "/ws/echo", anonHeaders);
            H2TestClient.Response r = h2.awaitHeaders(1, 8000);
            assertThat(r).as("anonymous H2 WS response").isNotNull();
            assertThat(r.status).as("anonymous H2 WS :status").isEqualTo(401);
            assertThat(r.header("www-authenticate")).as("anonymous H2 WS challenge header")
                    .isNotNull().contains("Basic").contains("R6B");
            assertThat(r.header("sec-websocket-accept")).isNull();
        }
        try (H2TestClient h2 = new H2TestClient(server.port())) {
            h2.connectPriorKnowledge(0x8, 1);
            h2.sendConnect(1, "websocket", "/ws/echo", h2HandshakeHeaders(basic("bob:secret")));
            H2TestClient.Response r = h2.awaitHeaders(1, 8000);
            assertThat(r).as("bob H2 WS response").isNotNull();
            assertThat(r.status).as("bob(user) H2 WS :status").isEqualTo(403);
            assertThat(r.header("sec-websocket-accept")).isNull();
        }
        try (H2TestClient h2 = new H2TestClient(server.port())) {
            h2.connectPriorKnowledge(0x8, 1);
            h2.sendConnect(1, "websocket", "/ws/echo", h2HandshakeHeaders(basic("alice:secret")));
            H2TestClient.Response r = h2.awaitHeaders(1, 8000);
            assertThat(r).as("alice H2 WS response").isNotNull();
            assertThat(r.status).as("alice(admin) H2 WS :status").isEqualTo(200);
            assertThat(r.endStream).as("200 WS handshake must not END_STREAM").isFalse();
            assertThat(r.header("sec-websocket-accept")).isNotBlank();
            // WS 文本帧作为 h2 DATA 发送；服务端 echo 应作为响应 DATA 返回（未协商 permessage-deflate）。
            byte[] masked = WsFrameEncoder.encodeMasked(true, false, 1,
                    "ping".getBytes(StandardCharsets.UTF_8), null);
            h2.sendData(1, masked, false);
            H2TestClient.Response after = h2.awaitBody(1, 2, 8000);
            assertThat(after).as("alice H2 echo response").isNotNull();
            byte[] bytes = after.body.toByteArray();
            int payloadLen = bytes[1] & 0x7f;
            after = h2.awaitBody(1, 2 + payloadLen, 8000);
            bytes = after.body.toByteArray();
            assertThat(bytes[0] & 0xff).as("server WS text frame header").isEqualTo(0x81);
            assertThat(new String(bytes, 2, payloadLen, StandardCharsets.UTF_8))
                    .as("echo payload over H2 WS tunnel").isEqualTo("echo:ping");
        }
    }

    /** H2 扩展 CONNECT 握带头：version + key + 可选 Authorization。 */
    private static Map<String, String> h2HandshakeHeaders(String authorization) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("sec-websocket-version", "13");
        headers.put("sec-websocket-key", WS_KEY);
        if (authorization != null) {
            headers.put("authorization", authorization);
        }
        return headers;
    }

    /**
     * FORM 认证方式的握手拒绝：未认证 → 302 到 form-login-page，并带新建会话的 {@code Set-Cookie}
     * （来自临时 Response 的 Location / Set-Cookie 经拒绝响应透传）；不写 101。
     */
    @Test
    void formLoginChallengeOnWebsocketHandshakeCarriesRedirectAndSessionCookie() throws Exception {
        startForm();
        try (WsClient anon = new WsClient(server.port(), "/ws/echo", null)) {
            assertThat(anon.status).as("anonymous FORM-protected WS upgrade status").contains(" 302");
            assertThat(anon.headers.get("location")).as("FORM login redirect Location")
                    .isNotNull().contains("/login.jsp");
            assertThat(anon.headers.get("set-cookie")).as("FORM saved-request session cookie")
                    .isNotNull().contains("JSESSIONID");
            assertThat(anon.headers).as("FORM-challenged WS upgrade must not accept")
                    .doesNotContainKey("sec-websocket-accept");
        }
    }
}
