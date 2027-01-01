package com.openweb.owc.jsp;

import java.io.IOException;
import java.util.Map;

/**
 * 经典语法 JSP 页面 / tag 文件的 XML view（JSP 3.1 §JSP.6.2.1，{@code TagLibraryValidator} 的
 * {@code PageData} 输入）：{@code <jsp:root>}（version 2.0，含 taglib xmlns 声明与 {@code jsp:id}）、
 * {@code jsp:directive.page/tag/attribute/variable}、{@code jsp:scriptlet}/{@code jsp:declaration}/
 * {@code jsp:expression}/{@code jsp:text}，RT 表达式属性 {@code <%= %>} → {@code %= %}，
 * include 指令内联为模板文本（XML view 中不出现 {@code jsp:directive.include}）。
 */
final class JspXmlView {

    /** 解析 include 指令内容（currentPath 相对解析）；返回 null 表示无法读取。 */
    interface IncludeSource {
        String resolve(String currentPath, String includeFile) throws IOException;
    }

    private JspXmlView() {
    }

    static String build(String source, String currentPath, Map<String, String> prefixToUri,
                        boolean xmlSyntax, IncludeSource includes) {
        if (xmlSyntax) {
            return source == null ? "" : source;
        }
        StringBuilder out = new StringBuilder((source == null ? 0 : source.length()) + 512);
        out.append("<jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\"");
        if (prefixToUri != null) {
            for (Map.Entry<String, String> e : prefixToUri.entrySet()) {
                String p = e.getKey();
                String uri = e.getValue();
                if (p == null || uri == null || uri.isBlank() || !isXmlName(p)
                        || "jsp".equals(p) || "xml".equals(p) || "xmlns".equals(p)) {
                    continue;
                }
                out.append(" xmlns:").append(p).append("=\"").append(attr(uri)).append('"');
            }
        }
        out.append(" version=\"2.0\" jsp:id=\"");
        Builder b = new Builder(prefixToUri, includes);
        out.append(b.nextId()).append("\">");
        try {
            b.emit(source == null ? "" : source, currentPath, out);
        } catch (IOException e) {
            // include 读取失败：保留已生成的视图（校验器将按其规则报告）
        }
        out.append("</jsp:root>");
        return out.toString();
    }

