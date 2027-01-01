package com.openweb.owc.http;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP trailer 字段校验 / 规范化（RFC 9110 §6.5；Servlet 4.0；2026-12-26 第四轮）。
 *
 * <p>HTTP/2 尾随 HEADERS 与 HTTP/1.1 chunked trailers 共用同一套规则（与第三轮 h2 实现一致）：
 * 字段名小写 token（不得含伪头/冒号/空格/非 ASCII），不得为连接级头或禁字段
 * （{@code content-length} / {@code host} / {@code expect} / {@code te}）；value 拒绝 CR/LF/NUL 及
 * 除 HTAB 外的其它 CTL 与 DEL。同名多值按到达顺序以 {@code ", "} 连接（Servlet getTrailerFields 语义）。</p>
 */
public final class HttpTrailers {

    private static final String[] CONNECTION_SPECIFIC = {
            "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade",
            "http2-settings"
    };

    private HttpTrailers() {
    }

    /**
     * 规范化并校验一组 trailer 字段：字段名转小写、同名合并、非法字段/值 → {@link IllegalArgumentException}。
     * 返回不可变有序 map（空输入 → 空 map）。
     */
    public static Map<String, String> normalize(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            String name = e.getKey();
            if (name == null) {
                throw new IllegalArgumentException("Illegal trailer name [null]");
            }
            String lower = name.toLowerCase(Locale.ROOT);
            String value = e.getValue() == null ? "" : e.getValue();
            validateField(lower, value);
            normalized.merge(lower, value, (a, b) -> a + ", " + b);
        }
        return Collections.unmodifiableMap(normalized);
    }

    /**
     * HTTP/1.1 chunked trailers 的规范化：校验规则与 {@link #normalize(Map)} 相同，但<b>保留应用给出的大小写</b>
     * （HTTP/1.1 字段名大小写不敏感；TCK TrailerTest 对原始响应文本断言 {@code myTrailer: foo} 按设置时的
     * 大小写输出）。HTTP/2 尾随 HEADERS 必须先转小写（RFC 9113），仍走 {@link #normalize(Map)}。
     * 同名（忽略大小写）合并时保留首次出现的名字并按到达顺序以 {@code ", "} 连接值。
     */
    public static Map<String, String> normalizeForHttp11(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, String> displayNames = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            String name = e.getKey();
            if (name == null) {
                throw new IllegalArgumentException("Illegal trailer name [null]");
            }
            String lower = name.toLowerCase(Locale.ROOT);
            String value = e.getValue() == null ? "" : e.getValue();
            validateField(lower, value);
            if (values.containsKey(lower)) {
                values.merge(lower, value, (a, b) -> a + ", " + b);
            } else {
                values.put(lower, value);
                displayNames.put(lower, name);
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : values.entrySet()) {
            out.put(displayNames.get(e.getKey()), e.getValue());
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * 校验单个 trailer 字段（字段名须已小写）：空名 / 伪头 / 大写 / 非 token / 连接级 / 禁字段 / 非法 value
     * → {@link IllegalArgumentException}。
     */
    public static void validateField(String name, String value) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("empty trailer name");
        }
        if (name.charAt(0) == ':') {
            throw new IllegalArgumentException("pseudo-header in trailers: " + name);
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                throw new IllegalArgumentException("uppercase trailer name: " + name);
            }
            if (c <= ' ' || c >= 0x7f || c == ':') {
                throw new IllegalArgumentException("invalid trailer name: " + name);
            }
        }
        if (isConnectionSpecific(name)) {
            throw new IllegalArgumentException("connection-specific trailer: " + name);
        }
        if (name.equals("content-length") || name.equals("host") || name.equals("expect")
                || name.equals("te")) {
            throw new IllegalArgumentException("forbidden trailer field: " + name);
        }
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if ((c < 0x20 && c != '\t') || c == 0x7f) {
                    throw new IllegalArgumentException("invalid trailer value: " + name);
                }
            }
        }
    }

    /** 连接级头（不得出现在 trailer 中；h2 普通头剥离亦用同一集合）。 */
    public static boolean isConnectionSpecific(String name) {
        for (String c : CONNECTION_SPECIFIC) {
            if (c.equals(name)) {
                return true;
            }
        }
        return false;
    }
}
