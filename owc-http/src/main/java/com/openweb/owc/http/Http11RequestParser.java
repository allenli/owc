package com.openweb.owc.http;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP/1.1 请求增量解析器（严格模式）。
 *
 * <p>安全规则见 docs/protocol/http11-compliance.md 第 3 节：</p>
 * <ul>
 *   <li>仅接受 CRLF 行结束，裸 CR/LF 一律 400；</li>
 *   <li>TE 与 CL 并存 → 400 并断连；重复 CL 不一致 → 400；</li>
 *   <li>Transfer-Encoding 仅接受单值 chunked（其他编码 → 501）；</li>
 *   <li>拒绝 obs-fold（行首空白续行）、控制字符、非法 token；</li>
 *   <li>HTTP/1.1 必须恰好一个合法 Host 头；</li>
 *   <li>请求目标拒绝反斜杠、空字节、非法 % 编码；解码后消解 dot-segment，越界 → 400；</li>
 *   <li>任何解析错误都携带 {@code closeAfter=true}（错误响应后强制关闭连接）。</li>
 * </ul>
 *
 * <p>解析器不阻塞、不读 Socket：调用方反复喂入 ByteBuffer 直到返回 COMPLETE。
 * 请求体在解析阶段有界缓冲（≤ maxRequestBodySize），超限 413 并断连。</p>
 */
public final class Http11RequestParser {

    public enum ParseResult {
        NEED_MORE_DATA,
        COMPLETE,
        /**
         * 请求头已解析完成，body 未缓冲：调用方须直接消费该请求的固定长度 body 字节
         * （2026-12-26 流式请求体；仅当 {@link BodyStreamPolicy} 返回 true 时出现）。
         */
        BODY_STREAMING
    }

    /**
     * 流式请求体策略（2026-12-26，OWC-DESIGN-012 §8）。
     *
     * <p>请求头解析完成后询问；返回 {@code true} → 解析器不缓冲 body，立即返回
     * {@link ParseResult#BODY_STREAMING} 并停在 {@code BODY_FIXED} 入口，随后由调用方直接读取 socket 字节。
     * 固定长度请求：{@link #contentLength()} 为该 body 的固定长度，调用方直接消费固定数量的字节。
     * {@code Transfer-Encoding: chunked} 请求：{@link #contentLength()} 为 -1，调用方须用
     * {@link ChunkedStreamDecoder} 增量解码 chunked 帧（2026-12-26 新增）。
     * 仅对「Content-Length &gt; 0 或 chunked、无 Expect: 100-continue」的请求询问；
     * 返回 false → 与旧版一致，全量缓冲到 {@code message.body()}。</p>
     */
    @FunctionalInterface
    public interface BodyStreamPolicy {
        boolean streamBody(HttpRequestMessage request);
    }

    private enum State {
        REQUEST_LINE,
        HEADERS,
        BODY_FIXED,
        CHUNK_SIZE,
        CHUNK_DATA,
        CHUNK_CRLF,
        CHUNK_TRAILERS,
        COMPLETE
    }

    private final HttpParserConfig config;
    private final byte[] line;
    private int lineLen;
    private boolean lastWasCR;

    private State state = State.REQUEST_LINE;
    private int headerBytes;
    private int headerCount;
    private long contentLength = -1;
    private boolean chunked;
    private long bodyRemaining;
    private long chunkRemaining;
    private int chunkCrlfState;
    private long bodyTotal;
    private ByteArrayOutputStream bodyBuffer;
    private boolean expectContinuePending;
    /** 流式请求体策略（null → 不启用流式；2026-12-26）。 */
    private BodyStreamPolicy bodyStreamPolicy;
    /** 当前请求是否已进入流式 body 模式（返回 BODY_STREAMING；reset 时清除）。 */
    private boolean streamingBody;

    /** absolute-form 请求目标的 authority（host[:port]）；仅 absolute-form 时使用（用于 Host 一致性校验）。 */
    private boolean absoluteForm;
    private String absoluteAuthority;
    private int absoluteDefaultPort;

    private HttpRequestMessage message;

    public Http11RequestParser(HttpParserConfig config) {
        this.config = config == null ? HttpParserConfig.defaults() : config;
        this.line = new byte[Math.max(this.config.maxRequestLineSize(), this.config.maxHeaderSize())];
    }

    /**
     * 安装流式请求体策略（2026-12-26）。策略在每次请求头解析完成时被询问；返回 true 的请求走
     * {@link ParseResult#BODY_STREAMING}，body 不进入解析器缓冲。
     */
    public void setBodyStreamPolicy(BodyStreamPolicy policy) {
        this.bodyStreamPolicy = policy;
    }

    /**
     * 当前请求的固定 Content-Length（chunked / 无 body 为 -1；固定长度 streaming 模式下为 body 长度；
     * chunked streaming 模式下为 -1，见 {@link #chunkedStreaming()}）。
     */
    public long contentLength() {
        return contentLength;
    }

    /** 当前请求是否为流式 chunked 请求体（{@code Transfer-Encoding: chunked}，body 由调用方增量解码）。 */
    public boolean chunkedStreaming() {
        return streamingBody && chunked;
    }

