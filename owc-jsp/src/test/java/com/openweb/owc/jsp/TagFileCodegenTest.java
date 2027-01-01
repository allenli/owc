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
 * R6/N6 回归：tag 文件（{@code .tag}）生成的公共 codegen 收敛到共享 {@link TagFileEmitter}，
 * 并接入 {@link PageLocalHoister}（跨 {@code TagBody} 捕获的局部变量提升为 doTag 内 per-invocation 持有类）。
 *
 * <p>行为等价：{@link TagFileEmitter} 抽取前（TaglibJspTranslator 内联生成）的完整输出已逐字节对比；
 * 本测试断言结构片段与 page scope 保存/恢复顺序，并验证真实 javac 编译。</p>
 */
class TagFileCodegenTest {

    @TempDir
    Path tempDir;

    private static final String SYNC_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>sync</short-name>
              <uri>http://example.test/sync</uri>
              <tag>
                <name>sync</name>
                <tag-class>com.example.test.NoSuchSyncTag</tag-class>
                <body-content>JSP</body-content>
                <attribute><name>bodyCount</name></attribute>
                <attribute><name>doStartTag</name></attribute>
                <attribute><name>doEndTag</name></attribute>
              </tag>
            </taglib>
            """;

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

    private JspCompiler.CompiledJsp compile(Path root, String page) throws Exception {
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        TaglibRegistry registry = TaglibRegistry.build(root, List.of(), options, getClass().getClassLoader());
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work"), getClass().getClassLoader(), options,
                registry);
        return compiler.compile("/" + page, Files.readString(root.resolve(page)), null);
    }

    private static final String TAGDIR_IMPLICIT_TLD = """
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version><short-name>tags</short-name>
            </taglib>
            """;

    // ------------------------------------------------------------------
    // 1) TagFileEmitter 单元：类头/字段/setter/doTag 隐式对象/page scope 保存恢复/try-finally/行标记
    // ------------------------------------------------------------------

    @Test
    void sharedEmitterGeneratesTagFileBoilerplateForAllAttributeKinds() {
        JspLineMap.Builder lineMap = JspLineMap.builder();
        String out = TagFileEmitter.emit(new TagFileEmitter.TagFileModel(
                "_OWC_TagFile_7", "/WEB-INF/tags/t.tag", "    int declared = 1;\n",
                List.of(new TagFileEmitter.Attribute("plain", "java.lang.Integer", false, false, false),
                        new TagFileEmitter.Attribute("frag", "jakarta.servlet.jsp.tagext.JspFragment", true, false,
                                false),
                        new TagFileEmitter.Attribute("dv", "java.lang.Object", false, true, false),
                        new TagFileEmitter.Attribute("dm", "java.lang.Object", false, false, true)),
                true, "dynMap", true, "body();\n"), lineMap);

        assertThat(out)
                .startsWith("//@OWC-JSP-REGION:0:1\n"
                        + "    public static final class _OWC_TagFile_7 extends "
                        + "jakarta.servlet.jsp.tagext.SimpleTagSupport implements "
                        + "jakarta.servlet.jsp.tagext.DynamicAttributes {\n"
                        + "        private static final long serialVersionUID = 1L;\n"
                        + "    int declared = 1;\n")
                .contains("        private final java.util.Map<String, jakarta.servlet.jsp.tagext.JspFragment> "
                        + "_fragments = new java.util.LinkedHashMap<>();\n")
                .contains("        private final java.util.Map<String, Object> _dynamicAttributes = "
                        + "new java.util.LinkedHashMap<>();\n")
                .contains("        private java.lang.Integer _a_plain;\n"
                        + "        public void setPlain(java.lang.Integer v) { _a_plain = v; }\n")
                .contains("        public void setFrag(jakarta.servlet.jsp.tagext.JspFragment v) "
                        + "{ _fragments.put(\"frag\", v); }\n")
                .contains("        private jakarta.el.ValueExpression _a_dv;\n"
                        + "        public void setDv(jakarta.el.ValueExpression v) { _a_dv = v; }\n")
                .contains("        private jakarta.el.MethodExpression _a_dm;\n"
                        + "        public void setDm(jakarta.el.MethodExpression v) { _a_dm = v; }\n")
                .contains("        @Override public void setDynamicAttribute(String uri, String localName, "
                        + "Object value) { _dynamicAttributes.put(localName, value); }\n")
                .contains("        @Override public void doTag() throws jakarta.servlet.jsp.JspException, "
                        + "java.io.IOException {\n")
                .contains("            com.openweb.owc.jsp.runtime.PageContextImpl pageContext = "
                        + "(com.openweb.owc.jsp.runtime.PageContextImpl) getJspContext();\n")
                .contains("            boolean _oldErrorOnELNotFound = pageContext.isErrorOnELNotFound();\n"
                        + "            pageContext.setErrorOnELNotFound(true);\n")
                // JSP 3.1 §JSP.7.1.2 tag 文件隐式对象（jspContext 显式声明，SimpleTagSupport 字段为 private）
                .contains("            jakarta.servlet.jsp.JspContext jspContext = pageContext;\n")
                .contains("            jakarta.servlet.jsp.JspWriter out = pageContext.getOut();\n")
                .contains("            jakarta.servlet.http.HttpServletRequest request = "
                        + "pageContext.getRequest();\n")
                .contains("            jakarta.servlet.http.HttpServletResponse response = "
                        + "pageContext.getResponse();\n")
                .contains("            jakarta.servlet.http.HttpSession session = pageContext.getSession();\n")
                .contains("            jakarta.servlet.ServletContext application = "
                        + "pageContext.getServletContext();\n")
                .contains("            jakarta.servlet.ServletConfig config = pageContext.getServletConfig();\n")
                .contains("            jakarta.servlet.jsp.tagext.JspFragment _owcBody = getJspBody();\n")
                // page scope 绑定：普通属性 + deferred 属性（deferredValue 同时写 VariableMapper）
                .contains("            Object _old_plain = pageContext.getAttribute(\"plain\", "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n"
                        + "            pageContext.setAttribute(\"plain\", _a_plain, "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n")
                .contains("            Object _old_dv = pageContext.getAttribute(\"dv\", "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n"
                        + "            pageContext.setAttribute(\"dv\", _a_dv, "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n"
                        + "            if (_a_dv != null) { pageContext.getELContext().getVariableMapper()"
                        + ".setVariable(\"dv\", _a_dv); }\n")
                .contains("            Object _old_dm = pageContext.getAttribute(\"dm\", "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n"
                        + "            pageContext.setAttribute(\"dm\", _a_dm, "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n")
                .doesNotContain("setVariable(\"dm\"")
                // fragment 属性只进 _fragments，不绑定 page scope
                .doesNotContain("_old_frag")
                .contains("            Object _old__dynamicAttributes = pageContext.getAttribute(\"dynMap\", "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n"
                        + "            pageContext.setAttribute(\"dynMap\", _dynamicAttributes, "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n")
                .contains("            try {\nbody();\n")
                .contains("                if (_old__dynamicAttributes == null) { pageContext.removeAttribute("
                        + "\"dynMap\", jakarta.servlet.jsp.PageContext.PAGE_SCOPE); } else { "
                        + "pageContext.setAttribute(\"dynMap\", _old__dynamicAttributes, "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE); }\n")
                .contains("                pageContext.setErrorOnELNotFound(_oldErrorOnELNotFound);\n")
                .endsWith("    }\n//@OWC-JSP-END\n");

        // finally 中按 pageAttrs 逆序恢复（dm → dv → plain），动态属性最先恢复；无线索时不产生 holder 包装。
        int idxDyn = out.indexOf("_old__dynamicAttributes == null");
        int idxDm = out.indexOf("if (_old_dm == null)");
        int idxDv = out.indexOf("if (_old_dv == null)");
        int idxPlain = out.indexOf("if (_old_plain == null)");
        assertThat(idxDyn).isGreaterThan(0);
        assertThat(idxDm).isGreaterThan(idxDyn);
        assertThat(idxDv).isGreaterThan(idxDm);
        assertThat(idxPlain).isGreaterThan(idxDv);
        assertThat(out).doesNotContain("_OwcTagFileLocals").doesNotContain("_owcLocals");
    }

    @Test
    void wrapHoistedLocalsIsSharedByPageAndTagFileHolders() {
        PageLocalHoister.Result locals = PageLocalHoister.hoist("""
                int beg = 0;
                if (com.openweb.owc.jsp.runtime.TagRuntime.execute(pageContext, "u", "t", new String[]{}, new Object[]{}, new com.openweb.owc.jsp.runtime.TagBody() { public void invoke(jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {
                beg = beg + 1;
                } }, "jspid_1")) { return; }
                out.println(beg);
                """);
        assertThat(locals.fields()).containsExactly("int _owcV1");
        String pageBlock = JspCodegen.wrapHoistedLocals(locals, "_OwcPageLocals", "            ");
        String tagBlock = JspCodegen.wrapHoistedLocals(locals, "_OwcTagFileLocals", "                ");
        assertThat(pageBlock).startsWith("            final class _OwcPageLocals {\n"
                + "                int _owcV1;\n"
                + "            }\n"
                + "            final _OwcPageLocals _owcLocals = new _OwcPageLocals();\n");
        assertThat(tagBlock).startsWith("                final class _OwcTagFileLocals {\n"
                + "                    int _owcV1;\n"
                + "                }\n"
                + "                final _OwcTagFileLocals _owcLocals = new _OwcTagFileLocals();\n");
        // 两种 holder 仅在类名/缩进上不同：重写后的 body（含 _owcLocals._owcV1）完全相同。
        assertThat(pageBlock.replace("_OwcPageLocals", "H").replaceAll("(?m)^\\s+", ""))
                .isEqualTo(tagBlock.replace("_OwcTagFileLocals", "H").replaceAll("(?m)^\\s+", ""));
        // 无线索时共享包装原样返回（页面与 tag 文件生成代码都不变）。
        PageLocalHoister.Result none = PageLocalHoister.hoist("int a = 1;\nout.println(a);\n");
        assertThat(JspCodegen.wrapHoistedLocals(none, "_OwcPageLocals", "            "))
                .isEqualTo("int a = 1;\nout.println(a);\n");
        assertThat(JspCodegen.wrapHoistedLocals(none, "_OwcTagFileLocals", "                "))
                .isEqualTo("int a = 1;\nout.println(a);\n");
    }

    // ------------------------------------------------------------------
    // 2) 集成：TaglibJspTranslator 调用共享 emitter 生成 tag 文件类（全部绑定形态 + 编译）
    // ------------------------------------------------------------------

    @Test
    void translatorGeneratesTagFileClassThroughSharedEmitterAndCompiles() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/sync.tld", SYNC_TLD);
        files.put("WEB-INF/tags/implicit.tld", TAGDIR_IMPLICIT_TLD);
        files.put("WEB-INF/tags/attrs.tag", """
                <%@ tag body-content="scriptless" dynamic-attributes="true" errorOnELNotFound="true" %>
                <%@ attribute name="frag" fragment="true" %>
                <%@ attribute name="dv" deferredValue="true" %>
                <%@ attribute name="dm" deferredMethod="true" deferredMethodSignature="java.lang.String run()" %>
                <%@ attribute name="plain" type="java.lang.Integer" %>
                <%@ variable name-given="v" variable-class="java.lang.String" scope="AT_BEGIN" %>
                <%! int counter = 0; %>
                [${plain}][<jsp:invoke fragment="frag"/>][<jsp:doBody/>]
                """);
        files.put("attrs.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>
                <t:attrs plain="${3}"><jsp:attribute name="frag">F</jsp:attribute>BODY</t:attrs>
                """);
        Path root = webapp(files);
        JspCompiler.CompiledJsp compiled = compile(root, "attrs.jsp");
        String java = compiled.javaSource();
        assertThat(java)
                .contains("//@OWC-JSP-REGION:1:1\n"
                        + "    public static final class _OWC_TagFile_1 extends "
                        + "jakarta.servlet.jsp.tagext.SimpleTagSupport implements "
                        + "jakarta.servlet.jsp.tagext.DynamicAttributes {\n"
                        + "        private static final long serialVersionUID = 1L;\n"
                        + " int counter = 0;")
                .contains("        private final java.util.Map<String, jakarta.servlet.jsp.tagext.JspFragment> "
                        + "_fragments = new java.util.LinkedHashMap<>();\n")
                .contains("        private final java.util.Map<String, Object> _dynamicAttributes = "
                        + "new java.util.LinkedHashMap<>();\n")
                .contains("        private jakarta.el.ValueExpression _a_dv;\n")
                .contains("        private jakarta.el.MethodExpression _a_dm;\n")
                .contains("        private java.lang.Integer _a_plain;\n")
                .contains("            boolean _oldErrorOnELNotFound = pageContext.isErrorOnELNotFound();\n")
                .contains("            Object _old_plain = pageContext.getAttribute(\"plain\", "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n")
                .contains("            Object _old__dynamicAttributes = pageContext.getAttribute(\"dynamicAttributes\", "
                        + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n")
                .contains("                pageContext.setErrorOnELNotFound(_oldErrorOnELNotFound);\n")
                // 该 tag 文件没有 TagBody 边界 / 跨边界赋值 → 不产生 holder，doTag 体保持原样。
                .doesNotContain("_OwcTagFileLocals")
                .doesNotContain("_owcLocals");
        assertThat(compiled.servletClass()).isNotNull();
    }

    // ------------------------------------------------------------------
    // 3) 集成：tag 文件 doTag 接入 PageLocalHoister（跨 TagBody 边界变量提升并编译）
    // ------------------------------------------------------------------

    @Test
    void tagFileDoTagHoistsLocalsCrossingTagBodyBoundaryAndCompiles() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/sync.tld", SYNC_TLD);
        files.put("WEB-INF/tags/implicit.tld", TAGDIR_IMPLICIT_TLD);
        files.put("WEB-INF/tags/hoist.tag", """
                <%@ tag body-content="scriptless" %>
                <%@ taglib uri="http://example.test/sync" prefix="tag" %>
                <%! int field = 0; %>
                <%
                    int beg = 0;
                %>
                <tag:sync bodyCount="2" doStartTag="EVAL_BODY_BUFFERED" doEndTag="EVAL_PAGE">
                <%
                    field = field + 1;
                    beg = beg + 1;
                    out.println("in " + beg + "/" + field);
                %>
                </tag:sync>
                <%
                    out.println("out " + beg + "/" + field);
                %>
                """);
        files.put("hoist.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>
                <t:hoist/>
                """);
        Path root = webapp(files);
        JspCompiler.CompiledJsp compiled = compile(root, "hoist.jsp");
        String java = compiled.javaSource();
        assertThat(java)
                .contains("    public static final class _OWC_TagFile_1 extends "
                        + "jakarta.servlet.jsp.tagext.SimpleTagSupport {")
                .contains("            try {\n"
                        + "                final class _OwcTagFileLocals {\n"
                        + "                    int _owcV1;\n"
                        + "                }\n"
                        + "                final _OwcTagFileLocals _owcLocals = new _OwcTagFileLocals();\n")
                .contains("_owcLocals._owcV1 = 0;")
                // 标签体内外对同一局部变量的读写都改写为持有对象字段（同一份状态）
                .contains("_owcLocals._owcV1 = _owcLocals._owcV1 + 1;")
                .contains("out.println(\"in \" + _owcLocals._owcV1 + \"/\" + field);")
                .contains("out.println(\"out \" + _owcLocals._owcV1 + \"/\" + field);")
                // <%! %> 成员字段是 SimpleTag 类字段，不是局部变量：不参与提升，保持原样
                .contains("field = field + 1;")
                .doesNotContain("_owcLocals._owcV2")
                .doesNotContain("int beg = 0;");
        assertThat(compiled.servletClass()).isNotNull();
    }

    @Test
    void tagFileWithoutTagBodyKeepsDoTagBodyUnchanged() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/implicit.tld", TAGDIR_IMPLICIT_TLD);
        files.put("WEB-INF/tags/plain.tag", """
                <%@ tag body-content="scriptless" %>
                <%
                    int x = 1;
                    x = x + 1;
                    out.print("x=" + x);
                %>
                """);
        files.put("plain.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>
                <t:plain/>
                """);
        Path root = webapp(files);
        JspCompiler.CompiledJsp compiled = compile(root, "plain.jsp");
        String java = compiled.javaSource();
        assertThat(java)
                .contains("public static final class _OWC_TagFile_1 extends "
                        + "jakarta.servlet.jsp.tagext.SimpleTagSupport {")
                .contains("    int x = 1; //@OWC-JSP:1:3")
                .contains("    x = x + 1; //@OWC-JSP:1:4")
                .doesNotContain("_OwcTagFileLocals")
                .doesNotContain("_owcLocals");
        assertThat(compiled.servletClass()).isNotNull();
    }

