package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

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
 * 2026-12-26 R8 C2：HTTP/2 协议 Minor 收尾回归（R6-HTTP-10 / 18 / 19）。
 *
 * <ul>
 *   <li><b>R6-HTTP-10</b>：HEADERS(无 END_HEADERS) 未完成头块期间任何非「同流 CONTINUATION」帧 →
 *       GOAWAY(PROTOCOL_ERROR)；合法多帧 CONTINUATION + 完整头块后的 PING / 新请求仍正常。</li>
 *   <li><b>R6-HTTP-18</b>：SETTINGS_INITIAL_WINDOW_SIZE=2^31 或 delta 使 sender 窗口 &gt; 2^31-1 →
 *       GOAWAY(FLOW_CONTROL_ERROR)；合法正/负 delta 调整后连接仍正常。</li>
 *   <li><b>R6-HTTP-19</b>：idle 流上的 RST_STREAM/WINDOW_UPDATE/DATA → 连接错误 PROTOCOL_ERROR；已关闭流
 *       （含跳过流号）的 RST_STREAM/WINDOW_UPDATE 忽略；新流号 ≤ lastStreamId → PROTOCOL_ERROR；
 *       PRIORITY 长度 ≠ 5 → RST_STREAM(FRAME_SIZE_ERROR)、streamId=0 → GOAWAY(PROTOCOL_ERROR)；
 *       WINDOW_UPDATE increment 0 检查保留；合法并发流 / half-closed / trailers 仍 200。</li>
 * </ul>
 */
