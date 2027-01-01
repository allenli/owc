package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * HTTP/2 流级限制端到端测试（2026-12-26）：
 * SETTINGS_MAX_HEADER_LIST_SIZE + 431、可配 MAX_CONCURRENT_STREAMS + REFUSED_STREAM、
 * 流级读超时（半开请求流 → RST_STREAM(CANCEL)；慢响应 / 有入站进展的上传不受影响）。
 */
class Http2StreamLimitsIntegrationTest {

    private static final int REFUSED_STREAM = 0x7;
    private static final int CANCEL = 0x8;
    private static final int SETTINGS_MAX_CONCURRENT_STREAMS = 0x3;
    private static final int SETTINGS_MAX_HEADER_LIST_SIZE = 0x6;
    private static final int SETTINGS_ENABLE_CONNECT_PROTOCOL = 0x8;

    @TempDir
    Path tempDir;

    private OwcServer server;

    public static class EchoServlet extends HttpServlet {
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
            byte[] body = req.getInputStream().readAllBytes();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("protocol=" + req.getProtocol() + ";bodyLen=" + body.length
                    + ";body=" + new String(body, StandardCharsets.UTF_8) + ";uri=" + req.getRequestURI());
        }
    }

    public static class SlowServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            long ms = 300;
            String v = req.getParameter("ms");
            if (v != null) {
                try {
                    ms = Long.parseLong(v);
                } catch (NumberFormatException ignored) {
                    // 默认 300ms
                }
            }
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("slow-ok;ms=" + ms);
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

    /** 通过 server.json 配置流级限制（connectors[0].http2.*）与较短的清扫周期。 */
    private void startWithLimits(int maxHeaderListSize, int maxConcurrentStreams, int streamReadTimeoutMs)
            throws Exception {
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, """
                {
                  "connectors": [
                    { "name": "http", "port": 0, "bind": "127.0.0.1",
                      "http2": { "maxHeaderListSize": %d, "maxConcurrentStreams": %d,
                                 "streamReadTimeoutMs": %d } }
                  ],
                  "limits": { "sweepIntervalMs": 40 }
                }
                """.formatted(maxHeaderListSize, maxConcurrentStreams, streamReadTimeoutMs),
                StandardCharsets.UTF_8);
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> {
                    ctx.addServlet("echo", EchoServlet.class).addMapping("/h2/echo");
                    ctx.addServlet("slow", SlowServlet.class).addMapping("/h2/slow");
                })
                .start();
    }

    private static List<Hpack.Header> getRequestHeaders(String path) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", "GET"));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        return hs;
    }

    // ------------------------------------------------------------------
    // SETTINGS 通告 + MAX_HEADER_LIST_SIZE / 431
    // ------------------------------------------------------------------

    @Test
    void serverSettingsAdvertiseConfiguredStreamLimits() throws Exception {
        startWithLimits(1024, 2, 400);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/echo");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(client.serverSetting(SETTINGS_MAX_CONCURRENT_STREAMS)).isEqualTo(2L);
            assertThat(client.serverSetting(SETTINGS_MAX_HEADER_LIST_SIZE)).isEqualTo(1024L);
            // RFC 8441 的 ENABLE_CONNECT_PROTOCOL 仍保留（rfc8441 子代理）
            assertThat(client.serverSetting(SETTINGS_ENABLE_CONNECT_PROTOCOL)).isEqualTo(1L);
        }
    }

    @Test
    void headerListOverLimitGets431AndNormalRequestStillWorks() throws Exception {
        startWithLimits(1024, 128, 0);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // 请求 header list size = Σ(name+value+32)（含伪头）≈ 181 + (7+300+32) = 520 < 1024 → 200
            client.sendGet(1, "/h2/echo", java.util.Map.of("x-under", "u".repeat(300)));
            H2TestClient.Response under = client.await(1);
            assertThat(under.status).isEqualTo(200);
            assertThat(under.bodyText()).contains("bodyLen=0");

            // 单个 2000 字节 header 值 → header list size 远超 1024 → 431（且 HPACK 状态保持一致）
            client.sendGet(3, "/h2/echo", java.util.Map.of("x-big", "a".repeat(2000)));
            H2TestClient.Response over = client.await(3);
            assertThat(over.status).as("请求 header list 超限 → 431").isEqualTo(431);
            assertThat(over.endStream).isTrue();
            assertThat(over.bodyText()).contains("431");

            // 超限拒绝后连接仍可用（HPACK 解码已完整处理，动态表不失步）
            client.sendGet(5, "/h2/echo");
            H2TestClient.Response after = client.await(5);
            assertThat(after.status).isEqualTo(200);
            assertThat(after.bodyText()).contains("protocol=HTTP/2.0");
        }
    }

    // ------------------------------------------------------------------
    // MAX_CONCURRENT_STREAMS 可配 + REFUSED_STREAM
    // ------------------------------------------------------------------

    @Test
    void maxConcurrentStreamsRejectsExcessStreamWithRefusedStream() throws Exception {
        startWithLimits(16384, 2, 0);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/slow?ms=600");
            client.sendGet(3, "/h2/slow?ms=600");
            Thread.sleep(120); // 保证 streams 1/3 已被服务端接受并处于活跃状态
            client.sendGet(5, "/h2/slow?ms=600");
            H2TestClient.Response refused = client.awaitEnd(5, 5_000);
            assertThat(refused).isNotNull();
            assertThat(refused.rstError).as("超过 maxConcurrentStreams=2 的新流 → RST_STREAM(REFUSED_STREAM)")
                    .isEqualTo(REFUSED_STREAM);

            H2TestClient.Response r1 = client.await(1);
            H2TestClient.Response r3 = client.await(3);
            assertThat(r1.status).isEqualTo(200);
            assertThat(r3.status).isEqualTo(200);

            // 流完成后释放名额：后续新流可被接受
            client.sendGet(7, "/h2/echo");
            H2TestClient.Response r7 = client.await(7);
            assertThat(r7.status).isEqualTo(200);
            assertThat(r7.bodyText()).contains("protocol=HTTP/2.0");
        }
    }

    // ------------------------------------------------------------------
    // 流级读超时
    // ------------------------------------------------------------------

    @Test
    void halfOpenStreamWithNoInboundProgressIsResetWithCancel() throws Exception {
        startWithLimits(16384, 128, 400);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // 只发 HEADERS（不带 END_STREAM）、不发任何 DATA → 半开请求流；400ms 无进展 → RST_STREAM(CANCEL)
            client.sendHeaders(1, getRequestHeaders("/h2/echo"), false);
            long t0 = System.nanoTime();
            H2TestClient.Response r = client.awaitEnd(1, 5_000);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(r).isNotNull();
            assertThat(r.rstError).as("半开流无入站进展 → RST_STREAM(CANCEL)").isEqualTo(CANCEL);
            assertThat(elapsedMs).as("应在配置的 streamReadTimeoutMs=400ms 之后被回收").isGreaterThanOrEqualTo(350L);

            // 只结束该流，不关闭连接：后续普通请求仍正常
            client.sendGet(3, "/h2/echo");
            H2TestClient.Response next = client.await(3);
            assertThat(next.status).isEqualTo(200);
            assertThat(next.bodyText()).contains("protocol=HTTP/2.0");
        }
    }

    @Test
    void streamReadTimeoutDoesNotKillSlowResponse() throws Exception {
        startWithLimits(16384, 128, 300);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // 请求头已带 END_STREAM（非半开流）：worker 慢 700ms（> 300ms 阈值）不得被流级读超时误杀
            client.sendGet(1, "/h2/slow?ms=700");
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText()).contains("slow-ok;ms=700");
            assertThat(r.rstError).isEqualTo(-1);
        }
    }

    @Test
    void streamReadTimeoutResetsOnInboundDataProgress() throws Exception {
        startWithLimits(16384, 128, 400);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            List<Hpack.Header> hs = new ArrayList<>();
            hs.add(new Hpack.Header(":method", "POST"));
            hs.add(new Hpack.Header(":scheme", "http"));
            hs.add(new Hpack.Header(":path", "/h2/echo"));
            hs.add(new Hpack.Header(":authority", "127.0.0.1"));
            hs.add(new Hpack.Header("content-length", "6"));
            client.sendHeaders(1, hs, false);
            Thread.sleep(250);
            client.sendData(1, "abc".getBytes(StandardCharsets.UTF_8), false); // 入站进展 → 重置计时
            Thread.sleep(250); // 累计 500ms > 400ms 阈值，但每个 DATA 间隔 250ms < 400ms
            client.sendData(1, "def".getBytes(StandardCharsets.UTF_8), true);
            H2TestClient.Response r = client.await(1);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.bodyText()).contains("bodyLen=6;body=abcdef");
            assertThat(r.rstError).isEqualTo(-1);
        }
    }

    // ------------------------------------------------------------------
    // 压缩头块累计上限（防 CONTINUATION 无限拼接内存放大）
    // ------------------------------------------------------------------

    @Test
    void oversizedCompressedHeaderBlockIsRejectedWithGoawayEnhanceYourCalm() throws Exception {
        startWithLimits(16384, 128, 0); // 压缩头块上限 = max(64 KiB, maxHeaderListSize) = 65536
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            writeRawFrame(out, 4, 0, 0, new byte[0]); // 客户端 SETTINGS（空）
            byte[] chunk = new byte[16_384];
            Arrays.fill(chunk, (byte) 0x00); // 不透明字节：超过压缩块上限前不会进入 HPACK 解码
            writeRawFrame(out, 1, 0, 1, chunk); // HEADERS（END_HEADERS 未置位）
            for (int i = 0; i < 4; i++) {
                writeRawFrame(out, 9, 0, 1, chunk); // CONTINUATION ×4 → 累计 80 KiB > 64 KiB
            }
            out.flush();

            int goawayError = -1;
            while (true) {
                byte[] h = new byte[9];
                in.readFully(h);
                int len = ((h[0] & 0xff) << 16) | ((h[1] & 0xff) << 8) | (h[2] & 0xff);
                int type = h[3] & 0xff;
                byte[] payload = new byte[len];
                in.readFully(payload);
                if (type == 7) { // GOAWAY
                    goawayError = ((payload[4] & 0xff) << 24) | ((payload[5] & 0xff) << 16)
                            | ((payload[6] & 0xff) << 8) | (payload[7] & 0xff);
                    break;
                }
            }
            assertThat(goawayError).as("超大头块累计 > 64 KiB → 连接错误 GOAWAY(ENHANCE_YOUR_CALM=0xb)")
                    .isEqualTo(0xb);
        }
    }

    private static void writeRawFrame(OutputStream out, int type, int flags, int streamId, byte[] payload)
            throws IOException {
        byte[] h = new byte[9];
        h[0] = (byte) ((payload.length >>> 16) & 0xff);
        h[1] = (byte) ((payload.length >>> 8) & 0xff);
        h[2] = (byte) (payload.length & 0xff);
        h[3] = (byte) type;
        h[4] = (byte) flags;
        h[5] = (byte) ((streamId >>> 24) & 0x7f);
        h[6] = (byte) ((streamId >>> 16) & 0xff);
        h[7] = (byte) ((streamId >>> 8) & 0xff);
        h[8] = (byte) (streamId & 0xff);
        out.write(h);
        out.write(payload);
    }
}
