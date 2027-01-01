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
 * BodyTag / 迭代标签：页面脚本局部变量跨匿名 {@code TagBody} 捕获的 codegen 回归。
 *
 * <p>覆盖 {@code bodyTagSupportVariableSynchronizationTest} 的根因：标签体内赋值/读取页面脚本局部变量
 * （如 {@code beg}）会被匿名 {@code TagBody} 内部类捕获；若该变量在标签体外被重复赋值，javac 会报
 * “local variables referenced from an inner class must be final or effectively final”。
 * {@link PageLocalHoister} 仅在检测到这种跨标签体边界且非 effectively final 的变量时，才把它们提升为
 * per-request 持有对象 {@code _OwcPageLocals} 的字段并重写声明/引用；其余页面生成代码保持不变。
 */
class PageLocalHoisterTest {

    @TempDir
    Path tempDir;

    @Test
    void hoistsScriptletLocalAssignedInsideTagBodyAndReadOutside() {
        String body = """
                java.lang.Integer begin = (java.lang.Integer) pageContext.getAttribute("begin", 2);
                int beg = (begin != null) ? begin.intValue() : 0;
                if (com.openweb.owc.jsp.runtime.TagRuntime.execute(pageContext, "u", "sync", new String[]{}, new Object[]{}, new com.openweb.owc.jsp.runtime.TagBody() { public void invoke(jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {
                java.lang.Integer begin = (java.lang.Integer) pageContext.getAttribute("begin", 2);
                out.write("x");
                beg = (begin != null) ? begin.intValue() : 0;
                if (beg < 6) { out.println("bad " + beg); }
                } }, "jspid_1")) { return; }
                beg = (begin != null) ? begin.intValue() : 0;
                if (beg < 9) { out.println("bad " + beg); }
                """;
        PageLocalHoister.Result r = PageLocalHoister.hoist(body);

        // 只有根作用域的 beg 被提升；标签体内的 begin 局部变量遮蔽了外层 begin，外层 begin 未被捕获。
        assertThat(r.fields()).containsExactly("int _owcV1");
        String out = r.code();
        assertThat(out.split("_owcLocals\\._owcV1 = \\(begin != null\\) \\? begin\\.intValue\\(\\) : 0;", -1).length - 1)
                .as("标签体内赋值 + 标签外两处赋值都改写为持有对象字段")
                .isEqualTo(3);
        assertThat(out)
                .contains("if (_owcLocals._owcV1 < 6) { out.println(\"bad \" + _owcLocals._owcV1); }")
                .contains("if (_owcLocals._owcV1 < 9) { out.println(\"bad \" + _owcLocals._owcV1); }")
                // 标签体内的 begin 声明及引用保持为局部变量（避免误改写被遮蔽的变量）
                .contains("java.lang.Integer begin = (java.lang.Integer) pageContext.getAttribute")
                .doesNotContain("java.lang.Integer _owc");
    }

    @Test
    void leavesEffectivelyFinalCaptureUnchanged() {
        String body = """
                int x = 1;
                if (com.openweb.owc.jsp.runtime.TagRuntime.execute(pageContext, "u", "t", new String[]{}, new Object[]{}, new com.openweb.owc.jsp.runtime.TagBody() { public void invoke(jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {
                out.println(x);
                } }, "jspid_1")) { return; }
                out.println(x);
                """;
        PageLocalHoister.Result r = PageLocalHoister.hoist(body);
        assertThat(r.fields()).isEmpty();
        assertThat(r.code()).isEqualTo(body);
    }

    @Test
    void hoistsNestedBlockLocalCapturedByNestedTagBodyWithShadowing() {
        // 嵌套块里的局部变量被嵌套 TagBody 捕获并在标签体外被重新赋值；字段名去重避免与外层同名变量冲突。
        String body = """
                int x = 0;
                if (x == 0) {
                int y = 0;
                if (com.openweb.owc.jsp.runtime.TagRuntime.execute(pageContext, "u", "t", new String[]{}, new Object[]{}, new com.openweb.owc.jsp.runtime.TagBody() { public void invoke(jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {
                y = y + 1;
                x = x + y;
                } }, "jspid_1")) { return; }
                y = y + 1;
                out.println(y);
                }
                out.println(x);
                """;
        PageLocalHoister.Result r = PageLocalHoister.hoist(body);
        assertThat(r.fields()).containsExactlyInAnyOrder("int _owcV1", "int _owcV2");
        assertThat(r.code())
                .contains("_owcLocals._owcV1 = 0;")
                .contains("_owcLocals._owcV2 = 0;")
                .contains("_owcLocals._owcV2 = _owcLocals._owcV2 + 1;")
                .contains("_owcLocals._owcV1 = _owcLocals._owcV1 + _owcLocals._owcV2;");
    }

    @Test
    void pageWithoutTagBodyIsReturnedVerbatim() {
        String body = "int a = 1;\na = 2;\nout.println(a);\n";
        PageLocalHoister.Result r = PageLocalHoister.hoist(body);
        assertThat(r.fields()).isEmpty();
        assertThat(r.code()).isEqualTo(body);
    }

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
                <variable>
                  <name-given>begin</name-given>
                  <variable-class>java.lang.Integer</variable-class>
                  <declare>true</declare>
                  <scope>AT_BEGIN</scope>
                </variable>
                <variable>
                  <name-given>nested</name-given>
                  <variable-class>java.lang.Integer</variable-class>
                  <declare>true</declare>
                  <scope>NESTED</scope>
                </variable>
                <variable>
                  <name-given>end</name-given>
                  <variable-class>java.lang.Integer</variable-class>
                  <declare>true</declare>
                  <scope>AT_END</scope>
                </variable>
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

