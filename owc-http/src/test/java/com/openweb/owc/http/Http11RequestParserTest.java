package com.openweb.owc.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/**
 * 严格解析器测试（http11-compliance.md 第 3/4/6 节）。
 */
class Http11RequestParserTest {

    private static final HttpParserConfig CFG = HttpParserConfig.defaults();

    // ---------- helpers ----------

    private static HttpRequestMessage parse(String raw) throws Exception {
        return parse(raw.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static HttpRequestMessage parse(byte[] raw) throws Exception {
        Http11RequestParser parser = new Http11RequestParser(CFG);
        HttpRequestMessage msg = new HttpRequestMessage();
        Http11RequestParser.ParseResult result = parser.parse(ByteBuffer.wrap(raw), msg);
        assertThat(result).isEqualTo(Http11RequestParser.ParseResult.COMPLETE);
        return msg;
    }

    private static HttpRequestMessage parseByteByByte(byte[] raw) throws Exception {
        Http11RequestParser parser = new Http11RequestParser(CFG);
        HttpRequestMessage msg = new HttpRequestMessage();
        Http11RequestParser.ParseResult result = Http11RequestParser.ParseResult.NEED_MORE_DATA;
        for (int i = 0; i < raw.length; i++) {
            ByteBuffer one = ByteBuffer.wrap(new byte[] {raw[i]});
            result = parser.parse(one, msg);
            if (result == Http11RequestParser.ParseResult.COMPLETE) {
                break;
            }
        }
        assertThat(result).isEqualTo(Http11RequestParser.ParseResult.COMPLETE);
        return msg;
    }

    private static HttpProtocolException fail(byte[] raw) {
        Http11RequestParser parser = new Http11RequestParser(CFG);
        HttpRequestMessage msg = new HttpRequestMessage();
        try {
            parser.parse(ByteBuffer.wrap(raw), msg);
            throw new AssertionError("Expected HttpProtocolException but parse succeeded");
        } catch (HttpProtocolException e) {
            return e;
        }
    }

    private static HttpProtocolException fail(String raw) {
        return fail(raw.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** 构造合法大小 5 的 chunked 请求，chunk-size 行原样使用给定文本（含可选的 chunk-ext）。 */
    private static String chunkedWithChunkLine(String chunkLine) {
        return "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + chunkedBodyWithChunkLine(chunkLine);
    }

    /** 仅 chunked body 帧（供 {@link Http11RequestParser.ChunkedStreamDecoder} 直接喂入）。 */
    private static String chunkedBodyWithChunkLine(String chunkLine) {
        return chunkLine + "\r\nhello\r\n0\r\n\r\n";
    }

    private static String decodeChunked(String raw) throws Exception {
        Http11RequestParser.ChunkedStreamDecoder decoder =
                new Http11RequestParser.ChunkedStreamDecoder(CFG);
        byte[] bytes = raw.getBytes(StandardCharsets.ISO_8859_1);
        decoder.feed(bytes, 0, bytes.length);
        assertThat(decoder.isDone()).isTrue();
        return new String(decoder.output(), 0, decoder.outputLength(), StandardCharsets.ISO_8859_1);
    }

    private static HttpProtocolException failDecode(String raw) {
        Http11RequestParser.ChunkedStreamDecoder decoder =
                new Http11RequestParser.ChunkedStreamDecoder(CFG);
        byte[] bytes = raw.getBytes(StandardCharsets.ISO_8859_1);
        try {
            decoder.feed(bytes, 0, bytes.length);
            throw new AssertionError("Expected HttpProtocolException but decode succeeded");
        } catch (HttpProtocolException e) {
            return e;
        }
    }

    // ---------- happy path ----------

    @Test
    void parsesSimpleGet() throws Exception {
        HttpRequestMessage msg = parse("GET /hello?a=1&b=2 HTTP/1.1\r\nHost: example.com\r\nUser-Agent: owc-test\r\n\r\n");
        assertThat(msg.method()).isEqualTo(HttpMethod.GET);
        assertThat(msg.requestTarget()).isEqualTo("/hello?a=1&b=2");
        assertThat(msg.path()).isEqualTo("/hello");
        assertThat(msg.queryString()).isEqualTo("a=1&b=2");
        assertThat(msg.version()).isEqualTo(HttpVersion.HTTP_1_1);
        assertThat(msg.header("host")).isEqualTo("example.com");
        assertThat(msg.header("User-Agent")).isEqualTo("owc-test");
        assertThat(msg.body()).isEmpty();
    }

    @Test
    void incrementalByteByByteFeedProducesSameResult() throws Exception {
        byte[] raw = "POST /submit?x=1 HTTP/1.1\r\nHost: h\r\nContent-Type: text/plain\r\nContent-Length: 11\r\n\r\nhello world".getBytes(StandardCharsets.ISO_8859_1);
        HttpRequestMessage msg = parseByteByByte(raw);
        assertThat(msg.method()).isEqualTo(HttpMethod.POST);
        assertThat(msg.path()).isEqualTo("/submit");
        assertThat(new String(msg.body(), StandardCharsets.UTF_8)).isEqualTo("hello world");
    }

    @Test
    void parsesFixedLengthBody() throws Exception {
        HttpRequestMessage msg = parse("POST /echo HTTP/1.1\r\nHost: h\r\nContent-Length: 5\r\n\r\nabcde");
        assertThat(new String(msg.body(), StandardCharsets.UTF_8)).isEqualTo("abcde");
    }

    @Test
    void parsesChunkedBody() throws Exception {
        HttpRequestMessage msg = parse("POST /upload HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n");
        assertThat(new String(msg.body(), StandardCharsets.UTF_8)).isEqualTo("hello world");
        assertThat(msg.headers().get("transfer-encoding")).isEqualTo("chunked");
    }

    @Test
    void parsesChunkedBodyWithTrailers() throws Exception {
        HttpRequestMessage msg = parse("POST /upload HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "4\r\ntest\r\n0\r\nX-Trailer: value\r\n\r\n");
        assertThat(new String(msg.body(), StandardCharsets.UTF_8)).isEqualTo("test");
        // 2026-12-26 第四轮：HTTP/1.1 chunked trailers 暴露（名小写；无 trailers → 空 map）
        assertThat(msg.trailerFields()).containsEntry("x-trailer", "value");
    }

    @Test
    void chunkedTrailersAreLowercasedMergedAndForbiddenFieldsRejected() throws Exception {
        HttpRequestMessage msg = parse("POST /upload HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "0\r\nX-Trace: a\r\nx-trace: b\r\n\r\n");
        assertThat(msg.trailerFields()).containsEntry("x-trace", "a, b");
        // 无 trailers 的普通请求：空 map
        HttpRequestMessage plain = parse("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(plain.trailerFields()).isEmpty();
        // 禁字段（content-length / host 等，与 h2 同规则）→ 400
        assertThatThrownBy(() -> parse("POST /upload HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "0\r\nContent-Length: 5\r\n\r\n"))
                .isInstanceOf(HttpProtocolException.class);
        assertThatThrownBy(() -> parse("POST /upload HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "0\r\nConnection: close\r\n\r\n"))
                .isInstanceOf(HttpProtocolException.class);
    }

    @Test
    void chunkedStreamDecoderCapturesTrailers() throws Exception {
        Http11RequestParser.ChunkedStreamDecoder decoder =
                new Http11RequestParser.ChunkedStreamDecoder(CFG);
        byte[] raw = "4\r\ntest\r\n0\r\nX-Trace: v1\r\nX-Trace: v2\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
        decoder.feed(raw, 0, raw.length);
        assertThat(decoder.isDone()).isTrue();
        assertThat(decoder.trailerFields()).containsEntry("x-trace", "v1, v2");
        assertThat(decoder.outputLength()).isEqualTo(4);
    }

    @Test
    void handlesHeaderCaseInsensitivityAndWhitespaceTrim() throws Exception {
        HttpRequestMessage msg = parse("GET / HTTP/1.1\r\nhOsT:  example.com  \r\nX-Custom:\tvalue\t\r\n\r\n");
        assertThat(msg.header("HOST")).isEqualTo("example.com");
        assertThat(msg.header("x-custom")).isEqualTo("value");
    }

    @Test
    void supportsAbsoluteFormRequestTarget() throws Exception {
        HttpRequestMessage msg = parse("GET http://example.com/a/b?x=1 HTTP/1.1\r\nHost: example.com\r\n\r\n");
        assertThat(msg.path()).isEqualTo("/a/b");
        assertThat(msg.queryString()).isEqualTo("x=1");
    }

    @Test
    void supportsOptionsAsterisk() throws Exception {
        HttpRequestMessage msg = parse("OPTIONS * HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(msg.path()).isEqualTo("*");
        assertThat(msg.method()).isEqualTo(HttpMethod.OPTIONS);
    }

    @Test
    void http10WithoutHostIsAccepted() throws Exception {
        HttpRequestMessage msg = parse("GET / HTTP/1.0\r\n\r\n");
        assertThat(msg.version()).isEqualTo(HttpVersion.HTTP_1_0);
        assertThat(msg.path()).isEqualTo("/");
    }

    @Test
    void normalizesDotSegments() throws Exception {
        assertThat(parse("GET /a/../b HTTP/1.1\r\nHost: h\r\n\r\n").path()).isEqualTo("/b");
        assertThat(parse("GET /a/./b HTTP/1.1\r\nHost: h\r\n\r\n").path()).isEqualTo("/a/b");
        assertThat(parse("GET /a/b/ HTTP/1.1\r\nHost: h\r\n\r\n").path()).isEqualTo("/a/b/");
        assertThat(parse("GET /a/b/.. HTTP/1.1\r\nHost: h\r\n\r\n").path()).isEqualTo("/a");
    }

    @Test
    void expects100ContinueFlag() throws Exception {
        Http11RequestParser parser = new Http11RequestParser(CFG);
        HttpRequestMessage msg = new HttpRequestMessage();
        Http11RequestParser.ParseResult r = parser.parse(ByteBuffer.wrap(
                "POST /x HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)), msg);
        assertThat(r).isEqualTo(Http11RequestParser.ParseResult.NEED_MORE_DATA);
        assertThat(msg.expectContinue()).isTrue();
        assertThat(parser.consumeExpectContinue()).isTrue();
        assertThat(parser.consumeExpectContinue()).isFalse();
        parser.parse(ByteBuffer.wrap("abc".getBytes(StandardCharsets.ISO_8859_1)), msg);
        assertThat(new String(msg.body(), StandardCharsets.UTF_8)).isEqualTo("abc");
    }

    @Test
    void resetAllowsReuseForNextRequest() throws Exception {
        Http11RequestParser parser = new Http11RequestParser(CFG);
        HttpRequestMessage msg = new HttpRequestMessage();
        assertThat(parser.parse(ByteBuffer.wrap("GET /a HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)), msg))
                .isEqualTo(Http11RequestParser.ParseResult.COMPLETE);
        assertThat(msg.path()).isEqualTo("/a");
        parser.reset();
        msg.reset();
        assertThat(parser.parse(ByteBuffer.wrap("GET /b HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)), msg))
                .isEqualTo(Http11RequestParser.ParseResult.COMPLETE);
        assertThat(msg.path()).isEqualTo("/b");
    }

    @Test
    void incompleteRequestReportsNeedMoreData() throws Exception {
        Http11RequestParser parser = new Http11RequestParser(CFG);
        HttpRequestMessage msg = new HttpRequestMessage();
        assertThat(parser.parse(ByteBuffer.wrap("GET / HTTP/1.1\r\nHost: h\r\n".getBytes(StandardCharsets.ISO_8859_1)), msg))
                .isEqualTo(Http11RequestParser.ParseResult.NEED_MORE_DATA);
        assertThat(parser.isInProgress()).isTrue();
        assertThat(parser.parse(ByteBuffer.wrap("\r\n".getBytes(StandardCharsets.ISO_8859_1)), msg))
                .isEqualTo(Http11RequestParser.ParseResult.COMPLETE);
    }

    // ---------- malformed / security ----------

    @Test
    void missingHostOnHttp11Is400() {
        HttpProtocolException e = fail("GET / HTTP/1.1\r\nUser-Agent: x\r\n\r\n");
        assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(e.closeAfter()).isTrue();
    }

    @Test
    void tePlusClIsRejectedAsSmugglingVector() {
        HttpProtocolException e = fail("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n");
        assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(e.closeAfter()).isTrue();
    }

    @Test
    void conflictingContentLengthIsRejected() {
        HttpProtocolException e = fail("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nContent-Length: 4\r\n\r\nabcd");
        assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void duplicateSameContentLengthIsAccepted() throws Exception {
        HttpRequestMessage msg = parse("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nContent-Length: 3\r\n\r\nabc");
        assertThat(new String(msg.body(), StandardCharsets.UTF_8)).isEqualTo("abc");
    }

    @Test
    void obsoleteLineFoldingIsRejected() {
        HttpProtocolException e = fail("GET / HTTP/1.1\r\nHost: h\r\nX-A: a\r\n b\r\n\r\n");
        assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void bareLfIsRejected() {
        assertThat(fail("GET / HTTP/1.1\nHost: h\n\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void bareCrIsRejected() {
        assertThat(fail("GET / HTTP/1.1\r\nHost: h\rX: y\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void unsupportedHttpVersionIs505() {
        assertThat(fail("GET / HTTP/2.0\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.HTTP_VERSION_NOT_SUPPORTED);
        assertThat(fail("GET / HTTP/1.2\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.HTTP_VERSION_NOT_SUPPORTED);
    }

    @Test
    void garbageVersionIs400() {
        assertThat(fail("GET / BANANA\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void unknownMethodIs501() {
        assertThat(fail("FOOBAR / HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.NOT_IMPLEMENTED);
    }

    @Test
    void requestLineTooLongIs414() {
        String path = "/" + "a".repeat(9000);
        HttpProtocolException e = fail("GET " + path + " HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(e.status()).isEqualTo(HttpStatus.URI_TOO_LONG);
    }

    @Test
    void headerTooLargeIs431() {
        String value = "x".repeat(17000);
        HttpProtocolException e = fail("GET / HTTP/1.1\r\nHost: h\r\nX-Big: " + value + "\r\n\r\n");
        assertThat(e.status()).isEqualTo(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE);
    }

    @Test
    void tooManyHeadersIs431() {
        StringBuilder sb = new StringBuilder("GET / HTTP/1.1\r\nHost: h\r\n");
        for (int i = 0; i < 110; i++) {
            sb.append("X-H").append(i).append(": v\r\n");
        }
        sb.append("\r\n");
        assertThat(fail(sb.toString()).status()).isEqualTo(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE);
    }

    @Test
    void contentLengthOverLimitIs413() {
        HttpProtocolException e = fail("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 20000000\r\n\r\n");
        assertThat(e.status()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(e.closeAfter()).isTrue();
    }

    @Test
    void chunkedBodyOverLimitIs413() {
        String bigChunk = Integer.toHexString(11 * 1024 * 1024);
        HttpProtocolException e = fail("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n" + bigChunk + "\r\n");
        assertThat(e.status()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
    }

    @Test
    void invalidChunkSizeIs400() {
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\nZZZ\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void missingChunkTerminatorIs400() {
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabcX\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void unsupportedTransferEncodingIs501() {
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: gzip\r\n\r\n").status())
                .isEqualTo(HttpStatus.NOT_IMPLEMENTED);
    }

    @Test
    void unknownExpectIs417() {
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nExpect: something-else\r\nContent-Length: 0\r\n\r\n").status())
                .isEqualTo(HttpStatus.EXPECTATION_FAILED);
    }

    @Test
    void invalidPercentEncodingIs400() {
        assertThat(fail("GET /a%ZZ HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET /a%2 HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void pathTraversalIsRejected() {
        assertThat(fail("GET /../etc/passwd HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET /%2e%2e/%2e%2e/etc/passwd HTTP/1.1\r\nHost: h\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET /a/../../b HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void encodedSlashIsRejected() {
        assertThat(fail("GET /a%2Fb HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void nullByteInPathIsRejected() {
        assertThat(fail("GET /a%00b HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void backslashInPathIsRejected() {
        assertThat(fail("GET /a\\b HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET /a%5Cb HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void invalidHeaderNameIsRejected() {
        assertThat(fail("GET / HTTP/1.1\r\nHost: h\r\nBad Name: v\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET / HTTP/1.1\r\nHost: h\r\nBad\tName: v\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void emptyHeaderValueIsLegal() throws Exception {
        HttpRequestMessage msg = parse("GET / HTTP/1.1\r\nHost: h\r\nX-Empty:\r\n\r\n");
        assertThat(msg.header("x-empty")).isEmpty();
        assertThat(msg.headers().contains("x-empty")).isTrue();
    }

    @Test
    void controlCharacterInHeaderValueIsRejected() {
        assertThat(fail("GET / HTTP/1.1\r\nHost: h\r\nX: a\u0001b\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void multipleHostHeadersAreRejected() {
        assertThat(fail("GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void nonNumericContentLengthIsRejected() {
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: abc\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: -1\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3, 3\r\n\r\nabc").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void emptyRequestLineIsRejected() {
        assertThat(fail("\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void nonAsciiInRequestLineIsRejected() {
        assertThat(fail("GET /caf\u00e9 HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void missingHttpVersionIsRejected() {
        assertThat(fail("GET /\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ---------- absolute-form 的 Host 一致性（Tomcat 10.1 默认 allowHostHeaderMismatch=false） ----------

    @Test
    void absoluteFormWithMatchingHostIsAcceptedAndKeepsPathAndQuery() throws Exception {
        HttpRequestMessage msg = parse("GET http://example.com/a/b?x=1 HTTP/1.1\r\nHost: example.com\r\n\r\n");
        assertThat(msg.path()).isEqualTo("/a/b");
        assertThat(msg.queryString()).isEqualTo("x=1");

        // 缺省/显式端口等价：authority :80 ↔ Host 无端口；显式同端口
        parse("GET http://example.com:80/a HTTP/1.1\r\nHost: example.com\r\n\r\n");
        parse("GET http://example.com:8080/a HTTP/1.1\r\nHost: example.com:8080\r\n\r\n");
        // 主机名大小写不敏感；IPv6 字面量
        parse("GET http://EXAMPLE.com/a HTTP/1.1\r\nHost: example.com\r\n\r\n");
        parse("GET http://[::1]:8080/a HTTP/1.1\r\nHost: [::1]:8080\r\n\r\n");
        // HTTP/1.0 无 Host：无 mismatch 检查
        parse("GET http://example.com/a HTTP/1.0\r\n\r\n");
    }

    @Test
    void absoluteFormWithMismatchedHostIsRejected() {
        assertThat(fail("GET http://evil.example/ HTTP/1.1\r\nHost: good.example\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        // 端口不一致
        assertThat(fail("GET http://example.com:8080/a HTTP/1.1\r\nHost: example.com\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET http://example.com/a HTTP/1.1\r\nHost: example.com:8080\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET http://example.com/a HTTP/1.1\r\nHost: example.com:443\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void absoluteFormRejectsInvalidAuthority() {
        assertThat(fail("GET http:///a HTTP/1.1\r\nHost: h\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET http://example.com:abc/a HTTP/1.1\r\nHost: example.com\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("GET http://user@example.com/a HTTP/1.1\r\nHost: example.com\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void absoluteFormStateDoesNotLeakAcrossRequestsOnSameParser() throws Exception {
        Http11RequestParser parser = new Http11RequestParser(CFG);
        HttpRequestMessage msg = new HttpRequestMessage();
        assertThat(parser.parse(ByteBuffer.wrap(
                "GET http://example.com/a HTTP/1.1\r\nHost: example.com\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1)), msg))
                .isEqualTo(Http11RequestParser.ParseResult.COMPLETE);
        parser.reset();
        msg.reset();
        assertThat(parser.parse(ByteBuffer.wrap(
                "GET /b HTTP/1.1\r\nHost: other.example\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1)), msg))
                .isEqualTo(Http11RequestParser.ParseResult.COMPLETE);
        assertThat(msg.path()).isEqualTo("/b");
    }

    @Test
    void http10AbsoluteFormAuthorityIsExposedAsHost() throws Exception {
        // 2026-12-26 R6 H-14：HTTP/1.0 无 Host 的 absolute-form → authority 写入 host（不再丢失成 socket 地址）
        HttpRequestMessage msg = parse("GET http://alt.example:8080/echo?x=1 HTTP/1.0\r\n\r\n");
        assertThat(msg.header("host")).isEqualTo("alt.example:8080");
        assertThat(msg.path()).isEqualTo("/echo");
        assertThat(msg.queryString()).isEqualTo("x=1");
        assertThat(msg.version()).isEqualTo(HttpVersion.HTTP_1_0);
    }

    @Test
    void chunkSizeWhitespaceAndControlCharsInExtensionAreRejected() throws Exception {
        // 2026-12-26 R6 H-09：chunk-size 无 BWS；chunk-ext 不允许 CTL（旧实现 trim 后接受 " 5"/"5 " 与控制字符）。
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n 5\r\nhello\r\n0\r\n\r\n")
                .status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n5 \r\nhello\r\n0\r\n\r\n")
                .status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fail("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n5;a\u0001b\r\nhello\r\n0\r\n\r\n")
                .status()).isEqualTo(HttpStatus.BAD_REQUEST);
        // 合法 chunk-ext 仍可用
        HttpRequestMessage ok = parse("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n5;foo=bar\r\nhello\r\n0\r\n\r\n");
        assertThat(new String(ok.body(), StandardCharsets.ISO_8859_1)).isEqualTo("hello");
    }

    @Test
    void chunkSizeHexOverflowIs400NotNegativeArraySizeException() {
        // 2026-12-26 R6 H-15：maxRequestBodySize=Long.MAX_VALUE 时 ffffffffffffffff 旧实现溢出为 -1 → NegativeArraySizeException
        HttpParserConfig cfg = new HttpParserConfig(8192, 16384, 100, Long.MAX_VALUE);
        Http11RequestParser parser = new Http11RequestParser(cfg);
        HttpRequestMessage msg = new HttpRequestMessage();
        byte[] raw = ("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "ffffffffffffffff\r\n").getBytes(StandardCharsets.ISO_8859_1);
        assertThatThrownBy(() -> parser.parse(ByteBuffer.wrap(raw), msg))
                .isInstanceOf(HttpProtocolException.class)
                .satisfies(e -> assertThat(((HttpProtocolException) e).status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    // ---------- R7-HTTP-01：RFC 9112 §7.1 chunk-size [ chunk-ext ] ABNF 严格解析 ----------

    @Test
    void chunkExtensionsFollowRfc9112AbnfMatrix() throws Exception {
        // 合法：BWS 仅出现在 chunk-ext 的 ";" 前/后与 "=" 两侧；chunk-ext-val 可为 token 或 quoted-string
        // （quoted-string 内允许 HTAB/SP/obs-text/quoted-pair）。解析器全量路径与 ChunkedStreamDecoder 必须一致。
        String[] valid = {
                "5",
                "5;foo=bar",
                "5 ;foo=bar",
                "5\t;foo=bar",
                "5 ; foo = bar",
                "5;foo",
                "5;foo=bar;baz=qux",
                "5;foo=bar ;baz=\"a b\"",
                "5;foo=\"a b\"",
                "5;foo=\"a\tb\"",
                "5;foo=\"a\\\"b\"",
                "5;foo=\"a\\\\b\"",
                "5;foo=\"a\\\u00e9b\"",
                "5;foo=\"a\u00e9b\"",
                "5;foo=\"\"",
        };
        for (String line : valid) {
            HttpRequestMessage msg = parse(chunkedWithChunkLine(line));
            assertThat(new String(msg.body(), StandardCharsets.ISO_8859_1))
                    .as("parser body for chunk line [%s]", line).isEqualTo("hello");
            assertThat(decodeChunked(chunkedBodyWithChunkLine(line)))
                    .as("decoder body for chunk line [%s]", line).isEqualTo("hello");
        }

        // 非法：chunk-size 前后无 ";" 的 BWS（" 5"/"5 "/"5\t"）、空 ext-name、未闭合引号、CTL/DEL/裸引号、
        // token 中的空格/obs-text、尾随 BWS/垃圾、缺 value、空 quoted-pair 等 → 两入口均 400。
        String[] invalid = {
                " 5",
                "5 ",
                "5\t",
                "\t5",
                "5;",
                "5 ;",
                "5; ",
                "5;foo bar",
                "5;foo=bar ",
                "5;foo=bar\t",
                "5;foo=",
                "5;foo= ",
                "5;x=\"abc",
                "5;x=\"a\u0001b\"",
                "5;x=\"a\u007fb\"",
                "5;x=\"a\\\u0001b\"",
                "5;x=\"a\"b",
                "5;x=\"a\"=b",
                "5;foo=a\u00e9b",
                "5;foo\u00e9=bar",
                "5;a\u0001b",
                "5;foo=a b",
                "5;=bar",
                "5;foo==bar",
                "5;foo=bar;",
                "5;foo=bar;;x=y",
                "5;foo=\"a\";x=",
                "5;foo=\"a\" x",
        };
        for (String line : invalid) {
            assertThat(fail(chunkedWithChunkLine(line)).status())
                    .as("parser status for chunk line [%s]", line).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(failDecode(chunkedBodyWithChunkLine(line)).status())
                    .as("decoder status for chunk line [%s]", line).isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    @Test
    void chunkedStreamDecoderAcceptsValidExtensionsAndRejectsBareWhitespace() throws Exception {
        // 解码器路径（非全量缓冲）：BWS+quoted-string obs-text 合法；非法 "5 ;" / 未闭合引号 400；" 5"/"5 " 仍 400。
        String raw = "5 ;foo=bar\r\nhello\r\n5;x=\"a\u00e9b\"\r\nworld\r\n0\r\n\r\n";
        assertThat(decodeChunked(raw)).isEqualTo("helloworld");
        assertThat(failDecode(" 5\r\nhello\r\n0\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(failDecode("5 \r\nhello\r\n0\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(failDecode("5 ;\r\nhello\r\n0\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(failDecode("5;x=\"a\u00e9b\r\nhello\r\n0\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(failDecode("5;foo bar\r\nhello\r\n0\r\n\r\n").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // R8 R6-HTTP-20：Host = uri-host [ ":" port ] 结构校验（RFC 9110 §7.2/§7.5）
    // ------------------------------------------------------------------

    @Test
    void hostHeaderRequiresValidUriHostAndPortSyntax() throws Exception {
        // 合法：hostname / IPv4 / 带方括号的 IPv6（可带端口）/ 端口 0–65535 / 单标签主机 / 结尾点 / 下划线。
        // 2026-12-26 R9 R9-HTTP-03（RFC 3986 §3.2.3 port = *DIGIT）：空端口（结尾 ":"，等价缺省端口）与
        // 带前导零的端口（按数值解析，000080 → 80）合法；旧 C2 测试误把空端口列为 invalid，已按规范移入本矩阵。
        String[] valid = {
                "example.com", "127.0.0.1", "[::1]", "example.com:8080", "[::1]:8080",
                "[2001:db8::1]:443", "[::ffff:192.0.2.1]", "localhost", "h", "EXAMPLE.com",
                "example.com.", "a:0", "a:65535", "a_b.example", "xn--bcher-kva.example",
                "example.com:", "[::1]:", "example.com:000080", "[::1]:000080",
                "a:000000", "a:00065535", "example.com:000000000000000000000000000000000080"
        };
        for (String host : valid) {
            HttpRequestMessage msg = parse("GET / HTTP/1.1\r\nHost: " + host + "\r\n\r\n");
            assertThat(msg.header("host")).as("valid Host [%s]", host).isEqualTo(host);
        }

        // 非法：端口非数字/越界（99999、65536、前导零后仍越界 0000065536）、空 host、缺方括号的 IPv6、
        // 括号后垃圾、用户信息/空白/非法字符。
        String[] invalid = {
                "a:b", ":80", "[::1]junk", "", "example.com:abc", "example.com:65536",
                "example.com:-1", "[::1", "::1", "[gggg::1]", "[]",
                "a b", "user@host", "[::1]:abc", "[::1]:65536", "a:1:2",
                "[::1]extra", "example.com:8o80", "example.com/path", "a\\b",
                "example.com:99999", "example.com:0000065536", "[::1]:99999", "a:00065536"
        };
        for (String host : invalid) {
            assertThat(fail("GET / HTTP/1.1\r\nHost: " + host + "\r\n\r\n").status())
                    .as("invalid Host [%s]", host).isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    /**
     * 2026-12-26 R9 R9-HTTP-03：RFC 3986 §3.2.3 `port = *DIGIT`——空端口等价缺省端口；前导零端口按数值解析。
     * 通过 absolute-form authority ↔ Host 一致性（hostMatchesAuthority）验证解析出的数值（80 / 0 / 65535）。
     */
    @Test
    void hostPortAllowsEmptyAndLeadingZeroPortsPerRfc3986() throws Exception {
        // 空端口：Host 单独出现、authority 单独出现、两侧同时出现 → 均按缺省端口 80 匹配。
        parse("GET / HTTP/1.1\r\nHost: example.com:\r\n\r\n");
        parse("GET / HTTP/1.1\r\nHost: [::1]:\r\n\r\n");
        parse("GET http://example.com:/a HTTP/1.1\r\nHost: example.com\r\n\r\n");
        parse("GET http://example.com/a HTTP/1.1\r\nHost: example.com:\r\n\r\n");
        parse("GET http://example.com:/a HTTP/1.1\r\nHost: example.com:\r\n\r\n");
        parse("GET http://[::1]:/a HTTP/1.1\r\nHost: [::1]:\r\n\r\n");
        // 空端口（缺省 80）≠ 显式 81
        assertThat(fail("GET http://example.com:81/a HTTP/1.1\r\nHost: example.com:\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        // 前导零：000080 → 80（与 :80 等价、与 :81 不等价）
        parse("GET http://example.com:000080/a HTTP/1.1\r\nHost: example.com:80\r\n\r\n");
        parse("GET http://example.com:80/a HTTP/1.1\r\nHost: example.com:000080\r\n\r\n");
        parse("GET http://example.com:000080/a HTTP/1.1\r\nHost: example.com:000080\r\n\r\n");
        assertThat(fail("GET http://example.com:000080/a HTTP/1.1\r\nHost: example.com:81\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        // 000000 → 0（显式 0，不是「缺省」）：与 authority :0 一致，与缺省 80 不一致
        parse("GET http://example.com:0/a HTTP/1.1\r\nHost: example.com:000000\r\n\r\n");
        assertThat(fail("GET http://example.com/a HTTP/1.1\r\nHost: example.com:000000\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        // 长度 > 5 位但数值在范围内：00065535 → 65535
        parse("GET http://example.com:65535/a HTTP/1.1\r\nHost: example.com:00065535\r\n\r\n");
        assertThat(fail("GET http://example.com:65535/a HTTP/1.1\r\nHost: example.com:00065536\r\n\r\n").status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

}
