package com.openweb.owc.jsp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * JSP / tag-file 生成 Servlet 源码的<b>唯一</b>代码生成支持（single source of truth）。
 *
 * <p>本类承载「与语法策略无关」的生成片段与转义规则：包名/隐式 import/类头、{@code _jspService}
 * 骨架（内容类型、session/pageContext、隐式对象、错误页 {@code exception}、try/finally/flush）、
 * Java 字符串字面量转义、页面类名/hash、include 相对路径、EL 花括号匹配、{@code SKIP_PAGE} 片段。
 * {@link JspTranslator}（0.8.x 子集）与 {@link TaglibJspTranslator}（taglib / tag-file 模式）只负责
 * 各自的「扫描 source → 产出 body 片段」语法策略，不得再各自拼接上述公共片段。</p>
 *
 * <p><b>兼容边界</b>：两翻译器历史上生成的源码有少量等价差异（legacy 页的 {@code _jspService} 声明
 * {@code JspException}、taglib 页不声明；legacy 页总是暴露 {@code session} 变量、taglib 在
 * {@code session="false"} 时只生成内部 {@code _owcSession}；错误页局部量类型 {@code java.lang.Throwable}
 * vs {@code Throwable}；taglib 页捕获页面异常交 {@code pageContext.handlePageException}）。这些差异
 * 由 {@link ServiceLayout} 显式参数化，使两模式生成源码在收敛前后逐字节不变，不引入行为变化。</p>
 */
final class JspCodegen {

    /** 生成类所在包（页面类与 tag 文件嵌套类共用）。 */
    static final String PACKAGE = "com.openweb.owc.jsp.generated";
    /** 页面生成类默认父类（{@code <%@ page extends %>} 可覆盖）。 */
    static final String DEFAULT_SUPERCLASS = "com.openweb.owc.jsp.HttpJspBase";
    /** 运行时/EL 实现包前缀（生成源码用全限定名，避免依赖页面 import）。 */
    static final String RUNTIME_PREFIX = "com.openweb.owc.jsp.runtime.";
    static final String EL_PREFIX = "com.openweb.owc.jsp.el.";

    /**
     * JSP 3.1 §JSP.7.1.1 隐式 import（JSP 页与 tag-file 生成类共用的单一来源）。
     * 两个翻译器的 {@code build()} 都通过 {@link #appendImplicitImports(StringBuilder)} 写入。
     */
    static final String IMPLICIT_IMPORTS =
            "import jakarta.servlet.*;\n"
            + "import jakarta.servlet.http.*;\n"
            + "import jakarta.servlet.jsp.*;\n";

    private JspCodegen() {
    }

    // ------------------------------------------------------------------
    // 隐式 import / 页面类名 / 默认 contentType
    // ------------------------------------------------------------------

    /** 把 JSP 规范隐式 import 追加到生成的 servlet 源码（显式 import 由调用方随后追加）。 */
    static void appendImplicitImports(StringBuilder src) {
        src.append(IMPLICIT_IMPORTS);
    }

    /** 页面有效编码：显式 page-charset / jsp-property-group 传入值，缺省 UTF-8。 */
    static String pageCharset(JspOptions options) {
        return options == null || options.pageCharset() == null || options.pageCharset().isBlank()
                ? "UTF-8" : options.pageCharset();
    }

    /**
     * 缺省响应 Content-Type（JSP 3.1 §JSP.4.2）：JSP 文档 {@code text/xml; charset=UTF-8}，
     * 标准语法 {@code text/html;charset=<页面编码>}。page 指令 contentType 可覆盖。
     */
    static String defaultContentType(boolean isXml, String pageCharset) {
        String cs = pageCharset == null || pageCharset.isBlank() ? "UTF-8" : pageCharset;
        return isXml ? "text/xml; charset=UTF-8" : "text/html;charset=" + cs;
    }

    /** 生成页面类名：{@code Jsp_<净化路径>_<12 位路径 hash>}（与 {@link JspCompiler} 的缓存 hash 无关）。 */
    static String pageClassName(String jspPath) {
        return "Jsp_" + jspPath.replaceAll("[^A-Za-z0-9]", "_") + "_" + shortHash(jspPath);
    }

