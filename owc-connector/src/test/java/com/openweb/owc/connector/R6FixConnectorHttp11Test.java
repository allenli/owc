package com.openweb.owc.connector;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.openweb.owc.core.scheduler.DefaultScheduler;
import com.openweb.owc.core.scheduler.Scheduler;
import com.openweb.owc.http.HttpStatus;

/**
 * R6 严格审查回归（r6-fix-connector）：
 *  - F-02（Major）：h1 空闲 keep-alive 超时必须使用 {@code keepAliveTimeoutMs}（不再误用 connectionTimeoutMs；
 *    connectionTimeoutMs=0 时也必须回收）；
 *  - F-04（Major）：h1 非法响应头/尾（或非法 Server 配置）导致响应序列化失败时，连接不得永久停在 PROCESSING：
 *    应回 500 + close（若已无法安全写则直接 close），释放 in-flight、连接槽位，后续连接仍可用。
 */
class R6FixConnectorHttp11Test {

    private static Http11Connector start(Scheduler s, RequestAdapter adapter, ConnectorConfig.Builder b) throws Exception {
        ConnectorConfig cfg = b.bindHost("127.0.0.1").port(0).build();
        Http11Connector c = new Http11Connector(cfg, s);
        c.setAdapter(adapter);
        c.init();
        c.start();
        return c;
    }

    private static void shutdown(Http11Connector c, Scheduler s) throws Exception {
        try {
            if (c != null) {
                if (c.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                    c.stop();
                }
                c.destroy();
            }
        } finally {
            if (s != null) {
                s.shutdown();
            }
        }
    }

    private static RequestAdapter echo() {
        return (req, resp) -> {
            resp.message().status(HttpStatus.OK);
            resp.message().headers().set("Content-Type", "text/plain; charset=utf-8");
            resp.output().write(("echo:" + req.message().method() + ":" + req.message().path()).getBytes(StandardCharsets.UTF_8));
        };
    }

