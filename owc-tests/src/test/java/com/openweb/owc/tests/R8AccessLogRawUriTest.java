package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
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
 * R8-CONT-02 补测：S-11 后 {@code getRequestURI()} 返回原始（未解码/未规范化）request-target path，
 * R7-CONT-01 的 AccessLog 入口捕获据此把 {@code %r/%U/%q} 记为原始入口请求（如 {@code /a%20b}、
 * {@code //}、dot-segment 原样、query 原样）；路由/Servlet mapping 仍按解码/规范化后的路径匹配。
 *
 * <p>覆盖：
 * <ul>
 *   <li>{@code /a%20b?x=1%202} → 精确 mapping {@code /a b}：日志含 {@code /a%20b}（非 {@code /a b}），
 *       status/bytes 正确；Servlet 看到 {@code getRequestURI()=/a%20b}、{@code servletPath=/a b}；</li>
 *   <li>{@code /raw//x%20y?q=a%2Fb} → 前缀 mapping {@code /raw/*}：{@code //} 保留在日志中，路由用规范化路径；</li>
 *   <li>{@code /raw/a/../b%20c?z=1} → dot-segment 原样入日志，路由用规范化后的 {@code /raw/b c}；</li>
 *   <li>{@code %q} 保留 query 的原始编码（不重编码/不解码）。</li>
 * </ul>
 */
class R8AccessLogRawUriTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private Path base;

    /** 回显容器当前映射/原始 URI 字段，用于验证「getRequestURI 原始、路由按解码路径」。 */
    public static class RawEchoServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("raw-ok|uri=" + req.getRequestURI()
                    + "|servletPath=" + req.getServletPath()
                    + "|pathInfo=" + req.getPathInfo()
                    + "|query=" + req.getQueryString());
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

    private void start() throws Exception {
        base = tempDir.resolve("base-" + System.nanoTime());
        Files.createDirectories(base.resolve("conf"));
        String pattern = "\"%r\" %>s %b %D %U %q";
        String json = "{ \"accessLog\": { \"enabled\": true, \"pattern\": \""
                + pattern.replace("\\", "\\\\").replace("\"", "\\\"") + "\", \"dir\": \"logs\" } }";
        Path conf = base.resolve("conf").resolve("server.json");
        Files.writeString(conf, json, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).configFile(conf).port(0)
                .webapp(app -> {
                    // Servlet mapping 按解码/规范化后的路径匹配：/a%20b → /a b；/raw//x%20y → /raw/x y。
                    app.addServlet("exact", RawEchoServlet.class).addMapping("/a b");
                    app.addServlet("prefix", RawEchoServlet.class).addMapping("/raw/*");
                })
                .start();
    }

    private record RawResponse(int status, String body, int bodyBytes) {
    }

    /** 用原始 socket 发送精确 request-target（避免客户端库规范化 %20 / // / dot-segment）。 */
    private RawResponse rawGet(String requestTarget) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", server.port()), 5_000);
            socket.setSoTimeout(15_000);
            OutputStream out = socket.getOutputStream();
            String request = "GET " + requestTarget + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + server.port() + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            byte[] raw;
            try (InputStream in = socket.getInputStream()) {
                raw = in.readAllBytes();
            }
            String text = new String(raw, StandardCharsets.ISO_8859_1);
            int sep = text.indexOf("\r\n\r\n");
            assertThat(sep).as("valid HTTP response for " + requestTarget).isGreaterThan(0);
            String head = text.substring(0, sep);
            String[] lines = head.split("\r\n");
            assertThat(lines[0]).startsWith("HTTP/1.1 ");
            int status = Integer.parseInt(lines[0].split(" ")[1]);
            int bodyOffset = sep + 4;
            String body = new String(raw, bodyOffset, raw.length - bodyOffset, StandardCharsets.UTF_8);
            return new RawResponse(status, body, raw.length - bodyOffset);
        }
    }

    private String awaitAccessLogContaining(String needle) throws Exception {
        Path log = base.resolve("logs").resolve("access.log");
        long deadline = System.currentTimeMillis() + 5_000;
        String text = "";
        while (System.currentTimeMillis() < deadline) {
            if (Files.isRegularFile(log)) {
                text = Files.readString(log, StandardCharsets.UTF_8);
                if (text.contains(needle)) {
                    return text;
                }
            }
            Thread.sleep(20);
        }
        return text;
    }

    private static String lineContaining(String text, String needle) {
        return text.lines().filter(l -> l.contains(needle)).findFirst().orElse("");
    }

    /**
     * 解析 pattern {@code "%r" %>s %b %D %U %q} 的行：
     * parts[3]=status, parts[4]=bytes, parts[5]=duration, parts[6]=%U, parts[7]=%q。
     */
    private static void assertLogLine(String text, String rawTarget, String rawUri, String querySuffix,
                                      RawResponse resp) {
        String needle = "\"GET " + rawTarget + " HTTP/1.1\"";
        String line = lineContaining(text, needle);
        assertThat(line).as("access.log 应含原始 request-target 行: %s\n日志:\n%s", needle, text)
                .isNotBlank();
        String[] parts = line.split(" ");
        assertThat(parts.length).as("log line fields: " + line).isGreaterThanOrEqualTo(8);
        assertThat(parts[3]).as("final status").isEqualTo("200");
        assertThat(parts[4]).as("response body bytes").isEqualTo(String.valueOf(resp.bodyBytes()));
        assertThat(Long.parseLong(parts[5])).as("elapsed micros").isGreaterThanOrEqualTo(0L);
        assertThat(parts[6]).as("%U must log the raw encoded URI, not the decoded path").isEqualTo(rawUri);
        assertThat(parts[7]).as("%q must log the raw query string").isEqualTo(querySuffix);
    }

    // ==================================================================
    // 1) /a%20b：精确 mapping 仍按解码后的 /a b 匹配，日志/％U 记 /a%20b
    // ==================================================================
    @Test
    void encodedSpacePathIsLoggedRawWhileRoutingUsesDecodedMapping() throws Exception {
        start();
        RawResponse resp = rawGet("/a%20b?x=1%202");
        assertThat(resp.status()).as("body=" + resp.body()).isEqualTo(200);
        // 路由按解码路径 /a b 命中精确 mapping；公开 API getRequestURI() 为原始编码路径。
        assertThat(resp.body()).contains("|uri=/a%20b|")
                .contains("|servletPath=/a b|")
                .contains("|pathInfo=null|")
                .contains("|query=x=1%202");

        String text = awaitAccessLogContaining("\"GET /a%20b?x=1%202 HTTP/1.1\"");
        assertThat(text).as("access log must contain raw %20 URI, not decoded /a b")
                .contains("\"GET /a%20b?x=1%202 HTTP/1.1\" 200")
                .doesNotContain("\"GET /a b");
        assertLogLine(text, "/a%20b?x=1%202", "/a%20b", "?x=1%202", resp);
    }

    // ==================================================================
    // 2) // 保留在日志中，路由按规范化路径；%q 原始编码
    // ==================================================================
    @Test
    void doubleSlashPathIsLoggedRawWhileRoutingUsesNormalizedPath() throws Exception {
        start();
        RawResponse resp = rawGet("/raw//x%20y?q=a%2Fb");
        assertThat(resp.status()).as("body=" + resp.body()).isEqualTo(200);
        assertThat(resp.body()).contains("|uri=/raw//x%20y|")
                .contains("|servletPath=/raw|")
                .contains("|pathInfo=/x y|")
                .contains("|query=q=a%2Fb");

        String text = awaitAccessLogContaining("\"GET /raw//x%20y?q=a%2Fb HTTP/1.1\"");
        assertThat(text).as("access log must preserve // and %20 in raw URI, and raw %2F query")
                .contains("\"GET /raw//x%20y?q=a%2Fb HTTP/1.1\" 200")
                .doesNotContain("\"GET /raw/x y")
                .doesNotContain("\"GET /raw/x%20y?q=a/b");
        assertLogLine(text, "/raw//x%20y?q=a%2Fb", "/raw//x%20y", "?q=a%2Fb", resp);
    }

    // ==================================================================
    // 3) dot-segment 原样入日志，路由按规范化路径
    // ==================================================================
    @Test
    void dotSegmentPathIsLoggedRawWhileRoutingUsesNormalizedPath() throws Exception {
        start();
        RawResponse resp = rawGet("/raw/a/../b%20c?z=1");
        assertThat(resp.status()).as("body=" + resp.body()).isEqualTo(200);
        assertThat(resp.body()).contains("|uri=/raw/a/../b%20c|")
                .contains("|servletPath=/raw|")
                .contains("|pathInfo=/b c|")
                .contains("|query=z=1");

        String text = awaitAccessLogContaining("\"GET /raw/a/../b%20c?z=1 HTTP/1.1\"");
        assertThat(text).as("access log must preserve dot-segments and %20 in raw URI")
                .contains("\"GET /raw/a/../b%20c?z=1 HTTP/1.1\" 200")
                .doesNotContain("\"GET /raw/b");
        assertLogLine(text, "/raw/a/../b%20c?z=1", "/raw/a/../b%20c", "?z=1", resp);
    }
}
