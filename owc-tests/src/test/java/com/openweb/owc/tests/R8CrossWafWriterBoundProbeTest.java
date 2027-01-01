package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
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
 * R8-C1 probe: is the R7-CROSS-01 bounded response buffer actually bounded for the getWriter() path?
 * ResponseImpl.afterBodyWrite() (which triggers flushToConnector(false) / the WAF cap boundary) is only
 * called from writeBody/writeBodyByte (ServletOutputStream path). WriterBodySink.write does NOT call
 * afterBodyWrite -> a servlet writing a large body via getWriter() without explicit flush never hits the
 * cap boundary: it is fully buffered (like 0.8.3) and the 64MiB h2 cap is evaluated only at commit.
 */
class R8CrossWafWriterBoundProbeTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    public static class WriterHugeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        static final AtomicLong WRITTEN = new AtomicLong();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            WRITTEN.set(0);
            resp.setContentType("text/plain;charset=UTF-8");
            char[] chunk = new char[256 * 1024];
            Arrays.fill(chunk, 'w');
            PrintWriter w = resp.getWriter();
            for (int i = 0; i < 160; i++) { // 160 * 256KiB chars = 40 MiB (ascii)
                w.write(chunk);
                WRITTEN.addAndGet(chunk.length * 1L);
            }
            // no explicit flush
        }
    }

    public static class StreamHugeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        static final AtomicLong WRITTEN = new AtomicLong();

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            WRITTEN.set(0);
            resp.setContentType("application/octet-stream");
            byte[] chunk = new byte[256 * 1024];
            Arrays.fill(chunk, (byte) 's');
            try {
                for (int i = 0; i < 160; i++) { // 40 MiB
                    resp.getOutputStream().write(chunk);
                    resp.getOutputStream().flush();
                    WRITTEN.addAndGet(chunk.length);
                }
            } catch (IOException ignored) {
                // connection reset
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

    private void start() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Path cfg = conf.resolve("server.json");
        Files.writeString(cfg, """
                { "waf": { "enabled": true, "mode": "block",
                    "response": { "enabled": true, "crs": true, "phishing": true } } }
                """, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(tempDir).configFile(cfg).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("writerhuge", WriterHugeServlet.class).addMapping("/writerhuge");
                    ctx.addServlet("streamhuge", StreamHugeServlet.class).addMapping("/streamhuge");
                }).start();
    }

    private static long usedHeap() {
        Runtime r = Runtime.getRuntime();
        return r.totalMemory() - r.freeMemory();
    }

    @Test
    void writerPathBypassesCapBoundary() throws Exception {
        start();
        System.gc();
        Thread.sleep(200);
        long beforeW = usedHeap();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/writerhuge");
            H2TestClient.Response rw = client.awaitEnd(1, 15_000);
            long afterW = usedHeap();
            System.out.println("[R8-WBOUND] writer40MiB: status=" + (rw == null ? -1 : rw.status)
                    + " len=" + (rw == null ? -1 : rw.body.size()) + " rst=" + (rw == null ? -1 : rw.rstError)
                    + " end=" + (rw == null ? null : rw.endStream)
                    + " servletWrittenChars=" + WriterHugeServlet.WRITTEN.get()
                    + " heapDelta=" + ((afterW - beforeW) / 1024 / 1024) + "MB");
            // R8-CROSS-02 修复：Writer 路径也走 afterBodyWrite/WAF 有界缓冲 → 不能整包 40MiB 缓冲。
            // 注：PrintWriter 会吞掉底层 IOException，WRITTEN 仍会计到 40MiB；以客户端实际收到的 body 大小 +
            // h2 流控 RST 为准（旧实现 body=40MiB 整包 200；修复后 ~1-3MiB 即被流控上限 RST）。
            assertThat(rw).isNotNull();
            assertThat(rw.rstError).isEqualTo(2);
            assertThat(rw.body.size())
                    .as("Writer 40MiB must be bounded/streamed then RST, not delivered as a fully buffered 40MiB body")
                    .isLessThan(20 * 1024 * 1024);
        }
        System.gc();
        Thread.sleep(200);
        long beforeS = usedHeap();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/streamhuge");
            H2TestClient.Response rs = client.awaitEnd(1, 15_000);
            long afterS = usedHeap();
            System.out.println("[R8-WBOUND] stream40MiB: status=" + (rs == null ? -1 : rs.status)
                    + " len=" + (rs == null ? -1 : rs.body.size()) + " rst=" + (rs == null ? -1 : rs.rstError)
                    + " end=" + (rs == null ? null : rs.endStream)
                    + " servletWrittenBytes=" + StreamHugeServlet.WRITTEN.get()
                    + " heapDelta=" + ((afterS - beforeS) / 1024 / 1024) + "MB");
            assertThat(rs).isNotNull();
            assertThat(rs.rstError).isEqualTo(2);
        }
    }
}