    /** 读取一个 Content-Length 响应；EOF 在响应前到达 → 返回 null。 */
    private static String readResponse(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (true) {
            int n = in.read(buf);
            if (n < 0) {
                return bos.size() == 0 ? null : bos.toString(StandardCharsets.ISO_8859_1);
            }
            bos.write(buf, 0, n);
            String cur = bos.toString(StandardCharsets.ISO_8859_1);
            int idx = cur.indexOf("\r\n\r\n");
            if (idx >= 0) {
                int cl = 0;
                for (String line : cur.substring(0, idx).split("\r\n")) {
                    if (line.toLowerCase().startsWith("content-length:")) {
                        cl = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                    }
                }
                if (bos.size() - (idx + 4) >= cl) {
                    return cur;
                }
            }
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

    // ------------------------------------------------------------------
    // F-02
    // ------------------------------------------------------------------

    @Test
    void idleKeepAliveConnectionClosesByKeepAliveTimeoutNotConnectionTimeout() throws Exception {
        Scheduler s = new DefaultScheduler(1);
        Http11Connector c = start(s, echo(), ConnectorConfig.builder()
                .keepAliveTimeoutMs(300).connectionTimeoutMs(4000).sweepIntervalMs(50));
        try (Socket so = new Socket("127.0.0.1", c.port())) {
            so.setSoTimeout(8000);
            so.getOutputStream().write("GET /x HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            InputStream in = so.getInputStream();
            String resp = readResponse(in);
            assertThat(resp).startsWith("HTTP/1.1 200");
            long t0 = System.currentTimeMillis();
            int eof = in.read(); // blocks until the server closes the idle keep-alive connection
            long elapsed = System.currentTimeMillis() - t0;
            assertThat(eof).isEqualTo(-1);
            assertThat(elapsed).as("idle keep-alive should close after keepAliveTimeoutMs=300, not connectionTimeoutMs=4000")
                    .isLessThan(1500).isGreaterThanOrEqualTo(150);
        } finally {
            shutdown(c, s);
        }
    }

    @Test
    void idleKeepAliveConnectionClosesWhenConnectionTimeoutDisabled() throws Exception {
        Scheduler s = new DefaultScheduler(1);
        Http11Connector c = start(s, echo(), ConnectorConfig.builder()
                .keepAliveTimeoutMs(300).connectionTimeoutMs(0).sweepIntervalMs(50));
        try (Socket so = new Socket("127.0.0.1", c.port())) {
            so.setSoTimeout(3000);
            so.getOutputStream().write("GET /x HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            assertThat(readResponse(so.getInputStream())).startsWith("HTTP/1.1 200");
            await(() -> c.endpoint().connectionCount() == 0, 2500,
                    "idle keep-alive closed with connectionTimeoutMs=0 (keepAliveTimeoutMs=300)");
            assertThat(c.endpoint().inFlight()).isZero();
        } finally {
            shutdown(c, s);
        }
    }

    @Test
    void newConnectionStillUsesConnectionTimeoutForFirstRequest() throws Exception {
        Scheduler s = new DefaultScheduler(1);
        Http11Connector c = start(s, echo(), ConnectorConfig.builder()
                .connectionTimeoutMs(400).keepAliveTimeoutMs(5000).headerTimeoutMs(5000).sweepIntervalMs(50));
        try (Socket so = new Socket("127.0.0.1", c.port())) {
            so.setSoTimeout(4000);
            long t0 = System.currentTimeMillis();
            int b = so.getInputStream().read(); // no bytes sent: first-request timeout (connectionTimeoutMs=400)
            long elapsed = System.currentTimeMillis() - t0;
            assertThat(b).isEqualTo(-1);
            assertThat(elapsed).as("new connection first-packet timeout should use connectionTimeoutMs=400")
                    .isLessThan(1800);
        } finally {
            shutdown(c, s);
        }
    }

    @Test
    void normalKeepAliveConnectionStillServesMultipleRequests() throws Exception {
        Scheduler s = new DefaultScheduler(1);
        Http11Connector c = start(s, echo(), ConnectorConfig.builder()
                .keepAliveTimeoutMs(3000).connectionTimeoutMs(4000).sweepIntervalMs(50));
        try (Socket so = new Socket("127.0.0.1", c.port())) {
            so.setSoTimeout(3000);
            OutputStream out = so.getOutputStream();
            InputStream in = so.getInputStream();
            for (int i = 0; i < 2; i++) {
                out.write(("GET /r" + i + " HTTP/1.1\r\nHost: h\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                String resp = readResponse(in);
                assertThat(resp).as("request " + i).startsWith("HTTP/1.1 200").contains("echo:GET:/r" + i);
            }
            assertThat(c.endpoint().inFlight()).isZero();
        } finally {
            shutdown(c, s);
        }
    }

    // ------------------------------------------------------------------
    // F-04
    // ------------------------------------------------------------------

    @Test
    void invalidResponseHeaderSends500AndReleasesConnectionAndInFlight() throws Exception {
        Scheduler s = new DefaultScheduler(1);
        AtomicInteger calls = new AtomicInteger();
        RequestAdapter adapter = (req, resp) -> {
            calls.incrementAndGet();
            if ("/bad".equals(req.message().path())) {
                resp.message().status(HttpStatus.OK);
                resp.message().headers().set("Bad Header", "v"); // serializer throws IllegalArgumentException
                resp.output().write("hi".getBytes(StandardCharsets.UTF_8));
            } else {
                resp.message().status(HttpStatus.OK);
                resp.message().headers().set("Content-Type", "text/plain");
                resp.output().write("ok".getBytes(StandardCharsets.UTF_8));
            }
        };
        Http11Connector c = start(s, adapter, ConnectorConfig.builder()
                .connectionTimeoutMs(300).headerTimeoutMs(300).keepAliveTimeoutMs(300).writeTimeoutMs(300)
                .sweepIntervalMs(50).maxConnections(2));
        try {
            try (Socket so = new Socket("127.0.0.1", c.port())) {
                so.setSoTimeout(3000);
                so.getOutputStream().write("GET /bad HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                so.getOutputStream().flush();
                String resp = readResponse(so.getInputStream());
                assertThat(resp).as("invalid response header must yield a minimal 500, not hang")
                        .startsWith("HTTP/1.1 500").contains("Connection: close");
                assertThat(so.getInputStream().read()).as("connection closed after 500").isEqualTo(-1);
            }
            await(() -> c.endpoint().inFlight() == 0 && c.endpoint().connectionCount() == 0, 2000,
                    "inFlight and connection slot released after invalid response header");
            assertThat(c.endpoint().activeConnections()).isZero();

            // 后续连接不受影响
            try (Socket so = new Socket("127.0.0.1", c.port())) {
                so.setSoTimeout(3000);
                so.getOutputStream().write("GET /ok HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
                so.getOutputStream().flush();
                String resp = readResponse(so.getInputStream());
                assertThat(resp).startsWith("HTTP/1.1 200").endsWith("ok");
            }
            await(() -> c.endpoint().inFlight() == 0, 2000, "inFlight zero after subsequent request");
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            shutdown(c, s);
        }
    }

    @Test
    void invalidResponseTrailerSends500OrClosesWithoutLeakingInFlight() throws Exception {
        Scheduler s = new DefaultScheduler(1);
        RequestAdapter adapter = (req, resp) -> {
            resp.message().status(HttpStatus.OK);
            resp.message().headers().set("Content-Type", "text/plain");
            resp.setTrailerFields(() -> Map.of("bad", "a\r\nb")); // illegal trailer value -> IAE
            resp.output().write("trailer".getBytes(StandardCharsets.UTF_8));
        };
        Http11Connector c = start(s, adapter, ConnectorConfig.builder()
                .connectionTimeoutMs(300).headerTimeoutMs(300).keepAliveTimeoutMs(300).writeTimeoutMs(300)
                .sweepIntervalMs(50).maxConnections(2));
        try (Socket so = new Socket("127.0.0.1", c.port())) {
            so.setSoTimeout(3000);
            so.getOutputStream().write("GET /t HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            String resp = readResponse(so.getInputStream());
            assertThat(resp).as("invalid trailer must not leave the connection hanging")
                    .startsWith("HTTP/1.1 500").contains("Connection: close");
            await(() -> c.endpoint().inFlight() == 0 && c.endpoint().connectionCount() == 0, 2000,
                    "inFlight/connection released after invalid response trailer");
        } finally {
            shutdown(c, s);
        }
    }

    @Test
    void invalidServerHeaderClosesConnectionAndReleasesInFlight() throws Exception {
        Scheduler s = new DefaultScheduler(1);
        // 非法 Server 配置：正常响应与 500 兜底都无法序列化 → 必须直接关闭连接（不得永久 PROCESSING）。
        Http11Connector c = start(s, echo(), ConnectorConfig.builder()
                .serverHeader("Bad\r\nInjected: 1")
                .connectionTimeoutMs(300).headerTimeoutMs(300).keepAliveTimeoutMs(300).writeTimeoutMs(300)
                .sweepIntervalMs(50).maxConnections(2));
        try (Socket so = new Socket("127.0.0.1", c.port())) {
            so.setSoTimeout(3000);
            so.getOutputStream().write("GET /x HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            so.getOutputStream().flush();
            long t0 = System.currentTimeMillis();
            int b;
            try {
                b = so.getInputStream().read();
            } catch (SocketTimeoutException e) {
                b = -2;
            }
            long elapsed = System.currentTimeMillis() - t0;
            assertThat(b).as("connection must be closed when no response (incl. 500 fallback) can be serialized")
                    .isEqualTo(-1);
            assertThat(elapsed).isLessThan(2000);
            await(() -> c.endpoint().inFlight() == 0 && c.endpoint().connectionCount() == 0, 2000,
                    "inFlight/connection released after invalid Server header");
        } finally {
            shutdown(c, s);
        }
    }
}
