package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openweb.owc.jsp.runtime.TagRuntime;
import com.openweb.owc.jsp.taglib.TagLibrary;
import com.openweb.owc.jsp.taglib.TldParser;
import com.openweb.owc.jsp.taglib.VariableDef;

import jakarta.servlet.jsp.JspException;

/**
 * Round-1 Pages 语义回归（api-semantics / jsp-action-semantics / compile / translation）：
 * PageContext / tag 变量 / TagLibraryValidator XML view / JspIdConsumer / 错误页 / 属性转义 / 强制转换。
 */
class PagesSemanticsRegressionTest {

    private static JspOptions taglibOptions() {
        return JspOptions.builder().taglibEnabled(true).build();
    }

    @Test
    void xmlViewResolvesNestedIncludeRelativeToIncludedFragmentPath() {
        String src = "<%@ include file=\"sub/f.jspf\" %>";
        Map<String, String> calls = new LinkedHashMap<>();
        String view = JspXmlView.build(src, "/dir/a.jsp", new LinkedHashMap<>(), false, (currentPath, includeFile) -> {
            calls.put(currentPath + " -> " + includeFile, "seen");
            String target = JspCodegen.resolveIncludePath(currentPath == null ? "/" : currentPath, includeFile);
            if (target.equals("/dir/sub/f.jspf")) {
                return "F1<%@ include file=\"g.jspf\" %>";
            }
            if (target.equals("/dir/sub/g.jspf")) {
                return "G1";
            }
            return "WRONG(" + target + ")";
        });
        assertThat(view).contains("F1").contains("G1").doesNotContain("WRONG");
        assertThat(calls).containsKey("/dir/sub/f.jspf -> g.jspf");
    }

    @Test
    void xmlViewEscapesAmpersandAndLtInCustomTagAttributeValuesSoPageDataIsWellFormed() throws Exception {
        String src = "<%@ taglib uri=\"http://example.test/esc\" prefix=\"e\" %>"
                + "<e:tag value=\"a & b < c\" other='x \"y\"'/>";
        Map<String, String> prefixes = new LinkedHashMap<>();
        prefixes.put("e", "http://example.test/esc");
        String view = JspXmlView.build(src, "/esc.jsp", prefixes, false, (path, file) -> null);
        assertThat(view)
                .contains("value=\"a &amp; b &lt; c\"")
                .contains("other='x \"y\"'");
        // PageData 必须是 well-formed XML（TLV 常直接 DOM/SAX 解析；裸 & / < 会让解析失败）。
        javax.xml.parsers.DocumentBuilderFactory f = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        org.w3c.dom.Document doc = f.newDocumentBuilder()
                .parse(new org.xml.sax.InputSource(new java.io.StringReader(view)));
        assertThat(doc.getDocumentElement().getNodeName()).isEqualTo("jsp:root");
    }

    @Test
    void xmlViewIsStructuredAndHasJspIdsAndConvertedRtExpressions() {
        String src = """
                <%@ page contentType="text/plain" import="java.util.List" %>
                <%@ taglib uri="http://java.sun.com/TCK 验证记录" prefix="pagedata" %>
                <%! int x = 1; %>
                <pagedata:test test="PageData" dynAttribute='<%= "dynamic" %>' />
                <% if (x == 1) { out.print("one"); } %>
                <%= "Expression Text" %>
                <%@ include file="template.txt" %>
                """;
        Map<String, String> prefixes = new LinkedHashMap<>();
        prefixes.put("pagedata", "http://java.sun.com/TCK 验证记录");
        String view = JspXmlView.build(src, "/PageDataTest.jsp", prefixes, false,
                (path, file) -> "Included template text.");
        assertThat(view)
                .contains("<jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\"")
                .contains("xmlns:pagedata=\"http://java.sun.com/TCK 验证记录\"")
                .contains("version=\"2.0\"")
                .contains("<jsp:declaration jsp:id=")
                .contains("<jsp:scriptlet jsp:id=")
                .contains("<jsp:expression jsp:id=")
                .contains("<jsp:text jsp:id=")
                .contains("Included template text.")
                .contains("dynAttribute='%= \"dynamic\" %'")
                .contains("jsp:directive.page")
                .doesNotContain("jsp:directive.include")
                .doesNotContain("&lt;%=");
        // 每个保留元素都带 jsp:id
        assertThat(view.split("jsp:id=", -1).length - 1).isGreaterThanOrEqualTo(6);
    }

