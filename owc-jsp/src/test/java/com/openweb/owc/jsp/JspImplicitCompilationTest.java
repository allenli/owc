package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.taglib.TaglibRegistry;

/**
 * 回归：JSP 3.1 隐式 import / 隐式对象（{@code pageContext}、tag 文件 {@code jspContext}）、
 * tag 指令 {@code import}，以及 {@code .jspx} XML 语法的基础翻译。
 */
class JspImplicitCompilationTest {

    @TempDir
    Path tempDir;

    private Path webapp(Map<String, String> files) throws Exception {
        Path root = tempDir.resolve("webapp");
        Files.createDirectories(root);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path file = root.resolve(e.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, e.getValue(), StandardCharsets.UTF_8);
        }
        return root;
    }

    @Test
    void nonTaglibPageGetsJspImplicitImportsAndPageContextImplicitObject() throws Exception {
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work1"));
        JspCompiler.CompiledJsp compiled = compiler.compile("/implicit.jsp", """
                <%@ page contentType="text/plain" %>
                <%
                    JspFactory jf = JspFactory.getDefaultFactory();
                    HttpServletRequest req = request;
                    HttpServletResponse res = response;
                    JspWriter w = out;
                    PageContext pc = pageContext;
                    JspException je = null;
                    ErrorData ed = null;
                    if (jf != null && req != null && res != null && w != null && pc != null
                            && je == null && ed == null) {
                        out.print("OK");
                    }
                %>
                """, null);
        assertThat(compiled.javaSource())
                .contains("import jakarta.servlet.*;")
                .contains("import jakarta.servlet.http.*;")
                .contains("import jakarta.servlet.jsp.*;")
                .contains("PageContextImpl pageContext =")
                .contains("jakarta.servlet.jsp.JspWriter out = pageContext.getOut();");
        assertThat(compiled.servletClass()).isNotNull();
    }

    @Test
    void tagFileGetsImplicitImportsTagImportAndJspContextLocal() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/ctx.tag", """
                <%@ tag import="java.util.ArrayList" import="java.util.Date" %>
                <%@ attribute name="x" required="true" %>
                <%
                    ArrayList<String> list = new ArrayList<>();
                    Date d = new Date();
                    list.add(d.toString());
                    Object a = jspContext.getAttribute("x", PageContext.PAGE_SCOPE);
                    Object b = pageContext.getAttribute("x", PageContext.PAGE_SCOPE);
                    if (a != null && b != null && request != null && response != null
                            && session != null && application != null && config != null && out != null) {
                        out.print(list.size() + ":" + a);
                    }
                %>
                """);
        files.put("WEB-INF/tags/xmlbody.tagx", """
                <?xml version="1.0"?>
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="2.0">
                  <jsp:body><status>Test PASSED</status></jsp:body>
                </jsp:root>
                """);
        files.put("page.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>
                <t:ctx x="hi"/>
                <t:xmlbody/>
                """);
        Path root = webapp(files);
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        TaglibRegistry registry = TaglibRegistry.build(root, List.of(), options);
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work2"), getClass().getClassLoader(),
                options, registry);
        JspCompiler.CompiledJsp compiled = compiler.compile("/page.jsp",
                Files.readString(root.resolve("page.jsp")), null);
        String java = compiled.javaSource();
        assertThat(java)
                .contains("import jakarta.servlet.*;")
                .contains("import jakarta.servlet.http.*;")
                .contains("import jakarta.servlet.jsp.*;")
                .contains("import java.util.ArrayList;")
                .contains("import java.util.Date;")
                .contains("jakarta.servlet.jsp.JspContext jspContext = pageContext;");
        assertThat(compiled.servletClass()).isNotNull();
    }

    @Test
    void jspxPathsAreTreatedAsXmlAndJspXmlConverterAcceptsNonJspRoot() {
        JspPropertyGroup.Resolved resolved = JspPropertyGroup.resolve(
                JspOptions.builder().taglibEnabled(true).build(), "/hello.jspx", List.of());
        assertThat(resolved.options().isXml()).isTrue();

        String hello = JspXmlConverter.toJspText("<?xml version=\"1.0\"?><hello></hello>", "/hello.jspx");
        assertThat(hello).contains("<?xml version=\"1.0\" encoding=\"UTF-8\"?>").contains("<hello/>");

        String omit = JspXmlConverter.toJspText("""
                <root xmlns:jsp="http://java.sun.com/JSP/Page">
                  <jsp:directive.page contentType="text/plain"/>
                  <jsp:output omit-xml-declaration="yes"/>
                </root>
                """, "/omit.jspx");
        assertThat(omit).doesNotContain("<?xml").doesNotContain("xmlns:jsp")
                .contains("<root>").contains("</root>").contains("<%@ page contentType=\"text/plain\" %>");

        String dtd = JspXmlConverter.toJspText("""
                <html xmlns:jsp="http://java.sun.com/JSP/Page">
                  <jsp:output omit-xml-declaration="true" doctype-root-element="html"
                              doctype-system="http://www.w3.org/TR/xhtml-basic/xhtml-basic10.dtd"/>
                  <body><h1>Example XHTML Document</h1></body>
                </html>
                """, "/dtd.jspx");
        assertThat(dtd).contains("<!DOCTYPE html SYSTEM \"http://www.w3.org/TR/xhtml-basic/xhtml-basic10.dtd\">")
                .contains("<h1>Example XHTML Document</h1>").doesNotContain("<?xml");

        String rootDefault = JspXmlConverter.toJspText("""
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="2.0">
                  <jsp:output/>
                </jsp:root>
                """, "/root.jspx");
        assertThat(rootDefault).doesNotContain("<?xml");
    }

    @Test
    void jspRootInStandardExtensionIsDetectedAsXmlAndDirectiveActionsWork() throws Exception {
        byte[] jspRoot = """
                <?xml version="1.0"?>
                <!-- comment -->
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="2.0">
                  <jsp:output omit-xml-declaration="no"/>
                </jsp:root>
                """.getBytes(StandardCharsets.UTF_8);
        assertThat(JspXmlConverter.looksLikeXmlDocument(jspRoot)).isTrue();
        assertThat(JspXmlConverter.looksLikeXmlDocument(
                "<html><body>plain</body></html>".getBytes(StandardCharsets.UTF_8))).isFalse();
        // UTF-16（含/不含 BOM）的 .jsp 顶层 <jsp:root> 同样应被内容识别为 XML 语法。
        String utf16Doc = "<?xml version=\"1.0\"?>\n<jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\" "
                + "version=\"2.0\"><jsp:text>ok</jsp:text></jsp:root>";
        assertThat(JspXmlConverter.looksLikeXmlDocument(utf16Doc.getBytes(StandardCharsets.UTF_16BE))).isTrue();
        assertThat(JspXmlConverter.looksLikeXmlDocument(utf16Doc.getBytes(StandardCharsets.UTF_16LE))).isTrue();
        assertThat(JspXmlConverter.looksLikeXmlDocument(
                ("\uFEFF" + utf16Doc).getBytes(StandardCharsets.UTF_16BE))).isTrue();
        assertThat(JspXmlConverter.looksLikeXmlDocument(
                ("\uFEFF" + utf16Doc).getBytes(StandardCharsets.UTF_16LE))).isTrue();
        assertThat(JspXmlConverter.looksLikeXmlDocument(
                utf16Doc.replace("<jsp:root", "<html").replace("</jsp:root>", "</html>")
                        .getBytes(StandardCharsets.UTF_16LE))).isFalse();

        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work3"), getClass().getClassLoader(),
                options, null);
        JspCompiler.CompiledJsp compiled = compiler.compile("/directives.jsp", """
                <%@ page contentType="text/plain" %>
                <body xmlns:jsp="http://java.sun.com/JSP/Page">
                  <jsp:directive.page import="java.util.List"/>
                  <jsp:directive.include file="/frag.jsp"/>
                  <%
                    List<String> list = new java.util.ArrayList<>();
                    list.add("a");
                    out.println("listSize" + list.size());
                  %>
                </body>
                """, (current, file) -> "<hello>HELLO</hello>");
        assertThat(compiled.javaSource()).contains("import java.util.List;")
                .contains("HELLO").contains("listSize");
        assertThat(compiled.servletClass()).isNotNull();

        String attr = JspXmlConverter.toJspText("""
                <root xmlns:jsp="http://java.sun.com/JSP/Page">
                  <jsp:element name='%= "element2" %'>body2</jsp:element>
                </root>
                """, "/attr.jspx");
        assertThat(attr).contains("name='<%= \"element2\" %>'");

        String nestedNs = JspXmlConverter.toJspText("""
                <root>
                  <scr:echo xmlns:scr="urn:example:tags" echo='%= "Test PASSED" %'/>
                </root>
                """, "/ns.jspx");
        assertThat(nestedNs).contains("<%@ taglib prefix=\"scr\" uri=\"urn:example:tags\" %>")
                .contains("echo='<%= \"Test PASSED\" %>'");

        String tagx = JspXmlConverter.toJspText("""
                <subroot xmlns:jsp="http://java.sun.com/JSP/Page">
                  <jsp:expression>"Test PASSED"</jsp:expression>
                </subroot>
                """, "/expr.tagx");
        assertThat(tagx).doesNotContain("<?xml").contains("<subroot>").contains("Test PASSED");

        JspTranslator.Result body = JspTranslator.translate("/body.jspx", """
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="2.0">
                  <jsp:body><status>Test PASSED</status></jsp:body>
                </jsp:root>
                """, null, options.toBuilder().isXml(true).build(), null);
        assertThat(body.javaSource()).contains("Test PASSED");
    }
}