    @Test
    void tagFileWithHoistingCalledTwiceStillCompiles() throws Exception {
        // 同一 tag 文件生成类被页面复用两次：holder 是 doTag 局部类（每次 tag 调用各自实例化），
        // 不会跨调用共享，也不会因重复生成类而冲突。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/sync.tld", SYNC_TLD);
        files.put("WEB-INF/tags/implicit.tld", TAGDIR_IMPLICIT_TLD);
        files.put("WEB-INF/tags/hoist.tag", """
                <%@ tag body-content="scriptless" %>
                <%@ taglib uri="http://example.test/sync" prefix="tag" %>
                <% int n = 0; %>
                <tag:sync bodyCount="1" doStartTag="EVAL_BODY_INCLUDE" doEndTag="EVAL_PAGE">
                <% n = n + 1; out.print(n); %>
                </tag:sync>
                <%= n %>
                """);
        files.put("twice.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>
                <t:hoist/><t:hoist/>
                """);
        Path root = webapp(files);
        JspCompiler.CompiledJsp compiled = compile(root, "twice.jsp");
        assertThat(compiled.javaSource())
                .contains("public static final class _OWC_TagFile_1")
                .contains("final class _OwcTagFileLocals")
                .contains("_owcLocals._owcV1 = _owcLocals._owcV1 + 1;");
        assertThat(compiled.servletClass()).isNotNull();
    }

    @Test
    void tagFileNestedTagBodyLocalHoistedAndCompiles() throws Exception {
        // 标签体内声明的局部变量被嵌套标签体捕获并赋值：提升到 doTag 的 holder 后，外层与内层
        // 匿名 TagBody 都捕获同一个 effectively-final 的 _owcLocals 引用，javac 可通过。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/sync.tld", SYNC_TLD);
        files.put("WEB-INF/tags/implicit.tld", TAGDIR_IMPLICIT_TLD);
        files.put("WEB-INF/tags/nested.tag", """
                <%@ tag body-content="scriptless" %>
                <%@ taglib uri="http://example.test/sync" prefix="tag" %>
                <tag:sync bodyCount="1" doStartTag="EVAL_BODY_INCLUDE" doEndTag="EVAL_PAGE">
                <%
                    int inner = 0;
                %>
                <tag:sync bodyCount="1" doStartTag="EVAL_BODY_INCLUDE" doEndTag="EVAL_PAGE">
                <% inner = inner + 1; out.print("inner=" + inner); %>
                </tag:sync>
                <% out.print("after=" + inner); %>
                </tag:sync>
                """);
        files.put("nested.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>
                <t:nested/>
                """);
        Path root = webapp(files);
        JspCompiler.CompiledJsp compiled = compile(root, "nested.jsp");
        String java = compiled.javaSource();
        assertThat(java)
                .contains("final class _OwcTagFileLocals {\n"
                        + "                    int _owcV1;\n"
                        + "                }")
                .contains("_owcLocals._owcV1 = 0;")
                .contains("_owcLocals._owcV1 = _owcLocals._owcV1 + 1;")
                .contains("out.print(\"inner=\" + _owcLocals._owcV1);")
                .contains("out.print(\"after=\" + _owcLocals._owcV1);");
        assertThat(compiled.servletClass()).isNotNull();
    }
}
