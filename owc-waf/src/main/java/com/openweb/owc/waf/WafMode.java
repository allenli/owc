package com.openweb.owc.waf;

import java.util.Locale;

/** WAF 运行模式：off（不检测）/ detect（只记录放行）/ block（命中即拦截）。 */
public enum WafMode {
    OFF,
    DETECT,
    BLOCK;

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** 解析（大小写不敏感）；空/未知回退默认值。 */
    public static WafMode parse(String text, WafMode def) {
        if (text == null || text.isBlank()) {
            return def;
        }
        String t = text.trim().toLowerCase(Locale.ROOT);
        return switch (t) {
            case "off" -> OFF;
            case "detect", "detection", "detectiononly" -> DETECT;
            case "block", "on", "blocking" -> BLOCK;
            default -> def;
        };
    }
}
