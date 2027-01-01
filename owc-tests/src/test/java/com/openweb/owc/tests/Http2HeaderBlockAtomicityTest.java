package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;

/**
 * 2026-12-26 R6 严格审查回归（r6-http H3）：HTTP/2 响应头块（HEADERS + CONTINUATION 多帧）必须整块原子发出。
 * 旧实现 sendHeaderBlock 不在连接级锁内 → 并发大响应头可交错（另一流 HEADERS 插在 CONTINUATION 之间）→
 * 客户端 PROTOCOL_ERROR。本测试：8 个并发流各返回 ~60KB 响应头；客户端按序读帧必须全部成功。
 */
class Http2HeaderBlockAtomicityTest {

    @TempDir
    Path tempDir;

    public static class BigHeaderServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        private static final String VALUE = "a".repeat(60_000);

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setHeader("X-Big", VALUE);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok");
        }
    }

    @Test
    void concurrentLargeResponseHeadersAreSentAsAtomicBlocks() throws Exception {
        OwcServer server = OwcServerBuilder.create().baseDir(tempDir).port(0).managementDisabled()
                .webapp(ctx -> ctx.addServlet("big", BigHeaderServlet.class).addMapping("/bigheader"))
                .start();
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            int n = 8;
            for (int i = 0; i < n; i++) {
                client.sendGet(1 + i * 2, "/bigheader");
            }
            for (int i = 0; i < n; i++) {
                int id = 1 + i * 2;
                H2TestClient.Response r = client.awaitEnd(id, 20_000);
                assertThat(r).as("stream %d response", id).isNotNull();
                assertThat(r.rstError).as("stream %d 不应因头块交错被重置", id).isEqualTo(-1);
                assertThat(r.status).isEqualTo(200);
                assertThat(r.bodyText()).isEqualTo("ok");
                assertThat(r.header("x-big")).as("stream %d 完整大响应头", id).hasSize(60_000);
            }
        } finally {
            server.stop();
        }
    }
}
