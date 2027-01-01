package com.openweb.owc.jsp;

/**
 * JSP 翻译或编译失败。
 *
 * <p>2026-12-26（P3）：新增可选 JSP 源位置（{@link #jspFile()} / {@link #jspLine()}，1-based；未知时
 * {@code jspLine() == -1}）。javac 诊断行号经 {@link JspLineMap} 换算为 JSP 源行；消息中也以
 * {@code file:line: message} 形式给出。原构造器/字段保持兼容。</p>
 */
public class JspCompilationException extends Exception {

    private static final long serialVersionUID = 1L;

    private final String generatedSource;

    /** JSP 源文件（上下文路径）；未知时 null。 */
    private String jspFile;
    /** JSP 源行号（1-based）；未知时 -1。 */
    private int jspLine = -1;

    public JspCompilationException(String message) {
        this(message, null, null);
    }

    public JspCompilationException(String message, Throwable cause) {
        this(message, null, cause);
    }

    public JspCompilationException(String message, String generatedSource) {
        this(message, generatedSource, null);
    }

    public JspCompilationException(String message, String generatedSource, Throwable cause) {
        super(message, cause);
        this.generatedSource = generatedSource;
    }

    /** 生成的 Java 源码（诊断用；可能为 null）。 */
    public String generatedSource() {
        return generatedSource;
    }

    /** 错误所在 JSP 源文件（上下文路径，如 {@code /bad.jsp}）；未知时 null。 */
    public String jspFile() {
        return jspFile;
    }

    /** 错误所在 JSP 源行号（1-based）；未知时 -1。 */
    public int jspLine() {
        return jspLine;
    }

    /** 是否带 JSP 源位置。 */
    public boolean hasJspLocation() {
        return jspFile != null && jspLine > 0;
    }

    /** {@code file:line} 形式的位置；未知时 null。 */
    public String location() {
        return hasJspLocation() ? jspFile + ":" + jspLine : null;
    }

    /** 记录 JSP 源位置（首个错误位置；已有位置时不覆盖）。返回 this 便于链式。 */
    public JspCompilationException withJspLocation(String file, int line) {
        if (this.jspFile == null && file != null) {
            this.jspFile = file;
            this.jspLine = line;
        }
        return this;
    }
}