    /**
     * 喂入一段字节并推进状态机。
     *
     * @return COMPLETE（请求完整）或 NEED_MORE_DATA（需要更多字节）
     * @throws HttpProtocolException 任何协议错误或超限（携带状态码与 closeAfter）
     */
    public ParseResult parse(ByteBuffer in, HttpRequestMessage target) throws HttpProtocolException {
        this.message = target;
        if (state == State.COMPLETE) {
            return ParseResult.COMPLETE;
        }
        while (true) {
            switch (state) {
                case REQUEST_LINE -> {
                    if (!readLine(in, config.maxRequestLineSize(), HttpStatus.URI_TOO_LONG)) {
                        return ParseResult.NEED_MORE_DATA;
                    }
                    onRequestLine(target);
                    resetLineBuffer();
                    state = State.HEADERS;
                }
                case HEADERS -> {
                    if (!readLine(in, config.maxHeaderSize(), HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE)) {
                        return ParseResult.NEED_MORE_DATA;
                    }
                    if (lineLen == 0) {
                        onHeadersComplete(target);
                        resetLineBuffer();
                        if (state == State.COMPLETE) {
                            return ParseResult.COMPLETE;
                        }
                        if (streamingBody) {
                            return ParseResult.BODY_STREAMING;
                        }
                    } else {
                        onHeaderLine(target);
                        resetLineBuffer();
                    }
                }
                case BODY_FIXED -> {
                    if (!in.hasRemaining()) {
                        return ParseResult.NEED_MORE_DATA;
                    }
                    int toCopy = (int) Math.min(in.remaining(), bodyRemaining);
                    byte[] chunk = new byte[toCopy];
                    in.get(chunk);
                    bodyBuffer.write(chunk, 0, toCopy);
                    bodyRemaining -= toCopy;
                    if (bodyRemaining == 0) {
                        target.body(bodyBuffer.toByteArray());
                        state = State.COMPLETE;
                        return ParseResult.COMPLETE;
                    }
                }
                case CHUNK_SIZE -> {
                    if (!readLine(in, config.maxRequestLineSize(), HttpStatus.BAD_REQUEST)) {
                        return ParseResult.NEED_MORE_DATA;
                    }
                    onChunkSizeLine();
                    resetLineBuffer();
                }
                case CHUNK_DATA -> {
                    if (!in.hasRemaining()) {
                        return ParseResult.NEED_MORE_DATA;
                    }
                    int toCopy = (int) Math.min(in.remaining(), chunkRemaining);
                    byte[] chunk = new byte[toCopy];
                    in.get(chunk);
                    bodyBuffer.write(chunk, 0, toCopy);
                    chunkRemaining -= toCopy;
                    bodyTotal += toCopy;
                    if (chunkRemaining == 0) {
                        state = State.CHUNK_CRLF;
                        chunkCrlfState = 0;
                    }
                }
                case CHUNK_CRLF -> {
                    while (in.hasRemaining() && state == State.CHUNK_CRLF) {
                        int b = in.get() & 0xFF;
                        if (chunkCrlfState == 0) {
                            if (b != '\r') {
                                throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                                        "Chunk data not terminated by CRLF");
                            }
                            chunkCrlfState = 1;
                        } else {
                            if (b != '\n') {
                                throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                                        "Chunk data not terminated by CRLF");
                            }
                            chunkCrlfState = 0;
                            state = State.CHUNK_SIZE;
                        }
                    }
                    if (state == State.CHUNK_CRLF) {
                        return ParseResult.NEED_MORE_DATA;
                    }
                }
                case CHUNK_TRAILERS -> {
                    if (!readLine(in, config.maxHeaderSize(), HttpStatus.BAD_REQUEST)) {
                        return ParseResult.NEED_MORE_DATA;
                    }
                    if (lineLen == 0) {
                        target.body(bodyBuffer == null ? new byte[0] : bodyBuffer.toByteArray());
                        resetLineBuffer();
                        state = State.COMPLETE;
                        return ParseResult.COMPLETE;
                    }
                    validateTrailerLine();
                    captureTrailer(target);
                    resetLineBuffer();
                }
                case COMPLETE -> {
                    return ParseResult.COMPLETE;
                }
            }
            if (!in.hasRemaining()) {
                if (state == State.COMPLETE) {
                    return ParseResult.COMPLETE;
                }
                if (state == State.CHUNK_CRLF && chunkCrlfState == 0 && in.remaining() == 0) {
                    // 刚进入 CHUNK_CRLF 且无数据，等待更多
                    return ParseResult.NEED_MORE_DATA;
                }
                if (state == State.BODY_FIXED || state == State.CHUNK_DATA
                        || state == State.CHUNK_SIZE || state == State.CHUNK_TRAILERS) {
                    return ParseResult.NEED_MORE_DATA;
                }
                return ParseResult.NEED_MORE_DATA;
            }
        }
    }

    /** 重置状态以复用（keep-alive 下一请求）。 */
    public void reset() {
        state = State.REQUEST_LINE;
        lineLen = 0;
        lastWasCR = false;
        headerBytes = 0;
        headerCount = 0;
        contentLength = -1;
        chunked = false;
        bodyRemaining = 0;
        chunkRemaining = 0;
        chunkCrlfState = 0;
        bodyTotal = 0;
        bodyBuffer = null;
        expectContinuePending = false;
        streamingBody = false;
        absoluteForm = false;
        absoluteAuthority = null;
        absoluteDefaultPort = 0;
    }

    /** 是否还有进行中的请求（用于连接超时分类：空闲 vs 慢速请求）。 */
    public boolean isInProgress() {
        return state != State.REQUEST_LINE && state != State.COMPLETE
                || lineLen > 0 || headerBytes > 0;
    }

    /** 是否待发送 100 Continue（读取后清除）。 */
    public boolean consumeExpectContinue() {
        if (expectContinuePending) {
            expectContinuePending = false;
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 行读取（严格 CRLF）
    // ------------------------------------------------------------------

    private boolean readLine(ByteBuffer in, int maxLen, HttpStatus limitStatus) throws HttpProtocolException {
        while (in.hasRemaining()) {
            int b = in.get() & 0xFF;
            if (b == '\n') {
                if (!lastWasCR) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Bare LF in request message");
                }
                lastWasCR = false;
                if (lineLen == 0) {
                    return true;
                }
                if (line[lineLen - 1] != '\r') {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Malformed line ending");
                }
                lineLen--;
                return true;
            } else if (b == '\r') {
                if (lastWasCR) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Bare CR in request message");
                }
                lastWasCR = true;
                if (lineLen >= maxLen) {
                    throw new HttpLimitExceededException(limitStatus, "Line exceeds limit: " + maxLen);
                }
                line[lineLen++] = (byte) '\r';
            } else {
                if (lastWasCR) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Bare CR in request message");
                }
                if (lineLen >= maxLen) {
                    throw new HttpLimitExceededException(limitStatus, "Line exceeds limit: " + maxLen);
                }
                line[lineLen++] = (byte) b;
            }
        }
        return false;
    }

    private String lineString() {
        return new String(line, 0, lineLen, StandardCharsets.ISO_8859_1);
    }

    private void resetLineBuffer() {
        lineLen = 0;
        lastWasCR = false;
    }

    // ------------------------------------------------------------------
    // 请求行
    // ------------------------------------------------------------------

    private void onRequestLine(HttpRequestMessage target) throws HttpProtocolException {
        if (lineLen == 0) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Empty request line");
        }
        for (int i = 0; i < lineLen; i++) {
            int b = line[i] & 0xFF;
            if (b < 0x20 || b == 0x7F) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Control character in request line");
            }
            if (b > 0x7E) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Non-ASCII character in request line");
            }
        }
        absoluteForm = false;
        absoluteAuthority = null;
        absoluteDefaultPort = 0;
        String requestLine = lineString();
        int sp1 = requestLine.indexOf(' ');
        if (sp1 < 1) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Malformed request line");
        }
        // 2026-12-26 R9 R9-HTTP-01（RFC 9110 §9.3.2）：一旦从 request-line 识别出方法就立即写入 message，
        // 必须早于版本/target/路径归一化等所有可能抛错的检查。否则 HEAD 的 request-line 阶段错误
        // （400/505，如 HEAD /a%ZZ、HEAD / HTTP/9.9）在 NioConnection.sendErrorAndClose 中 method()==null
        // → 被当作非 HEAD 仍输出消息体；此处提前后 HEAD 错误响应无体且保留 Content-Length。
        String methodToken = requestLine.substring(0, sp1);
        HttpMethod method = isToken(methodToken) ? HttpMethod.fromName(methodToken) : null;
        if (method != null) {
            target.method(method);
        }
        int sp2 = requestLine.indexOf(' ', sp1 + 1);
        if (sp2 < 0) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Malformed request line");
        }
        if (requestLine.indexOf(' ', sp2 + 1) >= 0) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Malformed request line: extra space");
        }
        String rawTarget = requestLine.substring(sp1 + 1, sp2);
        String versionToken = requestLine.substring(sp2 + 1);

        if (!isToken(methodToken)) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid method token");
        }
        if (method == null) {
            throw new HttpProtocolException(HttpStatus.NOT_IMPLEMENTED, "Unsupported method: " + methodToken);
        }

        HttpVersion version = HttpVersion.fromText(versionToken);
        if (version == null) {
            if (versionToken.startsWith("HTTP/")) {
                throw new HttpProtocolException(HttpStatus.HTTP_VERSION_NOT_SUPPORTED,
                        "HTTP version not supported: " + versionToken);
            }
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Malformed HTTP version");
        }

        if (rawTarget.isEmpty() || rawTarget.length() > config.maxRequestLineSize()) {
            throw new HttpLimitExceededException(HttpStatus.URI_TOO_LONG, "Request target too long");
        }
        for (int i = 0; i < rawTarget.length(); i++) {
            char c = rawTarget.charAt(i);
            if (c < 0x21 || c >= 0x7F) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid character in request target");
            }
            if (c == '\\' || c == '#') {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid character in request target");
            }
        }

        String pathPart;
        String query = null;
        if (rawTarget.startsWith("/")) {
            int q = rawTarget.indexOf('?');
            pathPart = q >= 0 ? rawTarget.substring(0, q) : rawTarget;
            query = q >= 0 ? rawTarget.substring(q + 1) : null;
        } else if (rawTarget.regionMatches(true, 0, "http://", 0, 7)) {
            // absolute-form：authority + path；authority 必须与 Host 头一致（Tomcat 10.1 默认 allowHostHeaderMismatch=false）
            int afterScheme = 7;
            int slash = -1;
            for (int i = afterScheme; i < rawTarget.length(); i++) {
                char c = rawTarget.charAt(i);
                if (c == '/' || c == '?') {
                    slash = i;
                    break;
                }
            }
            String authority = rawTarget.substring(afterScheme,
                    slash < 0 ? rawTarget.length() : slash);
            if (parseHostPort(authority) == null) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                        "Invalid authority in absolute-form request target");
            }
            absoluteForm = true;
            absoluteAuthority = authority;
            absoluteDefaultPort = 80;
            if (slash < 0) {
                pathPart = "/";
            } else if (rawTarget.charAt(slash) == '?') {
                pathPart = "/";
                query = rawTarget.substring(slash + 1);
            } else {
                int q = rawTarget.indexOf('?', slash);
                pathPart = q >= 0 ? rawTarget.substring(slash, q) : rawTarget.substring(slash);
                query = q >= 0 ? rawTarget.substring(q + 1) : null;
            }
        } else if ("*".equals(rawTarget) && method == HttpMethod.OPTIONS) {
            pathPart = "*";
        } else {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Unsupported request-target form");
        }

        String normalizedPath;
        if ("*".equals(pathPart)) {
            normalizedPath = "*";
        } else {
            normalizedPath = normalizePath(pathPart);
        }

        target.requestTarget(rawTarget);
        target.path(normalizedPath);
        target.queryString(query);
        target.version(version);
        headerBytes = 0;
        headerCount = 0;
    }

    // ------------------------------------------------------------------
    // 头部
    // ------------------------------------------------------------------

    private void onHeaderLine(HttpRequestMessage target) throws HttpProtocolException {
        if (line[0] == ' ' || line[0] == '\t') {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Obsolete line folding is not accepted");
        }
        int colon = -1;
        for (int i = 0; i < lineLen; i++) {
            if (line[i] == ':') {
                colon = i;
                break;
            }
        }
        if (colon <= 0) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Malformed header line (missing colon)");
        }
        for (int i = 0; i < colon; i++) {
            if (!isTokenByte(line[i] & 0xFF)) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid header name");
            }
        }
        String name = new String(line, 0, colon, StandardCharsets.ISO_8859_1);
        int vs = colon + 1;
        int ve = lineLen;
        while (vs < ve && (line[vs] == ' ' || line[vs] == '\t')) {
            vs++;
        }
        while (ve > vs && (line[ve - 1] == ' ' || line[ve - 1] == '\t')) {
            ve--;
        }
        for (int i = vs; i < ve; i++) {
            int b = line[i] & 0xFF;
            if (b == 0x7F || (b < 0x20 && b != '\t')) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Control character in header value");
            }
        }
        String value = new String(line, vs, ve - vs, StandardCharsets.ISO_8859_1);

        headerCount++;
        if (headerCount > config.maxHeaderCount()) {
            throw new HttpLimitExceededException(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE,
                    "Too many header fields: " + headerCount);
        }
        headerBytes += lineLen + 2;
        if (headerBytes > config.maxHeaderSize()) {
            throw new HttpLimitExceededException(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE,
                    "Header section too large: " + headerBytes);
        }
        target.headers().add(name, value);
    }

    private void validateTrailerLine() throws HttpProtocolException {
        if (line[0] == ' ' || line[0] == '\t') {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid trailer line");
        }
        int colon = -1;
        for (int i = 0; i < lineLen; i++) {
            if (line[i] == ':') {
                colon = i;
                break;
            }
        }
        if (colon <= 0) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid trailer line");
        }
        for (int i = 0; i < colon; i++) {
            if (!isTokenByte(line[i] & 0xFF)) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid trailer name");
            }
        }
        headerCount++;
        if (headerCount > config.maxHeaderCount()) {
            throw new HttpLimitExceededException(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE,
                    "Too many header/trailer fields");
        }
        headerBytes += lineLen + 2;
        if (headerBytes > config.maxHeaderSize()) {
            throw new HttpLimitExceededException(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE,
                    "Header/trailer section too large");
        }
        for (int i = colon + 1; i < lineLen; i++) {
            int b = line[i] & 0xFF;
            if (b == 0x7F || (b < 0x20 && b != '\t')) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Control character in trailer value");
            }
        }
    }

    /**
     * 2026-12-26 第四轮：解析并保存一个已通过格式校验的 HTTP/1.1 chunked trailer 字段（名小写、同名合并
     * {@code ", "}；与 h2 请求 trailers 同规则：连接级/禁字段/非法值 → 400）。
     */
    private void captureTrailer(HttpRequestMessage target) throws HttpProtocolException {
        int colon = -1;
        for (int i = 0; i < lineLen; i++) {
            if (line[i] == ':') {
                colon = i;
                break;
            }
        }
        int vs = colon + 1;
        while (vs < lineLen && (line[vs] == ' ' || line[vs] == '\t')) {
            vs++;
        }
        int ve = lineLen;
        while (ve > vs && (line[ve - 1] == ' ' || line[ve - 1] == '\t')) {
            ve--;
        }
        String name = new String(line, 0, colon, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        String value = new String(line, vs, ve - vs, StandardCharsets.ISO_8859_1);
        try {
            HttpTrailers.validateField(name, value);
        } catch (IllegalArgumentException e) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        target.addTrailerField(name, value);
    }

    private void onHeadersComplete(HttpRequestMessage target) throws HttpProtocolException {
        // --- Host ---
        List<String> hosts = target.headers().values("host");
        if (target.version() == HttpVersion.HTTP_1_1) {
            if (hosts.isEmpty()) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Missing Host header");
            }
            if (hosts.size() > 1) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Multiple Host headers");
            }
        }
        if (hosts.size() > 1) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Multiple Host headers");
        }
        // 2026-12-26 R8 R6-HTTP-20（RFC 9110 §7.2）：Host = uri-host [ ":" port ] —— 结构/端口合法性统一走
        // parseHostPort（旧实现对 a:b、:80、[::1]junk 等宽松放行）。Host 为空（Host:）同样在此 400。
        if (!hosts.isEmpty() && parseHostPort(hosts.get(0)) == null) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid Host header");
        }
        // absolute-form：authority 必须与 Host 一致（Tomcat 10.1 默认 allowHostHeaderMismatch=false → 400）
        if (absoluteForm && !hosts.isEmpty()
                && !hostMatchesAuthority(hosts.get(0), absoluteAuthority, absoluteDefaultPort)) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                    "Host header does not match request target authority");
        }
        // 2026-12-26 R6 审查 H-14：HTTP/1.0 无 Host 时，absolute-form 的 authority 即目标 authority（旧实现丢失 →
        // serverName 变成 socket 地址）。HTTP/1.1 缺 Host 仍按规范 400（已在上面检查）。
        if (absoluteForm && hosts.isEmpty() && target.version() == HttpVersion.HTTP_1_0) {
            target.headers().set("host", absoluteAuthority);
        }

        // --- Content-Length / Transfer-Encoding ---
        List<String> cls = target.headers().values("content-length");
        if (!cls.isEmpty()) {
            for (String v : cls) {
                if (v.indexOf(',') >= 0 || v.isEmpty()) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid Content-Length");
                }
                for (int i = 0; i < v.length(); i++) {
                    char c = v.charAt(i);
                    if (c < '0' || c > '9') {
                        throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid Content-Length");
                    }
                }
                long parsed;
                try {
                    parsed = Long.parseLong(v);
                } catch (NumberFormatException e) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid Content-Length");
                }
                if (contentLength < 0) {
                    contentLength = parsed;
                } else if (contentLength != parsed) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                            "Conflicting Content-Length headers");
                }
            }
            if (contentLength > config.maxRequestBodySize()) {
                throw new HttpLimitExceededException(HttpStatus.PAYLOAD_TOO_LARGE,
                        "Content-Length " + contentLength + " exceeds limit " + config.maxRequestBodySize());
            }
        }

        List<String> tes = target.headers().values("transfer-encoding");
        if (!tes.isEmpty()) {
            if (tes.size() > 1) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Multiple Transfer-Encoding headers");
            }
            String te = tes.get(0).trim();
            if (te.equalsIgnoreCase("chunked")) {
                chunked = true;
            } else {
                throw new HttpProtocolException(HttpStatus.NOT_IMPLEMENTED,
                        "Unsupported Transfer-Encoding: " + te);
            }
            if (target.version() != HttpVersion.HTTP_1_1) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                        "Transfer-Encoding requires HTTP/1.1");
            }
        }
        if (chunked && contentLength >= 0) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                    "Both Transfer-Encoding and Content-Length present (request smuggling vector)");
        }

        // --- Expect ---
        List<String> expects = target.headers().values("expect");
        if (!expects.isEmpty()) {
            if (expects.size() > 1) {
                throw new HttpProtocolException(HttpStatus.EXPECTATION_FAILED, "Multiple Expect headers");
            }
            String expect = expects.get(0).trim();
            if (!expect.equalsIgnoreCase("100-continue")) {
                throw new HttpProtocolException(HttpStatus.EXPECTATION_FAILED,
                        "Unsupported Expect: " + expect);
            }
            target.expectContinue(true);
        }

        boolean bodyExpected = chunked || contentLength > 0;
        if (target.expectContinue() && bodyExpected && target.version() == HttpVersion.HTTP_1_1) {
            expectContinuePending = true;
        }

        // --- 流式请求体（2026-12-26，OWC-DESIGN-012 §8；chunked 流式见 §8.12）---
        // 固定长度或 chunked、无 Expect 的请求可只解析头；body 字节留待调用方直接消费（不缓冲、不复制）。
        // 固定长度 → 调用方直接读固定数量字节；chunked → 调用方用 ChunkedStreamDecoder 增量解码。
        if ((chunked || contentLength > 0) && !target.expectContinue() && bodyStreamPolicy != null
                && bodyStreamPolicy.streamBody(target)) {
            streamingBody = true;
            target.body(new byte[0]);
            if (!chunked) {
                bodyRemaining = contentLength;
            }
            state = State.BODY_FIXED;
            return;
        }

        // --- 进入 body 或完成 ---
        if (chunked) {
            bodyBuffer = new ByteArrayOutputStream(1024);
            bodyTotal = 0;
            state = State.CHUNK_SIZE;
        } else if (contentLength > 0) {
            bodyBuffer = new ByteArrayOutputStream((int) Math.min(contentLength, 64 * 1024));
            bodyRemaining = contentLength;
            state = State.BODY_FIXED;
        } else {
            target.body(new byte[0]);
            state = State.COMPLETE;
        }
    }

    // ------------------------------------------------------------------
    // chunked
    // ------------------------------------------------------------------

    /**
     * 2026-12-26 R7 审查 R7-HTTP-01（H-09 回归）：按 RFC 9112 §7.1 ABNF 严格解析并校验 chunk-size 行：
     *
     * <pre>
     * chunk-size    = 1*HEXDIG
     * chunk-ext     = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )
     * chunk-ext-name = token
     * chunk-ext-val  = token / quoted-string
     * quoted-string  = DQUOTE *( qdtext / quoted-pair ) DQUOTE
     * qdtext         = HTAB / SP / %x21 / %x23-5B / %x5D-7E / obs-text
     * quoted-pair    = "\" ( HTAB / SP / VCHAR / obs-text )
     * </pre>
     *
     * <p>chunk-size 前/后无 {@code ;} 时的 BWS 不接受（如 {@code " 5"}、{@code "5 "} → 400）；chunk-ext 允许
     * {@code BWS ";" BWS} 与前导 BWS（如 {@code "5 ;foo=bar"}、{@code "5\t;foo=bar"}）；name/value 非法字符
     * （CTL、DEL、裸 {@code "}、未闭合引号、token 中的空格等）一律 400。解析器全量路径与
     * {@link ChunkedStreamDecoder} 共用本 helper，保证两个入口一致。</p>
     *
     * @return 解析出的 chunk size（未做累计 body 校验；调用方负责 {@code bodyTotal + size} 限额）
     */
    static long parseChunkSizeLine(String lineText, long maxBodyBytes) throws HttpProtocolException {
        int n = lineText.length();
        int i = 0;
        while (i < n && isHexDigit(lineText.charAt(i))) {
            i++;
        }
        int digits = i;
        if (digits == 0 || digits > 16) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid chunk size");
        }
        long size = 0;
        for (int k = 0; k < digits; k++) {
            int d = hexValue(lineText.charAt(k));
            // 2026-12-26 R6 审查 H-15：16 位十六进制可溢出 long 成负数 → 旧实现后续 NegativeArraySizeException；
            // 超 Long.MAX_VALUE 一律 400（任意合理 maxRequestBodySize 下都应拒绝，而非 413/崩溃）。
            if (size > (Long.MAX_VALUE - d) / 16) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Chunk size overflow");
            }
            size = (size << 4) | d;
            if (size > maxBodyBytes) {
                throw new HttpLimitExceededException(HttpStatus.PAYLOAD_TOO_LARGE, "Chunk size exceeds limit");
            }
        }
        // chunk-ext = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )
        while (i < n) {
            while (i < n && isBws(lineText.charAt(i))) {
                i++;
            }
            // 后面没有 ";" 的 BWS（如 "5 " / "5\t"）不是合法 chunk-ext → 400（保持 H-09）。
            if (i >= n || lineText.charAt(i) != ';') {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid chunk extension");
            }
            i++;
            while (i < n && isBws(lineText.charAt(i))) {
                i++;
            }
            int nameStart = i;
            while (i < n && isTokenByte(lineText.charAt(i))) {
                i++;
            }
            if (i == nameStart) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid chunk extension name");
            }
            int afterName = i;
            while (i < n && isBws(lineText.charAt(i))) {
                i++;
            }
            if (i < n && lineText.charAt(i) == '=') {
                i++;
                while (i < n && isBws(lineText.charAt(i))) {
                    i++;
                }
                if (i >= n) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Missing chunk extension value");
                }
                if (lineText.charAt(i) == '"') {
                    i = skipQuotedString(lineText, i);
                } else {
                    int valueStart = i;
                    while (i < n && isTokenByte(lineText.charAt(i))) {
                        i++;
                    }
                    if (i == valueStart) {
                        throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid chunk extension value");
                    }
                }
            } else {
                // 无 "="：回到 name 末尾；下一轮先消费 ";" 前 BWS（无 ";" 的尾随 BWS 仍会 400）。
                i = afterName;
            }
        }
        return size;
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        return c - 'A' + 10;
    }

    private static boolean isBws(char c) {
        return c == ' ' || c == '\t';
    }

    /**
     * 严格校验并跳过 quoted-string（RFC 9112 §7.1 / RFC 9110 §5.6.4）：
     * {@code DQUOTE *( qdtext / quoted-pair ) DQUOTE}；qdtext 允许 HTAB / SP / %x21 / %x23-5B / %x5D-7E / obs-text，
     * quoted-pair 允许 {@code "\"} 后跟 HTAB / SP / VCHAR / obs-text。其他 CTL/DEL、裸引号未闭合 → 400。
     *
     * @param start 开头 DQUOTE 的下标
     * @return 闭合 DQUOTE 之后的下标
     */
    private static int skipQuotedString(String s, int start) throws HttpProtocolException {
        int n = s.length();
        int i = start + 1;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '"') {
                return i + 1;
            }
            if (c == '\\') {
                i++;
                if (i >= n) {
                    break;
                }
                char e = s.charAt(i);
                boolean allowed = e == '\t' || e == ' ' || (e >= 0x21 && e <= 0x7E) || (e >= 0x80 && e <= 0xFF);
                if (!allowed) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                            "Invalid quoted-pair in chunk extension");
                }
                i++;
                continue;
            }
            // qdtext = HTAB / SP / %x21 / %x23-5B / %x5D-7E / obs-text（DQUOTE 与 "\" 已在前分支处理）
            boolean qdtext = c == '\t' || c == ' ' || c == 0x21 || (c >= 0x23 && c <= 0x5B)
                    || (c >= 0x5D && c <= 0x7E) || (c >= 0x80 && c <= 0xFF);
            if (!qdtext) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                        "Invalid character in chunk extension quoted-string");
            }
            i++;
        }
        throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                "Unterminated quoted-string in chunk extension");
    }

    private void onChunkSizeLine() throws HttpProtocolException {
        long size = parseChunkSizeLine(lineString(), config.maxRequestBodySize());
        if (size == 0) {
            state = State.CHUNK_TRAILERS;
            return;
        }
        if (size > config.maxRequestBodySize() - bodyTotal) {
            throw new HttpLimitExceededException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "Chunked body exceeds limit " + config.maxRequestBodySize());
        }
        chunkRemaining = size;
        state = State.CHUNK_DATA;
    }

    // ------------------------------------------------------------------
    // 路径规范化（解码 + dot-segment 消解）
    // ------------------------------------------------------------------

    public static String normalizePath(String rawPath) throws HttpProtocolException {
        if (!rawPath.startsWith("/")) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Path must start with '/'");
        }
        // 2026-12-26 性能优化（Tier 1）：常见「已规范化」路径快路径。
        // 条件：纯可打印 ASCII（0x20..0x7E，与原 else 分支允许范围一致）、无 '%'（无需百分号解码/UTF-8 校验）、
        // 无 '\'（旧实现拒绝）、无 '.'（因而无 "." / ".." 段）、无 "//"（旧实现会折叠空段）→ 旧实现必然原样返回。
        // 其它任何输入仍走下方原始严格路径（解码 / dot-segment / 校验逻辑完全没有改动）。
        boolean simple = true;
        char prev = 0;
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            if (c == '%' || c == '\\' || c == '.' || c < 0x20 || c >= 0x7F || (c == '/' && prev == '/')) {
                simple = false;
                break;
            }
            prev = c;
        }
        if (simple) {
            return rawPath;
        }
        byte[] decoded = new byte[rawPath.length()];
        int n = 0;
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            if (c == '%') {
                if (i + 2 >= rawPath.length()) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid percent encoding");
                }
                int hi = Character.digit(rawPath.charAt(i + 1), 16);
                int lo = Character.digit(rawPath.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid percent encoding");
                }
                int b = (hi << 4) | lo;
                if (b == 0) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "NUL byte in path");
                }
                if (b == '/') {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Encoded slash in path rejected");
                }
                if (b == '\\') {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Backslash in path rejected");
                }
                if (b < 0x20 || b == 0x7F) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Control character in path");
                }
                decoded[n++] = (byte) b;
                i += 2;
            } else {
                if (c == '\\') {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Backslash in path rejected");
                }
                if (c < 0x20 || c >= 0x7F) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid character in path");
                }
                decoded[n++] = (byte) c;
            }
        }
        String path;
        try {
            path = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(decoded, 0, n)).toString();
        } catch (CharacterCodingException e) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid UTF-8 in path");
        }

        boolean trailingSlash = path.endsWith("/");
        Deque<String> stack = new ArrayDeque<>();
        for (String seg : path.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (stack.isEmpty()) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                            "Path traversal rejected: " + rawPath);
                }
                stack.removeLast();
            } else {
                stack.addLast(seg);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String seg : stack) {
            sb.append('/').append(seg);
        }
        if (sb.length() == 0) {
            return "/";
        }
        if (trailingSlash) {
            sb.append('/');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 字符校验辅助
    // ------------------------------------------------------------------

    static boolean isTokenByte(int b) {
        if (b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9') {
            return true;
        }
        return switch (b) {
            case '!', '#', '$', '%', '&', '\'', '*', '+', '-', '.', '^', '_', '`', '|', '~' -> true;
            default -> false;
        };
    }

    private static boolean isToken(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > 0x7F || !isTokenByte(c)) {
                return false;
            }
        }
        return true;
    }

    /** 解析 host[:port]（含 `[IPv6]:port`）；非法返回 null。端口为空（`host:`）按缺省端口处理（port=-1）。 */
    private static HostPort parseHostPort(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        if (s.isEmpty() || s.length() > 255) {
            return null;
        }
        String host;
        int port = -1;
        if (s.charAt(0) == '[') {
            int close = s.indexOf(']');
            if (close < 0) {
                return null;
            }
            host = s.substring(0, close + 1);
            String rest = s.substring(close + 1);
            if (!rest.isEmpty()) {
                if (rest.charAt(0) != ':' || !isValidHost(host)) {
                    return null;
                }
                String portText = rest.substring(1);
                if (!portText.isEmpty()) {
                    port = parsePort(portText);
                    if (port < 0) {
                        return null;
                    }
                }
            } else if (!isValidHost(host)) {
                return null;
            }
        } else {
            int colon = s.indexOf(':');
            if (colon >= 0) {
                host = s.substring(0, colon);
                String portText = s.substring(colon + 1);
                if (!portText.isEmpty()) {
                    port = parsePort(portText);
                    if (port < 0) {
                        return null;
                    }
                }
            } else {
                host = s;
            }
            if (!isValidHost(host)) {
                return null;
            }
        }
        return new HostPort(host, port);
    }

    /**
     * 解析端口数字（RFC 3986 §3.2.3 `port = *DIGIT`；0–65535）。前导零合法并按数值解析（`000080` → 80，
     * 不因长度 &gt; 5 误拒）；非数字或数值越界返回 -1。空端口由调用方按缺省端口处理（不调用本方法）。
     */
    private static int parsePort(String s) {
        if (s == null || s.isEmpty()) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
            // 逐位即早退，避免超长前导零/超长数字串导致 int 溢出（value 始终 ≤ 655359）。
            if (value > 65535) {
                return -1;
            }
        }
        return value;
    }

    /**
     * absolute-form 的 authority 与 Host 头是否指向同一主机/端口（Tomcat 10.1 默认
     * {@code allowHostHeaderMismatch=false}：不一致 → 400）。缺省端口按 scheme 默认（http=80）。
     */
    private static boolean hostMatchesAuthority(String hostHeader, String authority, int defaultPort) {
        HostPort host = parseHostPort(hostHeader);
        HostPort target = parseHostPort(authority);
        if (host == null || target == null) {
            return false;
        }
        if (!host.host().equalsIgnoreCase(target.host())) {
            return false;
        }
        int hostPort = host.port() >= 0 ? host.port() : defaultPort;
        int targetPort = target.port() >= 0 ? target.port() : defaultPort;
        return hostPort == targetPort;
    }

    private record HostPort(String host, int port) {
    }

    /**
     * 2026-12-26 R8 R6-HTTP-20（RFC 9110 §7.2 / §7.5）：Host = uri-host [ ":" port ]；uri-host = IP-literal /
     * IPv4address / reg-name（RFC 3986 §3.2.2）。校验裸 host（不含端口；IP-literal 含方括号）。
     * 端口为 0–65535 的十进制数字；RFC 3986 §3.2.3 {@code port = *DIGIT} 允许空端口（`host:`）与前导零
     * （按数值解析，如 `000080` → 80）。host[:port] 结构由 {@link #parseHostPort} 校验。
     */
    private static boolean isValidHost(String host) {
        if (host == null || host.isEmpty() || host.length() > 255) {
            return false;
        }
        if (host.charAt(0) == '[') {
            return isValidIpLiteral(host);
        }
        return isValidRegName(host);
    }

    /** IP-literal = "[" ( IPv6address / IPvFuture ) "]"（RFC 3986 §3.2.2）。 */
    private static boolean isValidIpLiteral(String host) {
        if (host.length() < 4 || host.charAt(host.length() - 1) != ']') {
            return false;
        }
        String inner = host.substring(1, host.length() - 1);
        if (inner.isEmpty() || inner.length() > 45) {
            return false;
        }
        if (inner.charAt(0) == 'v' || inner.charAt(0) == 'V') {
            // IPvFuture = "v" 1*HEXDIG "." 1*( unreserved / sub-delims / ":" )
            int dot = inner.indexOf('.');
            if (dot < 2 || dot == inner.length() - 1) {
                return false;
            }
            for (int i = 1; i < dot; i++) {
                if (!isHexDigit(inner.charAt(i))) {
                    return false;
                }
            }
            for (int i = dot + 1; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (!(isUnreserved(c) || isSubDelim(c) || c == ':')) {
                    return false;
                }
            }
            return true;
        }
        return isValidIpv6(inner);
    }

    /** reg-name = *( unreserved / pct-encoded / sub-delims )（非空；RFC 3986 §3.2.2）。 */
    private static boolean isValidRegName(String host) {
        if (host.isEmpty()) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (isUnreserved(c) || isSubDelim(c)) {
                continue;
            }
            if (c == '%') {
                if (i + 2 >= host.length() || !isHexDigit(host.charAt(i + 1))
                        || !isHexDigit(host.charAt(i + 2))) {
                    return false;
                }
                i += 2;
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean isUnreserved(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '-' || c == '.' || c == '_' || c == '~';
    }

    private static boolean isSubDelim(char c) {
        return c == '!' || c == '$' || c == '&' || c == '\'' || c == '(' || c == ')'
                || c == '*' || c == '+' || c == ',' || c == ';' || c == '=';
    }

    /** IPv6address（RFC 3986 §3.2.2 / RFC 4291）：8 组 16 位十六进制，至多一次 "::" 压缩，末位可内嵌 IPv4。 */
    private static boolean isValidIpv6(String s) {
        if (s.isEmpty() || s.length() > 45) {
            return false;
        }
        int dc = s.indexOf("::");
        if (dc >= 0 && s.indexOf("::", dc + 2) >= 0) {
            return false;
        }
        String head = dc >= 0 ? s.substring(0, dc) : s;
        String tail = dc >= 0 ? s.substring(dc + 2) : "";
        if (dc < 0) {
            // 无 "::"：必须恰好 8 组（末组可内嵌 IPv4 = 2 组）
            return countIpv6Groups(head, true) == 8;
        }
        int hg = countIpv6Groups(head, false);
        int tg = countIpv6Groups(tail, true);
        if (hg < 0 || tg < 0) {
            return false;
        }
        return hg + tg < 8;
    }

    /** 数 IPv6 组数；非法返回 -1。allowIpv4Tail 仅对整段末位生效。 */
    private static int countIpv6Groups(String part, boolean allowIpv4Tail) {
        if (part.isEmpty()) {
            return 0;
        }
        String[] groups = part.split(":", -1);
        int count = 0;
        for (int i = 0; i < groups.length; i++) {
            String g = groups[i];
            if (g.isEmpty()) {
                return -1;
            }
            boolean last = i == groups.length - 1;
            if (allowIpv4Tail && last && g.indexOf('.') >= 0) {
                if (!isValidIpv4(g)) {
                    return -1;
                }
                count += 2;
                continue;
            }
            if (g.length() > 4) {
                return -1;
            }
            for (int j = 0; j < g.length(); j++) {
                if (!isHexDigit(g.charAt(j))) {
                    return -1;
                }
            }
            count++;
        }
        return count;
    }

    /** IPv4address = dec-octet "." dec-octet "." dec-octet "." dec-octet（RFC 3986 §3.2.2；禁前导零）。 */
    private static boolean isValidIpv4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return false;
            }
            if (p.length() > 1 && p.charAt(0) == '0') {
                return false;
            }
            int v = 0;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
                v = v * 10 + (c - '0');
            }
            if (v > 255) {
                return false;
            }
        }
        return true;
    }

    /**
     * 流式请求体的增量 chunked 帧解码器（2026-12-26，OWC-DESIGN-012 §8.12）。
     *
     * <p>供连接器在流式请求体（Poller 线程）上实时解码 {@code Transfer-Encoding: chunked} 帧，不缓冲
     * 完整 body。与解析器既有全量 chunked 路径同一套校验规则：</p>
     * <ul>
     *   <li>严格 CRLF 行结束；chunk-size 行十六进制 1..16 位（可带 {@code ;ext} 扩展）；非法 → 400；</li>
     *   <li>单个 chunk size 或累计解码后 body 超过 {@code maxRequestBodySize} → 413（{@link HttpLimitExceededException}）；</li>
     *   <li>chunk 数据后必须是 CRLF；trailer 行按请求头同规则校验（数量 / 字节数上限沿用解析器配置）；</li>
     *   <li>遇到 {@code 0\r\n[trailers]\r\n} 即完成；其后（同一读缓冲中）的剩余字节属于管线化的下一请求，
     *       经 {@link #feed(byte[], int, int)} 返回的消费长度归还调用方。</li>
     * </ul>
     *
     * <p>线程模型：单线程独占（连接器的流式读路径），非线程安全。{@link #feed} 的输出缓冲在下次
     * {@code feed} 前有效，调用方须在下次调用前拷贝 / 入队。</p>
     */
    public static final class ChunkedStreamDecoder {

        private enum State {
            CHUNK_SIZE,
            CHUNK_DATA,
            CHUNK_CRLF,
            TRAILERS,
            DONE
        }

        private final int maxChunkLineBytes;
        private final int maxTrailerLineBytes;
        private final int maxTrailerCount;
        private final int maxTrailerBytes;
        private final long maxBodyBytes;
        private final byte[] line;
        private int lineLen;
        private boolean lastWasCR;
        private State state = State.CHUNK_SIZE;
        private long chunkRemaining;
        private long bodyTotal;
        private int chunkCrlfState;
        private int trailerCount;
        private int trailerBytes;
        private byte[] output = new byte[0];
        private int outputLen;
        /** chunked 流式请求的 trailer 字段（2026-12-26 第四轮；名小写、同名合并；终止后由 NioConnection 取走）。 */
        private final Map<String, String> trailers = new LinkedHashMap<>();

        public ChunkedStreamDecoder(HttpParserConfig config) {
            HttpParserConfig c = config == null ? HttpParserConfig.defaults() : config;
            this.maxChunkLineBytes = Math.max(1, c.maxRequestLineSize());
            this.maxTrailerLineBytes = Math.max(1, c.maxHeaderSize());
            this.maxTrailerCount = c.maxHeaderCount();
            this.maxTrailerBytes = c.maxHeaderSize();
            this.maxBodyBytes = c.maxRequestBodySize();
            this.line = new byte[Math.max(maxChunkLineBytes, maxTrailerLineBytes)];
        }

        /** 是否已到达 chunked 终止（0 chunk + 空 trailer 行）。 */
        public boolean isDone() {
            return state == State.DONE;
        }

        /** 已解析的请求 trailer 字段（不可变；无 → 空 map）；终止（{@link #isDone()}）后完整。 */
        public Map<String, String> trailerFields() {
            return trailers.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(trailers));
        }

        /** 累计解码后的 body 字节数（用于限额 / 诊断）。 */
        public long bodyBytes() {
            return bodyTotal;
        }

        /** 本次 {@link #feed} 的解码输出缓冲（有效长度见 {@link #outputLength()}；下次 feed 前有效）。 */
        public byte[] output() {
            return output;
        }

        /** 本次 {@link #feed} 解码出的 body 字节数。 */
        public int outputLength() {
            return outputLen;
        }

        /**
         * 喂入原始 chunked 帧字节，解码结果写入 {@link #output()}。
         *
         * @return 本次消费的输入字节数；当 {@link #isDone()} 为 true 且返回值 &lt; len 时，
         *         {@code data[off + consumed, off + len)} 是 chunked 终止之后的字节（管线化下一请求），
         *         调用方须保留。
         * @throws HttpProtocolException 畸形 chunk / trailer（400）或超过 {@code maxRequestBodySize}（413）
         */
        public int feed(byte[] data, int off, int len) throws HttpProtocolException {
            if (data == null || len <= 0) {
                output = new byte[0];
                outputLen = 0;
                return 0;
            }
            byte[] out = new byte[len];
            int outLen = 0;
            int i = off;
            int end = off + len;
            while (i < end) {
                switch (state) {
                    case CHUNK_SIZE -> {
                        int b = data[i++] & 0xFF;
                        if (readLineByte(b, maxChunkLineBytes, "chunk size")) {
                            onChunkSizeLine();
                            resetLine();
                        }
                    }
                    case CHUNK_DATA -> {
                        int n = (int) Math.min(end - i, chunkRemaining);
                        System.arraycopy(data, i, out, outLen, n);
                        i += n;
                        outLen += n;
                        bodyTotal += n;
                        chunkRemaining -= n;
                        if (chunkRemaining == 0) {
                            state = State.CHUNK_CRLF;
                            chunkCrlfState = 0;
                        }
                    }
                    case CHUNK_CRLF -> {
                        int b = data[i++] & 0xFF;
                        if (chunkCrlfState == 0) {
                            if (b != '\r') {
                                throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                                        "Chunk data not terminated by CRLF");
                            }
                            chunkCrlfState = 1;
                        } else {
                            if (b != '\n') {
                                throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                                        "Chunk data not terminated by CRLF");
                            }
                            chunkCrlfState = 0;
                            state = State.CHUNK_SIZE;
                        }
                    }
                    case TRAILERS -> {
                        int b = data[i++] & 0xFF;
                        if (readLineByte(b, maxTrailerLineBytes, "trailer")) {
                            if (lineLen == 0) {
                                state = State.DONE;
                                resetLine();
                                output = out;
                                outputLen = outLen;
                                return i - off;
                            }
                            validateTrailerLine();
                            captureTrailerLine();
                            trailerCount++;
                            trailerBytes += lineLen + 2;
                            resetLine();
                        }
                    }
                    case DONE -> {
                        output = out;
                        outputLen = outLen;
                        return i - off;
                    }
                }
            }
            output = out;
            outputLen = outLen;
            return i - off;
        }

        private void resetLine() {
            lineLen = 0;
            lastWasCR = false;
        }

        /** 逐字节读取一行（严格 CRLF）；行完整返回 true。语义与解析器 {@code readLine} 一致。 */
        private boolean readLineByte(int b, int maxLen, String what) throws HttpProtocolException {
            if (b == '\n') {
                if (!lastWasCR) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Bare LF in request message");
                }
                lastWasCR = false;
                if (lineLen == 0) {
                    return true;
                }
                if (line[lineLen - 1] != '\r') {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Malformed line ending");
                }
                lineLen--;
                return true;
            }
            if (b == '\r') {
                if (lastWasCR) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Bare CR in request message");
                }
                lastWasCR = true;
                if (lineLen >= maxLen) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                            "Chunked " + what + " line exceeds limit: " + maxLen);
                }
                line[lineLen++] = (byte) '\r';
                return false;
            }
            if (lastWasCR) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Bare CR in request message");
            }
            if (lineLen >= maxLen) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST,
                        "Chunked " + what + " line exceeds limit: " + maxLen);
            }
            line[lineLen++] = (byte) b;
            return false;
        }

        /** chunk-size 行解析（与解析器 {@code onChunkSizeLine} 共用 {@link Http11RequestParser#parseChunkSizeLine}）：非法 → 400；超限 → 413。 */
        private void onChunkSizeLine() throws HttpProtocolException {
            String lineText = new String(line, 0, lineLen, StandardCharsets.ISO_8859_1);
            long size = parseChunkSizeLine(lineText, maxBodyBytes);
            if (size == 0) {
                state = State.TRAILERS;
                return;
            }
            if (size > maxBodyBytes - bodyTotal) {
                throw new HttpLimitExceededException(HttpStatus.PAYLOAD_TOO_LARGE,
                        "Chunked body exceeds limit " + maxBodyBytes);
            }
            chunkRemaining = size;
            state = State.CHUNK_DATA;
        }

        /** 2026-12-26 第四轮：保存已通过格式校验的 trailer 字段（与解析器 captureTrailer 同规则）。 */
        private void captureTrailerLine() throws HttpProtocolException {
            int colon = -1;
            for (int k = 0; k < lineLen; k++) {
                if (line[k] == ':') {
                    colon = k;
                    break;
                }
            }
            int vs = colon + 1;
            while (vs < lineLen && (line[vs] == ' ' || line[vs] == '\t')) {
                vs++;
            }
            int ve = lineLen;
            while (ve > vs && (line[ve - 1] == ' ' || line[ve - 1] == '\t')) {
                ve--;
            }
            String name = new String(line, 0, colon, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
            String value = new String(line, vs, ve - vs, StandardCharsets.ISO_8859_1);
            try {
                HttpTrailers.validateField(name, value);
            } catch (IllegalArgumentException e) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
            trailers.merge(name, value, (a, b) -> a + ", " + b);
        }

        /** trailer 行校验（同解析器 {@code validateTrailerLine}，数量 / 字节数上限按 trailer 段单独累计）。 */
        private void validateTrailerLine() throws HttpProtocolException {
            if (line[0] == ' ' || line[0] == '\t') {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid trailer line");
            }
            int colon = -1;
            for (int k = 0; k < lineLen; k++) {
                if (line[k] == ':') {
                    colon = k;
                    break;
                }
            }
            if (colon <= 0) {
                throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid trailer line");
            }
            for (int k = 0; k < colon; k++) {
                if (!isTokenByte(line[k] & 0xFF)) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Invalid trailer name");
                }
            }
            if (trailerCount + 1 > maxTrailerCount) {
                throw new HttpLimitExceededException(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE,
                        "Too many trailer fields");
            }
            if (trailerBytes + lineLen + 2 > maxTrailerBytes) {
                throw new HttpLimitExceededException(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE,
                        "Trailer section too large");
            }
            for (int k = colon + 1; k < lineLen; k++) {
                int b = line[k] & 0xFF;
                if (b == 0x7F || (b < 0x20 && b != '\t')) {
                    throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Control character in trailer value");
                }
            }
        }
    }
}
