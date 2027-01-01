package com.openweb.owc.jsp;

/**
 * 翻译期错误（段落/标签/指令级）附带 JSP 源位置：{@link JspCompiler} 捕获后写入
 * {@link JspCompilationException#jspFile()} / {@link JspCompilationException#jspLine()}，
 * 让 {@code owc jspc} 与 {@link JspServlet} 日志能打印 {@code file:line}。
 */
final class JspTranslationException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final String jspFile;
    private final int jspLine;

    JspTranslationException(String message, Throwable cause, String jspFile, int jspLine) {
        super(message, cause);
        this.jspFile = jspFile;
        this.jspLine = jspLine;
    }

    String jspFile() {
        return jspFile;
    }

    int jspLine() {
        return jspLine;
    }

    /** 已有位置的原样返回；否则用给定文件/行包装（保留原异常类型信息在 cause 中）。 */
    static RuntimeException locate(RuntimeException e, String file, int line) {
        if (e instanceof JspTranslationException te) {
            return te;
        }
        JspTranslationException located = new JspTranslationException(e.getMessage(), e, file, line);
        located.setStackTrace(e.getStackTrace());
        return located;
    }
}
