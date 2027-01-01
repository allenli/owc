package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.taglib.TaglibRegistry;
import com.openweb.owc.jsp.taglib.TldCache;

/**
 * Pages 3.1 negative / config / encoding 回归（Round-1 r2-pages-negcfg）：
 * <ul>
 *   <li>page 指令 isELIgnored 覆盖 jsp-property-group el-ignored（Table JSP.3-1）；</li>
 *   <li>errorOnELNotFound 生成 pageContext 标志；</li>
 *   <li>jsp:root version / 位置约束、jsp:text 体限制、jsp:attribute fragment 体禁脚本；</li>
 *   <li>jsp:plugin 属性/表达式/上下文校验；</li>
 *   <li>默认 contentType/charset 补全（页面编码 / JSP 文档）。</li>
 * </ul>
 */
class JspPages31ConfigRegressionTest {

    @TempDir
    Path tempDir;

    private Path root;
    private TaglibRegistry registry;

    private static final String TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>probe</short-name>
              <uri>http://example.test/probe</uri>
              <tag>
                <name>frag</name>
                <tag-class>owctest.tags.PrecompileEchoTag</tag-class>
                <body-content>JSP</body-content>
                <attribute><name>fragAttribute</name><fragment>true</fragment></attribute>
              </tag>
            </taglib>
            """;

    @BeforeEach
    void setUp() throws IOException {
        TldCache.clear();
        root = tempDir.resolve("webapp");
        Files.createDirectories(root);
        Path tld = root.resolve("WEB-INF/probe.tld");
        Files.createDirectories(tld.getParent());
        Files.writeString(tld, TLD, StandardCharsets.UTF_8);
        registry = TaglibRegistry.build(root, List.of(), options(), getClass().getClassLoader());
    }

    @AfterEach
    void tearDown() {
        TldCache.clear();
    }

    private static JspOptions options() {
        return JspOptions.builder().taglibEnabled(true).build();
    }

    private JspTranslator.Result translate(String path, String jsp, JspOptions opts) {
        return JspTranslator.translate(path, jsp, null, opts, registry);
    }

    private JspTranslator.Result translate(String path, String jsp) {
        return translate(path, jsp, options());
    }

    // ------------------------------------------------------------------ page isELIgnored override

    @Test
    void pageDirectiveIsElIgnoredOverridesPropertyGroupElIgnored() {
        // property group el-ignored=true，page 指令 isELIgnored="false" → 仍求值 EL。
        String jsp = "<%@ page isELIgnored=\"false\" %>${1+1}";
        JspOptions configTrue = JspOptions.builder().taglibEnabled(true).elIgnored(true).build();
        assertThat(translate("/a.jsp", jsp, configTrue).javaSource()).contains("ElEngine.value(\"1+1\"");

        // property group el-ignored=false，page 指令 isELIgnored="true" → EL 按字面量。
        String jsp2 = "<%@ page isELIgnored=\"true\" %>${1+1}";
        assertThat(translate("/b.jsp", jsp2).javaSource()).doesNotContain("ElEngine.value(\"1+1\"");
    }

    @Test
    void errorOnElNotFoundPageDirectiveIsEmittedIntoGeneratedService() {
        String jsp = "<%@ page errorOnELNotFound=\"true\" %>${notfound}";
        assertThat(translate("/e.jsp", jsp).javaSource())
                .contains("pageContext.setErrorOnELNotFound(true)");
        assertThat(translate("/e2.jsp", "<%@ page contentType=\"text/plain\" %>x").javaSource())
                .doesNotContain("setErrorOnELNotFound");
    }

    @Test
    void pageAutoFlushFalseAndBufferAreEmittedToPageContext() {
        assertThat(translate("/buf1.jsp", "<%@ page autoFlush=\"false\" %>x").javaSource())
                .contains("pageContext.setBufferConfig(8192, false)");
        assertThat(translate("/buf2.jsp", "<%@ page buffer=\"16kb\" autoFlush=\"false\" %>x").javaSource())
                .contains("pageContext.setBufferConfig(16384, false)");
        assertThat(translate("/buf3.jsp", "<%@ page buffer=\"none\" %>x").javaSource())
                .contains("pageContext.setBufferConfig(0, true)");
        assertThat(translate("/buf4.jsp", "<%@ page contentType=\"text/plain\" %>x").javaSource())
                .doesNotContain("setBufferConfig");
    }

    // ------------------------------------------------------------------ jsp:root

    @Test
    void jspRootVersionIsRequiredAndValidated() {
        JspOptions xml = JspOptions.builder().taglibEnabled(true).isXml(true).build();
        assertThatThrownBy(() -> translate("/r1.jspx",
                "<jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\"><jsp:text>x</jsp:text></jsp:root>", xml))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("version");
        assertThatThrownBy(() -> translate("/r2.jspx",
                "<jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\" version=\"999.2\"/>", xml))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid <jsp:root> version");
        assertThat(translate("/r3.jspx",
                "<jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\" version=\"2.0\"><jsp:text>ok</jsp:text></jsp:root>",
                xml).javaSource()).contains("ok");
    }

    @Test
    void jspRootMustBeDocumentRoot() {
        JspOptions xml = JspOptions.builder().taglibEnabled(true).isXml(true).build();
        String jsp = "<html xmlns:jsp=\"http://java.sun.com/JSP/Page\"><jsp:root version=\"2.0\">"
                + "<body>x</body></jsp:root></html>";
        assertThatThrownBy(() -> translate("/nested.jspx", jsp, xml))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be the root element");
    }

    // ------------------------------------------------------------------ jsp:text / jsp:attribute

    @Test
    void jspTextBodyAllowsOnlyTemplateText() {
        assertThatThrownBy(() -> translate("/t1.jsp",
                "<jsp:text><jsp:element name=\"myelement\">elementBody</jsp:element></jsp:text>"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("template text");
        assertThatThrownBy(() -> translate("/t2.jsp",
                "<jsp:text><% out.println(\"x\"); %></jsp:text>"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("template text");
        assertThat(translate("/t3.jsp", "<jsp:text>plain &amp; text</jsp:text>").javaSource())
                .contains("plain &amp; text");
    }

    @Test
    void fragmentAttributeBodyMustNotContainScriptingElements() {
        String bad = "<%@ taglib prefix=\"p\" uri=\"http://example.test/probe\" %>"
                + "<p:frag><jsp:attribute name=\"fragAttribute\"><%= \"x\" %></jsp:attribute></p:frag>";
        assertThatThrownBy(() -> translate("/frag1.jsp", bad))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not contain scripting elements");
        String bad2 = "<%@ taglib prefix=\"p\" uri=\"http://example.test/probe\" %>"
                + "<p:frag><jsp:attribute name=\"fragAttribute\"><%! String t = \"x\"; %></jsp:attribute></p:frag>";
        assertThatThrownBy(() -> translate("/frag2.jsp", bad2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not contain scripting elements");
        String ok = "<%@ taglib prefix=\"p\" uri=\"http://example.test/probe\" %>"
                + "<p:frag><jsp:attribute name=\"fragAttribute\">plain body</jsp:attribute></p:frag>";
        assertThat(translate("/frag3.jsp", ok).javaSource()).contains("JspFragmentImpl").contains("plain body");
    }

    // ------------------------------------------------------------------ jsp:plugin

    @Test
    void jspPluginValidatesAttributesAndAllowsExpressionsOnlyOnHeightAndWidth() {
        String ok = "<jsp:plugin type=\"bean\" code=\"foo.class\" codebase=\"/\" height=\"${'10'}\" "
                + "width='<%= \"10\" %>'/>after";
        String java = translate("/plugin.jsp", ok).javaSource();
        assertThat(java).contains("after");
        assertThat(java).doesNotContain("height=").doesNotContain("10");

        assertThatThrownBy(() -> translate("/plugin2.jsp",
                "<jsp:plugin type=\"bean\" code=\"foo.class\" codebase=\"/\" align=\"${'middle'}\"/>"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not accept request-time or EL expressions");
        assertThatThrownBy(() -> translate("/plugin3.jsp",
                "<jsp:plugin type=\"widget\" code=\"foo.class\" codebase=\"/\"/>"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid <jsp:plugin> type");
        assertThatThrownBy(() -> translate("/plugin4.jsp", "<jsp:params><jsp:param name=\"a\" value=\"b\"/></jsp:params>"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only allowed inside <jsp:plugin>");
        // jsp:param 直接嵌套在 jsp:plugin 下（不在 jsp:params 内）→ 翻译错误（TCK jspParamUsageContextTest3）。
        assertThatThrownBy(() -> translate("/plugin4b.jsp",
                "<jsp:plugin type=\"bean\" code=\"foo.class\" codebase=\"/\"><jsp:param name=\"a\" value=\"b\"/></jsp:plugin>"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only allowed inside <jsp:params>");
        // <jsp:attribute> 形式 + jsp:body 包裹的 params/fallback 可解析。
        String attr = "<jsp:plugin><jsp:attribute name=\"type\">bean</jsp:attribute>"
                + "<jsp:attribute name=\"code\">foo.class</jsp:attribute>"
                + "<jsp:attribute name=\"codebase\">/</jsp:attribute>"
                + "<jsp:body><jsp:params><jsp:param name=\"test\" value=\"v\"/></jsp:params>"
                + "<jsp:fallback>fallback_text</jsp:fallback></jsp:body></jsp:plugin>expected";
        String attrJava = translate("/plugin5.jsp", attr).javaSource();
        assertThat(attrJava).contains("expected").doesNotContain("fallback_text");
    }

    // ------------------------------------------------------------------ contentType / charset defaulting

    @Test
    void contentTypeGetsDefaultCharsetFromPageCharsetOrXmlRules() {
        JspOptions latin = JspOptions.builder().taglibEnabled(true).pageCharset("ISO-8859-1").build();
        // 默认 text/html + 页面编码（ISO-8859-1）。
        assertThat(translate("/c1.jsp", "hi", latin).contentType()).isEqualTo("text/html;charset=ISO-8859-1");
        // contentType 未带 charset → 补页面编码。
        assertThat(translate("/c2.jsp", "<%@ page contentType=\"text/plain\" %>hi", latin).contentType())
                .isEqualTo("text/plain;charset=ISO-8859-1");
        // contentType 已带 charset → 保留。
        assertThat(translate("/c3.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>hi", latin)
                .contentType()).isEqualTo("text/plain;charset=UTF-8");
        // 配置 encoding 场景：group page-encoding=UTF-8 + contentType=text/plain → text/plain;charset=UTF-8。
        JspOptions utf8 = JspOptions.builder().taglibEnabled(true).pageCharset("UTF-8").build();
        assertThat(translate("/c4.jsp", "<%@ page contentType=\"text/plain\" %>hi", utf8).contentType())
                .isEqualTo("text/plain;charset=UTF-8");
        // JSP 文档默认 text/xml; charset=UTF-8；contentType 未带 charset → ISO-8859-1。
        JspOptions xml = JspOptions.builder().taglibEnabled(true).isXml(true).pageCharset("UTF-16BE").build();
        assertThat(translate("/c5.jspx",
                "<jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\" version=\"2.0\"><jsp:text>hi</jsp:text></jsp:root>",
                xml).contentType()).isEqualTo("text/xml; charset=UTF-8");
        assertThat(translate("/c6.jspx",
                "<jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\" version=\"2.0\">"
                        + "<jsp:directive.page contentType=\"text/plain\"/><jsp:text>hi</jsp:text></jsp:root>",
                xml).contentType()).isEqualTo("text/plain; charset=ISO-8859-1");
    }
}
