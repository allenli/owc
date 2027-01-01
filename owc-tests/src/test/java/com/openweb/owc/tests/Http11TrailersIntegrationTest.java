package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;

/**
 * 2026-12-26 第四轮：HTTP/1.1 chunked trailers 端到端（Servlet 4.0）。
 *
 * <p>覆盖：① chunked 请求的 trailer 字段进入 {@code HttpServletRequest.getTrailerFields()} /
 * {@code isTrailerFieldsReady()}；② {@code HttpServletResponse.setTrailerFields(...)} 在 HTTP/1.1 下以
 * chunked 编码 + 尾部字段发送（有体与空体）；③ 未设置 trailers 时响应仍为原 Content-Length 路径。</p>
 */
class Http11TrailersIntegrationTest {

    @TempDir
    Path tempDir;

    /** 读取请求体 + 请求 trailers，并声明响应 trailers（空体分支：GET ?1）。 */
    public static class TrailerServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            byte[] body = req.getInputStream().readAllBytes();
            boolean ready = req.isTrailerFieldsReady();
            Map<String, String> tf = ready ? req.getTrailerFields() : Map.of();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.setTrailerFields(() -> Map.of("X-Checksum", "deadbeef", "X-Sum", "42"));
            resp.getWriter().write("body=" + new String(body, StandardCharsets.UTF_8)
                    + ";ready=" + ready
                    + ";trace=" + tf.get("x-trace")
                    + ";multi=" + tf.get("x-multi"));
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            if ("1".equals(req.getQueryString())) {
                // 空响应体 + trailers → 0 chunk 后发送 trailer 段
                resp.setTrailerFields(() -> Map.of("X-Empty", "yes"));
                return;
            }
            if ("2".equals(req.getQueryString())) {
                // H4 回归：回显本请求可见的请求 trailers（应始终为空；旧实现会泄漏上一请求的 x-trace）。
                Map<String, String> tf = req.isTrailerFieldsReady() ? req.getTrailerFields() : Map.of();
                resp.getWriter().write("trailers=" + tf);
                return;
            }
            resp.getWriter().write("get-ok");
        }
    }

    private OwcServer start() throws Exception {
        return OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .managementDisabled()
                .webapp(ctx -> ctx.addServlet("tr", TrailerServlet.class).addMapping("/tr"))
                .start();
    }

    @Test
    void requestTrailersExposedAndResponseTrailersSentOverHttp11() throws Exception {
        OwcServer server = start();
        try {
            String request = "POST /tr HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                    + "4\r\nbody\r\n0\r\nX-Trace: abc\r\nX-Multi: a\r\nX-Multi: b\r\n\r\n";
            RawResponse r = exchange(server.port(), request);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.headers.get("transfer-encoding")).containsIgnoringCase("chunked");
            assertThat(r.headers).doesNotContainKey("content-length");
            assertThat(r.body).isEqualTo("body=body;ready=true;trace=abc;multi=a, b");
            assertThat(r.trailers).containsEntry("x-checksum", "deadbeef").containsEntry("x-sum", "42");
        } finally {
            server.stop();
        }
    }

    @Test
    void requestTrailersDoNotLeakAcrossKeepAliveRequests() throws Exception {
        // 2026-12-26 R6 审查 H4（Major）：同一 keep-alive 连接上先 POST chunked（带 X-Trace trailer），
        // 再 GET /tr?2（无 trailers）→ 第二个请求 getTrailerFields() 必须为空（旧实现返回 {x-trace=abc}）。
        OwcServer server = start();
        try {
            String post = "POST /tr HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + "4\r\nbody\r\n0\r\nX-Trace: abc\r\n\r\n";
            String get = "GET /tr?2 HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n";
            String raw = exchangeRaw(server.port(), post + get);
            assertThat(raw).contains("body=body;ready=true;trace=abc;multi=null");
            assertThat(raw).as("H4：第二个 keep-alive 请求不得看到上一请求的 trailers").contains("trailers={}");
            assertThat(raw).doesNotContain("x-trace=");
        } finally {
            server.stop();
        }
    }

    /** 发送原始字节序列并读到 EOF（用于管线化/keep-alive 多请求回归）。 */
    private static String exchangeRaw(int port, String requests) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(requests.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) >= 0) {
                buf.write(chunk, 0, n);
            }
            return buf.toString(StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void emptyBodyResponseWithTrailersUsesChunked() throws Exception {
        OwcServer server = start();
        try {
            RawResponse r = exchange(server.port(), "GET /tr?1 HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n");
            assertThat(r.status).isEqualTo(200);
            assertThat(r.headers.get("transfer-encoding")).containsIgnoringCase("chunked");
            assertThat(r.body).isEmpty();
            assertThat(r.trailers).containsEntry("x-empty", "yes");
        } finally {
            server.stop();
        }
    }

    @Test
    void noTrailersKeepsContentLengthResponse() throws Exception {
        OwcServer server = start();
        try {
            RawResponse r = exchange(server.port(), "GET /tr HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n");
            assertThat(r.status).isEqualTo(200);
            assertThat(r.headers.get("content-length")).isEqualTo("6");
            assertThat(r.headers).doesNotContainKey("transfer-encoding");
            assertThat(r.body).isEqualTo("get-ok");
            assertThat(r.trailers).isEmpty();
        } finally {
            server.stop();
        }
    }

    // ------------------------------------------------------------------ raw HTTP/1.1 client

    private static final class RawResponse {
        int status;
        Map<String, String> headers = new LinkedHashMap<>();
        String body = "";
        Map<String, String> trailers = new LinkedHashMap<>();
    }

    private static RawResponse exchange(int port, String request) throws IOException {
        byte[] all;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) >= 0) {
                buf.write(chunk, 0, n);
            }
            all = buf.toByteArray();
        }
        RawResponse r = new RawResponse();
        int sep = indexOf(all, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        assertThat(sep).as("response header terminator").isGreaterThan(0);
        String head = new String(all, 0, sep, StandardCharsets.ISO_8859_1);
        String[] lines = head.split("\r\n");
        r.status = Integer.parseInt(lines[0].split(" ", 3)[1]);
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) {
                r.headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT),
                        lines[i].substring(c + 1).trim());
            }
        }
        byte[] body = java.util.Arrays.copyOfRange(all, sep + 4, all.length);
        if (r.headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT).contains("chunked")) {
            readChunked(body, r);
        } else {
            r.body = new String(body, StandardCharsets.UTF_8);
        }
        return r;
    }

    private static void readChunked(byte[] body, RawResponse r) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = 0;
        while (pos < body.length) {
            int eol = indexOf(body, "\r\n".getBytes(StandardCharsets.ISO_8859_1), pos);
            assertThat(eol).as("chunk size line").isGreaterThanOrEqualTo(pos);
            String sizeLine = new String(body, pos, eol - pos, StandardCharsets.ISO_8859_1);
            int semi = sizeLine.indexOf(';');
            int size = Integer.parseInt((semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim(), 16);
            pos = eol + 2;
            if (size == 0) {
                // trailer section until blank line
                while (pos < body.length) {
                    int te = indexOf(body, "\r\n".getBytes(StandardCharsets.ISO_8859_1), pos);
                    if (te <= pos) {
                        break;
                    }
                    String line = new String(body, pos, te - pos, StandardCharsets.ISO_8859_1);
                    pos = te + 2;
                    int c = line.indexOf(':');
                    if (c > 0) {
                        r.trailers.merge(line.substring(0, c).trim().toLowerCase(Locale.ROOT),
                                line.substring(c + 1).trim(), (a, b) -> a + ", " + b);
                    }
                }
                break;
            }
            out.write(body, pos, size);
            pos += size + 2;
        }
        r.body = new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int indexOf(byte[] data, byte[] needle) {
        return indexOf(data, needle, 0);
    }

    private static int indexOf(byte[] data, byte[] needle, int from) {
        outer:
        for (int i = from; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
