package com.openweb.owc.security;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 日志/响应脱敏辅助（威胁模型：敏感信息不入日志）。
 */
public final class SensitiveDataMasker {

    public static final String MASK = "***";

    private SensitiveDataMasker() {
    }

    /** 对 Authorization / Cookie 等头的值脱敏（保留方案前缀，如 "Bearer ***"）。 */
    public static String maskAuthorization(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        int space = trimmed.indexOf(' ');
        if (space > 0) {
            return trimmed.substring(0, space) + " " + MASK;
        }
        return MASK;
    }

    public static String maskCookie(String value) {
        return value == null ? null : MASK;
    }

    public static String maskToken(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        if (value.length() <= 6) {
            return MASK;
        }
        return value.substring(0, 3) + "***" + value.substring(value.length() - 2);
    }

    /** 通用脱敏：password/token/secret/authorization 相关字段值替换为 ***。 */
    public static String maskField(String fieldName, String value) {
        if (fieldName == null || value == null) {
            return value;
        }
        if (isSensitiveName(fieldName)) {
            return MASK;
        }
        return value;
    }

    /** 字段名是否属于敏感类（password/passwd/pwd/secret/credential/token/access_key/apikey/api_key/cookie/authorization）。 */
    public static boolean isSensitiveName(String fieldName) {
        if (fieldName == null) {
            return false;
        }
        String lower = fieldName.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("password") || lower.contains("passwd") || lower.contains("pwd")
                || lower.contains("token") || lower.contains("secret") || lower.contains("credential")
                || lower.contains("authorization") || lower.contains("cookie")
                || lower.contains("api_key") || lower.contains("apikey") || lower.contains("access_key")
                || lower.contains("api-key") || lower.contains("access-key")
                || lower.equals("jsessionid");
    }

    /**
     * 对查询串脱敏（保留非敏感参数与参数名、顺序、分隔符；敏感参数值替换为 {@code ***}）。
     *
     * <p>例：{@code password=SuperSecret123&token=tok_ABC&x=1} → {@code password=***&token=***&x=1}。
     * 同时支持 {@code &} 与 {@code ;} 分隔；无值的敏感参数保持无值；参数名含 URL 编码时按解码后的名字判定。</p>
     */
    public static String maskQuery(String query) {
        if (query == null || query.isEmpty()) {
            return query;
        }
        StringBuilder out = new StringBuilder(query.length());
        int start = 0;
        while (start <= query.length()) {
            int end = start;
            while (end < query.length() && query.charAt(end) != '&' && query.charAt(end) != ';') {
                end++;
            }
            String part = query.substring(start, end);
            int eq = part.indexOf('=');
            if (eq > 0) {
                String name = part.substring(0, eq);
                if (isSensitiveName(decodeName(name))) {
                    out.append(name).append('=').append(MASK);
                } else {
                    out.append(part);
                }
            } else {
                out.append(part);
            }
            if (end >= query.length()) {
                break;
            }
            out.append(query.charAt(end));
            start = end + 1;
        }
        return out.toString();
    }

    /** 对单个请求/响应头值按头名脱敏（Authorization 保留方案前缀；Cookie 全部打码；其它敏感名替换为 ***）。 */
    public static String maskHeader(String name, String value) {
        if (value == null) {
            return null;
        }
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        if ("authorization".equals(lower) || "proxy-authorization".equals(lower)) {
            return maskAuthorization(value);
        }
        if ("cookie".equals(lower) || "set-cookie".equals(lower)) {
            return maskCookie(value);
        }
        return maskField(name, value);
    }

    // ------------------------------------------------------------------
    // 2026-12-26 R7-A4（R6 M12）：自由文本日志消息脱敏（logback %mask converter 使用）
    // ------------------------------------------------------------------

