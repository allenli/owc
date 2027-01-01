package com.openweb.owc.http;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;

/** 旧 normalizePath 实现（性能优化前，git HEAD 逐字拷贝）——测试 oracle。 */
final class LegacyNormalizePath {
    private LegacyNormalizePath() {
    }

    public static String normalizePath(String rawPath) throws HttpProtocolException {
        if (!rawPath.startsWith("/")) {
            throw new HttpProtocolException(HttpStatus.BAD_REQUEST, "Path must start with '/'");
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

}