    @Test
    void elStyleCoercionRulesForTagAttributes() throws Exception {
        // EL 规范：Boolean 强制转换只接受 Boolean / String；TypeBean 之类的对象必须失败。
        assertThatThrownBy(() -> TagRuntime.coerce(new Object(), Boolean.class, "boolean"))
                .isInstanceOf(JspException.class);
        assertThat(TagRuntime.coerce("false", Boolean.class, "boolean")).isEqualTo(Boolean.FALSE);
        // 空 String → Boolean 为 false；空 String → 无 PropertyEditor 的其它类型为 null。
        assertThat(TagRuntime.coerce("", Boolean.class, "boolean")).isEqualTo(Boolean.FALSE);
        assertThat(TagRuntime.coerce("", java.util.Date.class, "typeBean")).isNull();
        assertThat(TagRuntime.coerce("true", boolean.class, "b")).isEqualTo(Boolean.TRUE);
    }

    @Test
    void tldVariablesAcceptDeclareYesDefaultNestedScopeAndNameFromAttributeWithoutAlias() {
        String tld = """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version>
                  <short-name>tv</short-name>
                  <uri>/tv</uri>
                  <tag>
                    <name>sync</name>
                    <tag-class>owctest.tags.EchoTag</tag-class>
                    <body-content>JSP</body-content>
                    <variable><name-given>begin</name-given><variable-class>java.lang.Integer</variable-class>
                      <declare>yes</declare><scope>AT_BEGIN</scope></variable>
                    <variable><name-given>nested</name-given><variable-class>java.lang.Integer</variable-class></variable>
                    <variable><name-from-attribute>test</name-from-attribute><scope>AT_BEGIN</scope></variable>
                    <attribute><name>test</name><required>true</required><type>java.lang.String</type></attribute>
                  </tag>
                </taglib>
                """;
        TagLibrary lib = new TldParser(1024 * 1024, 100).parseString(tld, "test");
        var vars = lib.tag("sync").variables();
        assertThat(vars).hasSize(3);
        VariableDef begin = vars.get(0);
        assertThat(begin.declare()).isTrue();
        assertThat(begin.scope()).isEqualTo(VariableDef.AT_BEGIN);
        // 未声明 <scope> 的 TLD <variable> 默认 NESTED（TCK tagvarinfo 期望）。
        assertThat(vars.get(1).scope()).isEqualTo(VariableDef.NESTED);
        assertThat(vars.get(2).nameFromAttribute()).isEqualTo("test");
        assertThat(vars.get(2).alias()).isNull();
    }

    @Test
    void pageDirectiveErrorPageInfoExtendsAndJspIdAreGenerated() {
        String jsp = """
                <%@ page contentType="text/plain" errorPage="Err.jsp" info="hello info" %>
                <%
                %>
                """;
        JspTranslator.Result result = JspTranslator.translate("/dir/Page.jsp", jsp, null, taglibOptions(), null);
        assertThat(result.javaSource())
                .contains("pageContext.setErrorPage(\"/dir/Err.jsp\")")
                .contains("getServletInfo()")
                .contains("hello info");
        JspTranslator.Result ext = JspTranslator.translate("/E.jsp",
                "<%@ page extends=\"com.example.BasePage\" %>\n<%= 1 %>", null, taglibOptions(), null);
        assertThat(ext.javaSource()).contains("extends com.example.BasePage");
    }

    @Test
    void jspScriptletAndTemplateEscapesAreConverted() {
        String jsp = """
                <%@ page contentType="text/plain" %>
                <p><%= "Joe said %\\>" %></p>
                <p>Joe said <\\%</p>
                """;
        JspTranslator.Result result = JspTranslator.translate("/Esc.jsp", jsp, null, taglibOptions(), null);
        assertThat(result.javaSource())
                .contains("out.print(\"Joe said %>\")")
                .doesNotContain("%\\>");
    }
}
