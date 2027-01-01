package com.openweb.owc.jsp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * JSP → Java Servlet 源码翻译器。
 *
 * <p>支持：模板文本（含 EL {@code ${...}}）、脚本片 {@code <% ... %>}、表达式 {@code <%= ... %>}、
 * 声明 {@code <%! ... %>}、JSP 注释 {@code <%-- --%>}、page 指令（contentType/import/session/isErrorPage）、
 * include 指令（编译期内联，由 {@link IncludeResolver} 解析）。taglib/自定义标签不在支持范围。</p>
 *
 * <p><b>EL 路径（R5.1）：</b>本类仅在 {@code jsp.taglib.enabled=false} 时作为 0.8.x legacy 翻译器
 * 使用；其模板 EL 走 {@link ElRuntime}/{@link ElEvaluator}（JSP EL 子集，legacy-only，非 EL 5.0、
 * 非 EL TCK 来源）。默认（R5 起 {@code taglib.enabled=true}）由 {@code TaglibJspTranslator} →
 * {@code ElEngine} → Expressly 求值；{@code jsp.el.engine} 无效键已于 R5.1 删除。</p>
 */
public final class JspTranslator {

    /** include 指令：解析目标文件内容（相对 currentJspPath）。 */
    @FunctionalInterface
    public interface IncludeResolver {
        String resolve(String currentJspPath, String includeFile) throws IOException;
    }

    /**
     * 翻译结果（2026-12-26 P3：新增 {@code lineMap}：生成 Java 行 → JSP 源行映射；4 参构造保留兼容）。
     */
    public record Result(String className, String javaSource, String contentType, boolean sessionEnabled,
                         JspLineMap lineMap) {
        public Result(String className, String javaSource, String contentType, boolean sessionEnabled) {
            this(className, javaSource, contentType, sessionEnabled, JspLineMap.EMPTY);
        }
    }

    private JspTranslator() {
    }

    public static Result translate(String jspPath, String jspSource) {
        return translate(jspPath, jspSource, null, null, null);
    }

    public static Result translate(String jspPath, String jspSource, IncludeResolver resolver) {
        return translate(jspPath, jspSource, resolver, null, null);
    }

    /**
     * 带配置/注册表的翻译入口：{@code options.taglibEnabled()=true} → taglib 模式
     * （{@link TaglibJspTranslator}：TLD/自定义标签/EL 函数/JSTL 机制/标准动作）；否则走 0.8.x 子集（本类）。
     */
    public static Result translate(String jspPath, String jspSource, IncludeResolver resolver,
                                   JspOptions options, com.openweb.owc.jsp.taglib.TaglibRegistry registry) {
        if (options != null && options.taglibEnabled()) {
            return TaglibJspTranslator.translate(jspPath, jspSource, resolver, options, registry);
        }
        State state = new State();
        state.elIgnored = options != null && options.elIgnored();
        state.scriptingInvalid = options != null && options.scriptingInvalid();
        state.trimDirectiveWhitespaces = options != null && options.trimDirectiveWhitespaces();
        state.pageCharset = JspCodegen.pageCharset(options);
        state.isXml = options != null && options.isXml();
        state.contentType = JspCodegen.defaultContentType(state.isXml, state.pageCharset);
        state.includeStack.add(jspPath);
        String source = jspSource == null ? "" : jspSource;
        if (options != null && options.isXml()) {
            source = JspXmlConverter.toJspText(source, jspPath);
        }
        if (options != null && options.trimDirectiveWhitespaces()) {
            source = JspWhitespaceTrimmer.trim(source);
        }
        new Scanner(state, resolver).process(source, jspPath, 0);
        return state.build(jspPath);
    }

    // ------------------------------------------------------------------

