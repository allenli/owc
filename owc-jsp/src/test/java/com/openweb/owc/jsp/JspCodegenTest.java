package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 回归：JSP 页面（legacy 子集）与 taglib 模式共用唯一 {@link JspCodegen}——
 * 隐式 import、页面类头、{@code _jspService} 骨架、转义/词法辅助不再各写一套。
 */
class JspCodegenTest {

    private static final String PAGE = """
            <%@ page contentType="text/plain" import="java.util.List" %>x <%= 1 + 1 %> ${2 + 3}""";

    private static JspTranslator.Result translate(boolean taglib, String jspPath, String source,
                                                  boolean isErrorPage) {
        // R5：jsp.taglib.enabled 默认 true；本测试显式区分 legacy / taglib 两种翻译器，不能依赖默认值。
        JspOptions options = JspOptions.builder().taglibEnabled(taglib).build();
        String page = isErrorPage ? "<%@ page isErrorPage=\"true\" %>" + source : source;
        return JspTranslator.translate(jspPath, page, null, options, null);
    }

    @Test
    void bothTranslatorModesShareImplicitImportsAndServiceSkeleton() {
        JspTranslator.Result legacy = translate(false, "/shared/page.jsp", PAGE, false);
        JspTranslator.Result taglib = translate(true, "/shared/page.jsp", PAGE, false);
        for (JspTranslator.Result r : new JspTranslator.Result[] {legacy, taglib}) {
            assertThat(r.javaSource())
                    .startsWith("package com.openweb.owc.jsp.generated;\n\n" + JspCodegen.IMPLICIT_IMPORTS
                            + "import java.util.List;\n\npublic final class " + r.className()
                            + " extends com.openweb.owc.jsp.HttpJspBase {\n")
                    .contains("    private static final long serialVersionUID = 1L;\n")
                    .contains("    @Override\n    public void _jspService("
                            + "jakarta.servlet.http.HttpServletRequest request,\n")
                    .contains("        response.setContentType(\"text/plain;charset=UTF-8\");\n")
                    .contains("        com.openweb.owc.jsp.runtime.PageContextImpl pageContext = ")
                    .contains("        pageContext.setJspPath(\"/shared/page.jsp\");\n")
                    .contains("        jakarta.servlet.jsp.JspWriter out = pageContext.getOut();\n")
                    .contains("        jakarta.servlet.ServletContext application = "
                            + "pageContext.getServletContext();\n")
                    .contains("        jakarta.servlet.ServletConfig config = pageContext.getServletConfig();\n")
                    .contains("        Object page = pageContext.getPage();\n")
                    .contains("        try {\n")
                    .contains("            pageContext.release();\n")
                    .contains("out.write(\"x \");\n")
                    .contains("out.print(1 + 1);");
        }
        assertThat(legacy.className()).isEqualTo(taglib.className())
                .isEqualTo(JspCodegen.pageClassName("/shared/page.jsp"));
        // 兼容边界：legacy 页声明 JspException，taglib 页不声明；两者都是 HttpJspBase 的合法覆盖。
        assertThat(legacy.javaSource()).contains("jakarta.servlet.jsp.JspException,");
        assertThat(taglib.javaSource()).doesNotContain("jakarta.servlet.jsp.JspException,");
    }

