package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;

/**
 * Phase 3 验收：畸形报文语料库（真实 Socket → 内置 HTTP 服务）。
 *
 * <p>每条向量断言：响应状态码符合 http11-compliance.md 第 4 节映射；
 * 安全类错误（closeAfter）连接必须被关闭。语料与 scripts/http-diff.py 保持同步。</p>
 */
class HttpMalformedCorpusTest {

    private static OwcServer server;
    private static int port;
    private static Path baseDir;

    @BeforeAll
    static void startServer() throws Exception {
        baseDir = Files.createTempDirectory("owc-corpus-");
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).start();
        port = server.port();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) {
            server.stop();
            server.destroy();
        }
        if (baseDir != null) {
            try (var stream = Files.walk(baseDir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // best-effort
                    }
                });
            }
        }
    }

    record Vector(String name, String raw, int expectedStatus, boolean expectClose) {
    }

    private static List<Vector> corpus() {
        List<Vector> vectors = new ArrayList<>();
        vectors.add(new Vector("valid-get", "GET /ok HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n", 200, true));
        vectors.add(new Vector("missing-host", "GET / HTTP/1.1\r\nUser-Agent: x\r\n\r\n", 400, true));
        vectors.add(new Vector("bad-request-line", "THIS IS NOT HTTP\r\n\r\n", 400, true));
        vectors.add(new Vector("te-cl-conflict", "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", 400, true));
        vectors.add(new Vector("conflicting-cl", "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nContent-Length: 4\r\n\r\nabcd", 400, true));
        vectors.add(new Vector("obs-fold", "GET / HTTP/1.1\r\nHost: h\r\nX-A: a\r\n b\r\n\r\n", 400, true));
        vectors.add(new Vector("bare-lf", "GET / HTTP/1.1\nHost: h\n\n", 400, true));
        vectors.add(new Vector("bad-version", "GET / HTTP/2.0\r\nHost: h\r\n\r\n", 505, true));
        vectors.add(new Vector("unknown-method", "FOOBAR / HTTP/1.1\r\nHost: h\r\n\r\n", 501, true));
        vectors.add(new Vector("uri-too-long", "GET /" + "a".repeat(9000) + " HTTP/1.1\r\nHost: h\r\n\r\n", 414, true));
        vectors.add(new Vector("header-too-large", "GET / HTTP/1.1\r\nHost: h\r\nX-Big: " + "a".repeat(17000) + "\r\n\r\n", 431, true));
        StringBuilder many = new StringBuilder("GET / HTTP/1.1\r\nHost: h\r\n");
        for (int i = 0; i < 110; i++) {
            many.append("X-H").append(i).append(": v\r\n");
        }
        many.append("\r\n");
        vectors.add(new Vector("too-many-headers", many.toString(), 431, true));
        vectors.add(new Vector("content-length-too-large", "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 20000000\r\n\r\n", 413, true));
        vectors.add(new Vector("bad-chunk-size", "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\nZZZ\r\n", 400, true));
        vectors.add(new Vector("unsupported-te", "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: gzip\r\n\r\n", 501, true));
        vectors.add(new Vector("unknown-expect", "POST / HTTP/1.1\r\nHost: h\r\nExpect: something-else\r\nContent-Length: 0\r\n\r\n", 417, true));
        vectors.add(new Vector("path-traversal", "GET /a/../../etc/passwd HTTP/1.1\r\nHost: h\r\n\r\n", 400, true));
        vectors.add(new Vector("encoded-traversal", "GET /%2e%2e/%2e%2e/etc/passwd HTTP/1.1\r\nHost: h\r\n\r\n", 400, true));
        vectors.add(new Vector("encoded-slash", "GET /a%2Fb HTTP/1.1\r\nHost: h\r\n\r\n", 400, true));
        vectors.add(new Vector("null-byte", "GET /a%00b HTTP/1.1\r\nHost: h\r\n\r\n", 400, true));
        vectors.add(new Vector("backslash", "GET /a\\b HTTP/1.1\r\nHost: h\r\n\r\n", 400, true));
        vectors.add(new Vector("duplicate-host", "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n", 400, true));
        vectors.add(new Vector("bad-percent", "GET /a%ZZ HTTP/1.1\r\nHost: h\r\n\r\n", 400, true));
        vectors.add(new Vector("non-numeric-cl", "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: abc\r\n\r\n", 400, true));
        vectors.add(new Vector("empty-request-line", "\r\n\r\n", 400, true));
        return vectors;
    }

    @Test
    void malformedRequestCorpusMatchesPolicy() throws Exception {
        List<String> failures = new ArrayList<>();
        for (Vector v : corpus()) {
            Result result = exchange(v.raw());
            if (result == null) {
                failures.add(v.name() + ": no response (connection closed before status line)");
                continue;
            }
            if (result.status != v.expectedStatus()) {
                failures.add(v.name() + ": expected " + v.expectedStatus() + " but got " + result.status);
            }
            if (v.expectClose() && !result.eof) {
                failures.add(v.name() + ": expected connection close after response");
            }
        }
        assertThat(failures).as("corpus failures").isEmpty();
    }

    // ------------------------------------------------------------------

    private record Result(int status, boolean eof) {
    }

    private static Result exchange(String raw) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(raw.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            String statusLine = readLine(in);
            if (statusLine == null) {
                return null;
            }
            String[] parts = statusLine.split(" ", 3);
            int status = Integer.parseInt(parts[1]);
            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    headers.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
                }
            }
            int len = headers.containsKey("content-length") ? Integer.parseInt(headers.get("content-length")) : 0;
            byte[] buf = new byte[len];
            int read = 0;
            while (read < len) {
                int n = in.read(buf, read, len - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            boolean eof = false;
            try {
                eof = in.read() == -1;
            } catch (SocketTimeoutException timeout) {
                eof = false;
            }
            return new Result(status, eof);
        }
    }

    private static String readLine(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) {
                return buf.size() == 0 ? null : buf.toString(StandardCharsets.ISO_8859_1);
            }
            if (b == '\n') {
                byte[] bytes = buf.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            buf.write(b);
            prev = b;
        }
    }
}
