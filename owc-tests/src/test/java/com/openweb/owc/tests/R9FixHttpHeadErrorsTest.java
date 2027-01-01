package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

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
 * 2026-12-26 R9 修复回归：
 *
 * <ul>
 *   <li><b>R9-HTTP-01</b>（R6-HTTP-11 补全）：h1 HEAD 在 request-line 阶段的错误（非法 target/percent 编码、
 *       不支持版本、多余空格、路径越界）同样不得带消息体，但必须保留 {@code Content-Length}；
 *       GET 对照仍带体；正常 HEAD 200 仍无体。</li>
 *   <li><b>R9-HTTP-03</b>（R6-HTTP-20 过严修正）：RFC 3986 §3.2.3 {@code port = *DIGIT}——空端口
 *       （{@code Host: example.com:} / {@code Host: [::1]:}）与带前导零的端口（{@code example.com:000080}
 *       → 80）必须被接受；越界端口仍 400。</li>
 * </ul>
 */
class R9FixHttpHeadErrorsTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    public static class EchoServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok\n");
        }
    }

    /** 回显容器解析出的 serverName / serverPort（验证 Host 端口解析结果）。 */
    public static class HostInfoServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write(req.getServerName() + "|" + req.getServerPort());
        }
    }

    private void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp(ctx -> {
            ctx.addServlet("echo", EchoServlet.class).addMapping("/echo");
            ctx.addServlet("hostinfo", HostInfoServlet.class).addMapping("/hostinfo");
        }).start();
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

    /** 发原始 HTTP/1.1 请求并读到连接关闭（错误响应为 Connection: close）。 */
    private String exchangeRaw(String rawRequest) throws IOException {
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write(rawRequest.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    /** 响应头（含结尾的空行），便于断言 "Header: value\\r\\n"。 */
    private static String headOf(String response) {
        int sep = response.indexOf("\r\n\r\n");
        assertThat(sep).as("response must contain header terminator: [%s]", response).isGreaterThan(0);
        return response.substring(0, sep + 4);
    }

    private static String bodyOf(String response) {
        int sep = response.indexOf("\r\n\r\n");
        assertThat(sep).as("response must contain header terminator: [%s]", response).isGreaterThan(0);
        return response.substring(sep + 4);
    }

    /** 一条 request-line 阶段错误：target+version 文本、状态码、错误体长度/内容。 */
    private record RequestLineError(String targetAndVersion, int status, int contentLength, String body) {
    }

    // ==================================================================
    // R9-HTTP-01：h1 HEAD request-line 阶段错误无体、保留 Content-Length
    // ==================================================================

    @Test
    void headRequestLineErrorsHaveNoBodyButKeepContentLength() throws Exception {
        start();
        List<RequestLineError> cases = List.of(
                new RequestLineError("/a%ZZ HTTP/1.1", 400, 16, "400 Bad Request\n"),
                new RequestLineError("/ HTTP/9.9", 505, 31, "505 HTTP Version Not Supported\n"),
                new RequestLineError("/ HTTP/1.1 extra", 400, 16, "400 Bad Request\n"),
                new RequestLineError("/a/../../b HTTP/1.1", 400, 16, "400 Bad Request\n"));

        for (RequestLineError c : cases) {
            String label = c.targetAndVersion();

            // HEAD：状态码正确、Content-Length 保留、Connection: close，但 socket 读到 0 字节体
            String headResp = exchangeRaw("HEAD " + c.targetAndVersion() + "\r\nHost: x\r\n\r\n");
            String head = headOf(headResp);
            assertThat(head).as("HEAD [%s] status line", label)
                    .startsWith("HTTP/1.1 " + c.status() + " ");
            assertThat(head).as("HEAD [%s] keeps Content-Length", label)
                    .contains("Content-Length: " + c.contentLength() + "\r\n");
            assertThat(head).as("HEAD [%s] closes the connection", label)
                    .contains("Connection: close\r\n");
            assertThat(bodyOf(headResp)).as("HEAD [%s] must not carry a message body (RFC 9110 §9.3.2)", label)
                    .isEmpty();

            // GET 对照：同一 request-line 错误仍带消息体
            String getResp = exchangeRaw("GET " + c.targetAndVersion() + "\r\nHost: x\r\n\r\n");
            String get = headOf(getResp);
            assertThat(get).as("GET [%s] status line", label)
                    .startsWith("HTTP/1.1 " + c.status() + " ");
            assertThat(get).as("GET [%s] keeps Content-Length", label)
                    .contains("Content-Length: " + c.contentLength() + "\r\n");
            assertThat(bodyOf(getResp)).as("GET [%s] control still carries the error body", label)
                    .isEqualTo(c.body());
        }

        // 正常 HEAD 200 仍无体；GET 200 仍有体
        String headOk = exchangeRaw("HEAD /echo HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        assertThat(headOf(headOk)).as("normal HEAD 200").startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(bodyOf(headOk)).as("normal HEAD 200 must not carry a body").isEmpty();
        String getOk = exchangeRaw("GET /echo HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        assertThat(headOf(getOk)).as("normal GET 200").startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(bodyOf(getOk)).as("normal GET 200 body").isEqualTo("ok\n");
    }

    // ==================================================================
    // R9-HTTP-03：Host 空端口 / 前导零端口端到端合法
    // ==================================================================

    @Test
    void hostEmptyPortAndLeadingZeroPortAreAcceptedEndToEnd() throws Exception {
        start();

        // 空端口：RFC 3986 §3.2.3 port = *DIGIT（0 位合法）→ 等价缺省端口。
        String emptyPort = exchangeRaw("GET /hostinfo HTTP/1.1\r\nHost: example.com:\r\nConnection: close\r\n\r\n");
        assertThat(headOf(emptyPort)).as("Host: example.com: → 200").startsWith("HTTP/1.1 200 OK\r\n");
        String[] emptyParts = bodyOf(emptyPort).split("\\|", -1);
        assertThat(emptyParts[0]).as("Host: example.com: serverName").isEqualTo("example.com");
        assertThat(Integer.parseInt(emptyParts[1])).as("Host: example.com: serverPort 回退到 connector 端口或默认 80")
                .isIn(80, server.port());

        String v6Empty = exchangeRaw("GET /hostinfo HTTP/1.1\r\nHost: [::1]:\r\nConnection: close\r\n\r\n");
        assertThat(headOf(v6Empty)).as("Host: [::1]: → 200").startsWith("HTTP/1.1 200 OK\r\n");
        String[] v6EmptyParts = bodyOf(v6Empty).split("\\|", -1);
        assertThat(v6EmptyParts[0]).as("Host: [::1]: serverName").contains("::1");
        assertThat(Integer.parseInt(v6EmptyParts[1])).as("Host: [::1]: serverPort 回退到 connector 端口或默认 80")
                .isIn(80, server.port());

        // 前导零端口：按数值解析为 80（不再因长度 > 5 被拒）。
        String leadingZero = exchangeRaw(
                "GET /hostinfo HTTP/1.1\r\nHost: example.com:000080\r\nConnection: close\r\n\r\n");
        assertThat(headOf(leadingZero)).as("Host: example.com:000080 → 200").startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(bodyOf(leadingZero)).as("Host: example.com:000080 → serverName|serverPort(80)")
                .isEqualTo("example.com|80");

        String longLeadingZero = exchangeRaw(
                "GET /hostinfo HTTP/1.1\r\nHost: example.com:000000000000000000000000000000000080\r\n"
                        + "Connection: close\r\n\r\n");
        assertThat(headOf(longLeadingZero)).as("Host with long leading-zero port → 200")
                .startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(bodyOf(longLeadingZero)).as("long leading-zero port still parses to 80").isEqualTo("example.com|80");

        String v6LeadingZero = exchangeRaw(
                "GET /hostinfo HTTP/1.1\r\nHost: [::1]:000080\r\nConnection: close\r\n\r\n");
        assertThat(headOf(v6LeadingZero)).as("Host: [::1]:000080 → 200").startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(bodyOf(v6LeadingZero)).as("Host: [::1]:000080 → serverPort 80").endsWith("|80");

        // 越界端口仍 400（范围 0–65535 不放松）。
        for (String host : List.of("example.com:99999", "example.com:65536",
                "example.com:0000065536", "[::1]:99999")) {
            String resp = exchangeRaw("GET /hostinfo HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
            assertThat(headOf(resp)).as("invalid out-of-range Host [%s] → 400", host)
                    .startsWith("HTTP/1.1 400 Bad Request\r\n");
        }
    }
}
