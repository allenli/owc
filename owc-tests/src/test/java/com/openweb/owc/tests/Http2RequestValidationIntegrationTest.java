package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * 2026-12-26 R7 审查 R7-HTTP-02：补齐 R6 归档声称存在、但仓库缺失的 h2 请求校验回归测试
 * （{@code Http2RequestValidation*}）。只断言当前 0.8.4 已修复行为：
 *
 * <ul>
 *   <li>h2 请求 Content-Length 非法（{@code abc}、冲突 5+10、CL=5 实发 10、CL=10 实发 5、
 *       END_STREAM + CL&gt;0）→ 流错误 RST_STREAM(PROTOCOL_ERROR=1)；</li>
 *   <li>合法 CL=5 实 5 / 无 CL → 200；</li>
 *   <li>h2 初始请求头 value 含 CR/LF、NUL、首/尾 SP 或 HTAB → RST(1)；合法内部空格/HTAB/obs-text → 200。</li>
 * </ul>
 *
 * <p>每个用例独立新建 {@link H2TestClient}（独立连接），避免 RST/HPACK/流号状态互相污染。</p>
 */
class Http2RequestValidationIntegrationTest {

    private static final int PROTOCOL_ERROR = 0x1;
    private static final long TIMEOUT_MS = 4_000;

    @TempDir
    Path tempDir;

    private OwcServer server;

