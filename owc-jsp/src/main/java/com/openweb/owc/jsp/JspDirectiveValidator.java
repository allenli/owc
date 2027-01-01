package com.openweb.owc.jsp;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * JSP 指令（{@code <%@ page %>} 等）的单一校验/解析入口（2026-12-26 负向翻译校验）。
 *
 * <p>设计要求（单一来源）：标准语法 JSP 有两条既有翻译路径——taglib 模式
 * （{@link TaglibJspTranslator}）与 0.8.x 子集模式（{@link JspTranslator}）；两者都通过本类解析指令属性并
 * 执行同一套 page 指令语义校验，避免“同一规范规则在两套翻译器中各写一份”。本类只做规范层校验，不生成代码，
 * 不改变翻译器既有的 {@code IllegalArgumentException → located → JspTranslationException → HTTP 500} 错误通道。</p>
 *
 * <p>校验规则（JSP.10.1 / JSP.7.3 等，按 TCK {@code spec/core_syntax/directives/page} 断言）：</p>
 * <ul>
 *   <li>同一指令或同一翻译单元内同名 page 属性重复且值不同 → 翻译错误；值相同允许；{@code import} 可重复并累加；</li>
 *   <li>{@code buffer} 只能是 {@code none} 或 {@code <数字>kb}；{@code autoFlush="false"} 不能与 {@code buffer="none"} 组合；</li>
 *   <li>{@code language} 只能是 {@code java}；布尔属性只接受 {@code true}/{@code false}；未知属性 → 翻译错误。</li>
 * </ul>
 */
final class JspDirectiveValidator {

    private static final Set<String> PAGE_ATTRS = Set.of("import", "contentType", "pageEncoding", "session",
            "isELIgnored", "isErrorPage", "errorPage", "buffer", "autoFlush", "isThreadSafe", "info",
            "extends", "language", "deferredSyntaxAllowedAsLiteral", "trimDirectiveWhitespaces",
            "errorOnELNotFound");

    private static final Set<String> BOOLEAN_PAGE_ATTRS = Set.of("session", "isELIgnored", "isErrorPage",
            "isThreadSafe", "trimDirectiveWhitespaces", "deferredSyntaxAllowedAsLiteral", "errorOnELNotFound");

    /** 跨指令的 page 属性值（检测重复属性冲突；import 不在其中）。 */
    private final Map<String, String> seen = new LinkedHashMap<>();
    private String buffer;
    private Boolean autoFlush;

    /**
     * 解析指令属性（{@code name="value"} / {@code name='value'} / {@code name=value}）。
     * 同名属性：{@code import} 累加（逗号连接）；值相同允许；值不同 → 翻译错误。
     */
    static Map<String, String> parseAttributes(String attrs) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = 0;
        int n = attrs.length();
        while (i < n) {
            while (i < n && (Character.isWhitespace(attrs.charAt(i)) || attrs.charAt(i) == ',')) {
                i++;
            }
            int nameStart = i;
            while (i < n && (Character.isLetterOrDigit(attrs.charAt(i)) || attrs.charAt(i) == '_'
                    || attrs.charAt(i) == '-')) {
                i++;
            }
            if (i == nameStart) {
                i++;
                continue;
            }
            String name = attrs.substring(nameStart, i);
            while (i < n && Character.isWhitespace(attrs.charAt(i))) {
                i++;
            }
            if (i >= n || attrs.charAt(i) != '=') {
                continue;
            }
            i++;
            while (i < n && Character.isWhitespace(attrs.charAt(i))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            char quote = attrs.charAt(i);
            String value;
            if (quote == '"' || quote == '\'') {
                int end = attrs.indexOf(quote, i + 1);
                if (end < 0) {
                    end = n;
                }
                value = attrs.substring(i + 1, end);
                i = end + 1;
            } else {
                int end = i;
                while (end < n && !Character.isWhitespace(attrs.charAt(end))) {
                    end++;
                }
                value = attrs.substring(i, end);
                i = end;
            }
            String prev = map.get(name);
            if (prev != null) {
                if ("import".equals(name)) {
                    map.put(name, prev + "," + value);
                } else if (!prev.equals(value)) {
                    throw new IllegalArgumentException("Duplicate directive attribute [" + name
                            + "] with conflicting values ('" + prev + "' vs '" + value + "')");
                }
            } else {
                map.put(name, value);
            }
        }
        return map;
    }

    /** 校验一个 {@code <%@ page %>} 指令（同值重复允许；不同值重复 / 非法值 / 非法组合 → 翻译错误）。 */
    void validatePage(Map<String, String> attrs, String jspPath) {
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            String name = e.getKey();
            String value = e.getValue() == null ? "" : e.getValue().trim();
            if (!PAGE_ATTRS.contains(name)) {
                throw new IllegalArgumentException("Unknown page directive attribute [" + name + "] in " + jspPath);
            }
            if (!"import".equals(name)) {
                String prev = seen.get(name);
                if (prev != null && !prev.equals(value)) {
                    throw new IllegalArgumentException("Duplicate page directive attribute [" + name
                            + "] with conflicting values ('" + prev + "' vs '" + value + "') in " + jspPath);
                }
                seen.put(name, value);
            }
        }
        String language = attrs.get("language");
        if (language != null && !"java".equals(language.trim())) {
            throw new IllegalArgumentException("Invalid page directive language [" + language
                    + "]: only 'java' is supported in " + jspPath);
        }
        String bufferValue = attrs.get("buffer");
        if (bufferValue != null) {
            String v = normalize(bufferValue);
            if (!"none".equals(v) && !v.matches("\\d+kb")) {
                throw new IllegalArgumentException("Invalid page directive buffer [" + bufferValue
                        + "]: expected 'none' or '<size>kb' in " + jspPath);
            }
            buffer = v;
        }
        String autoFlushValue = attrs.get("autoFlush");
        if (autoFlushValue != null) {
            String v = normalize(autoFlushValue);
            if (!"true".equals(v) && !"false".equals(v)) {
                throw new IllegalArgumentException("Invalid page directive autoFlush [" + autoFlushValue
                        + "]: expected 'true' or 'false' in " + jspPath);
            }
            autoFlush = Boolean.valueOf(v);
        }
        for (String boolAttr : BOOLEAN_PAGE_ATTRS) {
            String raw = attrs.get(boolAttr);
            if (raw != null) {
                String v = normalize(raw);
                if (!"true".equals(v) && !"false".equals(v)) {
                    throw new IllegalArgumentException("Invalid page directive " + boolAttr + " [" + raw
                            + "]: expected 'true' or 'false' in " + jspPath);
                }
            }
        }
        if ("none".equals(buffer) && Boolean.FALSE.equals(autoFlush)) {
            throw new IllegalArgumentException("Invalid page directive combination autoFlush=\"false\" with "
                    + "buffer=\"none\" in " + jspPath);
        }
    }

    private static String normalize(String v) {
        return v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
    }
}
