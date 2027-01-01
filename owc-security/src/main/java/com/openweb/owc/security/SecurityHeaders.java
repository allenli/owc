package com.openweb.owc.security;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 默认安全响应头（威胁模型：响应安全头默认输出）。
 */
public final class SecurityHeaders {

    public static final String X_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    public static final String X_FRAME_OPTIONS = "X-Frame-Options";
    public static final String REFERRER_POLICY = "Referrer-Policy";
    public static final String STRICT_TRANSPORT_SECURITY = "Strict-Transport-Security";

    public static final String NOSNIFF = "nosniff";
    public static final String FRAME_DENY = "DENY";
    public static final String REFERRER_NO_REFERRER = "no-referrer";
    public static final String HSTS_DEFAULT = "max-age=31536000; includeSubDomains";

    /** 默认三头（不可变、按固定顺序；2026-12-26 性能优化：每请求不再新建 LinkedHashMap）。 */
    private static final Map<String, String> DEFAULTS = createDefaults();

    private SecurityHeaders() {
    }

    private static Map<String, String> createDefaults() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(X_CONTENT_TYPE_OPTIONS, NOSNIFF);
        headers.put(X_FRAME_OPTIONS, FRAME_DENY);
        headers.put(REFERRER_POLICY, REFERRER_NO_REFERRER);
        return Collections.unmodifiableMap(headers);
    }

    /** 默认三头：X-Content-Type-Options / X-Frame-Options / Referrer-Policy（返回不可变常量表）。 */
    public static Map<String, String> defaults() {
        return DEFAULTS;
    }

    /** 在默认三头基础上追加 HSTS（仅 HTTPS 连接器启用）。 */
    public static Map<String, String> withHsts(Map<String, String> base) {
        Map<String, String> headers = new LinkedHashMap<>(base);
        headers.put(STRICT_TRANSPORT_SECURITY, HSTS_DEFAULT);
        return headers;
    }
}
