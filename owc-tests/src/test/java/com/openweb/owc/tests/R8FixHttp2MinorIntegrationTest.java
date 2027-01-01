package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * 2026-12-26 R8 C2：HTTP/2 &amp; h1 协议 Minor 收尾回归（R6-HTTP-11 / 12 / 13 / 20）。
 *
 * <ul>
 *   <li><b>R6-HTTP-11</b>：HEAD 错误响应不得带消息体——h1（HEAD + 畸形头 → 400、保留 Content-Length、无体；
 *       GET 错误仍带体）；h2（HEAD 错误路径只发 HEADERS(END_STREAM)，无 DATA；GET 错误仍带 DATA 体）。</li>
 *   <li><b>R6-HTTP-12</b>：maxRequestBodySize=0 语义统一（h1 与 h2 均对任何正 body → 413；无体请求仍 200）。</li>
 *   <li><b>R6-HTTP-13</b>：h2c Upgrade 多个 / 非法 HTTP2-Settings → 400（在 101 之前拒绝，不切协议）；
 *       合法单个仍 101 并完成 HTTP/2 升级；h2c prior knowledge 不受影响。</li>
 *   <li><b>R6-HTTP-20</b>：h1 Host 语法（a:b / :80 / [::1]junk / 空 host → 400；合法 hostname/IPv4/
 *       [::1]/host:port 仍 200）；h1 响应头 name 必须 RFC token（非 token → F-04 的 500+close）。</li>
 * </ul>
 */
