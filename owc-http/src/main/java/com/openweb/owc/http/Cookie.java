package com.openweb.owc.http;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cookie 最小模型：解析 Cookie 请求头（name=value; ...）与生成 Set-Cookie 值。
 *
 * <p>完整会话 Cookie 策略（HttpOnly/SameSite/Secure）在 owc-session 中实现；本类提供协议层基础。</p>
 */
public final class Cookie {

    private final String name;
    private final String value;
    private final Map<String, String> attributes = new LinkedHashMap<>();

    public Cookie(String name, String value) {
        this.name = name;
        this.value = value;
    }

    public String name() {
        return name;
    }

    public String value() {
        return value;
    }

    public Cookie attribute(String key, String value) {
        attributes.put(key, value);
        return this;
    }

    public String attribute(String key) {
        return attributes.get(key);
    }

    /** 解析 Cookie 请求头（多个 Cookie 头可分别解析后合并）。 */
    public static List<Cookie> parseCookieHeader(String header) {
        if (header == null || header.isEmpty()) {
            return Collections.emptyList();
        }
        List<Cookie> result = new ArrayList<>();
        for (String part : header.split(";")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if (!name.isEmpty()) {
                result.add(new Cookie(name, value));
            }
        }
        return result;
    }

    /** 生成 Set-Cookie 头值（不包含 "Set-Cookie:" 前缀）。 */
    public String toSetCookieValue() {
        StringBuilder sb = new StringBuilder();
        sb.append(name).append('=').append(value);
        for (Map.Entry<String, String> attr : attributes.entrySet()) {
            sb.append("; ").append(attr.getKey());
            if (attr.getValue() != null && !attr.getValue().isEmpty()) {
                sb.append('=').append(attr.getValue());
            }
        }
        return sb.toString();
    }

    /** 生成 Set-Cookie 头值（大小写规范化的辅助方法）。 */
    public static String setCookie(String name, String value, String path, boolean httpOnly,
                                   String sameSite, boolean secure) {
        StringBuilder sb = new StringBuilder();
        sb.append(name).append('=').append(value);
        if (path != null) {
            sb.append("; Path=").append(path);
        }
        if (httpOnly) {
            sb.append("; HttpOnly");
        }
        if (sameSite != null) {
            sb.append("; SameSite=").append(sameSite);
        }
        if (secure) {
            sb.append("; Secure");
        }
        return sb.toString();
    }

    /** 名称是否合法 cookie-name（RFC 6265 token，简化检查）。 */
    public static boolean isValidName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x20 || c >= 0x7F || "()<>@,;:\\\"/[]?={}".indexOf(c) >= 0) {
                return false;
            }
        }
        return true;
    }

    public static String normalize(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return name + "=" + value;
    }
}
