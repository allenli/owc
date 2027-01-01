package com.openweb.owc.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class Http11ResponseWriterTest {

    private static String s(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    /** 两次序列化若跨秒，Date 头会差 1s；比较时序无关的其余头部（Date 存在性/格式由独立用例覆盖）。 */
    private static String stripDate(String s) {
        return s.replaceAll("Date: [^\\r\\n]*\\r\\n", "Date: <normalized>\\r\\n");
    }

    @Test
    void serializesBasic200WithContentLengthDateServer() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.status(HttpStatus.OK);
        msg.headers().set("Content-Type", "text/plain");
        msg.body("hello".getBytes(StandardCharsets.UTF_8));
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC"));
        assertThat(out).startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(out).contains("Content-Type: text/plain\r\n");
        assertThat(out).contains("Content-Length: 5\r\n");
        assertThat(out).contains("Server: OWC\r\n");
        assertThat(out).contains("Date: ");
        assertThat(out).doesNotContain("Connection: close");
        assertThat(out).endsWith("\r\n\r\nhello");
    }

    @Test
    void fileBodySerializesHeadersOnlyWithFileLength() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.status(HttpStatus.OK);
        msg.headers().set("Content-Type", "application/octet-stream");
        msg.fileBody(java.nio.file.Path.of("/tmp/owc-sendfile-does-not-matter.bin"), 10, 12345);
        String out = s(Http11ResponseWriter.serializeFileHeaders(msg, HttpVersion.HTTP_1_1, true, "OWC"));
        assertThat(out).startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(out).contains("Content-Type: application/octet-stream\r\n");
        assertThat(out).contains("Content-Length: 12345\r\n");
        assertThat(out).contains("Server: OWC\r\n");
        assertThat(out).endsWith("\r\n\r\n");
        assertThat(out).doesNotContain("Connection: close");
        // 常规 serialize 遇文件体时也只输出头（体由调用方 sendfile 写出）
        assertThat(stripDate(s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC"))))
                .isEqualTo(stripDate(out));
        // keep-alive=false → Connection: close
        assertThat(s(Http11ResponseWriter.serializeFileHeaders(msg, HttpVersion.HTTP_1_1, false, "OWC")))
                .contains("Connection: close\r\n");
        // bodyForbidden（304）→ 无 Content-Length
        HttpResponseMessage nm = new HttpResponseMessage();
        nm.status(HttpStatus.NOT_MODIFIED);
        nm.fileBody(java.nio.file.Path.of("/tmp/x"), 0, 5);
        assertThat(s(Http11ResponseWriter.serializeFileHeaders(nm, HttpVersion.HTTP_1_1, true, "OWC")))
                .doesNotContain("Content-Length");
    }

    @Test
    void keepAliveFalseEmitsConnectionClose() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.body(new byte[0]);
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, false, "OWC"));
        assertThat(out).contains("Connection: close\r\n");
    }

    @Test
    void http10KeepAliveEmitsConnectionKeepAlive() {
        HttpResponseMessage msg = new HttpResponseMessage();
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_0, true, "OWC"));
        assertThat(out).contains("Connection: keep-alive\r\n");
    }

    @Test
    void headRequestHasContentLengthButNoBody() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.body("hello".getBytes(StandardCharsets.UTF_8));
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC", true, false));
        assertThat(out).contains("Content-Length: 5\r\n");
        assertThat(out).endsWith("\r\n\r\n");
    }

    @Test
    void headRequestWithChunkedFlagDoesNotEmitZeroChunk() {
        // 2026-12-26 R6 H-17：HEAD 即使 chunked=true 也只发头（旧实现末尾多发 0\r\n\r\n）
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.body("hello".getBytes(StandardCharsets.UTF_8));
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC", true, true));
        assertThat(out).contains("Transfer-Encoding: chunked\r\n");
        assertThat(out).endsWith("\r\n\r\n");
        assertThat(out.substring(out.indexOf("\r\n\r\n") + 4)).isEmpty();
        assertThat(out).doesNotContain("0\r\n\r\n");
    }

    @Test
    void noContentHasNoBodyAndNoContentLength() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.status(HttpStatus.NO_CONTENT);
        msg.body("ignored".getBytes(StandardCharsets.UTF_8));
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC"));
        assertThat(out).startsWith("HTTP/1.1 204 No Content\r\n");
        assertThat(out).doesNotContain("Content-Length");
        assertThat(out).endsWith("\r\n\r\n");
    }

    @Test
    void chunkedSerialization() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.body("hello world".getBytes(StandardCharsets.UTF_8));
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC", false, true));
        assertThat(out).contains("Transfer-Encoding: chunked\r\n");
        assertThat(out).doesNotContain("Content-Length");
        assertThat(out).endsWith("\r\n\r\nb\r\nhello world\r\n0\r\n\r\n");
    }

    @Test
    void chunkedSerializationWithTrailers() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.body("hi".getBytes(StandardCharsets.UTF_8));
        // 2026-12-26 第四轮：HTTP/1.1 响应 trailers（chunked 尾部字段，0 chunk 之后）
        // 2026-12-26 R6：Map.of 迭代顺序不确定 → 用 LinkedHashMap 固定 trailer 输出顺序（测试去 flaky）。
        Map<String, String> trailers = new LinkedHashMap<>();
        trailers.put("x-checksum", "abc");
        trailers.put("x-sum", "42");
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC", false, true,
                trailers));
        assertThat(out).contains("Transfer-Encoding: chunked\r\n");
        assertThat(out).doesNotContain("Content-Length");
        assertThat(out).endsWith("2\r\nhi\r\n0\r\nx-checksum: abc\r\nx-sum: 42\r\n\r\n");
    }

    @Test
    void chunkedEmptyBodyWithTrailers() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.body(new byte[0]);
        String out = s(Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC", false, true,
                Map.of("x-trace", "v")));
        assertThat(out).contains("Transfer-Encoding: chunked\r\n");
        assertThat(out).endsWith("\r\n0\r\nx-trace: v\r\n\r\n");
    }

    @Test
    void invalidTrailerNameRejected() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.body("hi".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC", false, true,
                Map.of("Content-Length", "5")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void headerValueWithCrLfIsRejected() {
        HttpResponseMessage msg = new HttpResponseMessage();
        msg.headers().set("X-Evil", "a\r\nInjected: yes");
        assertThatThrownBy(() -> Http11ResponseWriter.serialize(msg, HttpVersion.HTTP_1_1, true, "OWC"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void errorResponseIsMinimalPlainText() {
        HttpResponseMessage err = Http11ResponseWriter.errorResponse(HttpStatus.BAD_REQUEST);
        assertThat(err.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(err.headers().get("content-type")).contains("text/plain");
        assertThat(new String(err.body(), StandardCharsets.UTF_8)).isEqualTo("400 Bad Request\n");
    }

    @Test
    void dateFormattingIsImfFixdateUtc() {
        // 2026-12-26 R6 H5：IMF-fixdate（RFC 9110 §5.6.7）day 必须两位补零。
        String formatted = HttpDate.format(0L);
        assertThat(formatted).isEqualTo("Thu, 01 Jan 1970 00:00:00 GMT");
        assertThat(HttpDate.now()).endsWith("GMT");
    }

    @Test
    void responseHeaderNameMustBeRfcToken() {
        // 2026-12-26 R8 R6-HTTP-20：h1 响应头 name 必须 RFC 9110 token（与 h2 validateResponseHeaderName 一致）。
        HttpResponseMessage ok = new HttpResponseMessage();
        ok.body(new byte[0]);
        ok.headers().set("!#$%&'*+-.^_`|~", "v");
        ok.headers().set("X-Custom_1", "v");
        String out = s(Http11ResponseWriter.serialize(ok, HttpVersion.HTTP_1_1, true, "OWC"));
        assertThat(out).contains("!#$%&'*+-.^_`|~: v\r\n").contains("X-Custom_1: v\r\n");

        // 非 token 字符（含 h2 已拒的 ( ) , / : ; 空格 等）→ IAE（NioConnection F-04 → 500 + close）。
        for (String bad : List.of("X(Bad", "X)Bad", "X,Bad", "X/Bad", "X:Bad", "X;Bad", "X<Bad", "X=Bad",
                "X>Bad", "X?Bad", "X@Bad", "X[Bad", "X\\Bad", "X]Bad", "X{Bad", "X}Bad", "X Bad", "X\"Bad",
                "X\u00e9Bad", "X\u007fBad")) {
            HttpResponseMessage m = new HttpResponseMessage();
            m.body(new byte[0]);
            m.headers().set(bad, "v");
            assertThatThrownBy(() -> Http11ResponseWriter.serialize(m, HttpVersion.HTTP_1_1, true, "OWC"))
                    .as("bad response header name [%s]", bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Illegal response header name");
            assertThatThrownBy(() -> Http11ResponseWriter.serializeFileHeaders(m, HttpVersion.HTTP_1_1, true, "OWC"))
                    .as("bad file-header name [%s]", bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Illegal response header name");
        }
    }

    @Test
    void headErrorResponseKeepsContentLengthButSendsNoBody() {
        // 2026-12-26 R8 R6-HTTP-11：HEAD 错误响应序列化只发头（含 Content-Length），不发体。
        HttpResponseMessage err = Http11ResponseWriter.errorResponse(HttpStatus.BAD_REQUEST);
        String out = s(Http11ResponseWriter.serialize(err, HttpVersion.HTTP_1_1, false, "OWC", true, false));
        assertThat(out).startsWith("HTTP/1.1 400 Bad Request\r\n");
        assertThat(out).contains("Content-Length: 16\r\n");
        assertThat(out).endsWith("\r\n\r\n");
        // GET 对照仍带体
        String getOut = s(Http11ResponseWriter.serialize(err, HttpVersion.HTTP_1_1, false, "OWC", false, false));
        assertThat(getOut).endsWith("\r\n\r\n400 Bad Request\n");
    }
}