class R8FixHttp2MinorIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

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
            resp.getWriter().write("ok:" + body.length + ":" + new TreeMap<>(req.getTrailerFields()));
        }
    }

    /** 应用设置含非 token 字符（括号）的响应头 name → h1 写回器应抛 IAE → F-04 500+close。 */
    public static class BadHeaderServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setHeader("X-Bad(Name", "v");
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("must-not-send\n");
        }
    }

    public static class GoodTokenHeaderServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setHeader("X-Good_1", "v");
            resp.getWriter().write("ok\n");
        }
    }

    private void start() throws Exception {
        startWithConfig(null);
    }

    private void startWithConfig(String json) throws Exception {
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir).port(0);
        if (json != null) {
            Path conf = tempDir.resolve("conf");
            Files.createDirectories(conf);
            Path file = conf.resolve("server.json");
            Files.writeString(file, json, StandardCharsets.UTF_8);
            builder = builder.configFile(file);
        }
        server = builder.webapp(ctx -> {
            ctx.addServlet("echo", EchoServlet.class).addMapping("/echo");
            ctx.addServlet("badheader", BadHeaderServlet.class).addMapping("/badheader");
            ctx.addServlet("goodheader", GoodTokenHeaderServlet.class).addMapping("/goodheader");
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

    private static byte[] iso(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** 发原始 HTTP/1.1 请求并读到连接关闭（EOF）；用于 Connection: close 或错误响应关闭路径。 */
    private String sendHttp11Raw(String rawRequest) throws IOException {
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write(iso(rawRequest));
            out.flush();
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    /** 读 HTTP/1.1 响应头（直到空行；逐字节读，不在 socket 流上额外缓冲）。 */
    private static String readHttp11Head(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        int b;
        while (state < 4 && (b = in.read()) >= 0) {
            buf.write(b);
            if ((state % 2 == 0 && b == '\r') || (state % 2 == 1 && b == '\n')) {
                state++;
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        return buf.toString(StandardCharsets.ISO_8859_1);
    }

    /** 构造 HTTP2-Settings 头值：base64url（无 padding）编码 SETTINGS payload（id/value 对）。 */
    private static String settingsHeader(long... idValuePairs) {
        byte[] payload = new byte[idValuePairs.length / 2 * 6];
        int p = 0;
        for (int i = 0; i < idValuePairs.length; i += 2) {
            int id = (int) idValuePairs[i];
            long value = idValuePairs[i + 1];
            payload[p++] = (byte) ((id >>> 8) & 0xff);
            payload[p++] = (byte) (id & 0xff);
            payload[p++] = (byte) ((value >>> 24) & 0xff);
            payload[p++] = (byte) ((value >>> 16) & 0xff);
            payload[p++] = (byte) ((value >>> 8) & 0xff);
            payload[p++] = (byte) (value & 0xff);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload);
    }

    private static List<Hpack.Header> headers(String method, String path, String... extra) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", method));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        for (int i = 0; i + 1 < extra.length; i += 2) {
            hs.add(new Hpack.Header(extra[i].toLowerCase(Locale.ROOT), extra[i + 1]));
        }
        return hs;
    }

    // ==================================================================
    // R6-HTTP-11：HEAD 错误响应不得带体
    // ==================================================================

    @Test
    void h1HeadErrorResponseHasNoBodyButKeepsContentLength() throws Exception {
        start();
        // HEAD + 畸形头 → 400：保留 Content-Length: 16，不发消息体
        String head = sendHttp11Raw("HEAD /echo HTTP/1.1\r\nHost: x\r\nBad Header\r\n\r\n");
        assertThat(head).startsWith("HTTP/1.1 400 Bad Request\r\n");
        assertThat(head).contains("Content-Length: 16\r\n");
        assertThat(head).contains("Connection: close\r\n");
        int sep = head.indexOf("\r\n\r\n");
        assertThat(sep).isGreaterThan(0);
        assertThat(head.substring(sep + 4)).as("h1 HEAD 错误响应不得带消息体").isEmpty();

        // GET 对照：同样 400 仍带 16 字节消息体
        String get = sendHttp11Raw("GET /echo HTTP/1.1\r\nHost: x\r\nBad Header\r\n\r\n");
        assertThat(get).startsWith("HTTP/1.1 400 Bad Request\r\n");
        assertThat(get).contains("Content-Length: 16\r\n");
        assertThat(get).endsWith("\r\n\r\n400 Bad Request\n");
    }

    @Test
    void h2HeadErrorResponseHasNoDataBody() throws Exception {
        start();
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();

            // HEAD + 非法 :path（normalizePath 失败）→ 400 错误响应：只 HEADERS(END_STREAM)+CL，无 DATA
            c.sendHeaders(1, headers("HEAD", "/a%ZZ"), true);
            H2TestClient.Response head = c.awaitEnd(1, 4000);
            assertThat(head).isNotNull();
            assertThat(head.status).isEqualTo(400);
            assertThat(head.endStream).isTrue();
            assertThat(head.dataFrames).as("h2 HEAD 错误响应不得发 DATA").isZero();
            assertThat(head.body.size()).isZero();
            assertThat(head.header("content-length")).isEqualTo("16");

            // GET 对照：同样 400 仍带 16 字节 DATA 体
            c.sendHeaders(3, headers("GET", "/a%ZZ"), true);
            H2TestClient.Response get = c.awaitEnd(3, 4000);
            assertThat(get.status).isEqualTo(400);
            assertThat(get.dataFrames).isGreaterThan(0);
            assertThat(get.bodyText()).isEqualTo("400 Bad Request\n");

            // 同连接后续正常 HEAD /echo → 200，无 DATA 体（HEAD 正常响应既有行为）
            c.sendHeaders(5, headers("HEAD", "/echo"), true);
            H2TestClient.Response ok = c.awaitEnd(5, 4000);
            assertThat(ok.status).isEqualTo(200);
            assertThat(ok.endStream).isTrue();
            assertThat(ok.dataFrames).isZero();
            assertThat(ok.header("content-length")).isNotNull();

            // HEAD + header list 超限 → 431 错误响应同样只 HEADERS(END_STREAM)，无 DATA
            List<Hpack.Header> huge = headers("HEAD", "/echo");
            for (int i = 0; i < 400; i++) {
                huge.add(new Hpack.Header("x-pad-" + i, "v"));
            }
            c.sendHeaders(7, huge, true);
            H2TestClient.Response tooLarge = c.awaitEnd(7, 4000);
            assertThat(tooLarge).isNotNull();
            assertThat(tooLarge.status).as("HEAD + header list 超限 → 431").isEqualTo(431);
            assertThat(tooLarge.dataFrames).as("h2 HEAD 431 错误响应不得发 DATA").isZero();
            assertThat(tooLarge.body.size()).isZero();
            String expected = "431 Request Header Fields Too Large\n";
            assertThat(tooLarge.header("content-length")).isEqualTo(Integer.toString(expected.length()));

            // 连接仍可用
            c.sendGet(9, "/echo");
            assertThat(c.await(9).status).isEqualTo(200);
        }
    }

    // ==================================================================
    // R6-HTTP-12：maxRequestBodySize=0 语义统一（h1 与 h2 均禁止任何正 body → 413）
    // ==================================================================

    @Test
    void maxRequestBodySizeZeroIsRejectedConsistentlyOnH1AndH2() throws Exception {
        startWithConfig("""
                {
                  "connectors": [ { "name": "http", "port": 0, "bind": "127.0.0.1" } ],
                  "limits": { "maxRequestBodySize": 0 }
                }
                """);

        // h1：任何正 Content-Length → 413
        String h1 = sendHttp11Raw("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 10\r\n"
                + "Connection: close\r\n\r\n0123456789");
        assertThat(h1).startsWith("HTTP/1.1 413 Payload Too Large\r\n");

        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();

            // h2：32 KiB DATA → 413（旧实现 limit>0 把 0 当不限 → 200）
            c.sendHeaders(1, headers("POST", "/echo", "content-type", "text/plain",
                    "content-length", "32768"), false);
            c.sendData(1, new byte[16384], false);
            c.sendData(1, new byte[16384], true);
            H2TestClient.Response r = c.awaitEnd(1, 4000);
            assertThat(r).isNotNull();
            assertThat(r.status).as("maxRequestBodySize=0 → h2 超限 413（与 h1 一致）").isEqualTo(413);

            // 无 body 请求不受影响：GET 200
            c.sendGet(3, "/echo");
            assertThat(c.await(3).status).isEqualTo(200);
            // 空 body POST（CL=0 + END_STREAM）→ 200
            c.sendHeaders(5, headers("POST", "/echo", "content-type", "text/plain",
                    "content-length", "0"), true);
            H2TestClient.Response empty = c.await(5);
            assertThat(empty).isNotNull();
            assertThat(empty.status).as("maxRequestBodySize=0 允许空 body 请求").isEqualTo(200);
        }
    }

    // ==================================================================
    // R6-HTTP-13：h2c Upgrade settings 校验必须在 101 之前；多个 HTTP2-Settings → 400
    // ==================================================================

    private String h2cRequest(String settingsHeaders) throws IOException {
        return sendHttp11Raw("GET /echo HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\n" + settingsHeaders + "\r\n");
    }

    @Test
    void h2cUpgradeRejectsMultipleOrInvalidHttp2SettingsBefore101() throws Exception {
        start();
        String valid = settingsHeader(0x4, 65535);

        // 1) 多个 HTTP2-Settings → 400（RFC 7540 §3.2.1 MUST NOT upgrade）
        String dup = h2cRequest("HTTP2-Settings: " + valid + "\r\nHTTP2-Settings: " + valid + "\r\n");
        assertThat(dup).as("duplicate HTTP2-Settings → 400").startsWith("HTTP/1.1 400 Bad Request\r\n");
        assertThat(dup).doesNotContain("101 Switching Protocols");
        assertThat(dup).endsWith("\r\n\r\n400 Bad Request\n");

        // 2) base64url 解码失败 → 400（不是 101 + GOAWAY）
        String badB64 = h2cRequest("HTTP2-Settings: !!!not-base64!!!\r\n");
        assertThat(badB64).as("bad base64url → 400").startsWith("HTTP/1.1 400 Bad Request\r\n");
        assertThat(badB64).doesNotContain("101 Switching Protocols");
        assertThat(badB64).endsWith("\r\n\r\n400 Bad Request\n");

        // 3) SETTINGS 值非法（INITIAL_WINDOW_SIZE=2^31 > 2^31-1）→ 400，且在 101 之前拒绝
        String badValue = h2cRequest("HTTP2-Settings: " + settingsHeader(0x4, 0x80000000L) + "\r\n");
        assertThat(badValue).as("invalid SETTINGS value → 400").startsWith("HTTP/1.1 400 Bad Request\r\n");
        assertThat(badValue).doesNotContain("101 Switching Protocols");
        assertThat(badValue).endsWith("\r\n\r\n400 Bad Request\n");

        // 4) SETTINGS payload 长度非 6 的倍数（5 字节）→ 400
        String badLen = h2cRequest("HTTP2-Settings: " + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(new byte[] {0, 4, 0, 0, 0}) + "\r\n");
        assertThat(badLen).as("SETTINGS payload length % 6 != 0 → 400")
                .startsWith("HTTP/1.1 400 Bad Request\r\n");
        assertThat(badLen).doesNotContain("101 Switching Protocols");
        assertThat(badLen).endsWith("\r\n\r\n400 Bad Request\n");

        // 拒绝后服务器仍正常：h2c prior knowledge 不受影响
        try (H2TestClient c = new H2TestClient(server.port())) {
            c.connectPriorKnowledge();
            c.sendGet(1, "/echo");
            assertThat(c.await(1).status).isEqualTo(200);
        }
    }

    @Test
    void h2cUpgradeWithSingleValidSettingsStillSwitchesToHttp2() throws Exception {
        start();
        String settings = settingsHeader(0x4, 65535); // 合法 INITIAL_WINDOW_SIZE（保持默认窗口）
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(iso("GET /echo HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\n"
                    + "HTTP2-Settings: " + settings + "\r\n\r\n"));
            out.flush();
            String head = readHttp11Head(socket.getInputStream());
            assertThat(head).as("合法单个 HTTP2-Settings → 101 Switching Protocols")
                    .startsWith("HTTP/1.1 101 Switching Protocols\r\n");
            assertThat(head).contains("Upgrade: h2c");

            R8Http2Raw raw = new R8Http2Raw(socket, false);
            raw.sendPreface();
            // 服务端 SETTINGS + 原请求（stream 1）响应；解码 HEADERS 确认 :status=200
            Hpack.Decoder decoder = new Hpack.Decoder();
            Integer status = null;
            boolean endStream = false;
            StringBuilder body = new StringBuilder();
            for (R8Http2Raw.Frame f : raw.readUntil(
                    x -> x.type == R8Http2Raw.DATA && x.streamId == 1
                            && x.has(R8Http2Raw.FLAG_END_STREAM), 5000)) {
                if (f.type == R8Http2Raw.HEADERS && f.streamId == 1) {
                    for (Hpack.Header h : decoder.decode(f.payload)) {
                        if (":status".equals(h.name())) {
                            status = Integer.parseInt(h.value());
                        }
                    }
                } else if (f.type == R8Http2Raw.DATA && f.streamId == 1) {
                    body.append(new String(f.payload, StandardCharsets.UTF_8));
                    if (f.has(R8Http2Raw.FLAG_END_STREAM)) {
                        endStream = true;
                    }
                }
            }
            assertThat(status).as("合法单个 HTTP2-Settings → 101 → stream 1 响应 200").isEqualTo(200);
            assertThat(endStream).isTrue();
            assertThat(body.toString()).startsWith("ok:0:");
            assertThat(raw.readGoaway(300)).as("合法 h2c Upgrade 不应触发 GOAWAY").isNull();
        }
    }

    // ==================================================================
    // R6-HTTP-20：h1 Host 语法；h1 响应头 name 必须 RFC token
    // ==================================================================

    @Test
    void h1HostSyntaxRejectsMalformedAndAcceptsValid() throws Exception {
        start();
        // 非法 Host → 400（a:b / :80 / [::1]junk / 空 host / 非数字或越界端口）
        for (String host : List.of("a:b", ":80", "[::1]junk", "", "example.com:abc", "example.com:65536")) {
            String resp = sendHttp11Raw("GET /echo HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
            assertThat(resp).as("invalid Host [%s] → 400", host).startsWith("HTTP/1.1 400 Bad Request\r\n");
        }
        // 合法 Host → 200
        for (String host : List.of("example.com", "127.0.0.1", "[::1]", "example.com:8080", "[::1]:8080")) {
            String resp = sendHttp11Raw("GET /echo HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
            assertThat(resp).as("valid Host [%s] → 200", host).startsWith("HTTP/1.1 200 OK\r\n");
        }
    }

    @Test
    void h1NonTokenResponseHeaderNameTakes500AndClosePath() throws Exception {
        start();
        // 应用设置非法响应头 name（含括号）→ h1 writer 抛 IAE → F-04 500 + Connection: close
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write(iso("GET /badheader HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"));
            out.flush();
            String resp = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertThat(resp).as("非 token 响应头 name → 500+close").startsWith(
                    "HTTP/1.1 500 Internal Server Error\r\n");
            assertThat(resp).contains("Connection: close\r\n");
            assertThat(resp).doesNotContain("X-Bad(Name");
        }
        // 合法 token（含下划线）→ 200 且头写出
        String ok = sendHttp11Raw("GET /goodheader HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n");
        assertThat(ok).startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(ok).contains("X-Good_1: v\r\n");
    }
}
