package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;

/**
 * 2026-12-26 R6 严格审查回归（r6-http R6-HTTP-08 / H7，Major）：RFC 8441 扩展 CONNECT 握手完成前到达的 DATA
 * 不得归还流级窗口（否则无界缓冲），并设 256 KiB 硬上限；超限（客户端无视流控）→ RST_STREAM(FLOW_CONTROL_ERROR)。
 */
class Http2TunnelPreHandshakeBackpressureTest {

    @TempDir
    Path tempDir;

    public static class SlowServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try {
                Thread.sleep(1_500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("slow");
        }
    }

    @Test
    void preHandshakeTunnelDataIsBoundedAndStreamWindowIsNotReturnedEarly() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"),
                "{\"limits\":{\"maxThreads\":1,\"maxQueueSize\":8}}", StandardCharsets.UTF_8);
        OwcServer server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .websocket(WebSocketHttp2IntegrationTest.H2EchoEndpoint.class)
                .webapp(ctx -> ctx.addServlet("slow", SlowServlet.class).addMapping("/slow"))
                .start();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/slow"); // 占满唯一 worker
            Thread.sleep(300);
            client.sendConnect(3, "websocket", "/h2ws/echo/pre", Map.of("sec-websocket-version", "13"));
            byte[] chunk = new byte[16_384];
            java.util.Arrays.fill(chunk, (byte) 'x');
            for (int i = 0; i < 18; i++) { // 294,912 B > 256 KiB 上限
                client.sendData(3, chunk, false);
            }
            H2TestClient.Response r = client.awaitEnd(3, 6_000);
            assertThat(r).as("stream 3 RST").isNotNull();
            assertThat(r.rstError).as("握手前超限 → RST_STREAM(FLOW_CONTROL_ERROR=0x3)").isEqualTo(0x3);
            assertThat(client.streamWindowUpdates.getOrDefault(3, 0L))
                    .as("H7：握手前不得归还流级窗口（旧实现 18 帧各 +16384）").isZero();

            H2TestClient.Response slow = client.awaitEnd(1, 8_000);
            assertThat(slow).isNotNull();
            assertThat(slow.status).as("占用 worker 的慢请求不受隧道 abort 影响").isEqualTo(200);
            assertThat(slow.bodyText()).isEqualTo("slow");
        } finally {
            server.stop();
        }
    }
}
