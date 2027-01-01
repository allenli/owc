package com.openweb.owc.http;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * HTTP/1.1 响应序列化器。
 *
 * <p>职责：状态行、头部（Date/Server/Connection/Content-Length 统一管理）、
 * 响应体（定长或 chunked）。响应头值中的 CR/LF 一律拒绝（响应拆分防御）。</p>
 */
final class LegacyHttp11ResponseWriter {

    private static final String CRLF = "\r\n";

    private LegacyHttp11ResponseWriter() {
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
        if (response.hasFileBody()) {
            // 文件体（sendfile）：常规序列化无法携带文件内容 → 仅序列化头（Content-Length 取文件长度）；
            // 调用方须用 serializeFileHeaders + FileChannel.transferTo 写体（NioConnection）。
            return serializeFileHeaders(response, version, keepAlive, serverHeader);
        }
        HttpVersion effectiveVersion = version == null ? HttpVersion.HTTP_1_1 : version;
        byte[] body = response.body() == null ? new byte[0] : response.body();
        boolean bodyForbidden = response.bodyForbidden();

        ByteArrayOutputStream out = new ByteArrayOutputStream(256 + body.length);
        writeAscii(out, effectiveVersion.text() + " " + response.statusCode() + " " + response.reasonPhrase() + CRLF);

        List<String[]> passthrough = new ArrayList<>();
        for (String name : response.headers().names()) {
            for (String value : response.headers().values(name)) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("content-length") || lower.equals("transfer-encoding")
                        || lower.equals("connection") || lower.equals("date") || lower.equals("server")) {
                    continue; // 由写回器统一管理
                }
                validateHeaderValue(name, value);
                passthrough.add(new String[] {name, value});
            }
        }
        String declaredLength = response.headers().get("Content-Length");
        for (String[] h : passthrough) {
            writeAscii(out, h[0] + ": " + h[1] + CRLF);
        }
        writeAscii(out, "Date: " + HttpDate.now() + CRLF);
        if (serverHeader != null && !serverHeader.isEmpty()) {
            writeAscii(out, "Server: " + serverHeader + CRLF);
        }
        if (!keepAlive) {
            writeAscii(out, "Connection: close" + CRLF);
        } else if (effectiveVersion == HttpVersion.HTTP_1_0) {
            writeAscii(out, "Connection: keep-alive" + CRLF);
        }

        if (bodyForbidden) {
            // 1xx/204/304：无体、无 Content-Length
            writeAscii(out, CRLF);
            return out.toByteArray();
        }
        if (chunked) {
            writeAscii(out, "Transfer-Encoding: chunked" + CRLF);
            writeAscii(out, CRLF);
            // 2026-12-26 R6 H-17：HEAD 响应不得有任何消息体（含零块）；参考实现同步对齐新语义。
            if (headRequest) {
                return out.toByteArray();
            }
            if (body.length > 0) {
                writeAscii(out, Integer.toHexString(body.length) + CRLF);
                out.writeBytes(body);
                writeAscii(out, CRLF);
            }
            writeAscii(out, "0" + CRLF + CRLF);
            return out.toByteArray();
        }
        long contentLength = body.length;
        if (headRequest && declaredLength != null) {
            try {
                contentLength = Long.parseLong(declaredLength.trim());
            } catch (NumberFormatException ignored) {
                contentLength = body.length;
            }
        }
        writeAscii(out, "Content-Length: " + contentLength + CRLF);
        writeAscii(out, CRLF);
        if (!headRequest) {
            out.writeBytes(body);
        }
        return out.toByteArray();
    }

    /**
     * sendfile：只序列化响应头（{@code Content-Length} = {@link HttpResponseMessage#fileBodyLength()}），
     * 不输出响应体；调用方随后用 {@code FileChannel.transferTo} 写出文件区间（2026-12-25）。
     */
    public static byte[] serializeFileHeaders(HttpResponseMessage response, HttpVersion version,
                                              boolean keepAlive, String serverHeader) {
        HttpVersion effectiveVersion = version == null ? HttpVersion.HTTP_1_1 : version;
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        writeAscii(out, effectiveVersion.text() + " " + response.statusCode() + " " + response.reasonPhrase() + CRLF);

        List<String[]> passthrough = new ArrayList<>();
        for (String name : response.headers().names()) {
            for (String value : response.headers().values(name)) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("content-length") || lower.equals("transfer-encoding")
                        || lower.equals("connection") || lower.equals("date") || lower.equals("server")) {
                    continue; // 由写回器统一管理
                }
                validateHeaderValue(name, value);
                passthrough.add(new String[] {name, value});
            }
        }
        for (String[] h : passthrough) {
            writeAscii(out, h[0] + ": " + h[1] + CRLF);
        }
        writeAscii(out, "Date: " + HttpDate.now() + CRLF);
        if (serverHeader != null && !serverHeader.isEmpty()) {
            writeAscii(out, "Server: " + serverHeader + CRLF);
        }
        if (!keepAlive) {
            writeAscii(out, "Connection: close" + CRLF);
        } else if (effectiveVersion == HttpVersion.HTTP_1_0) {
            writeAscii(out, "Connection: keep-alive" + CRLF);
        }
        if (response.bodyForbidden()) {
            writeAscii(out, CRLF);
            return out.toByteArray();
        }
        writeAscii(out, "Content-Length: " + response.fileBodyLength() + CRLF);
        writeAscii(out, CRLF);
        return out.toByteArray();
    }

    /** 构造最小化错误响应（text/plain 一行，不泄露内部信息）。始终 Connection: close 由调用方决定。 */
    public static HttpResponseMessage errorResponse(HttpStatus status) {
        HttpResponseMessage message = new HttpResponseMessage();
        message.status(status);
        message.headers().set("Content-Type", "text/plain; charset=utf-8");
        message.body((status.code() + " " + status.reason() + "\n").getBytes(StandardCharsets.UTF_8));
        return message;
    }

    private static void validateHeaderValue(String name, String value) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == 0) {
                throw new IllegalArgumentException("Illegal character in response header [" + name + "]");
            }
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == ':') {
                throw new IllegalArgumentException("Illegal response header name [" + name + "]");
            }
        }
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) {
        out.writeBytes(s.getBytes(StandardCharsets.ISO_8859_1));
    }
}
