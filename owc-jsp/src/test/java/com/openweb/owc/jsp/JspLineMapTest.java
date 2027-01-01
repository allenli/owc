package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.JspLineMap.SourcePos;

/**
 * JSP P3 行号映射单元测试：翻译器行标记 → 生成 Java 行 → JSP 源行（页面 / include 片段 / 脚本类型），
 * javac 编译错误 → JSP 行，以及运行期栈帧 → JSP 行。
 */
class JspLineMapTest {

    @TempDir
    Path tempDir;

    private static int generatedLineOf(String javaSource, String needle) {
        String[] lines = javaSource.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(needle)) {
                return i + 1;
            }
        }
        throw new AssertionError("generated Java source does not contain [" + needle + "]:\n" + javaSource);
    }

    // ------------------------------------------------------------------
    // 旧 translator（非 taglib 模式）
    // ------------------------------------------------------------------

    @Test
    void legacyTranslatorMapsScriptletExpressionAndElLines() {
        String jsp = """
                <%@ page contentType="text/plain;charset=UTF-8" %>
                line2
                <%
                    int a = 1;
                    int b = a + 1;
                %>
                x=${1 + 2}
                <%= b %>
                """;
        JspTranslator.Result result = JspTranslator.translate("/map.jsp", jsp);
        JspLineMap map = result.lineMap();

        assertThat(map.mappedLineCount()).isGreaterThan(0);
        assertThat(map.map(generatedLineOf(result.javaSource(), "int b = a + 1;")))
                .isEqualTo(new SourcePos("/map.jsp", 5));
        assertThat(map.map(generatedLineOf(result.javaSource(), "int a = 1;")))
                .isEqualTo(new SourcePos("/map.jsp", 4));
        assertThat(map.map(generatedLineOf(result.javaSource(), "ElRuntime.value(\"1 + 2\"")))
                .isEqualTo(new SourcePos("/map.jsp", 7));
        assertThat(map.map(generatedLineOf(result.javaSource(), "out.print(b);")))
                .isEqualTo(new SourcePos("/map.jsp", 8));
    }

    @Test
    void legacyTranslatorKeepsStatementTextBeforeCommentMarker() {
        JspTranslator.Result result = JspTranslator.translate("/s.jsp", "A<%= 1 + 1 %>B");
        // 既有断言（JspTranslatorTest）依赖 out.print(...); 原样保留；标记只追加在行尾
        assertThat(result.javaSource()).contains("out.print(1 + 1);");
    }

    @Test
    void legacyIncludeFragmentMapsToFragmentFileAndLine() {
        String page = "A<%@ include file=\"frag.jspf\" %>B";
        String fragment = "frag-line1\n<% int z = 3; %>\nfrag-line3\n";
        JspTranslator.Result result = JspTranslator.translate("/dir/inc.jsp", page,
                (current, file) -> fragment);
        JspLineMap map = result.lineMap();
        assertThat(map.map(generatedLineOf(result.javaSource(), "int z = 3;")))
                .isEqualTo(new SourcePos("/dir/frag.jspf", 2));
    }

    @Test
    void legacyTranslatorDoesNotMarkElWhenElIgnored() {
        // R5：默认 taglib 模式已为 true；本测试针对 legacy 翻译器的 el-ignored 行为，显式关闭 taglib。
        JspOptions options = JspOptions.builder().taglibEnabled(false).elIgnored(true).build();
        JspTranslator.Result result = JspTranslator.translate("/e.jsp", "a ${1 + 2} b", null, options, null);
        assertThat(result.javaSource()).doesNotContain("ElRuntime.value");
        // 字面量文本行没有行内标记；映射为空（不崩溃）
        assertThat(result.lineMap().mappedLineCount()).isZero();
    }

    @Test
    void translationErrorsCarryJspLine() {
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work-translate"));
        // 未闭合的 JSP 标签落在第 2 行
        assertThatThrownBy(() -> compiler.compile("/broken.jsp", "line1\nline2 <%= x\nline3", null))
                .isInstanceOf(JspCompilationException.class)
                .satisfies(e -> {
                    JspCompilationException ce = (JspCompilationException) e;
                    assertThat(ce.jspFile()).isEqualTo("/broken.jsp");
                    assertThat(ce.jspLine()).isEqualTo(2);
                    assertThat(ce.location()).isEqualTo("/broken.jsp:2");
                });
    }

    // ------------------------------------------------------------------
    // taglib 模式 translator
    // ------------------------------------------------------------------

    @Test
    void taglibTranslatorMapsScriptletExpressionElAndJspScriptletElements() {
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        String jsp = """
                <%@ page contentType="text/plain;charset=UTF-8" %>
                <%
                    int a = 1;
                    int b = a + 2;
                %>
                val=${1 + 2}
                exp=<%= b %>
                <jsp:scriptlet>
                    int c = b + 3;
                </jsp:scriptlet>
                <jsp:expression>c</jsp:expression>
                """;
        JspTranslator.Result result = JspTranslator.translate("/tagmap.jsp", jsp, null, options, null);
        JspLineMap map = result.lineMap();
        String java = result.javaSource();

        assertThat(map.map(generatedLineOf(java, "int b = a + 2;")))
                .isEqualTo(new SourcePos("/tagmap.jsp", 4));
        assertThat(map.map(generatedLineOf(java, "ElEngine.value(\"1 + 2\"")))
                .isEqualTo(new SourcePos("/tagmap.jsp", 6));
        assertThat(map.map(generatedLineOf(java, "out.print(b);")))
                .isEqualTo(new SourcePos("/tagmap.jsp", 7));
        assertThat(map.map(generatedLineOf(java, "int c = b + 3;")))
                .isEqualTo(new SourcePos("/tagmap.jsp", 9));
        assertThat(map.map(generatedLineOf(java, "out.print(c);")))
                .isEqualTo(new SourcePos("/tagmap.jsp", 11));
    }

    @Test
    void textBlockScriptletFallsBackToRunMarker() {
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        String jsp = "line1\n<%\n    String block = \"\"\"\n        hello\n        \"\"\";\n%>\n${block}\n";
        JspTranslator.Result result = JspTranslator.translate("/block.jsp", jsp, null, options, null);
        JspLineMap map = result.lineMap();
        String java = result.javaSource();
        assertThat(java).contains("String block = \"\"\"");
        // 文本块起始行 = JSP 第 3 行；块内第 4/5 行按 RUN 顺序映射
        assertThat(map.map(generatedLineOf(java, "String block = \"\"\"")))
                .isEqualTo(new SourcePos("/block.jsp", 3));
        assertThat(map.map(generatedLineOf(java, "hello")))
                .isEqualTo(new SourcePos("/block.jsp", 4));
    }

    @Test
    void taglibIncludeFragmentMapsToFragmentFileAndLine() {
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        String page = "head\n<%@ include file=\"part.jspf\" %>\ntail\n";
        String fragment = "p1\n<% int z = 9; %>\n";
        JspTranslator.Result result = JspTranslator.translate("/sub/page.jsp", page,
                (current, file) -> fragment, options, null);
        assertThat(result.lineMap().map(generatedLineOf(result.javaSource(), "int z = 9;")))
                .isEqualTo(new SourcePos("/sub/part.jspf", 2));
    }

    @Test
    void taglibCompileErrorMapsToJspLine() {
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work-taglib"), null, options, null);
        String jsp = "line1\nline2\n<%\n    int broken = ;\n%>\nline6\n";
        assertThatThrownBy(() -> compiler.compile("/bad-taglib.jsp", jsp, null))
                .isInstanceOf(JspCompilationException.class)
                .satisfies(e -> {
                    JspCompilationException ce = (JspCompilationException) e;
                    assertThat(ce.jspFile()).isEqualTo("/bad-taglib.jsp");
                    assertThat(ce.jspLine()).isEqualTo(4);
                    assertThat(ce.getMessage()).contains("/bad-taglib.jsp:4");
                    // 不再以生成 Java 行号作为主定位
                    assertThat(ce.getMessage()).doesNotContain("line 20:");
                });
    }

    @Test
    void scriptingInvalidReportsDirectiveLocation() {
        JspOptions options = JspOptions.builder().taglibEnabled(true).scriptingInvalid(true).build();
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work-si"), null, options, null);
        assertThatThrownBy(() -> compiler.compile("/si.jsp", "ok\n<%\n int x = 1;\n%>\n", null))
                .isInstanceOf(JspCompilationException.class)
                .satisfies(e -> {
                    JspCompilationException ce = (JspCompilationException) e;
                    assertThat(ce.jspFile()).isEqualTo("/si.jsp");
                    assertThat(ce.jspLine()).isEqualTo(2);
                    assertThat(ce.getMessage()).contains("scripting-invalid");
                });
    }

    // ------------------------------------------------------------------
    // 运行期栈帧 → JSP 行
    // ------------------------------------------------------------------

    @Test
    void stackFrameOfGeneratedClassMapsToJspLine() {
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        String jsp = "l1\n<%\n    int a = 1;\n    throw new IllegalStateException(\"boom\");\n%>\n";
        JspTranslator.Result result = JspTranslator.translate("/rt.jsp", jsp, null, options, null);
        JspLineMap map = result.lineMap();
        int javaLine = generatedLineOf(result.javaSource(), "throw new IllegalStateException");

        Throwable boom = new IllegalStateException("boom");
        boom.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("com.openweb.owc.jsp.generated." + result.className(), "_jspService",
                        result.className() + ".java", javaLine),
                new StackTraceElement("com.openweb.owc.jsp.HttpJspBase", "service", "HttpJspBase.java", 28)
        });
        assertThat(map.mapThrowable(boom, result.className()))
                .isEqualTo(new SourcePos("/rt.jsp", 4));
        assertThat(map.mapThrowable(boom))
                .isEqualTo(new SourcePos("/rt.jsp", 4));
        // 非生成类栈帧不映射
        assertThat(map.map(new StackTraceElement("com.example.App", "run", "App.java", 10))).isNull();
        assertThat(map.formatThrowable(boom, result.className()))
                .contains("/rt.jsp:4")
                .contains("HttpJspBase.java:28");
    }

    @Test
    void stackFrameOfOtherGeneratedPageIsNotMapped() {
        JspOptions options = JspOptions.builder().taglibEnabled(true).build();
        JspTranslator.Result result = JspTranslator.translate("/a.jsp", "<% int x = 1; %>\n", null, options, null);
        int javaLine = generatedLineOf(result.javaSource(), "int x = 1;");
        Throwable boom = new IllegalStateException("other");
        boom.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("com.openweb.owc.jsp.generated.Jsp__b_jsp_other", "_jspService",
                        "Jsp__b_jsp_other.java", javaLine)
        });
        assertThat(result.lineMap().mapThrowable(boom, result.className())).isNull();
    }

    @Test
    void emptyAndOutOfRangeMappingReturnNull() {
        JspLineMap empty = JspLineMap.EMPTY;
        assertThat(empty.map(1)).isNull();
        assertThat(empty.mapNearest(3)).isNull();
        assertThat(empty.mappedLineCount()).isZero();
        JspTranslator.Result result = JspTranslator.translate("/x.jsp", "hi", null,
                JspOptions.builder().taglibEnabled(true).build(), null);
        assertThat(result.lineMap().map(-1)).isNull();
        assertThat(result.lineMap().map(999_999)).isNull();
    }
}