    @Test
    void tagBodyVariableSynchronizationPageGeneratesHoistedLocalsAndCompiles() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/sync.tld", SYNC_TLD);
        // 与 TCK BodyTagSupportSynchronizationTest.jsp 同构：EVAL_BODY_BUFFERED 两轮迭代 + EVAL_BODY_INCLUDE
        // 两轮迭代 + SKIP_BODY；标签体内声明同名局部变量，标签外重复声明/赋值/读取 beg。
        files.put("Sync.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib uri="http://example.test/sync" prefix="tag" %>
                <%! int counter = 2; %>
                <tag:sync bodyCount="2" doStartTag="EVAL_BODY_BUFFERED" doEndTag="EVAL_PAGE">
                <%
                    int beg = (begin != null) ? begin.intValue() : 0;
                    int nes = (nested != null) ? nested.intValue() : 0;
                    if (counter == 2) {
                        out.println("first " + beg + "/" + nes);
                    } else {
                        out.println("again " + beg + "/" + nes);
                    }
                    counter--;
                %>
                </tag:sync>
                <%
                    int beg = (begin != null) ? begin.intValue() : 0;
                    int eend = (end != null) ? end.intValue() : 0;
                    out.println("after " + beg + "/" + eend);
                %>
                <%
                    counter = 2;
                %>
                <tag:sync bodyCount="2" doStartTag="EVAL_BODY_INCLUDE" doEndTag="EVAL_PAGE">
                <%
                    beg = (begin != null) ? begin.intValue() : 0;
                    int nes = (nested != null) ? nested.intValue() : 0;
                    out.println("include " + beg + "/" + nes + "/" + counter);
                    counter--;
                %>
                </tag:sync>
                <%
                    beg = (begin != null) ? begin.intValue() : 0;
                    eend = (end != null) ? end.intValue() : 0;
                    out.println("include-after " + beg + "/" + eend);
                %>
                """);
        Path root = webapp(files);
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        TaglibRegistry registry = TaglibRegistry.build(root, List.of(), options, getClass().getClassLoader());
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work"), getClass().getClassLoader(), options,
                registry);
        JspCompiler.CompiledJsp compiled = compiler.compile("/Sync.jsp",
                Files.readString(root.resolve("Sync.jsp")), null);
        String java = compiled.javaSource();
        assertThat(java)
                .contains("final class _OwcPageLocals {")
                .contains("int _owcV1;")
                .contains("final _OwcPageLocals _owcLocals = new _OwcPageLocals();")
                .contains("_owcLocals._owcV1 = (begin != null) ? begin.intValue() : 0;")
                .contains("out.println(\"after \" + _owcLocals._owcV1 + \"/\" + eend);")
                .contains("out.println(\"include \" + _owcLocals._owcV1 + \"/\" + nes + \"/\" + counter);")
                .doesNotContain("java.lang.Integer _owcV");
        assertThat(compiled.servletClass()).isNotNull();
    }

    @Test
    void arrayInitializerShorthandHoistedPageStillCompiles() throws Exception {
        // `int[] arr = {1, 2};` + 标签体内重新赋值 → 提升后必须生成 `new int[]{1, 2}` 才能通过 javac。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/sync.tld", SYNC_TLD);
        files.put("Arr.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib uri="http://example.test/sync" prefix="tag" %>
                <% int[] arr = {1, 2}; %>
                <tag:sync bodyCount="1" doStartTag="EVAL_BODY_BUFFERED" doEndTag="EVAL_PAGE">
                <% arr = new int[]{3, 4}; out.print(arr[0]); %>
                </tag:sync>
                <%= arr[1] %>
                """);
        Path root = webapp(files);
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        TaglibRegistry registry = TaglibRegistry.build(root, List.of(), options, getClass().getClassLoader());
        JspCompiler compiler = new JspCompiler(tempDir.resolve("workArr"), getClass().getClassLoader(), options,
                registry);
        JspCompiler.CompiledJsp compiled = compiler.compile("/Arr.jsp",
                Files.readString(root.resolve("Arr.jsp")), null);
        assertThat(compiled.javaSource())
                .contains("final class _OwcPageLocals {")
                .contains("int[] _owcV1;")
                .contains("_owcLocals._owcV1 = new int[]{1, 2};")
                .contains("_owcLocals._owcV1 = new int[]{3, 4};");
        assertThat(compiled.servletClass()).isNotNull();
    }

    @Test
    void pageWithOnlyEffectivelyFinalTagBodyCaptureDoesNotGetNewCodegen() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/sync.tld", SYNC_TLD);
        files.put("Plain.jsp", """
                <%@ page contentType="text/plain" %>
                <%@ taglib uri="http://example.test/sync" prefix="tag" %>
                <%
                    int fixed = 7;
                %>
                <tag:sync doStartTag="SKIP_BODY" doEndTag="EVAL_PAGE" bodyCount="0" />
                <tag:sync doStartTag="EVAL_BODY_INCLUDE" doEndTag="EVAL_PAGE" bodyCount="0">
                <% out.println("fixed=" + fixed); %>
                </tag:sync>
                """);
        Path root = webapp(files);
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        TaglibRegistry registry = TaglibRegistry.build(root, List.of(), options, getClass().getClassLoader());
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work2"), getClass().getClassLoader(), options,
                registry);
        JspCompiler.CompiledJsp compiled = compiler.compile("/Plain.jsp",
                Files.readString(root.resolve("Plain.jsp")), null);
        assertThat(compiled.javaSource())
                .doesNotContain("_OwcPageLocals")
                .doesNotContain("_owcLocals");
        assertThat(compiled.servletClass()).isNotNull();
    }
}
