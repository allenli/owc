package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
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
import com.openweb.owc.servlet.DefaultServlet;

/**
 * R8-CONN-01（Major）回归：h2 帧必须不受 h1 Upgrade 出站积压上限 {@code owc.upgrade.maxOutboundBytes}
 * （默认 4 MiB）约束。旧实现 h2 所有 DATA/HEADERS 帧经共享 {@code enqueueUpgraded} → 大窗口客户端
 * （INITIAL_WINDOW_SIZE 8 MiB + 连接 WINDOW_UPDATE 8 MiB、高速读取）下载 8 MiB h2 静态文件时，一次 flush
 * 入队的 DATA 帧把积压推到 4 MiB 上限 → 后续帧被拒 → 连接关闭/EOF 截断。
 *
 * <p>覆盖：默认配置 8 MiB 文件 + 8 MiB 窗口 → 200 完整 8388608/endStream；16 MiB 文件 + 16 MiB 窗口完成；
 * 把 {@code owc.upgrade.maxOutboundBytes} 调到 64 KiB 仍不影响 h2 大文件（证明与 h1 Upgrade 解耦）；
 * 8 MiB 非文件响应体（动态 Servlet）大窗口下同样完整。</p>
 */
class R8FixConnectorH2LargeFileTest {

    private static final int MIB = 1024 * 1024;

    @TempDir
    Path tempDir;

    private OwcServer server;

    @AfterEach
    void tearDown() throws Exception {
        System.clearProperty("owc.upgrade.maxOutboundBytes");
        System.clearProperty("owc.http2.maxOutboundQueueBytes");
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                try {
                    server.stop();
                } catch (Throwable ignored) {
                    // best effort
                }
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                try {
                    server.destroy();
                } catch (Throwable ignored) {
                    // best effort
                }
            }
            server = null;
        }
    }

    /** 8 MiB 动态响应（非文件体）：h2 整包响应经 sendResponse → flushStreamLocked 分块入队。 */
    public static class BigResponseServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            int size = 8 * MIB;
            resp.setContentType("application/octet-stream");
            resp.setContentLengthLong(size);
            OutputStream os = resp.getOutputStream();
            byte[] chunk = new byte[64 * 1024];
            int off = 0;
            while (off < size) {
                int n = Math.min(chunk.length, size - off);
                for (int i = 0; i < n; i++) {
                    chunk[i] = (byte) (((off + i) * 31 + 7) & 0xFF);
                }
                os.write(chunk, 0, n);
                off += n;
            }
        }
    }

    private static void writePatternFile(Path f, int size) throws IOException {
        Files.createDirectories(f.getParent());
        byte[] chunk = new byte[64 * 1024];
        try (OutputStream out = Files.newOutputStream(f)) {
            int off = 0;
            while (off < size) {
                int n = Math.min(chunk.length, size - off);
                for (int i = 0; i < n; i++) {
                    chunk[i] = (byte) (((off + i) * 31 + 7) & 0xFF);
                }
                out.write(chunk, 0, n);
                off += n;
            }
        }
    }

    private void start(int bigFileSize) throws Exception {
        Path docroot = tempDir.resolve("docroot");
        writePatternFile(docroot.resolve("big.bin"), bigFileSize);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("static", new DefaultServlet(docroot)).addMapping("/*");
                    ctx.addServlet("bigresp", BigResponseServlet.class).addMapping("/bigresp");
                })
                .start();
    }

    /** 大窗口 h2c GET：INITIAL_WINDOW_SIZE=window + 连接 WINDOW_UPDATE=window，客户端持续高速读取。 */
    private H2TestClient.Response h2GetWithWindow(int window, String path, long timeoutMs) throws Exception {
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge(0x4, window); // SETTINGS_INITIAL_WINDOW_SIZE
            client.sendWindowUpdate(0, window);       // 连接级窗口
            client.sendGet(1, path);
            H2TestClient.Response r = client.awaitEnd(1, timeoutMs);
            assertThat(client.goaways()).as("no GOAWAY for legitimate large h2 response").isEmpty();
            return r;
        }
    }

    @Test
    void h2EightMiBFileWithEightMiBWindowDeliveredUnderDefaultUpgradeLimit() throws Exception {
        System.clearProperty("owc.upgrade.maxOutboundBytes"); // 默认 4 MiB h1 Upgrade 上限
        start(8 * MIB);
        H2TestClient.Response r = h2GetWithWindow(8 * MIB, "/big.bin", 25_000);
        assertThat(r.status).isEqualTo(200);
        assertThat(r.body.size()).as("8 MiB h2 file body must be complete (no EOF truncation)").isEqualTo(8 * MIB);
        assertThat(r.rstError).isEqualTo(-1);
        assertThat(r.endStream).isTrue();
        byte[] body = r.body.toByteArray();
        for (int i = 0; i < body.length; i += 4096) {
            assertThat(body[i]).as("pattern byte at " + i).isEqualTo((byte) ((i * 31 + 7) & 0xFF));
        }
    }

    @Test
    void h2SixteenMiBFileWithSixteenMiBWindowDelivered() throws Exception {
        System.clearProperty("owc.upgrade.maxOutboundBytes");
        start(16 * MIB);
        H2TestClient.Response r = h2GetWithWindow(16 * MIB, "/big.bin", 40_000);
        assertThat(r.status).isEqualTo(200);
        assertThat(r.body.size()).isEqualTo(16 * MIB);
        assertThat(r.rstError).isEqualTo(-1);
        assertThat(r.endStream).isTrue();
    }

    @Test
    void smallUpgradeLimitDoesNotRestrictH2Frames() throws Exception {
        // h1 Upgrade 上限压到 64 KiB：h2 帧必须不受影响（专用 enqueueH2Frame 路径）。
        System.setProperty("owc.upgrade.maxOutboundBytes", Integer.toString(64 * 1024));
        start(8 * MIB);
        H2TestClient.Response r = h2GetWithWindow(8 * MIB, "/big.bin", 25_000);
        assertThat(r.status).isEqualTo(200);
        assertThat(r.body.size()).as("h2 must ignore owc.upgrade.maxOutboundBytes")
                .isEqualTo(8 * MIB);
        assertThat(r.rstError).isEqualTo(-1);
        assertThat(r.endStream).isTrue();
    }

    @Test
    void h2LargeDynamicResponseWithLargeWindowDelivered() throws Exception {
        System.clearProperty("owc.upgrade.maxOutboundBytes");
        start(MIB);
        H2TestClient.Response r = h2GetWithWindow(8 * MIB, "/bigresp", 25_000);
        assertThat(r.status).isEqualTo(200);
        assertThat(r.body.size()).as("8 MiB dynamic h2 response must be complete with 8 MiB window")
                .isEqualTo(8 * MIB);
        assertThat(r.rstError).isEqualTo(-1);
        assertThat(r.endStream).isTrue();
    }
}
