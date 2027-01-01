package com.openweb.owc.http;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.List;

/**
 * HTTP/1.1 响应序列化器。
 *
 * <p>职责：状态行、头部（Date/Server/Connection/Content-Length 统一管理）、
 * 响应体（定长或 chunked）。响应头值中的 CR/LF 一律拒绝（响应拆分防御）。</p>
 *
 * <p>2026-12-26 性能优化（Tier 1，不改语义）：单遍遍历 {@link HttpHeaders} 条目（校验 + 写出），
 * 不再构造 {@code ArrayList<String[]>}、不再逐头 {@code names()/values()/toLowerCase}；头块用
 * {@link StringBuilder} 一次拼装并按 ISO-8859-1 编码一次（与旧 {@code writeAscii} 的
 * {@code String.getBytes(ISO_8859_1)} 字节完全一致，含非 Latin-1 字符替换为 '?' 的行为）；
 * 定长响应把「头块 + body」一次组装，避免旧实现 body 的二次复制。校验规则/顺序/错误消息不变。</p>
 */
public final class Http11ResponseWriter {

    private static final String CRLF = "\r\n";
    private static final byte[] EMPTY = new byte[0];
    private static final byte[] CHUNK_TAIL = "\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] ZERO_CHUNK = "0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    private Http11ResponseWriter() {
    }

    /** 定长响应序列化（非 HEAD）。 */
    public static byte[] serialize(HttpResponseMessage response, HttpVersion version,
                                   boolean keepAlive, String serverHeader) {
        return serialize(response, version, keepAlive, serverHeader, false, false);
    }

    /**
     * 序列化响应。
     *
     * @param headRequest 为 true 时输出 Content-Length 但不输出响应体
     * @param chunked     为 true 时使用 chunked 传输编码（与 Content-Length 互斥）
     */
    public static byte[] serialize(HttpResponseMessage response, HttpVersion version, boolean keepAlive,
                                   String serverHeader, boolean headRequest, boolean chunked) {
        return serialize(response, version, keepAlive, serverHeader, headRequest, chunked, Map.of());
    }

    /**
     * 序列化响应（2026-12-26 第四轮）：{@code trailers} 非空 → 以 chunked 编码发送响应体 + 尾部 trailers
     * （Servlet 4.0 {@code setTrailerFields}；HTTP/1.1；调用方保证 {@code chunked = true}、names 已小写）。
     * 无 trailers 时输出与旧重载逐字节相同。
     */
    public static byte[] serialize(HttpResponseMessage response, HttpVersion version, boolean keepAlive,
                                   String serverHeader, boolean headRequest, boolean chunked,
                                   Map<String, String> trailers) {
        if (response.hasFileBody()) {
            // 文件体（sendfile）：常规序列化无法携带文件内容 → 仅序列化头（Content-Length 取文件长度）；
            // 调用方须用 serializeFileHeaders + FileChannel.transferTo 写体（NioConnection）。
            return serializeFileHeaders(response, version, keepAlive, serverHeader);
        }
        HttpVersion effectiveVersion = version == null ? HttpVersion.HTTP_1_1 : version;
        validateReasonPhrase(response.reasonPhrase());
        byte[] body = response.body() == null ? EMPTY : response.body();
        boolean bodyForbidden = response.bodyForbidden();
        // headers 字段固定为 HttpHeaders（HttpResponseMessage.headersImpl() 包内强类型视图，无强制转换）。
        HttpHeaders headers = response.headersImpl();

        String declaredLength = null;
        StringBuilder sb = new StringBuilder(256 + body.length + headers.size() * 48);
        sb.append(effectiveVersion.text()).append(' ').append(response.statusCode()).append(' ')
                .append(response.reasonPhrase()).append(CRLF);
        for (HttpHeaders.Entry entry : headers.entries()) {
            String key = entry.key;
            if (isManagedHeader(key)) {
                // 与旧实现一致：被统一管理的头不进入 passthrough、不做 validate；仅记录 Content-Length 的首值（HEAD 用）。
                if (declaredLength == null && "content-length".equals(key)) {
                    List<String> values = entry.values;
                    if (!values.isEmpty()) {
                        declaredLength = values.get(0);
                    }
                }
                continue;
            }
            String name = entry.name;
            boolean nameChecked = false;
            for (String value : entry.values) {
                validateHeaderValue(name, value, !nameChecked);
                nameChecked = true;
                sb.append(name).append(": ").append(value).append(CRLF);
            }
        }
        sb.append("Date: ").append(HttpDate.now()).append(CRLF);
        if (serverHeader != null && !serverHeader.isEmpty()) {
            validateServerHeader(serverHeader);
            sb.append("Server: ").append(serverHeader).append(CRLF);
        }
        if (!keepAlive) {
            sb.append("Connection: close").append(CRLF);
        } else if (effectiveVersion == HttpVersion.HTTP_1_0) {
            sb.append("Connection: keep-alive").append(CRLF);
        }

        if (bodyForbidden) {
            // 1xx/204/304：无体、无 Content-Length
            sb.append(CRLF);
            return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        }
        if (chunked) {
            byte[] trailerBytes = trailerBytes(trailers);
            sb.append("Transfer-Encoding: chunked").append(CRLF).append(CRLF);
            byte[] headerBytes = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
            if (headRequest) {
                // 2026-12-26 R6 审查 H-17：HEAD 不得有任何消息体（含零块）；仅发头部（旧实现多发 "0\r\n\r\n"）。
                return headerBytes;
            }
            if (body.length == 0) {
                if (trailerBytes == null) {
                    return concat(headerBytes, ZERO_CHUNK, null, 0);
                }
                return join(headerBytes, "0\r\n".getBytes(StandardCharsets.ISO_8859_1), trailerBytes,
                        CRLF.getBytes(StandardCharsets.ISO_8859_1));
            }
            byte[] hex = (Integer.toHexString(body.length) + CRLF).getBytes(StandardCharsets.ISO_8859_1);
            if (trailerBytes == null) {
                return concat(headerBytes, hex, body, CHUNK_TAIL.length);
            }
            return join(headerBytes, hex, body, "\r\n0\r\n".getBytes(StandardCharsets.ISO_8859_1),
                    trailerBytes, CRLF.getBytes(StandardCharsets.ISO_8859_1));
        }
        long contentLength = body.length;
        if (headRequest && declaredLength != null) {
            try {
                contentLength = Long.parseLong(declaredLength.trim());
            } catch (NumberFormatException ignored) {
                contentLength = body.length;
            }
        }
        sb.append("Content-Length: ").append(contentLength).append(CRLF).append(CRLF);
        byte[] headerBytes = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        if (headRequest || body.length == 0) {
            return headerBytes;
        }
        byte[] out = new byte[headerBytes.length + body.length];
        System.arraycopy(headerBytes, 0, out, 0, headerBytes.length);
        System.arraycopy(body, 0, out, headerBytes.length, body.length);
        return out;
    }