    @Test
    void errorPageAndSessionCompatibilityBoundariesLiveInSharedSkeleton() {
        JspTranslator.Result legacy = translate(false, "/err/legacy.jsp",
                "<%@ page session=\"false\" %>x<%= 1 %>", true);
        assertThat(legacy.javaSource())
                .contains("jakarta.servlet.http.HttpSession session = request.getSession(false);\n")
                .contains("        java.lang.Throwable exception = (java.lang.Throwable) request.getAttribute("
                        + "\"jakarta.servlet.error.exception\");\n")
                .contains("        } finally {\n            pageContext.release();\n        }\n")
                .contains("        try { out.flush(); } catch (java.io.IOException _owcFlush) { }\n")
                .doesNotContain("_owcHandled")
                .doesNotContain("handlePageException");

        JspTranslator.Result taglib = translate(true, "/err/taglib.jsp",
                "<%@ page session=\"false\" errorPage=\"/err.jsp\" %>x<%= 1 %>", true);
        assertThat(taglib.javaSource())
                .contains("        jakarta.servlet.http.HttpSession _owcSession = request.getSession(false);\n")
                .doesNotContain("jakarta.servlet.http.HttpSession session =")
                .contains("PageContextImpl.create(this, request, response, _owcSession);\n")
                .contains("        pageContext.setErrorPage(\"/err.jsp\");\n")
                .contains("        Throwable exception = (Throwable) request.getAttribute("
                        + "\"jakarta.servlet.error.exception\");\n")
                .contains("        boolean _owcHandled = false;\n")
                .contains("        } catch (java.lang.Throwable _owcErr) {\n"
                        + "            pageContext.handlePageException(_owcErr);\n"
                        + "            _owcHandled = true;\n"
                        + "        } finally {\n")
                .contains("        if (!_owcHandled) { try { out.flush(); } "
                        + "catch (java.io.IOException _owcFlush) { } }\n");
    }

    @Test
    void pageClassNameAndDefaultContentTypeAreSingleSource() {
        assertThat(JspCodegen.pageClassName("/a/b.jsp")).matches("Jsp__a_b_jsp_[0-9a-f]{12}");
        assertThat(JspCodegen.pageClassName("/a/b.jsp")).isEqualTo(JspCodegen.pageClassName("/a/b.jsp"));
        assertThat(JspCodegen.pageClassName("/a/b.jsp")).isNotEqualTo(JspCodegen.pageClassName("/a/c.jsp"));
        assertThat(JspCodegen.defaultContentType(false, "EUC-JP")).isEqualTo("text/html;charset=EUC-JP");
        assertThat(JspCodegen.defaultContentType(true, "EUC-JP")).isEqualTo("text/xml; charset=UTF-8");
        assertThat(JspCodegen.pageCharset(null)).isEqualTo("UTF-8");
        assertThat(JspCodegen.pageCharset(JspOptions.builder().pageCharset("Shift_JIS").build()))
                .isEqualTo("Shift_JIS");
    }

    @Test
    void sharedLexicalAndSnippetHelpersKeepLegacyBehaviour() {
        assertThat(JspCodegen.escapeJava("a\"b\\c\n\t\u0001")).isEqualTo("a\\\"b\\\\c\\n\\t\\u0001");
        assertThat(JspCodegen.findClosingBrace("${a + '}' + {x}} tail", 2)).isEqualTo(15);
        assertThat(JspCodegen.findClosingBrace("${a", 2)).isEqualTo(-1);
        assertThat(JspCodegen.resolveIncludePath("/dir/page.jsp", "frag.jspf")).isEqualTo("/dir/frag.jspf");
        assertThat(JspCodegen.resolveIncludePath("/dir/page.jsp", "/WEB-INF/x.jspf")).isEqualTo("/WEB-INF/x.jspf");
        assertThat(JspCodegen.skipPageStatement(false))
                .isEqualTo("try { out.flush(); } catch (java.io.IOException _owcFlush) { } return; ");
        assertThat(JspCodegen.skipPageStatement(true))
                .isEqualTo("if (true) { throw new jakarta.servlet.jsp.SkipPageException(); } ");
    }

    @Test
    void expressionStatementHonoursBothLineMappingCompatibilities() {
        JspLineMap.Builder builder = JspLineMap.builder();
        String legacySingle = JspCodegen.expressionStatement("\n 1 + 1", 3, builder, "/p.jsp", true);
        String taglibSingle = JspCodegen.expressionStatement("\n 1 + 1", 3, builder, "/p.jsp", false);
        assertThat(legacySingle).isEqualTo("out.print(1 + 1); //@OWC-JSP:0:4\n");
        assertThat(taglibSingle).isEqualTo("out.print(1 + 1); //@OWC-JSP:0:3\n");
        assertThat(JspCodegen.expressionStatement("1 +\n 1", 0, builder, "/p.jsp", false))
                .isEqualTo("out.print(1 +\n 1);\n");
    }
}