    private static boolean isXmlName(String s) {
        if (s == null || s.isEmpty() || !(Character.isLetter(s.charAt(0)) || s.charAt(0) == '_')) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    private static final class Builder {
        private final Map<String, String> prefixToUri;
        private final IncludeSource includes;
        private int idSeq;

        Builder(Map<String, String> prefixToUri, IncludeSource includes) {
            this.prefixToUri = prefixToUri;
            this.includes = includes;
        }

        String nextId() {
            return "jsp_" + (++idSeq);
        }

        void emit(String src, String path, StringBuilder out) throws IOException {
            int n = src.length();
            int i = 0;
            StringBuilder text = new StringBuilder();
            while (i < n) {
                char c = src.charAt(i);
                if (c == '<' && src.startsWith("<%--", i)) {
                    flushText(text, out);
                    int e = src.indexOf("--%>", i + 4);
                    if (e < 0) {
                        break;
                    }
                    i = e + 4;
                    continue;
                }
                if (c == '<' && src.startsWith("<%@", i)) {
                    int e = src.indexOf("%>", i + 3);
                    if (e < 0) {
                        break;
                    }
                    flushText(text, out);
                    directive(src.substring(i + 3, e).trim(), path, out);
                    i = e + 2;
                    continue;
                }
                if (c == '<' && src.startsWith("<%=", i)) {
                    int e = src.indexOf("%>", i + 3);
                    if (e < 0) {
                        break;
                    }
                    flushText(text, out);
                    element(out, "jsp:expression", src.substring(i + 3, e));
                    i = e + 2;
                    continue;
                }
                if (c == '<' && src.startsWith("<%!", i)) {
                    int e = src.indexOf("%>", i + 3);
                    if (e < 0) {
                        break;
                    }
                    flushText(text, out);
                    element(out, "jsp:declaration", src.substring(i + 3, e));
                    i = e + 2;
                    continue;
                }
                if (c == '<' && src.startsWith("<%", i)) {
                    int e = src.indexOf("%>", i + 2);
                    if (e < 0) {
                        break;
                    }
                    flushText(text, out);
                    element(out, "jsp:scriptlet", src.substring(i + 2, e));
                    i = e + 2;
                    continue;
                }
                if (c == '<' && isTagStart(src, i)) {
                    int e = findTagEnd(src, i);
                    if (e < 0) {
                        text.append(c);
                        i++;
                        continue;
                    }
                    flushText(text, out);
                    out.append(convertTag(src.substring(i, e + 1)));
                    i = e + 1;
                    continue;
                }
                text.append(c);
                i++;
            }
            flushText(text, out);
        }

        private void flushText(StringBuilder text, StringBuilder out) {
            if (text.length() == 0) {
                return;
            }
            String s = text.toString();
            text.setLength(0);
            if (s.trim().isEmpty()) {
                return;
            }
            element(out, "jsp:text", s);
        }

        private void element(StringBuilder out, String qname, String body) {
            out.append('<').append(qname).append(" jsp:id=\"").append(nextId()).append("\">")
                    .append(text(body)).append("</").append(qname).append('>');
        }

        private void directive(String inner, String path, StringBuilder out) throws IOException {
            int split = 0;
            while (split < inner.length() && !Character.isWhitespace(inner.charAt(split))) {
                split++;
            }
            String name = inner.substring(0, split);
            String attrText = split < inner.length() ? inner.substring(split + 1) : "";
            Map<String, String> attrs = JspDirectiveValidator.parseAttributes(attrText);
            switch (name) {
                case "page" -> directiveElement(out, "jsp:directive.page", attrs);
                case "tag" -> directiveElement(out, "jsp:directive.tag", attrs);
                case "attribute" -> directiveElement(out, "jsp:directive.attribute", attrs);
                case "variable" -> directiveElement(out, "jsp:directive.variable", attrs);
                case "include" -> {
                    String file = attrs.get("file");
                    if (file != null && includes != null) {
                        String inc = includes.resolve(path, file.trim());
                        if (inc != null) {
                            // 嵌套 include 的相对路径按被包含片段的「上下文内实际路径」解析，而不是原始
                            // include file 文本（如 /dir/a.jsp include sub/f.jspf 内再 include g.jspf
                            // 应为 /dir/sub/g.jspf，而非 sub/g.jspf）。
                            emit(inc, JspCodegen.resolveIncludePath(path == null ? "/" : path, file.trim()), out);
                        }
                    }
                }
                default -> {
                    // taglib 已转为 jsp:root 的 xmlns 声明；其它指令不进 XML view。
                }
            }
        }

        private void directiveElement(StringBuilder out, String qname, Map<String, String> attrs) {
            out.append('<').append(qname);
            if (attrs != null) {
                for (Map.Entry<String, String> e : attrs.entrySet()) {
                    out.append(' ').append(e.getKey()).append("=\"").append(attr(e.getValue())).append('"');
                }
            }
            out.append(" jsp:id=\"").append(nextId()).append("\"/>");
        }

        /** 保留标签（jsp: 或已声明 taglib 前缀）；HTML 等其它文本按文本转义。 */
        private boolean isTagStart(String src, int i) {
            int j = i + 1;
            boolean closing = j < src.length() && src.charAt(j) == '/';
            if (closing) {
                j++;
            }
            if (j >= src.length() || !(Character.isLetter(src.charAt(j)) || src.charAt(j) == '_')) {
                return false;
            }
            int start = j;
            while (j < src.length() && (Character.isLetterOrDigit(src.charAt(j)) || src.charAt(j) == '_'
                    || src.charAt(j) == '-' || src.charAt(j) == '.')) {
                j++;
            }
            if (j < src.length() && src.charAt(j) == ':') {
                String prefix = src.substring(start, j);
                return "jsp".equals(prefix) || (prefixToUri != null && prefixToUri.containsKey(prefix));
            }
            // 无前缀的 jsp 动作（如 jsp:root 之外）不常见；仅当闭合标签对应已保留元素时更复杂——按文本。
            return false;
        }

        private String convertTag(String raw) {
            if (raw.startsWith("</")) {
                return raw;
            }
            String tag = raw.replace("<%=", "%=").replace("%>", "%");
            int close = tag.endsWith("/>") ? tag.length() - 2 : tag.length() - 1;
            // 自定义标签属性值在经典语法里可含裸 `&` / `<`；XML view 必须转义这些字符，否则
            // TagLibraryValidator 以 XML 解析 PageData 时会因 non-well-formed 失败。
            return escapeAttrValues(tag.substring(0, close)) + " jsp:id=\"" + nextId() + "\""
                    + tag.substring(close);
        }
    }

    /** 仅转义引号内属性值中的 `&` / `<`（保留引号与非 ASCII；引号内文本保持原值供 TLV 读取）。 */
    private static String escapeAttrValues(String tag) {
        StringBuilder sb = new StringBuilder(tag.length() + 16);
        char quote = 0;
        for (int i = 0; i < tag.length(); i++) {
            char c = tag.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    sb.append(c);
                    quote = 0;
                } else if (c == '&') {
                    sb.append("&amp;");
                } else if (c == '<') {
                    sb.append("&lt;");
                } else {
                    sb.append(c);
                }
            } else {
                sb.append(c);
                if (c == '"' || c == '\'') {
                    quote = c;
                }
            }
        }
        return sb.toString();
    }

    private static int findTagEnd(String src, int start) {
        char quote = 0;
        for (int i = start + 1; i < src.length(); i++) {
            char c = src.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static String text(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String attr(String s) {
        return text(s).replace("\"", "&quot;").replace("\n", "&#10;");
    }
}