    /** 页面类名后缀：SHA-256 前 6 字节（12 hex）。 */
    static String shortHash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------
    // 转义 / 词法辅助（两翻译器共用唯一实现）
    // ------------------------------------------------------------------

    /** Java 字符串字面量转义（保留非 ASCII 原字符，编译时以 UTF-8 编码）。 */
    static String escapeJava(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    /** 模板文本字面量输出片段：{@code out.write("<已转义>");}（两翻译器唯一生成点）。 */
    static void appendLiteralWrite(StringBuilder dst, String text) {
        dst.append("out.write(\"").append(escapeJava(text)).append("\");\n");
    }

    /**
     * {@code <%= expr %>} / {@code <jsp:expression>} 的表达式输出片段（单行保持 {@code out.print(expr);}
     * 原样 + 行尾标记；多行逐行标记）。
     *
     * <p>兼容边界 {@code singleLineUsesExprLine}：legacy 翻译器把单行表达式的行标记落在去掉前导空白后
     * 首个 token 所在行；taglib 翻译器历史上落在表达式起始行。两者仅影响行号映射标记，不影响输出。</p>
     *
     * @param expr        {@code <%= %} 之后的原始内容（含前导空白，未 trim）
     * @param firstLine   表达式起始 JSP 行；{@code <= 0} 表示 snippet（不写行标记）
     * @param lineMap     当前翻译的行号映射构建器
     * @param mappingFile 当前映射文件（页面 / include / tag 文件）
     */
    static String expressionStatement(String expr, int firstLine, JspLineMap.Builder lineMap,
                                      String mappingFile, boolean singleLineUsesExprLine) {
        String trimmed = expr.trim();
        if (firstLine <= 0) {
            return "out.print(" + trimmed + ");\n";
        }
        int exprLine = firstLine;
        for (int k = 0; k < expr.length() && Character.isWhitespace(expr.charAt(k)); k++) {
            if (expr.charAt(k) == '\n') {
                exprLine++;
            }
        }
        if (trimmed.indexOf('\n') < 0) {
            int line = singleLineUsesExprLine ? exprLine : firstLine;
            return "out.print(" + trimmed + ");" + lineMap.exactSuffix(mappingFile, line) + "\n";
        }
        return "out.print(" + lineMap.annotate(trimmed, exprLine, mappingFile) + ");\n";
    }

    /** 相对 include 目标路径（按当前 JSP 上下文路径解析，仅用于映射/嵌套解析）。 */
    static String resolveIncludePath(String currentJspPath, String includeFile) {
        if (includeFile.startsWith("/")) {
            return includeFile;
        }
        int slash = currentJspPath.lastIndexOf('/');
        String dir = slash >= 0 ? currentJspPath.substring(0, slash + 1) : "/";
        return dir + includeFile;
    }

    /** 从 {@code from} 起匹配 {@code ${...}} / {@code #{...}} 的闭合 {@code }}（感知引号与嵌套花括号）。 */
    static int findClosingBrace(String text, int from) {
        int depth = 0;
        char quote = 0;
        boolean escape = false;
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                if (depth == 0) {
                    return i;
                }
                depth--;
            }
        }
        return -1;
    }

    /**
     * 标签/动作返回 {@code SKIP_PAGE}（或 tag 文件内 {@code jsp:forward} 后）的结束片段。
     * tag 文件 {@code doTag()} 或标签体 lambda 内需抛 {@link jakarta.servlet.jsp.SkipPageException}
     * 向上传播；页面 {@code _jspService} 内先 flush 再 return。
     */
    static String skipPageStatement(boolean nested) {
        if (nested) {
            // 用 if (true) 包裹以满足 javac 可达性分析（后续生成代码仍可达）。
            return "if (true) { throw new jakarta.servlet.jsp.SkipPageException(); } ";
        }
        return "try { out.flush(); } catch (java.io.IOException _owcFlush) { } return; ";
    }

    /**
     * 把 {@link PageLocalHoister} 的局部变量提升结果包进 per-request/per-invocation 持有类（唯一包装实现）：
     * 页面 {@code _jspService} 与 tag 文件 {@code doTag} 共用同一结构——
     * {@code final class <holder> { <fields> } final <holder> _owcLocals = new <holder>(); <重写后的 body>}。
     *
     * <p>无线索（{@code fields} 为空）时原样返回 {@code code}，因此未启用提升的页面/tag 文件生成代码逐字节不变。
     * 持有类声明为局部类（不是 servlet / SimpleTag 实例字段），并发请求/tag 调用互不干扰。</p>
     *
     * @param locals          提升结果（重写后的代码 + 字段声明）
     * @param holderClassName 局部持有类名（页面 {@code _OwcPageLocals}；tag 文件 {@code _OwcTagFileLocals}）
     * @param indent          持有类声明与实例化行相对于当前块缩进（页面 12 空格；tag 文件 doTag 16 空格）
     */
    static String wrapHoistedLocals(PageLocalHoister.Result locals, String holderClassName, String indent) {
        if (locals == null) {
            return "";
        }
        if (locals.fields().isEmpty()) {
            return locals.code();
        }
        StringBuilder hoisted = new StringBuilder();
        hoisted.append(indent).append("final class ").append(holderClassName).append(" {\n");
        for (String field : locals.fields()) {
            hoisted.append(indent).append("    ").append(field).append(";\n");
        }
        hoisted.append(indent).append("}\n");
        hoisted.append(indent).append("final ").append(holderClassName)
                .append(" _owcLocals = new ").append(holderClassName).append("();\n");
        hoisted.append(locals.code());
        return hoisted.toString();
    }

    // ------------------------------------------------------------------
    // 页面类头 / _jspService 骨架（两翻译器唯一生成点）
    // ------------------------------------------------------------------

    /**
     * 页面类头：package → 隐式 import → 显式 import → {@code public final class ... extends ...} →
     * {@code serialVersionUID} → {@code declarations}（{@code <%! %>}）。调用方随后可追加页面字段
     * （taglib 的 {@code _OWC_FUNCTIONS} / tag 文件嵌套类）再调用 {@link #appendService}。
     */
    static void appendPageHeader(StringBuilder src, String className, String superClass,
                                 Iterable<String> imports, CharSequence declarations) {
        src.append("package ").append(PACKAGE).append(";\n\n");
        appendImplicitImports(src);
        for (String imp : imports) {
            src.append("import ").append(imp).append(";\n");
        }
        src.append("\npublic final class ").append(className)
                .append(" extends ")
                .append(superClass == null || superClass.isBlank() ? DEFAULT_SUPERCLASS : superClass)
                .append(" {\n");
        src.append("    private static final long serialVersionUID = 1L;\n");
        src.append(declarations);
    }

    /**
     * 两翻译器 {@code _jspService} 骨架的等价历史差异（均属合法/等价的生成形式）。显式建模而不是把
     * {@code if (legacy)} 散落到生成片段里。
     *
     * @param exposeSessionVariable   是否暴露隐式 {@code session} 变量（taglib 在 session="false" 时不暴露）
     * @param declareJspException     {@code _jspService} throws 是否声明 {@code JspException}
     * @param errorPageExceptionType  {@code isErrorPage} 时局部量 {@code exception} 的类型写法
     * @param handlePageException     是否生成 {@code catch (Throwable) -> pageContext.handlePageException}
     */
    record ServiceLayout(boolean exposeSessionVariable, boolean declareJspException,
                         String errorPageExceptionType, boolean handlePageException) {

        /** 0.8.x 子集（{@link JspTranslator}）的历史生成形式。 */
        static final ServiceLayout LEGACY =
                new ServiceLayout(true, true, "java.lang.Throwable", false);

        /** taglib 模式（{@link TaglibJspTranslator}）的历史生成形式；session="false" 时不暴露 session。 */
        static ServiceLayout taglib(boolean sessionEnabled) {
            return new ServiceLayout(sessionEnabled, false, "Throwable", true);
        }
    }

    /**
     * 追加完整 {@code _jspService}（签名 + 隐式对象 + body + 错误处理/finally/flush + 类收尾）。
     * 两翻译器只提供各自 body 与（taglib 的）{@code pageContextSetup}。
     *
     * @param src            生成源码缓冲（已含 {@link #appendPageHeader} 与页面字段）
     * @param layout         兼容边界，见 {@link ServiceLayout}
     * @param contentType    已确定的响应 Content-Type（page 指令已覆盖默认值）
     * @param jspPath        页面上下文路径（用于 {@code pageContext.setJspPath}）
     * @param sessionEnabled page 指令 session 取值
     * @param errorPage      page 指令 isErrorPage 取值
     * @param pageContextSetup {@code PageContextImpl.create} 之后、{@code setJspPath} 之前的注入片段
     *                        （taglib：setFunctions/setBufferConfig/setErrorOnELNotFound/setErrorPage；
     *                        legacy：null）
     * @param body           页面/标签生成的 Java 语句（两翻译器各自的语法策略产物）
     */
    static void appendService(StringBuilder src, ServiceLayout layout, String contentType, String jspPath,
                              boolean sessionEnabled, boolean errorPage, CharSequence pageContextSetup,
                              CharSequence body) {
        appendServiceHeader(src, layout.declareJspException());
        src.append("        response.setContentType(\"").append(escapeJava(contentType)).append("\");\n");
        if (layout.exposeSessionVariable()) {
            src.append("        jakarta.servlet.http.HttpSession session = request.getSession(")
                    .append(sessionEnabled).append(");\n");
        } else {
            // JSP 规范：session="false" 时隐式对象 session 不可用；引用它必须是翻译期错误（javac 未知符号 → 500）
            src.append("        jakarta.servlet.http.HttpSession _owcSession = request.getSession(false);\n");
        }
        String sessionVar = layout.exposeSessionVariable() ? "session" : "_owcSession";
        src.append("        ").append(RUNTIME_PREFIX).append("PageContextImpl pageContext = ")
                .append(RUNTIME_PREFIX).append("PageContextImpl.create(this, request, response, ")
                .append(sessionVar).append(");\n");
        if (pageContextSetup != null && pageContextSetup.length() > 0) {
            src.append(pageContextSetup);
        }
        src.append("        pageContext.setJspPath(\"").append(escapeJava(jspPath)).append("\");\n");
        src.append("        jakarta.servlet.jsp.JspWriter out = pageContext.getOut();\n");
        src.append("        jakarta.servlet.ServletContext application = pageContext.getServletContext();\n");
        src.append("        jakarta.servlet.ServletConfig config = pageContext.getServletConfig();\n");
        src.append("        Object page = pageContext.getPage();\n");
        if (errorPage) {
            String exType = layout.errorPageExceptionType();
            src.append("        ").append(exType).append(" exception = (").append(exType)
                    .append(") request.getAttribute(\"jakarta.servlet.error.exception\");\n");
        }
        boolean handle = layout.handlePageException();
        if (handle) {
            src.append("        boolean _owcHandled = false;\n");
        }
        src.append("        try {\n");
        src.append(body);
        if (handle) {
            // P3 错误处理：页面体抛出异常时不 flush（应用层 flush 会提交响应，容器无法再写 500/错误页）。
            // finally 只 release；正常结束时在 try 之后 flush；SkipPage/forward 的提前 return 前显式 flush。
            src.append("        } catch (java.lang.Throwable _owcErr) {\n");
            src.append("            pageContext.handlePageException(_owcErr);\n");
            src.append("            _owcHandled = true;\n");
            src.append("        } finally {\n");
        } else {
            src.append("        } finally {\n");
        }
        src.append("            pageContext.release();\n");
        src.append("        }\n");
        if (handle) {
            src.append("        if (!_owcHandled) { try { out.flush(); } catch (java.io.IOException _owcFlush) { } }\n");
        } else {
            src.append("        try { out.flush(); } catch (java.io.IOException _owcFlush) { }\n");
        }
        src.append("    }\n}\n");
    }

    /** {@code _jspService} 方法签名（两模式唯一模板；throws 子句由兼容边界决定）。 */
    private static void appendServiceHeader(StringBuilder src, boolean declareJspException) {
        src.append("\n    @Override\n");
        src.append("    public void _jspService(jakarta.servlet.http.HttpServletRequest request,\n");
        src.append("                            jakarta.servlet.http.HttpServletResponse response)\n");
        if (declareJspException) {
            src.append("            throws jakarta.servlet.ServletException, jakarta.servlet.jsp.JspException,\n");
            src.append("                   java.io.IOException {\n");
        } else {
            src.append("            throws jakarta.servlet.ServletException, java.io.IOException {\n");
        }
    }
}