    /** 回显请求体长度 / 内容 / x-test 头，便于验证合法请求确实到达应用且未丢值。 */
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
            resp.getWriter().write("ok:" + body.length + ":"
                    + new String(body, StandardCharsets.UTF_8) + "|" + req.getHeader("x-test"));
        }
    }

    @BeforeEach
    void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(ctx -> ctx.addServlet("echo", EchoServlet.class).addMapping("/h2/validate"))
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

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private H2TestClient newClient() throws IOException {
        H2TestClient client = new H2TestClient(server.port());
        client.connectPriorKnowledge();
        return client;
    }

    /** 构造带伪头的请求头列表；extra 为 name,value 交替（name 自动小写）。 */
    private static List<Hpack.Header> headers(String method, String... extra) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", method));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", "/h2/validate"));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        for (int i = 0; i + 1 < extra.length; i += 2) {
            hs.add(new Hpack.Header(extra[i].toLowerCase(Locale.ROOT), extra[i + 1]));
        }
        return hs;
    }

    /** 发送一次请求（可带 DATA 帧），返回服务器对该流的最终响应/RST 视图。 */
    private H2TestClient.Response send(int streamId, List<Hpack.Header> hs, boolean endStream,
                                       byte[] data, boolean dataEndStream) throws IOException {
        try (H2TestClient client = newClient()) {
            client.sendHeaders(streamId, hs, endStream);
            if (data != null) {
                client.sendData(streamId, data, dataEndStream);
            }
            H2TestClient.Response r = client.awaitEnd(streamId, TIMEOUT_MS);
            assertThat(r).as("stream %d should get a response or RST_STREAM", streamId).isNotNull();
            return r;
        }
    }

    /** 断言该请求以 RST_STREAM(PROTOCOL_ERROR=1) 结束（而不是 HTTP 响应）。 */
    private void assertRst(int streamId, List<Hpack.Header> hs, boolean endStream,
                           byte[] data, boolean dataEndStream) throws IOException {
        H2TestClient.Response r = send(streamId, hs, endStream, data, dataEndStream);
        assertThat(r.rstError)
                .as("stream %d should be RST_STREAM(PROTOCOL_ERROR); status=%d endStream=%s body=%s",
                        streamId, r.status, r.endStream, r.bodyText())
                .isEqualTo(PROTOCOL_ERROR);
        assertThat(r.status).as("malformed request must not reach application/HTTP response").isEqualTo(-1);
    }

    private void assertOk(int streamId, List<Hpack.Header> hs, boolean endStream,
                          byte[] data, boolean dataEndStream, String expectedBody) throws IOException {
        H2TestClient.Response r = send(streamId, hs, endStream, data, dataEndStream);
        assertThat(r.rstError).as("stream %d should not be reset", streamId).isEqualTo(-1);
        assertThat(r.status).as("stream %d status", streamId).isEqualTo(200);
        assertThat(r.endStream).as("stream %d END_STREAM", streamId).isTrue();
        assertThat(r.bodyText()).as("stream %d body", streamId).isEqualTo(expectedBody);
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    // ------------------------------------------------------------------
    // R7-HTTP-02（1）：h2 请求 Content-Length 校验（RFC 9113 §8.1.1）
    // ------------------------------------------------------------------

    @Test
    void invalidContentLengthIsRstWithProtocolError() throws IOException {
        // 非数字 Content-Length
        assertRst(1, headers("POST", "content-length", "abc"), true, null, false);
        // 冲突 Content-Length：5 + 10（两个独立头字段）
        List<Hpack.Header> conflicting = headers("POST");
        conflicting.add(new Hpack.Header("content-length", "5"));
        conflicting.add(new Hpack.Header("content-length", "10"));
        assertRst(3, conflicting, true, null, false);
        // CL=5 实发 10：DATA 超出声明长度
        assertRst(5, headers("POST", "content-length", "5"), false, ascii("0123456789"), true);
        // CL=10 实发 5：END_STREAM 时 DATA 不足声明长度
        assertRst(7, headers("POST", "content-length", "10"), false, ascii("hello"), true);
        // END_STREAM + CL>0：无请求体却声明了长度
        assertRst(9, headers("POST", "content-length", "5"), true, null, false);
    }

    @Test
    void validContentLengthAndNoContentLengthSucceed() throws IOException {
        // 合法 CL=5 实发 5
        assertOk(1, headers("POST", "content-length", "5"), false, ascii("hello"), true,
                "ok:5:hello|null");
        // 无 CL，DATA END_STREAM 定界（h2 允许）
        assertOk(3, headers("POST"), false, ascii("hello"), true, "ok:5:hello|null");
        // 无 CL、无 body 的 GET
        assertOk(5, headers("GET"), true, null, false, "ok:0:|null");
    }

    // ------------------------------------------------------------------
    // R7-HTTP-02（2）：h2 初始请求头 value 校验（RFC 9113 §8.2.1 / RFC 9110 field-value）
    // ------------------------------------------------------------------

    @Test
    void invalidRequestHeaderValuesAreRstWithProtocolError() throws IOException {
        String[] badValues = {
                "a\r\nb",            // CRLF
                "a\nb",              // 裸 LF
                "a\rb",              // 裸 CR
                "a\u0000b",          // NUL
                " abc",              // 首 SP
                "abc ",              // 尾 SP
                "\tabc",             // 首 HTAB
                "abc\t",             // 尾 HTAB
                "a\u0001b",          // 其他 CTL
                "a\u007fb",          // DEL
        };
        int streamId = 1;
        for (String bad : badValues) {
            List<Hpack.Header> hs = headers("GET", "x-test", bad);
            assertRst(streamId, hs, true, null, false);
            streamId += 2;
        }
        // 伪头 value 同样校验：:authority 首 SP → RST(1)
        List<Hpack.Header> badAuthority = headers("GET");
        for (int i = 0; i < badAuthority.size(); i++) {
            if (":authority".equals(badAuthority.get(i).name())) {
                badAuthority.set(i, new Hpack.Header(":authority", " 127.0.0.1"));
            }
        }
        assertRst(streamId, badAuthority, true, null, false);
    }

    @Test
    void validRequestHeaderValuesWithInternalWhitespaceAndObsTextSucceed() throws IOException {
        // 内部 SP / HTAB / obs-text（0x80-0xFF）合法，且应原样到达 Servlet。
        String[] goodValues = {
                "a b",
                "a  b",
                "a\tb",
                "caf\u00e9",
                "a b\tcaf\u00e9",
                "",
        };
        int streamId = 1;
        for (String good : goodValues) {
            // 回显中的 null 表示 header 不存在；空值 "" 的 getHeader 返回 ""（非 null）。
            String expected = "ok:0:|" + good;
            assertOk(streamId, headers("GET", "x-test", good), true, null, false, expected);
            streamId += 2;
        }
    }
}