    /**
     * Authorization / Proxy-Authorization（头/键值形态）：值 = 可选 scheme + token，保留 scheme 前缀
     * （{@code Authorization: Bearer abc} → {@code Authorization: Bearer ***}）。
     */
    private static final Pattern MASK_AUTH = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_.\\-])((?:proxy-)?authorization)(\\s*[:=]\\s*)"
                    + "(?:\"([^\"]*)\"|'([^']*)'|((?:[A-Za-z][A-Za-z0-9_-]*\\s+)?[^\\s,}\\]]+))");

    /** Cookie / Set-Cookie（头/键值形态）：整个值打码（Cookie 值本身含 {@code ;}，一路到分隔符/行尾）。 */
    private static final Pattern MASK_COOKIE = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_.\\-])((?:set-)?cookie)(\\s*[:=]\\s*)"
                    + "(?:\"([^\"]*)\"|'([^']*)'|([^\\r\\n,}\\]]+))");

    /** 通用 name=value / name: value / "name":"value" / 'name':'value'（query、form、JSON、Map 日志）。 */
    private static final Pattern MASK_KV = Pattern.compile(
            "(?i)(?:\"([A-Za-z0-9_.\\-]+)\"|'([A-Za-z0-9_.\\-]+)'|(?<![A-Za-z0-9_.\\-])([A-Za-z0-9_.\\-]+))"
                    + "(\\s*[:=]\\s*)(?:\"([^\"]*)\"|'([^']*)'|([^\\s&;,\"'\\]\\}]+))");

    /** 独立的 Bearer token（无字段名上下文，如 "sent Bearer abc.def"）。 */
    private static final Pattern MASK_BEARER = Pattern.compile("(?i)(\\bBearer\\s+)([A-Za-z0-9._~+/=-]+)");

    /**
     * 对自由文本日志消息脱敏（logback {@code %mask} converter 使用）。
     *
     * <p>覆盖：query/form 的 {@code password=}/{@code token=}/{@code api_key=} 等；JSON 引号键值；
     * {@code Authorization: Bearer ...}（保留 scheme）；{@code Cookie}/{@code Set-Cookie} 整值打码；
     * 独立 Bearer token。非敏感字段与其余文本原样保留；重复调用幂等。</p>
     *
     * @param message 原始日志消息（可为 null）
     * @return 脱敏后的消息；null/空串原样返回
     */
    public static String maskMessage(String message) {
        if (message == null || message.isEmpty()) {
            return message;
        }
        String out = maskAuthHeaders(message);
        out = maskCookieHeaders(out);
        out = maskKeyValues(out);
        out = maskBearerTokens(out);
        return out;
    }

    private static boolean isAuthorizationName(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return "authorization".equals(lower) || "proxy-authorization".equals(lower);
    }

    private static boolean isCookieHeaderName(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return "cookie".equals(lower) || "set-cookie".equals(lower);
    }

    private static String maskAuthHeaders(String message) {
        Matcher m = MASK_AUTH.matcher(message);
        StringBuilder sb = new StringBuilder(message.length() + 16);
        while (m.find()) {
            String sep = m.group(2);
            String dq = m.group(3);
            String sq = m.group(4);
            String raw = dq != null ? dq : (sq != null ? sq : m.group(5));
            String masked = maskAuthorization(raw == null ? "" : raw.trim());
            if (masked == null || masked.isEmpty()) {
                masked = MASK;
            }
            String q = dq != null ? "\"" : (sq != null ? "'" : "");
            String repl = m.group(1) + sep + q + masked + q;
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String maskCookieHeaders(String message) {
        Matcher m = MASK_COOKIE.matcher(message);
        StringBuilder sb = new StringBuilder(message.length() + 16);
        while (m.find()) {
            String sep = m.group(2);
            String dq = m.group(3);
            String sq = m.group(4);
            String q = dq != null ? "\"" : (sq != null ? "'" : "");
            String repl = m.group(1) + sep + q + MASK + q;
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String maskKeyValues(String message) {
        Matcher m = MASK_KV.matcher(message);
        StringBuilder sb = new StringBuilder(message.length() + 16);
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
            if (name == null || !isSensitiveName(name)) {
                continue;
            }
            boolean quotedName = m.group(1) != null || m.group(2) != null;
            if (!quotedName && (isAuthorizationName(name) || isCookieHeaderName(name))) {
                // 非引号的头/键值形态已由 MASK_AUTH / MASK_COOKIE 处理（含 scheme 保留、整 Cookie 打码）。
                continue;
            }
            String sep = m.group(4);
            String qn = m.group(1) != null ? "\"" : (m.group(2) != null ? "'" : "");
            String qv = m.group(5) != null ? "\"" : (m.group(6) != null ? "'" : "");
            String repl = qn + name + qn + sep + qv + MASK + qv;
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String maskBearerTokens(String message) {
        Matcher m = MASK_BEARER.matcher(message);
        if (!m.find()) {
            return message;
        }
        StringBuilder sb = new StringBuilder(message.length() + 16);
        do {
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + MASK));
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    private static String decodeName(String raw) {
        if (raw.indexOf('%') < 0 && raw.indexOf('+') < 0) {
            return raw;
        }
        try {
            return java.net.URLDecoder.decode(raw, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }
}