class R8FixHttp2ProtocolIntegrationTest {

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
            resp.getWriter().write("ok:" + body.length + ":" + new TreeMap<>(req.getTrailerFields()));
        }
    }

    private void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> ctx.addServlet("echo", EchoServlet.class).addMapping("/echo"))
                .start();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (server != null) {
                if (server.getState() == LifecycleState.STARTED) {
                    server.stop();
                }
                if (server.getState() != LifecycleState.DESTROYED) {
                    server.destroy();
                }
            }
        } finally {
            server = null;
        }
    }

    private static List<Hpack.Header> postHeaders(String path, String contentLength) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", "POST"));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        hs.add(new Hpack.Header("content-type", "text/plain"));
        hs.add(new Hpack.Header("content-length", contentLength));
        return hs;
    }

    // ==================================================================
    // R6-HTTP-10：未完成 header block 期间只允许同流 CONTINUATION
    // ==================================================================

    @Test
    void continuationInterleavingWithAnyOtherFrameIsConnectionError() throws Exception {
        start();
        // 未完成 HEADERS（无 END_HEADERS）期间任何非「同流 CONTINUATION」帧 → GOAWAY(PROTOCOL_ERROR=1)（RFC 9113 §6.10）。
        List<String> kinds = List.of("PING", "SETTINGS", "DATA", "RST_STREAM", "WINDOW_UPDATE", "HEADERS",
                "PRIORITY", "CONTINUATION_other_stream", "UNKNOWN_EXTENSION");
        for (String kind : kinds) {
            try (R8Http2Raw raw = new R8Http2Raw(server.port())) {
                byte[] block = raw.requestBlock("GET", "/echo", null);
                int half = Math.max(1, block.length / 2);
                byte[] first = Arrays.copyOfRange(block, 0, half);
                byte[] second = Arrays.copyOfRange(block, half, block.length);
                assertThat(second.length).as("请求头块应可切成两段非空片段").isGreaterThan(0);

                raw.write(R8Http2Raw.HEADERS, R8Http2Raw.FLAG_END_STREAM, 1, first); // 无 END_HEADERS

                switch (kind) {
                    case "PING" -> raw.write(R8Http2Raw.PING, 0, 0, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
                    case "SETTINGS" -> raw.write(R8Http2Raw.SETTINGS, 0, 0, new byte[0]);
                    case "DATA" -> raw.write(R8Http2Raw.DATA, 0, 1,
                            "x".getBytes(StandardCharsets.ISO_8859_1));
                    case "RST_STREAM" -> raw.write(R8Http2Raw.RST_STREAM, 0, 1, new byte[] {0, 0, 0, 8});
                    case "WINDOW_UPDATE" -> raw.write(R8Http2Raw.WINDOW_UPDATE, 0, 1, new byte[] {0, 0, 0, 1});
                    case "HEADERS" -> raw.write(R8Http2Raw.HEADERS,
                            R8Http2Raw.FLAG_END_HEADERS | R8Http2Raw.FLAG_END_STREAM, 3,
                            raw.requestBlock("GET", "/echo", null));
                    case "PRIORITY" -> raw.write(R8Http2Raw.PRIORITY, 0, 1, new byte[] {0, 0, 0, 0, 15});
                    case "CONTINUATION_other_stream" -> raw.write(R8Http2Raw.CONTINUATION,
                            R8Http2Raw.FLAG_END_HEADERS, 3, second);
                    case "UNKNOWN_EXTENSION" -> raw.write(0xfa, 0, 1, new byte[] {0x01});
                    default -> throw new IllegalStateException(kind);
                }
                if (!"CONTINUATION_other_stream".equals(kind)) {
                    raw.write(R8Http2Raw.CONTINUATION, R8Http2Raw.FLAG_END_HEADERS, 1, second);
                }

                R8Http2Raw.Frame goaway = raw.readGoaway(4000);
                assertThat(goaway).as("interleaved %s between HEADERS and CONTINUATION → GOAWAY", kind)
                        .isNotNull();
                assertThat(goaway.errorCode()).as("GOAWAY error for interleaved %s", kind)
                        .isEqualTo(R8Http2Raw.PROTOCOL_ERROR);
            }
        }
    }

    @Test
    void legalContinuationAndNormalPingStillWork() throws Exception {
        start();
        // 合法：HEADERS(无 END_HEADERS) → 同流 CONTINUATION（多帧）→ 200；完整头块后的 PING / 新请求正常。
        try (R8Http2Raw raw = new R8Http2Raw(server.port())) {
            byte[] block = raw.requestBlock("GET", "/echo", null);
            int third = Math.max(1, block.length / 3);
            byte[] p1 = Arrays.copyOfRange(block, 0, third);
            byte[] p2 = Arrays.copyOfRange(block, third, Math.min(2 * third, block.length));
            byte[] p3 = Arrays.copyOfRange(block, Math.min(2 * third, block.length), block.length);
            raw.write(R8Http2Raw.HEADERS, R8Http2Raw.FLAG_END_STREAM, 1, p1);
            raw.write(R8Http2Raw.CONTINUATION, 0, 1, p2);
            raw.write(R8Http2Raw.CONTINUATION, R8Http2Raw.FLAG_END_HEADERS, 1, p3);

            R8Http2Raw.Frame end = raw.readStreamEnd(1, 4000);
            assertThat(end).as("合法 CONTINUATION 应得到 DATA(END_STREAM)").isNotNull();
            assertThat(end.type).isEqualTo(R8Http2Raw.DATA);
            assertThat(new String(end.payload, StandardCharsets.UTF_8)).startsWith("ok:0:");

            // 完整头块之后的普通 PING 仍正常（ACK）
            raw.write(R8Http2Raw.PING, 0, 0, new byte[] {9, 8, 7, 6, 5, 4, 3, 2});
            R8Http2Raw.Frame pong = null;
            for (R8Http2Raw.Frame f : raw.readUntil(
                    x -> x.type == R8Http2Raw.PING && x.streamId == 0, 3000)) {
                if (f.type == R8Http2Raw.PING && f.streamId == 0 && f.has(R8Http2Raw.FLAG_ACK)) {
                    pong = f;
                }
            }
            assertThat(pong).as("完整头块后的普通 PING 应回 ACK").isNotNull();

            // 连接仍可用：新流 3 → 200
            raw.write(R8Http2Raw.HEADERS,
                    R8Http2Raw.FLAG_END_HEADERS | R8Http2Raw.FLAG_END_STREAM, 3,
                    raw.requestBlock("GET", "/echo", null));
            R8Http2Raw.Frame end3 = raw.readStreamEnd(3, 4000);
            assertThat(end3).isNotNull();
            assertThat(end3.type).isEqualTo(R8Http2Raw.DATA);
            assertThat(raw.readGoaway(300)).as("合法 CONTINUATION / PING 不应触发 GOAWAY").isNull();
        }

        // 直连 H2TestClient 的正常 GET + PING 仍正常
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendGet(1, "/echo");
            assertThat(c.await(1).status).isEqualTo(200);
            c.sendPing();
            assertThat(c.awaitPingAck(2000)).as("普通 PING 仍应回 ACK").isTrue();
            c.sendGet(3, "/echo");
            assertThat(c.await(3).status).isEqualTo(200);
        }
    }

    // ==================================================================
    // R6-HTTP-18：SETTINGS_INITIAL_WINDOW_SIZE 变更溢出
    // ==================================================================

    @Test
    void settingsInitialWindowSizeOverflowIsFlowControlError() throws Exception {
        start();
        // 值 > 2^31-1（value=2^31）→ 连接错误 FLOW_CONTROL_ERROR（GOAWAY error=3）
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendSettings(0x4, 0x80000000); // 2147483648 = 2^31
            List<String> g = c.awaitGoaways(4000);
            assertThat(g).as("INITIAL_WINDOW_SIZE=2^31 → GOAWAY(FLOW_CONTROL_ERROR=3)")
                    .anyMatch(s -> s.endsWith("error=3"));
        }
        // delta 使 sender 窗口溢出 > 2^31-1：
        // 初始 65535 + WINDOW_UPDATE(1,1)=65536；SETTINGS 2147483647 → delta=2147418112
        // → 65536 + 2147418112 = 2147483648 > Integer.MAX_VALUE → FLOW_CONTROL_ERROR。
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendHeaders(1, postHeaders("/echo", "5"), false); // 无 END_STREAM：流保持打开（全量缓冲等 body）
            c.sendWindowUpdate(1, 1);
            c.sendSettings(0x4, Integer.MAX_VALUE);
            List<String> g = c.awaitGoaways(4000);
            assertThat(g).as("SETTINGS delta 使 sender 窗口溢出 → GOAWAY(FLOW_CONTROL_ERROR=3)")
                    .anyMatch(s -> s.endsWith("error=3"));
        }
    }

    @Test
    void legalSettingsInitialWindowAdjustmentsStillWork() throws Exception {
        start();
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendSettings(0x4, 100_000); // 合法增大
            c.sendGet(1, "/echo");
            assertThat(c.await(1).status).isEqualTo(200);
            c.sendSettings(0x4, 65_535); // 合法减小（负 delta）
            c.sendGet(3, "/echo");
            assertThat(c.await(3).status).isEqualTo(200);
            c.sendSettings(0x4, 131_072); // 再次增大
            c.sendGet(5, "/echo");
            assertThat(c.await(5).status).isEqualTo(200);
            assertThat(c.goaways()).as("合法 INITIAL_WINDOW_SIZE 调整不应触发 GOAWAY").isEmpty();
        }
    }

    // ==================================================================
    // R6-HTTP-19：idle / closed 流帧状态校验
    // ==================================================================

    @Test
    void idleStreamFramesAreConnectionErrors() throws Exception {
        start();
        // idle 流（尚未 HEADERS 的新流号；偶数流号从未由服务端开启）上的各类帧 → 连接错误 PROTOCOL_ERROR。
        for (String kind : List.of("RST_STREAM", "WINDOW_UPDATE", "DATA", "WINDOW_UPDATE_ZERO", "RST_STREAM_EVEN")) {
            try (R8Http2Raw raw = new R8Http2Raw(server.port())) {
                switch (kind) {
                    case "RST_STREAM" -> raw.write(R8Http2Raw.RST_STREAM, 0, 1, new byte[] {0, 0, 0, 8});
                    case "WINDOW_UPDATE" -> raw.write(R8Http2Raw.WINDOW_UPDATE, 0, 1, new byte[] {0, 0, 0, 10});
                    case "DATA" -> raw.write(R8Http2Raw.DATA, 0, 1,
                            "x".getBytes(StandardCharsets.ISO_8859_1));
                    case "WINDOW_UPDATE_ZERO" -> raw.write(R8Http2Raw.WINDOW_UPDATE, 0, 1, new byte[4]);
                    case "RST_STREAM_EVEN" -> raw.write(R8Http2Raw.RST_STREAM, 0, 2, new byte[] {0, 0, 0, 8});
                    default -> throw new IllegalStateException(kind);
                }
                R8Http2Raw.Frame goaway = raw.readGoaway(4000);
                assertThat(goaway).as("idle-stream %s → GOAWAY(PROTOCOL_ERROR)", kind).isNotNull();
                assertThat(goaway.errorCode()).as("GOAWAY error for idle-stream %s", kind)
                        .isEqualTo(R8Http2Raw.PROTOCOL_ERROR);
            }
        }
    }

    @Test
    void closedStreamRstAndWindowUpdateAreIgnored() throws Exception {
        start();
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendGet(1, "/echo");
            assertThat(c.await(1).status).isEqualTo(200);
            // 已关闭流上的 RST_STREAM / WINDOW_UPDATE：RFC 9113 §5.1/§6.9 要求忽略，不得断连
            c.sendRstStream(1, 8);
            c.sendWindowUpdate(1, 100);
            c.sendGet(3, "/echo");
            H2TestClient.Response r3 = c.await(3);
            assertThat(r3).isNotNull();
            assertThat(r3.status).as("closed-stream RST/WINDOW_UPDATE ignored → new stream 3 200").isEqualTo(200);
            assertThat(c.goaways()).as("closed-stream RST/WINDOW_UPDATE 不应触发 GOAWAY").isEmpty();
        }
        // 跳号流隐式 closed（开流 5 后跳过 3）：流 3 的 RST_STREAM/WINDOW_UPDATE 忽略
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendGet(1, "/echo");
            assertThat(c.await(1).status).isEqualTo(200);
            c.sendGet(5, "/echo");
            assertThat(c.await(5).status).isEqualTo(200);
            c.sendRstStream(3, 8);
            c.sendWindowUpdate(3, 5);
            c.sendGet(7, "/echo");
            assertThat(c.await(7).status).isEqualTo(200);
            assertThat(c.goaways()).isEmpty();
        }
    }

    @Test
    void reusedOrRegressedStreamIdIsConnectionError() throws Exception {
        start();
        // 精确复用已关闭流号 1（≤ lastStreamId）→ PROTOCOL_ERROR
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendGet(1, "/echo");
            assertThat(c.await(1).status).isEqualTo(200);
            c.sendGet(1, "/echo");
            List<String> g = c.awaitGoaways(4000);
            assertThat(g).as("复用已关闭流号 → GOAWAY(PROTOCOL_ERROR=1)")
                    .anyMatch(s -> s.endsWith("error=1"));
        }
        // 回退：开流 5 后使用更低的新流号 3（跳号隐式 closed）→ PROTOCOL_ERROR
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendGet(5, "/echo");
            assertThat(c.await(5).status).isEqualTo(200);
            c.sendGet(3, "/echo");
            List<String> g = c.awaitGoaways(4000);
            assertThat(g).as("流号回退（3 ≤ lastStreamId=5）→ GOAWAY(PROTOCOL_ERROR=1)")
                    .anyMatch(s -> s.endsWith("error=1"));
        }
    }

    @Test
    void priorityFrameValidation() throws Exception {
        start();
        // 合法 PRIORITY（长度 5，idle 流 1）→ 忽略，不影响后续开流
        try (R8Http2Raw raw = new R8Http2Raw(server.port())) {
            raw.write(R8Http2Raw.PRIORITY, 0, 1, new byte[] {0, 0, 0, 0, 15});
            raw.write(R8Http2Raw.HEADERS,
                    R8Http2Raw.FLAG_END_HEADERS | R8Http2Raw.FLAG_END_STREAM, 1,
                    raw.requestBlock("GET", "/echo", null));
            R8Http2Raw.Frame end = raw.readStreamEnd(1, 4000);
            assertThat(end).isNotNull();
            assertThat(end.type).isEqualTo(R8Http2Raw.DATA);
            assertThat(raw.readGoaway(300)).as("合法 PRIORITY 不应触发 GOAWAY").isNull();
        }
        // 长度 ≠ 5 → 流错误 FRAME_SIZE_ERROR（RST_STREAM error=6）；连接仍可用
        try (R8Http2Raw raw = new R8Http2Raw(server.port())) {
            raw.write(R8Http2Raw.PRIORITY, 0, 1, new byte[] {0, 0, 0, 0}); // 4 字节
            R8Http2Raw.Frame end = raw.readStreamEnd(1, 4000);
            assertThat(end).as("PRIORITY len=4 → RST_STREAM(FRAME_SIZE_ERROR=6)").isNotNull();
            assertThat(end.type).isEqualTo(R8Http2Raw.RST_STREAM);
            assertThat(end.streamId).isEqualTo(1);
            assertThat(end.errorCode()).isEqualTo(R8Http2Raw.FRAME_SIZE_ERROR);
            // 连接未被连接级错误关闭：新流 3 → 200
            raw.write(R8Http2Raw.HEADERS,
                    R8Http2Raw.FLAG_END_HEADERS | R8Http2Raw.FLAG_END_STREAM, 3,
                    raw.requestBlock("GET", "/echo", null));
            R8Http2Raw.Frame end3 = raw.readStreamEnd(3, 4000);
            assertThat(end3).isNotNull();
            assertThat(end3.type).isEqualTo(R8Http2Raw.DATA);
        }
        // streamId=0 → 连接错误 PROTOCOL_ERROR
        try (R8Http2Raw raw = new R8Http2Raw(server.port())) {
            raw.write(R8Http2Raw.PRIORITY, 0, 0, new byte[] {0, 0, 0, 0, 15});
            R8Http2Raw.Frame goaway = raw.readGoaway(4000);
            assertThat(goaway).isNotNull();
            assertThat(goaway.errorCode()).isEqualTo(R8Http2Raw.PROTOCOL_ERROR);
        }
    }

    @Test
    void windowUpdateZeroChecksStillHold() throws Exception {
        start();
        // 流级 increment 0（活动流）→ RST_STREAM(PROTOCOL_ERROR=1)，连接仍可用
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendHeaders(1, postHeaders("/echo", "5"), false);
            c.sendWindowUpdate(1, 0);
            H2TestClient.Response r = c.awaitEnd(1, 4000);
            assertThat(r).isNotNull();
            assertThat(r.rstError).as("流级 WINDOW_UPDATE increment 0 → RST_STREAM(PROTOCOL_ERROR)")
                    .isEqualTo(R8Http2Raw.PROTOCOL_ERROR);
            c.sendGet(3, "/echo");
            assertThat(c.await(3).status).isEqualTo(200);
        }
        // 连接级 increment 0 → GOAWAY(PROTOCOL_ERROR)
        try (R8Http2Raw raw = new R8Http2Raw(server.port())) {
            raw.write(R8Http2Raw.WINDOW_UPDATE, 0, 0, new byte[4]);
            R8Http2Raw.Frame goaway = raw.readGoaway(4000);
            assertThat(goaway).isNotNull();
            assertThat(goaway.errorCode()).isEqualTo(R8Http2Raw.PROTOCOL_ERROR);
        }
    }

    @Test
    void legalConcurrentHalfClosedAndTrailersStillWork() throws Exception {
        start();
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            // 并发流 + half-closed(remote)（GET END_STREAM）→ 全 200
            c.sendGet(1, "/echo");
            c.sendGet(3, "/echo");
            c.sendGet(5, "/echo");
            assertThat(c.await(1).status).isEqualTo(200);
            assertThat(c.await(3).status).isEqualTo(200);
            assertThat(c.await(5).status).isEqualTo(200);
            // 请求 trailers（全量缓冲路径）：HEADERS + DATA(无 END_STREAM) + trailing HEADERS(END_STREAM) → 200
            c.sendHeaders(7, postHeaders("/echo", "3"), false);
            c.sendData(7, "abc".getBytes(StandardCharsets.UTF_8), false);
            c.sendTrailers(7, Map.of("x-checksum", "123"), true);
            H2TestClient.Response r7 = c.await(7);
            assertThat(r7).isNotNull();
            assertThat(r7.status).isEqualTo(200);
            assertThat(r7.bodyText()).contains("ok:3").contains("x-checksum=123");
            assertThat(c.goaways()).isEmpty();
        }
    }
}