    /**
     * sendfile：只序列化响应头（{@code Content-Length} = {@link HttpResponseMessage#fileBodyLength()}），
     * 不输出响应体；调用方随后用 {@code FileChannel.transferTo} 写出文件区间（2026-12-25）。
     */
    public static byte[] serializeFileHeaders(HttpResponseMessage response, HttpVersion version,
                                              boolean keepAlive, String serverHeader) {
        HttpVersion effectiveVersion = version == null ? HttpVersion.HTTP_1_1 : version;
        validateReasonPhrase(response.reasonPhrase());
        HttpHeaders headers = response.headersImpl();
        StringBuilder sb = new StringBuilder(256 + headers.size() * 48);
        sb.append(effectiveVersion.text()).append(' ').append(response.statusCode()).append(' ')
                .append(response.reasonPhrase()).append(CRLF);
        for (HttpHeaders.Entry entry : headers.entries()) {
            if (isManagedHeader(entry.key)) {
                continue;
            }
            String name = entry.name;
            boolean nameChecked = false;
            for (String value : entry.values) {
                validateHeaderValue(name, value, !nameChecked);
                nameChecked = true;
                sb.append(name).append(": ").append(value).append(CRLF);
            }
        }
        sb.append("Date: ").append(HttpDate.now()).append(CRLF);
        if (serverHeader != null && !serverHeader.isEmpty()) {
            validateServerHeader(serverHeader);
            sb.append("Server: ").append(serverHeader).append(CRLF);
        }
        if (!keepAlive) {
            sb.append("Connection: close").append(CRLF);
        } else if (effectiveVersion == HttpVersion.HTTP_1_0) {
            sb.append("Connection: keep-alive").append(CRLF);
        }
        if (response.bodyForbidden()) {
            sb.append(CRLF);
            return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        }
        sb.append("Content-Length: ").append(response.fileBodyLength()).append(CRLF).append(CRLF);
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * R4（2026-12-27）：HTTP/1.1 应用层流式响应的首块（状态行 + 响应头，不含消息体）。
     *
     * <p>与整包 {@link #serialize} 共用同一套响应头校验（CR/LF/CTL / token 名 / Server / reason-phrase）
     * 与管理头规则；区别仅在定界：{@code chunked=true} → {@code Transfer-Encoding: chunked}（忽略已声明的
     * Content-Length），否则按调用方已校验的 {@code declaredContentLength} 输出 {@code Content-Length}
     * （定长流式：应用显式声明长度且未声明 trailers）。首块发送后状态/头不可再改（已 commit）。</p>
     */
    public static byte[] serializeStreamingHeaders(HttpResponseMessage response, HttpVersion version,
                                                   boolean keepAlive, String serverHeader,
                                                   boolean chunked, long declaredContentLength) {
        HttpVersion effectiveVersion = version == null ? HttpVersion.HTTP_1_1 : version;
        validateReasonPhrase(response.reasonPhrase());
        HttpHeaders headers = response.headersImpl();
        StringBuilder sb = new StringBuilder(256 + headers.size() * 48);
        sb.append(effectiveVersion.text()).append(' ').append(response.statusCode()).append(' ')
                .append(response.reasonPhrase()).append(CRLF);
        for (HttpHeaders.Entry entry : headers.entries()) {
            if (isManagedHeader(entry.key)) {
                continue;
            }
            String name = entry.name;
            boolean nameChecked = false;
            for (String value : entry.values) {
                validateHeaderValue(name, value, !nameChecked);
                nameChecked = true;
                sb.append(name).append(": ").append(value).append(CRLF);
            }
        }
        sb.append("Date: ").append(HttpDate.now()).append(CRLF);
        if (serverHeader != null && !serverHeader.isEmpty()) {
            validateServerHeader(serverHeader);
            sb.append("Server: ").append(serverHeader).append(CRLF);
        }
        if (!keepAlive) {
            sb.append("Connection: close").append(CRLF);
        } else if (effectiveVersion == HttpVersion.HTTP_1_0) {
            sb.append("Connection: keep-alive").append(CRLF);
        }
        if (chunked) {
            sb.append("Transfer-Encoding: chunked").append(CRLF).append(CRLF);
        } else {
            sb.append("Content-Length: ").append(declaredContentLength).append(CRLF).append(CRLF);
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * R4：HTTP/1.1 流式响应体单块编码（chunked：{@code <hex>\r\n<bytes>\r\n}）。
     * 空数据返回空数组（调用方跳过）；仅用于 {@link #serializeStreamingHeaders} chunked 模式。
     */
    public static byte[] chunkedBody(byte[] data) {
        if (data == null || data.length == 0) {
            return EMPTY;
        }
        byte[] hex = (Integer.toHexString(data.length) + CRLF).getBytes(StandardCharsets.ISO_8859_1);
        byte[] out = new byte[hex.length + data.length + 2];
        System.arraycopy(hex, 0, out, 0, hex.length);
        System.arraycopy(data, 0, out, hex.length, data.length);
        out[out.length - 2] = '\r';
        out[out.length - 1] = '\n';
        return out;
    }

    /**
     * R4：HTTP/1.1 流式响应终止块（{@code 0\r\n[trailers]\r\n}）；trailers 求值/校验复用整包路径的
     * {@link #trailerBytes}（保留应用声明的大小写，字段名按小写规则校验）。
     */
    public static byte[] lastChunk(Map<String, String> trailers) {
        byte[] trailerBytes = trailerBytes(trailers);
        if (trailerBytes == null) {
            return ZERO_CHUNK;
        }
        return join("0\r\n".getBytes(StandardCharsets.ISO_8859_1), trailerBytes,
                CRLF.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** 构造最小化错误响应（text/plain 一行，不泄露内部信息）。始终 Connection: close 由调用方决定。 */
    public static HttpResponseMessage errorResponse(HttpStatus status) {
        HttpResponseMessage message = new HttpResponseMessage();
        message.status(status);
        message.headers().set("Content-Type", "text/plain; charset=utf-8");
        message.body((status.code() + " " + status.reason() + "\n").getBytes(StandardCharsets.UTF_8));
        return message;
    }

    /** 与旧实现相同的统一管理头集合（小写）。 */
    private static boolean isManagedHeader(String lowerKey) {
        return "content-length".equals(lowerKey) || "transfer-encoding".equals(lowerKey)
                || "connection".equals(lowerKey) || "date".equals(lowerKey) || "server".equals(lowerKey);
    }

    /**
     * 校验响应头（2026-12-26 N7 严格化；2026-12-26 R8 R6-HTTP-20 收敛 name 为 RFC token）：value 不得含
     * CR/LF/NUL（及其它 CTL/DEL）；name 非空且每个字符必须是 RFC 9110 token 字符（与 h2 的
     * {@code validateResponseHeaderName} 一致：拒绝 {@code ( ) , / : ; < = > ? @ [ \ ] { } SP 引号} 等）。
     * 同一值内先校验 value 再校验 name（消息同旧）；每个头的 name 在首个值处校验一次（**值为 null 也校验 name**
     * —— 修复旧实现 {@code value == null} 提前 return 导致 name 校验被绕过的问题）。
     * 注意：对「非法 name + [null, 非法 value]」组合，旧实现先报 value 异常、新实现先报 name 异常——两者均拒绝，
     * 仅异常消息不同（{@code PerfEquivalenceTest} 记录了该差异）。
     *
     * <p>Tier 1.5（2026-12-26）：value 用 {@code String.indexOf} 快速扫描（等价逐字符判断）。</p>
     */
    private static void validateHeaderValue(String name, String value, boolean checkName) {
        if (value != null && containsIllegalFieldChar(value)) {
            throw new IllegalArgumentException("Illegal character in response header [" + name + "]");
        }
        if (checkName) {
            if (name.isEmpty()) {
                throw new IllegalArgumentException("Illegal response header name [" + name + "]");
            }
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (!isTokenChar(c)) {
                    throw new IllegalArgumentException("Illegal response header name [" + name + "]");
                }
            }
        }
    }

    /** RFC 9110 §5.6.2 token 字符：ALPHA / DIGIT / {@code !#$%&'*+-.^_`|~}（非 ASCII 一律拒绝）。 */
    private static boolean isTokenChar(char c) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
            return true;
        }
        return c == '!' || c == '#' || c == '$' || c == '%' || c == '&' || c == '\''
                || c == '*' || c == '+' || c == '-' || c == '.' || c == '^' || c == '_'
                || c == '`' || c == '|' || c == '~';
    }

    /** 响应 reason-phrase：不得含 CR/LF/NUL（防状态行注入；2026-12-26 N7 严格化）。 */
    private static void validateReasonPhrase(String reason) {
        if (reason != null && containsIllegalFieldChar(reason)) {
            throw new IllegalArgumentException("Illegal character in response reason phrase");
        }
    }

    /** Server 响应头：不得含 CR/LF/NUL（防头注入；2026-12-26 N7 严格化）。 */
    private static void validateServerHeader(String serverHeader) {
        if (containsIllegalFieldChar(serverHeader)) {
            throw new IllegalArgumentException("Illegal character in Server header");
        }
    }

    /**
     * 响应头 value / reason-phrase / Server：RFC 9110 field-value 允许 HTAB(0x09)、SP(0x20)、VCHAR(0x21–0x7E)、
     * obs-text(0x80–0xFF)；拒绝其余控制字符（0x00–0x08、0x0A–0x1F、0x7F）——含 CR/LF/NUL
     * 与其它 CTL（2026-12-26 第二轮 N7 残留面补齐）。
     */
    private static boolean containsIllegalFieldChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    /** trailer 段字节（每字段一行 {@code name: value CRLF}；无 → null）；字段名须已小写（调用方规范化）。 */
    private static byte[] trailerBytes(Map<String, String> trailers) {
        if (trailers == null || trailers.isEmpty()) {
            return null;
        }
        StringBuilder tsb = new StringBuilder(64);
        for (Map.Entry<String, String> e : trailers.entrySet()) {
            String name = e.getKey();
            String value = e.getValue() == null ? "" : e.getValue();
            // HTTP/1.1 字段名大小写不敏感：校验按小写规则，输出保留应用声明的大小写（TCK TrailerTest）。
            HttpTrailers.validateField(name.toLowerCase(java.util.Locale.ROOT), value);
            tsb.append(name).append(": ").append(value).append(CRLF);
        }
        return tsb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** 按顺序拼接多段字节（trailers chunked 输出用；零长度段允许）。 */
    private static byte[] join(byte[]... parts) {
        int len = 0;
        for (byte[] part : parts) {
            len += part.length;
        }
        byte[] out = new byte[len];
        int pos = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, pos, part.length);
            pos += part.length;
        }
        return out;
    }

    /**
     * 拼接多段字节：header + second + body + 末尾 {@code tailLen} 字节（来自 {@link #CHUNK_TAIL}）。
     * second 可为 null（无第二段）；body 可为 null。
     */
    private static byte[] concat(byte[] header, byte[] second, byte[] body, int tailLen) {
        int len = header.length + (second == null ? 0 : second.length) + (body == null ? 0 : body.length) + tailLen;
        byte[] out = new byte[len];
        int pos = 0;
        System.arraycopy(header, 0, out, pos, header.length);
        pos += header.length;
        if (second != null) {
            System.arraycopy(second, 0, out, pos, second.length);
            pos += second.length;
        }
        if (body != null) {
            System.arraycopy(body, 0, out, pos, body.length);
            pos += body.length;
        }
        if (tailLen > 0) {
            System.arraycopy(CHUNK_TAIL, 0, out, pos, tailLen);
        }
        return out;
    }
}
