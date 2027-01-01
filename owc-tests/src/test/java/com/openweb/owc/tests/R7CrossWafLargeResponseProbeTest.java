package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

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
 * R7-CROSS-01 probe (memory amplification of the F3 fix): with {@code waf.response.enabled=true} the h2
 * response is whole-body buffered in ResponseImpl before the connector's 64 MiB cap
 * ({@code owc.http2.maxResponseBodyBytes}) is evaluated at commit. A servlet writing >64 MiB makes the
 * server buffer the entire body (+ a full copy in afterResponse's response.bodyBytes()) before RST.
 * Control (waf.response.enabled=false): streaming path aborts at ~64 MiB while chunks are being sent and
 * frees them, so heap delta stays far smaller.
 */
class R7CrossWafLargeResponseProbeTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    public static class HugeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        static final AtomicLong WRITTEN = new AtomicLong();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            WRITTEN.set(0);
            resp.setContentType("application/octet-stream");
            byte[] chunk = new byte[256 * 1024];
            java.util.Arrays.fill(chunk, (byte) 'x');
            try {
                for (int i = 0; i < 280; i++) { // 280 * 256 KiB = 70 MiB
                    resp.getOutputStream().write(chunk);
                    resp.getOutputStream().flush();
                    WRITTEN.addAndGet(chunk.length);
                }
            } catch (IOException ignored) {
                // connection reset by RST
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
        Files.writeString(cfg, (wafJson == null ? "{}" : "{ \"waf\": " + wafJson + " }"), StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(cfg).port(0)
                .webapp(ctx -> ctx.addServlet("huge", HugeServlet.class).addMapping("/huge"))
                .start();
    }

    private static long usedHeap() {
        Runtime r = Runtime.getRuntime();
        return r.totalMemory() - r.freeMemory();
    }

    private void run(String label, String wafJson) throws Exception {
        start(wafJson);
        System.gc();
        Thread.sleep(200);
        long before = usedHeap();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/huge");
            H2TestClient.Response r = client.awaitEnd(1, 15_000);
            long after = usedHeap();
            System.out.println("[R7-HUGE] " + label + ": rst=" + (r == null ? "null" : r.rstError)
                    + " status=" + (r == null ? -1 : r.status) + " servletWritten=" + HugeServlet.WRITTEN.get()
                    + " heapBefore=" + (before / 1024 / 1024) + "MB heapAfter=" + (after / 1024 / 1024)
                    + "MB delta=" + ((after - before) / 1024 / 1024) + "MB");
            assertThat(r).isNotNull();
            // 70 MiB body > default owc.http2.maxResponseBodyBytes (64 MiB) -> RST_STREAM(INTERNAL_ERROR=2)
            assertThat(r.rstError).isEqualTo(2);
            // R7-CROSS-01 修复：有界缓冲（默认 1MiB）在边界扫描后切回流式，不能先把 70MiB 全量缓冲再 RST。
            // 仅对 WAF 有界缓冲路径断言（控制组 response.enabled=false 依赖 h2 队列/flow-control RST 的到达时机，
            // 写入循环可能在 RST 被应用观察到之前继续写若干 MiB —— 该路径原本就是流式，仅断言 rst=2）。
            if (label.startsWith("response.enabled=true")) {
                assertThat(HugeServlet.WRITTEN.get())
                        .as("WAF bounded buffering must abort/stream long before 70 MiB is buffered")
                        .isLessThan(40L * 1024 * 1024);
            }
        }
    }

    @Test
    void responseEnabledStreamsOversizeBodyWithinBoundedMemory() throws Exception {
        run("response.enabled=true", """
                { "enabled": true, "mode": "block",
                  "response": { "enabled": true, "crs": true, "phishing": true } }
                """);
    }

    @Test
    void responseDisabledStreamsAndAbortsAtLimit() throws Exception {
        run("response.enabled=false", """
                { "enabled": true, "mode": "block" }
                """);
    }
}
