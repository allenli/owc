package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * R7-CROSS-01 probe (new issue review of the F3 fix): when {@code waf.response.enabled=true},
 * {@code WafManager.prepareResponse()} disables h2 application streaming for the whole request
 * ({@code ResponseImpl.disableResponseStreamingForWaf()}). Consequences for SSE-like incremental
 * responses on h2:
 *  - events written+flushed by the application never reach the client until the servlet returns;
 *  - the whole body is buffered in ResponseImpl's ByteArrayOutputStream without any explicit cap
 *    (maxResponseBodyBytes is only evaluated at commit, after the servlet returns);
 *  - for an unbounded SSE stream the servlet never returns -> client gets nothing, heap grows.
 * Control: CSP-only (response.enabled=false) keeps streaming and delivers the first chunk promptly.
 */
class R7CrossWafStreamingRegressionTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    /** SSE-like incremental servlet: 64 chunks x 32 KiB, flush after each, 20 ms apart (~1.3s total). */
    public static class SseServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/event-stream;charset=UTF-8");
            byte[] chunk = new byte[32 * 1024];
            java.util.Arrays.fill(chunk, (byte) 'e');
            for (int i = 0; i < 64; i++) {
                resp.getOutputStream().write(chunk);
                resp.getOutputStream().flush();
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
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
            server = null;
        }
    }

    private void start(String wafJson) throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Path cfg = conf.resolve("server.json");
        Files.writeString(cfg, "{ \"waf\": " + wafJson + " }", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(cfg).port(0)
                .webapp(ctx -> ctx.addServlet("sse", SseServlet.class).addMapping("/sse"))
                .start();
    }

    private static long usedHeap() {
        Runtime r = Runtime.getRuntime();
        return r.totalMemory() - r.freeMemory();
    }

    @Test
    void responseEnabledKeepsH2StreamingForSseWithBoundedBuffer() throws Exception {
        start("""
                { "enabled": true, "mode": "block",
                  "response": { "enabled": true, "crs": true, "phishing": true } }
                """);
        long heapBefore = usedHeap();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.currentTimeMillis();
            client.sendGet(1, "/sse");
            H2TestClient.Response early = client.awaitBody(1, 1024, 900);
            long tEarly = System.currentTimeMillis() - t0;
            long heapDuring = usedHeap();
            System.out.println("[R7-CROSS-01] response.enabled: bodyWithin900ms=" + (early != null)
                    + " elapsedMs=" + tEarly + " heapBefore=" + (heapBefore / 1024 / 1024) + "MB heapDuring="
                    + (heapDuring / 1024 / 1024) + "MB delta=" + ((heapDuring - heapBefore) / 1024) + "KB");
            H2TestClient.Response full = client.awaitEnd(1, 10_000);
            long totalMs = System.currentTimeMillis() - t0;
            System.out.println("[R7-CROSS-01] response.enabled: full status=" + full.status + " len=" + full.body.size()
                    + " totalMs=" + totalMs);
            // R7-CROSS-01 修复：WAF 有界缓冲在显式 flush/上限处扫描已缓冲前缀后切回流式 → 首块及时到达。
            assertThat(early).as("waf.response.enabled must keep h2 streaming (bounded buffer + boundary scan)")
                    .isNotNull();
            assertThat(tEarly).as("first SSE chunk should arrive well before the ~1.3s servlet completes")
                    .isLessThan(900L);
            assertThat(full.status).isEqualTo(200);
            assertThat(full.body.size()).isEqualTo(64 * 32 * 1024);
            assertThat(totalMs).isGreaterThan(900);
        }
    }

    @Test
    void detectModeAlsoKeepsH2StreamingForSse() throws Exception {
        start("""
                { "enabled": true, "mode": "detect",
                  "response": { "enabled": true, "crs": true, "phishing": true } }
                """);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.currentTimeMillis();
            client.sendGet(1, "/sse");
            H2TestClient.Response early = client.awaitBody(1, 1024, 900);
            long tEarly = System.currentTimeMillis() - t0;
            H2TestClient.Response full = client.awaitEnd(1, 10_000);
            System.out.println("[R7-CROSS-01] detect SSE: bodyWithin900ms=" + (early != null)
                    + " elapsedMs=" + tEarly + " fullLen=" + (full == null ? -1 : full.body.size()));
            assertThat(early).as("detect mode must keep h2 streaming too").isNotNull();
            assertThat(tEarly).isLessThan(900L);
            assertThat(full).isNotNull();
            assertThat(full.body.size()).isEqualTo(64 * 32 * 1024);
        }
    }

    @Test
    void cspOnlyKeepsH2StreamingForSse() throws Exception {
        start("""
                { "enabled": true, "mode": "block",
                  "response": { "enabled": false, "csp": { "enabled": true, "reportOnly": false,
                      "policy": "default-src 'self'" } } }
                """);
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            long t0 = System.currentTimeMillis();
            client.sendGet(1, "/sse");
            H2TestClient.Response early = client.awaitBody(1, 1024, 900);
            long tEarly = System.currentTimeMillis() - t0;
            System.out.println("[R7-CROSS-01] csp-only: bodyWithin900ms=" + (early != null)
                    + " elapsedMs=" + tEarly + " bytes=" + (early == null ? -1 : early.body.size())
                    + " csp=" + (early == null ? null : early.header("content-security-policy")));
            H2TestClient.Response full = client.awaitEnd(1, 10_000);
            System.out.println("[R7-CROSS-01] csp-only: full status=" + full.status + " len=" + full.body.size());
            assertThat(early).as("CSP-only keeps h2 streaming: first chunk should arrive before servlet ends")
                    .isNotNull();
            assertThat(full.status).isEqualTo(200);
            assertThat(full.body.size()).isEqualTo(64 * 32 * 1024);
        }
    }
}