    private static final class State {
        final StringBuilder body = new StringBuilder();
        final StringBuilder declarations = new StringBuilder();
        final Set<String> imports = new LinkedHashSet<>();
        final List<String> includeStack = new ArrayList<>();
        /** P3：生成 Java 行 → JSP 源行映射。 */
        final JspLineMap.Builder lineMap = JspLineMap.builder();
        String contentType = "text/html;charset=UTF-8";
        boolean sessionEnabled = true;
        boolean errorPage;
        /** jsp-property-group（2026-12-25）：el-ignored / scripting-invalid（由 translate 按有效 options 设置）。 */
        boolean elIgnored;
        boolean scriptingInvalid;
        /** jsp-property-group（2026-12-26）：trim-directive-whitespaces（静态 include 片段同样裁剪）。 */
        boolean trimDirectiveWhitespaces;
        /** 本页有效编码 / 是否 XML 文档（contentType 缺省 charset 补全用；来自 JspOptions.pageCharset/isXml）。 */
        String pageCharset = "UTF-8";
        boolean isXml;
        /** page 指令校验：与 taglib 翻译器共用 {@link JspDirectiveValidator}（单一实现）。 */
        final JspDirectiveValidator directiveValidator = new JspDirectiveValidator();

        Result build(String jspPath) {
            // 类头 / 隐式 import / _jspService 骨架统一由 JspCodegen 生成（与 taglib 模式同源）。
            String className = JspCodegen.pageClassName(jspPath);
            StringBuilder src = new StringBuilder(2048);
            JspCodegen.appendPageHeader(src, className, null, imports, declarations);
            JspCodegen.appendService(src, JspCodegen.ServiceLayout.LEGACY, contentType, jspPath,
                    sessionEnabled, errorPage, null, body);
            String java = src.toString();
            return new Result(className, java, contentType, sessionEnabled, lineMap.parse(java));
        }
    }

    // ------------------------------------------------------------------

    private static final class Scanner {
        private final State state;
        private final IncludeResolver resolver;

        Scanner(State state, IncludeResolver resolver) {
            this.state = state;
            this.resolver = resolver;
        }

        void process(String source, String jspPath, int depth) {
            int i = 0;
            int n = source.length();
            StringBuilder text = new StringBuilder();
            int textStart = 0;
            while (i < n) {
                int open = source.indexOf("<%", i);
                if (open < 0) {
                    if (text.length() == 0) {
                        textStart = i;
                    }
                    text.append(source, i, n);
                    break;
                }
                if (text.length() == 0) {
                    textStart = i;
                }
                text.append(source, i, open);
                emitText(text.toString(), JspLineMap.Builder.lineAt(source, textStart), jspPath);
                text.setLength(0);
                if (source.startsWith("<%--", open)) {
                    int end = source.indexOf("--%>", open + 4);
                    if (end < 0) {
                        throw new JspTranslationException("Unterminated JSP comment in " + jspPath, null,
                                jspPath, JspLineMap.Builder.lineAt(source, open));
                    }
                    i = end + 4;
                    continue;
                }
                if (open + 2 >= n) {
                    throw new JspTranslationException("Unterminated JSP tag in " + jspPath, null,
                            jspPath, JspLineMap.Builder.lineAt(source, open));
                }
                int close = source.indexOf("%>", open + 2);
                if (close < 0) {
                    throw new JspTranslationException("Unterminated JSP tag in " + jspPath, null,
                            jspPath, JspLineMap.Builder.lineAt(source, open));
                }
                char kind = source.charAt(open + 2);
                String inner = source.substring(open + 2, close);
                int line = JspLineMap.Builder.lineAt(source, open);
                if (kind != '@' && state.scriptingInvalid) {
                    throw new JspTranslationException("Scripting elements are disallowed by jsp-property-group "
                            + "(scripting-invalid) in " + jspPath, null, jspPath, line);
                }
                if (kind == '@') {
                    try {
                        handleDirective(inner.substring(1), jspPath, depth);
                    } catch (RuntimeException e) {
                        throw JspTranslationException.locate(e, jspPath, line);
                    }
                } else if (kind == '!') {
                    state.declarations.append(state.lineMap.annotate(inner.substring(1), line, jspPath));
                } else if (kind == '=') {
                    appendExpression(inner.substring(1), line, jspPath);
                } else {
                    state.body.append(state.lineMap.annotate(inner, line, jspPath));
                }
                i = close + 2;
            }
            emitText(text.toString(), JspLineMap.Builder.lineAt(source, textStart), jspPath);
        }

        /** {@code <%= expr %>}：生成片段统一由 {@link JspCodegen#expressionStatement} 产出。 */
        private void appendExpression(String expr, int line, String jspPath) {
            state.body.append(JspCodegen.expressionStatement(expr, line, state.lineMap, jspPath, true));
        }

