package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JspTranslatorTest {

    @Test
    void translatesTemplateTextExpressionsScriptletsDeclarations() {
        String jsp = """
                <%@ page contentType="text/plain;charset=UTF-8" import="java.util.*, java.time.*" %>
                <%! int counter = 0; %>
                Hello, <%= name %>!
                <% counter++; %>
                Sum=${1 + 2}
                """;
        JspTranslator.Result result = JspTranslator.translate("/hello.jsp", jsp);
        String java = result.javaSource();

        assertThat(result.className()).startsWith("Jsp__hello_jsp_");
        assertThat(result.contentType()).isEqualTo("text/plain;charset=UTF-8");
        assertThat(result.sessionEnabled()).isTrue();
        assertThat(java).contains("import java.util.*;").contains("import java.time.*;");
        assertThat(java).contains("int counter = 0;");
        assertThat(java).contains("out.write(").contains("Hello, ");
        assertThat(java).contains("out.print(name);");
        assertThat(java).contains("counter++;");
        assertThat(java).contains("ElRuntime.value(\"1 + 2\", request, session, application)");
        assertThat(java).contains("extends com.openweb.owc.jsp.HttpJspBase");
        assertThat(java).contains("request.getSession(true)");
    }

    @Test
    void jspCommentsAreStrippedAndSessionFlagHonoured() {
        String jsp = "<%-- secret comment --%><%@ page session=\"false\" isErrorPage=\"true\" %>"
                + "A<%= 1 + 1 %>B";
        JspTranslator.Result result = JspTranslator.translate("/x.jsp", jsp);
        assertThat(result.javaSource()).doesNotContain("secret comment");
        assertThat(result.javaSource()).contains("request.getSession(false)");
        assertThat(result.javaSource()).contains("Throwable exception");
        assertThat(result.javaSource()).contains("out.print(1 + 1);");
    }

    @Test
    void includeDirectiveResolvesContent() {
        String jsp = "A<%@ include file=\"frag.jspf\" %>B";
        JspTranslator.Result result = JspTranslator.translate("/inc.jsp", jsp,
                (current, file) -> {
                    assertThat(file).isEqualTo("frag.jspf");
                    return "FRAG(${param.x})";
                });
        assertThat(result.javaSource()).contains("out.write(\"A\");");
        assertThat(result.javaSource()).contains("FRAG(");
        assertThat(result.javaSource()).contains("ElRuntime.value(\"param.x\"");
        assertThat(result.javaSource()).contains("out.write(\"B\");");
    }

    @Test
    void unterminatedTagFailsWithClearMessage() {
        assertThatThrownBy(() -> JspTranslator.translate("/bad.jsp", "hello <%= x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unterminated");
    }

    // ------------------------------------------------------------------

    @TempDir
    Path tempDir;

    @Test
    void compilerProducesLoadableServletClass() throws Exception {
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work"));
        JspCompiler.CompiledJsp compiled = compiler.compile("/hello.jsp",
                "Hi <%= 1 + 1 %> and ${2 + 3}", null);
        assertThat(compiled.className()).startsWith("Jsp_");
        assertThat(compiled.servletClass()).isNotNull();
        assertThat(HttpJspBase.class.isAssignableFrom(compiled.servletClass())).isTrue();
        assertThat(compiled.javaSource()).contains("extends com.openweb.owc.jsp.HttpJspBase");
    }

    @Test
    void compilerReportsSyntaxErrorsAsJspCompilationException() {
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work2"));
        assertThatThrownBy(() -> compiler.compile("/broken.jsp", "<% int x = ; %>", null))
                .isInstanceOf(JspCompilationException.class)
                .hasMessageContaining("JSP compilation failed");
    }

    @Test
    void compilerReportsTranslationErrors() {
        JspCompiler compiler = new JspCompiler(tempDir.resolve("work3"));
        assertThatThrownBy(() -> compiler.compile("/bad.jsp", "text <%= 1", null))
                .isInstanceOf(JspCompilationException.class);
    }
}
