package com.openweb.owc.waf;

import java.util.List;
import java.util.regex.Pattern;

/**
 * OWC 自研 XSS 启发式（{@code @owcXss} 算子；不依赖 libinjection 或任何外部实现）。
 *
 * <p>检测脚本标签、事件处理器属性、危险协议（javascript:/vbscript:/data:text/html）、DOM 访问/弹窗函数、
 * SVG/Math 向量等。保守取向：富文本/HTML 表单的正常内容可能误报 → 用 exclusions 或 detect 模式治理。</p>
 */
public final class OwcXss {

    private OwcXss() {
    }

    private static final List<Pattern> PATTERNS = List.of(
            // <script ...> / </script>
            Pattern.compile("(?is)<\\s*/?\\s*script\\b"),
            // 危险标签
            Pattern.compile("(?is)<\\s*/?\\s*(?:iframe|frameset|object|embed|applet)\\b"),
            Pattern.compile("(?is)<\\s*(?:svg|math)\\b[^>]*>"),
            // 事件处理器属性（onerror=/onload=/onclick=/onmouseover=...）
            Pattern.compile("(?is)<\\s*[a-z][a-z0-9]*\\b[^>]*\\bon[a-z]{2,}\\s*="),
            // 实体编码后的 <script 片段（未解码时也捕到）
            Pattern.compile("(?is)&lt;\\s*/?\\s*script\\b"),
            // 危险协议
            Pattern.compile("(?is)\\b(?:javascript|vbscript)\\s*:"),
            Pattern.compile("(?is)data\\s*:\\s*text/html"),
            // DOM / 弹窗 / Cookie 访问
            Pattern.compile("(?is)\\b(?:alert|prompt|confirm)\\s*\\("),
            Pattern.compile("(?is)\\b(?:document\\.(?:cookie|write|domain|location)|window\\.location)\\b"),
            Pattern.compile("(?is)\\beval\\s*\\("),
            // CSS 表达式 / 属性注入
            Pattern.compile("(?is)expression\\s*\\("),
            Pattern.compile("(?is)<\\s*(?:img|body|details|input|video|audio|source|marquee|a)\\b[^>]*\\b(?:src|href|dynsrc|lowsrc|action)\\s*=\\s*['\"]?\\s*(?:javascript|vbscript|data)\\s*:")
    );

    /** 是否疑似 XSS payload。 */
    public static boolean detect(String value) {
        if (value == null) {
            return false;
        }
        String v = value;
        if (v.length() < 4) {
            return false;
        }
        for (Pattern p : PATTERNS) {
            if (p.matcher(v).find()) {
                return true;
            }
        }
        return false;
    }
}