        private static int newlinesBefore(String s, int end) {
            int count = 0;
            for (int k = 0; k < end && k < s.length(); k++) {
                if (s.charAt(k) == '\n') {
                    count++;
                }
            }
            return count;
        }

        // ------------------------------------------------------------------
        // 指令
        // ------------------------------------------------------------------

        private void handleDirective(String body, String jspPath, int depth) {
            String content = body.trim();
            int split = 0;
            while (split < content.length() && !Character.isWhitespace(content.charAt(split))) {
                split++;
            }
            String name = content.substring(0, split);
            String attrText = split < content.length() ? content.substring(split + 1) : "";
            Map<String, String> attrs = JspDirectiveValidator.parseAttributes(attrText);
            switch (name) {
                case "page" -> {
                    state.directiveValidator.validatePage(attrs, jspPath);
                    String contentType = attrs.get("contentType");
                    if (contentType != null) {
                        state.contentType = JspEncoding.withDefaultCharset(contentType,
                                state.pageCharset, state.isXml);
                    }
                    String imports = attrs.get("import");
                    if (imports != null) {
                        for (String imp : imports.split(",")) {
                            String trimmed = imp.trim();
                            if (!trimmed.isEmpty()) {
                                state.imports.add(trimmed);
                            }
                        }
                    }
                    String session = attrs.get("session");
                    if (session != null) {
                        state.sessionEnabled = !"false".equalsIgnoreCase(session.trim());
                    }
                    String isErrorPage = attrs.get("isErrorPage");
                    if (isErrorPage != null) {
                        state.errorPage = "true".equalsIgnoreCase(isErrorPage.trim());
                    }
                }
                case "include" -> {
                    String file = attrs.get("file");
                    if (file != null && resolver != null && depth < 20 && !state.includeStack.contains(file)) {
                        try {
                            String included = resolver.resolve(jspPath, file);
                            if (state.trimDirectiveWhitespaces) {
                                included = JspWhitespaceTrimmer.trim(included);
                            }
                            state.includeStack.add(file);
                            // P3：include 片段以自身路径+行号参与映射（解析相对 include 也更准确）
                            process(included, JspCodegen.resolveIncludePath(jspPath, file), depth + 1);
                            state.includeStack.remove(file);
                        } catch (IOException e) {
                            throw new IllegalArgumentException("JSP include failed: " + file + ": " + e.getMessage(), e);
                        }
                    }
                }
                default -> {
                    // taglib 等：不在支持范围，忽略
                }
            }
        }


        // ------------------------------------------------------------------
        // 文本（含 EL）
        // ------------------------------------------------------------------

        private void emitText(String text, int startLine, String jspPath) {
            if (text.isEmpty()) {
                return;
            }
            if (state.elIgnored) {
                // el-ignored：模板文本中的 ${...} 按字面量输出
                JspCodegen.appendLiteralWrite(state.body, text);
                return;
            }
            int i = 0;
            int n = text.length();
            StringBuilder literal = new StringBuilder();
            while (i < n) {
                int start = text.indexOf("${", i);
                if (start < 0) {
                    literal.append(text, i, n);
                    break;
                }
                literal.append(text, i, start);
                int end = JspCodegen.findClosingBrace(text, start + 2);
                if (end < 0) {
                    literal.append(text, start, n);
                    break;
                }
                flushLiteral(literal);
                String expression = text.substring(start + 2, end);
                // P3：该 EL 语句对应 JSP 源行（文本起始行 + 文本内换行数）
                int elLine = startLine + newlinesBefore(text, start);
                state.body.append("out.print(com.openweb.owc.jsp.ElRuntime.value(\"")
                        .append(JspCodegen.escapeJava(expression))
                        .append("\", request, session, application));")
                        .append(state.lineMap.exactSuffix(jspPath, elLine)).append('\n');
                i = end + 1;
            }
            flushLiteral(literal);
        }

        private void flushLiteral(StringBuilder literal) {
            if (literal.length() > 0) {
                JspCodegen.appendLiteralWrite(state.body, literal.toString());
                literal.setLength(0);
            }
        }
    }

}
