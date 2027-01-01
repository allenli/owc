package com.openweb.owc.waf;

import java.util.Locale;

/**
 * WAF 引擎内部错误/超预算/规则异常时的失败语义：
 * open = 放行（默认，保可用性）；closed = 403（保安全）。
 */
public enum WafFailMode {
    OPEN,
    CLOSED;

    public static WafFailMode parse(String text, WafFailMode def) {
        if (text == null || text.isBlank()) {
            return def;
        }
        return "closed".equalsIgnoreCase(text.trim()) ? CLOSED : def;
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
