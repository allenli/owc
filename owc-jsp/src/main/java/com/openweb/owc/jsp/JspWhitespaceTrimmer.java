package com.openweb.owc.jsp;

/**
 * {@code jsp-property-group} 的 {@code trim-directive-whitespaces}（2026-12-26）：
 * 删除「整行只包含 JSP 指令/脚本/表达式/声明/注释 + 空白」的模板文本空白（保留元素本身及其效果）。
 *
 * <p>语义（参考 JSP 规范与 Tomcat 行为）：</p>
 * <ul>
 *   <li>某一行若只含 JSP 元素（{@code <%@ %>}、{@code <% %>}、{@code <%= %>}、{@code <%! %>}、
 *       {@code <%-- --%>}）与空白，则该行的模板空白（含行尾换行）被删除，元素仍按原位置保留并执行；</li>
 *   <li>含非空白模板文本的行保持不变（如 {@code <%@ page %> text}）；</li>
 *   <li>纯空白行（不含任何 JSP 元素）保持不变；</li>
 *   <li>跨多行的元素：其占据的每一行若没有其它模板文本，则该行的模板空白被删除（元素本身完整保留）。</li>
 * </ul>
 *
 * <p>预处理发生在翻译前（P1 旧 translator 与 taglib 模式一致）；静态 include 片段同样适用。</p>
 */
public final class JspWhitespaceTrimmer {

    private JspWhitespaceTrimmer() {
    }

    public static String trim(String source) {
        if (source == null || source.isEmpty()) {
            return source == null ? "" : source;
        }
        int n = source.length();
        boolean[] inElement = new boolean[n];
        int[] lineOf = new int[n];
        int lines = 1;
        for (int i = 0; i < n; i++) {
            lineOf[i] = lines - 1;
            if (source.charAt(i) == '\n') {
                lines++;
            }
        }
        // 标记 JSP 元素区间（与翻译器相同的词法：<%-- --%> 注释、<%@ 指令、<% 其它）
        int i = 0;
        while (i < n) {
            int open = source.indexOf("<%", i);
            if (open < 0) {
                break;
            }
            int end;
            if (source.startsWith("<%--", open)) {
                int e = source.indexOf("--%>", open + 4);
                if (e < 0) {
                    end = n;
                } else {
                    end = e + 4;
                }
            } else {
                int e = source.indexOf("%>", open + 2);
                if (e < 0) {
                    end = n;
                } else {
                    end = e + 2;
                }
            }
            for (int k = open; k < end; k++) {
                inElement[k] = true;
            }
            i = end;
        }
        boolean[] hasElement = new boolean[lines];
        boolean[] hasText = new boolean[lines];
        for (int k = 0; k < n; k++) {
            int line = lineOf[k];
            if (inElement[k]) {
                hasElement[line] = true;
            } else if (!Character.isWhitespace(source.charAt(k))) {
                hasText[line] = true;
            }
        }
        boolean[] drop = new boolean[lines];
        boolean any = false;
        for (int l = 0; l < lines; l++) {
            drop[l] = hasElement[l] && !hasText[l];
            any |= drop[l];
        }
        if (!any) {
            return source;
        }
        StringBuilder out = new StringBuilder(n);
        for (int k = 0; k < n; k++) {
            if (drop[lineOf[k]] && !inElement[k]) {
                continue;
            }
            out.append(source.charAt(k));
        }
        return out.toString();
    }
}
