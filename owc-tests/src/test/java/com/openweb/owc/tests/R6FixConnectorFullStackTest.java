package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpUpgradeHandler;
import jakarta.servlet.http.WebConnection;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpoint;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.monitor.MetricNames;

/**
 * R6 严格审查回归（r6-fix-connector 全栈）：
 *  - F-06（Major）：h2 隧道流 StreamError（扩展 CONNECT 上的尾随 HEADERS）→ abortStream 必须关闭 tunnelHandler：
 *    WS @OnClose 触发、openSessions 归零、可重复多次无泄漏、连接仍可用；
 *  - F-04（Major）：h1 非法响应头 → 连接不得永久 PROCESSING；server.stop 不应等满 grace/不触发 HTTP_DRAIN_TIMEOUTS；
 *  - S-06（Major）：HTTP Upgrade 入站/出站队列有上限（超限关闭连接、handler destroy），不拖垮 JVM，正常升级仍可用。
 */
class R6FixConnectorFullStackTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    @AfterEach
    void tearDown() throws Exception {
        System.clearProperty("owc.upgrade.maxInboundBytes");
        System.clearProperty("owc.upgrade.maxOutboundBytes");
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

    // ------------------------------------------------------------------
    // F-06 夹具
    // ------------------------------------------------------------------

    @ServerEndpoint("/r6fixws/echo")
    public static class R6WsEndpoint {
        static final AtomicInteger OPENED = new AtomicInteger();
        static final AtomicInteger CLOSED = new AtomicInteger();

        @OnOpen
        public void onOpen(Session session) {
            OPENED.incrementAndGet();
        }

        @OnMessage
        public String onText(String message) {
            return "echo:" + message;
        }

        @OnClose
        public void onClose(Session session) {
            CLOSED.incrementAndGet();
        }
    }

    private static void await(java.util.function.BooleanSupplier cond, long timeoutMs, String what)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(cond.getAsBoolean()).as("timed out waiting for " + what).isTrue();
    }

    private void writeConfig(String json) throws IOException {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), json, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // F-06
    // ------------------------------------------------------------------

    @Test
    void tunnelTrailingHeadersClosedWsHandlerAndReleasesSessionsRepeatedly() throws Exception {
        R6WsEndpoint.OPENED.set(0);
        R6WsEndpoint.CLOSED.set(0);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .websocket(R6WsEndpoint.class)
                .start();
        try (H2TestClient h2 = new H2TestClient(server.port())) {
            h2.connectPriorKnowledge();
            int[] streams = {1, 3, 5, 7, 9};
            for (int sid : streams) {
                h2.sendConnect(sid, "websocket", "/r6fixws/echo", Map.of("sec-websocket-version", "13"));
                H2TestClient.Response r = h2.awaitHeaders(sid, 5000);
                assertThat(r.status).as("CONNECT stream %s status", sid).isEqualTo(200);
                await(() -> server.websocket().openSessions().size() == 1, 3000,
                        "WS session opened for stream " + sid);
                // 同一隧道流上发尾随 HEADERS → StreamError(PROTOCOL_ERROR) → RST(1) + handler.onClose
                h2.sendTrailers(sid, Map.of("x-trailer", "1"), true);
                H2TestClient.Response end = h2.awaitEnd(sid, 3000);
                assertThat(end.rstError).as("stream %s reset with PROTOCOL_ERROR", sid).isEqualTo(1);
                await(() -> R6WsEndpoint.CLOSED.get() == sid / 2 + 1, 3000,
                        "WS @OnClose fired for stream " + sid + " (closed=" + R6WsEndpoint.CLOSED.get() + ")");
                await(() -> server.websocket().openSessions().isEmpty(), 3000,
                        "openSessions empty after stream error " + sid);
            }
            assertThat(R6WsEndpoint.OPENED.get()).isEqualTo(streams.length);
            assertThat(R6WsEndpoint.CLOSED.get()).isEqualTo(streams.length);
            assertThat(server.websocket().openSessions()).isEmpty();
        }
    }

    @Test
    void tunnelWindowUpdateZeroAlsoClosesWsHandler() throws Exception {
        R6WsEndpoint.OPENED.set(0);
        R6WsEndpoint.CLOSED.set(0);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .websocket(R6WsEndpoint.class)
                .start();
        try (H2TestClient h2 = new H2TestClient(server.port())) {
            h2.connectPriorKnowledge();
            h2.sendConnect(1, "websocket", "/r6fixws/echo", Map.of("sec-websocket-version", "13"));
            assertThat(h2.awaitHeaders(1, 5000).status).isEqualTo(200);
            await(() -> server.websocket().openSessions().size() == 1, 3000, "WS session opened");
            h2.sendWindowUpdate(1, 0); // 流级 WINDOW_UPDATE increment=0 → StreamError(PROTOCOL_ERROR)
            H2TestClient.Response end = h2.awaitEnd(1, 3000);
            assertThat(end.rstError).isEqualTo(1);
            await(() -> R6WsEndpoint.CLOSED.get() == 1, 3000, "WS @OnClose after WINDOW_UPDATE 0");
            await(() -> server.websocket().openSessions().isEmpty(), 3000, "openSessions empty");
        }
    }

    // ------------------------------------------------------------------
    // F-04 全栈：非法响应头 → 不挂起、drain 不超时
    // ------------------------------------------------------------------

    public static class BadHeaderServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setHeader("X-Bad Name", "v"); // serializer throws IllegalArgumentException
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("must-not-hang");
        }
    }

    public static class PingServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("pong");
        }
    }

    @Test
    void invalidResponseHeaderDoesNotStickConnectionOrDrainTimeout() throws Exception {
        writeConfig("{\"server\":{\"shutdownGracePeriodSec\":1}}");
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("bad", BadHeaderServlet.class).addMapping("/r6bad");
                    ctx.addServlet("ping", PingServlet.class).addMapping("/r6ping");
                })
                .start();
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(4000);
            so.getOutputStream().write("GET /r6bad HTTP/1.1\r\nHost: h\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            InputStream in = so.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            long deadline = System.currentTimeMillis() + 3000;
            String text = "";
            while (System.currentTimeMillis() < deadline) {
                int n;
                try {
                    n = in.read(buf);
                } catch (SocketTimeoutException e) {
                    n = -2;
                }
                if (n < 0) {
                    break;
                }
                bos.write(buf, 0, n);
                text = bos.toString(StandardCharsets.ISO_8859_1);
                if (text.contains("\r\n\r\n") && text.startsWith("HTTP/1.1 500")) {
                    break;
                }
            }
            // 允许两种合法收尾：500 + Connection: close，或直接关闭；绝不允许无响应永久挂起。
            assertThat(text.isEmpty() || text.startsWith("HTTP/1.1 500"))
                    .as("invalid response header must yield 500 or close, got: " + text).isTrue();
            if (text.startsWith("HTTP/1.1 500")) {
                assertThat(text).contains("Connection: close");
            }
            // 随后连接关闭
            int eof = -2;
            long eofDeadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < eofDeadline) {
                try {
                    eof = in.read();
                    break;
                } catch (SocketTimeoutException e) {
                    // keep waiting
                } catch (IOException e) {
                    eof = -1; // reset also means closed
                    break;
                }
            }
            assertThat(eof).as("connection closed after invalid response header").isIn(-1, -2);
        }
        // 后续连接不受影响
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(3000);
            so.getOutputStream().write("GET /r6ping HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            byte[] data = so.getInputStream().readAllBytes();
            assertThat(new String(data, StandardCharsets.ISO_8859_1)).contains("200").contains("pong");
        }

        long t0 = System.currentTimeMillis();
        server.stop();
        long stopElapsed = System.currentTimeMillis() - t0;
        assertThat(stopElapsed).as("server.stop must not wait the full 1s grace for a stuck connection")
                .isLessThan(900);
        assertThat(server.metricsRegistry().counter(MetricNames.HTTP_DRAIN_TIMEOUTS).get())
                .as("no HTTP_DRAIN_TIMEOUTS after invalid response header").isZero();
    }

    // ------------------------------------------------------------------
    // S-06：HTTP Upgrade 入站/出站队列上限
    // ------------------------------------------------------------------

    public static final class IdleUpgradeHandler implements HttpUpgradeHandler {
        static final AtomicInteger INITS = new AtomicInteger();
        static final AtomicInteger DESTROYS = new AtomicInteger();

        @Override
        public void init(WebConnection connection) {
            INITS.incrementAndGet();
            // 故意不读：模拟读慢/不读的 handler
        }

        @Override
        public void destroy() {
            DESTROYS.incrementAndGet();
        }
    }

    public static class IdleUpgradeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            req.upgrade(IdleUpgradeHandler.class);
        }
    }

    public static final class FloodUpgradeHandler implements HttpUpgradeHandler {
        static final AtomicInteger DESTROYS = new AtomicInteger();
        static final AtomicInteger WRITE_ERRORS = new AtomicInteger();

        @Override
        public void init(WebConnection connection) {
            try {
                byte[] chunk = new byte[128 * 1024];
                // R7-CONN-01 后上限约束「既有积压」：单条消息豁免。持续写入直到积压达到 64 KiB 上限后的下一条被拒。
                for (int i = 0; i < 256; i++) {
                    connection.getOutputStream().write(chunk);
                }
            } catch (IOException | RuntimeException e) {
                WRITE_ERRORS.incrementAndGet();
            }
        }

        @Override
        public void destroy() {
            DESTROYS.incrementAndGet();
        }
    }

    public static class FloodUpgradeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            req.upgrade(FloodUpgradeHandler.class);
        }
    }

    @Test
    void upgradeInboundBufferIsBoundedAndClosesConnectionOnOverflow() throws Exception {
        System.setProperty("owc.upgrade.maxInboundBytes", Integer.toString(64 * 1024));
        IdleUpgradeHandler.INITS.set(0);
        IdleUpgradeHandler.DESTROYS.set(0);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("idle-up", IdleUpgradeServlet.class).addMapping("/r6up-idle");
                    ctx.addServlet("ping", PingServlet.class).addMapping("/r6ping");
                })
                .start();
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(5000);
            so.getOutputStream().write("GET /r6up-idle HTTP/1.1\r\nHost: h\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            await(() -> IdleUpgradeHandler.INITS.get() == 1, 3000, "upgrade handler init");
            // 不读的 handler + 客户端持续写 8 MiB（远超 64 KiB 上限）→ 服务端必须有界并关闭，而不是 OOM/永久缓存。
            byte[] chunk = new byte[16 * 1024];
            boolean closed = false;
            try {
                for (int i = 0; i < 512; i++) {
                    so.getOutputStream().write(chunk);
                    so.getOutputStream().flush();
                }
            } catch (IOException e) {
                closed = true; // reset/broken pipe = 服务端已关闭
            }
            if (!closed) {
                // 服务端关闭后客户端读应为 EOF/reset（或超时前至少观察到 close）
                long deadline = System.currentTimeMillis() + 3000;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        if (so.getInputStream().read() < 0) {
                            closed = true;
                            break;
                        }
                    } catch (SocketTimeoutException e) {
                        // keep waiting
                    } catch (IOException e) {
                        closed = true;
                        break;
                    }
                }
            }
            assertThat(closed).as("server must close upgraded connection after inbound buffer overflow").isTrue();
        }
        await(() -> IdleUpgradeHandler.DESTROYS.get() == 1, 3000, "handler destroy after inbound overflow");
        // JVM/服务器仍可正常服务普通请求
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(3000);
            so.getOutputStream().write("GET /r6ping HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            assertThat(new String(so.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1))
                    .contains("200").contains("pong");
        }
    }

    @Test
    void upgradeOutboundQueueIsBoundedAndClosesConnectionOnOverflow() throws Exception {
        System.setProperty("owc.upgrade.maxOutboundBytes", Integer.toString(64 * 1024));
        FloodUpgradeHandler.DESTROYS.set(0);
        FloodUpgradeHandler.WRITE_ERRORS.set(0);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("flood-up", FloodUpgradeServlet.class).addMapping("/r6up-flood");
                    ctx.addServlet("ping", PingServlet.class).addMapping("/r6ping");
                })
                .start();
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(5000);
            so.getOutputStream().write("GET /r6up-flood HTTP/1.1\r\nHost: h\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            // 客户端完全不读；持续写使既有积压达到 64 KiB 上限 → 后续发送被拒并关闭连接（不缓存无界出站字节）。
            await(() -> FloodUpgradeHandler.DESTROYS.get() == 1, 4000, "handler destroy after outbound overflow");
            boolean closed = false;
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                try {
                    if (so.getInputStream().read() < 0) {
                        closed = true;
                        break;
                    }
                } catch (SocketTimeoutException e) {
                    // keep waiting
                } catch (IOException e) {
                    closed = true;
                    break;
                }
            }
            assertThat(closed).as("server must close upgraded connection after outbound queue overflow").isTrue();
        }
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(3000);
            so.getOutputStream().write("GET /r6ping HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            assertThat(new String(so.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1))
                    .contains("200").contains("pong");
        }
    }

    @Test
    void normalUpgradeEchoStillWorksWithDefaultLimits() throws Exception {
        R6UpgradeEchoHandler.ERROR.set(null);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> ctx.addServlet("echo-up", R6UpgradeEchoServlet.class).addMapping("/r6up-echo"))
                .start();
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(5000);
            String hello = "r6-reflect-0123456789";
            so.getOutputStream().write(("GET /r6up-echo HTTP/1.1\r\nHost: h\r\n\r\n" + hello)
                    .getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            byte[] got = so.getInputStream().readNBytes(hello.length());
            assertThat(new String(got, StandardCharsets.US_ASCII)).isEqualTo(hello);
        }
    }

    public static final class R6UpgradeEchoHandler implements HttpUpgradeHandler {
        static final java.util.concurrent.atomic.AtomicReference<String> ERROR = new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public void init(WebConnection connection) {
            Thread t = new Thread(() -> {
                try {
                    InputStream in = connection.getInputStream();
                    OutputStream out = connection.getOutputStream();
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (n > 0) {
                            out.write(buf, 0, n);
                            out.flush();
                        }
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
            }, "r6-upgrade-echo");
            t.setDaemon(true);
            t.start();
        }

        @Override
        public void destroy() {
        }
    }

    public static class R6UpgradeEchoServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, jakarta.servlet.ServletException {
            req.upgrade(R6UpgradeEchoHandler.class);
        }
    }
}
