package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.runtime.JspWriterImpl;
import com.openweb.owc.jsp.runtime.TagRuntime;

import jakarta.servlet.jsp.JspException;

/**
 * Round-3 Pages/XML 收尾回归（configuration / i18n / jspdocument / core_syntax / EL coercion）：
 * EL 强转单一来源（Expressly）、XML plain URI 命名空间、XML prelude/coda 根内隐式包含、
 * jsp:param 负向校验、模板文本转义、EBCDIC / XML 声明 / 被包含片段编码、buffer="none"。
 */
class R3PagesXmlRegressionTest {

    @TempDir
    Path tempDir;

    private static JspOptions taglibOptions() {
        return JspOptions.builder().taglibEnabled(true).build();
    }

    private JspCompiler compiler(String name) {
        return new JspCompiler(tempDir.resolve(name), getClass().getClassLoader(), taglibOptions(), null);
    }

    @Test
    void elCoercionDelegatesToExpresslyForEmptyStringNumbersAndCharacter() throws Exception {
        // TCK elCharacterCoercionTest / elNumberCoercionTest：空串 → char 0 / 数值 0；Number ↔ Character。
        assertThat(TagRuntime.coerce("", Character.class, "char")).isEqualTo((char) 0);
        assertThat(TagRuntime.coerce("", Byte.class, "byte")).isEqualTo((byte) 0);
        assertThat(TagRuntime.coerce("", Integer.class, "int")).isEqualTo(0);
        assertThat(TagRuntime.coerce("", BigDecimal.class, "bd")).isEqualTo(java.math.BigDecimal.ZERO);
        assertThat(TagRuntime.coerce("strng", Character.class, "char")).isEqualTo('s');
        assertThat(TagRuntime.coerce((byte) 30, Character.class, "char")).isEqualTo((char) 30);
        assertThat(TagRuntime.coerce((char) 31, Integer.class, "int")).isEqualTo(31);
        assertThat(TagRuntime.coerce((char) 31, BigDecimal.class, "bd"))
                .isEqualTo(java.math.BigDecimal.valueOf(31));
        // EL 规范：Boolean → 数值/Character 必须失败（TCK 负向 coercion 预期异常）。
        assertThatThrownBy(() -> TagRuntime.coerce(Boolean.TRUE, Integer.class, "int"))
                .isInstanceOf(JspException.class);
        assertThatThrownBy(() -> TagRuntime.coerce(Boolean.TRUE, Character.class, "char"))
                .isInstanceOf(JspException.class);
        // 非 EL 标准类型仍走回退（空串 → null），不破坏既有 Bean 行为。
        assertThat(TagRuntime.coerce("", java.util.Date.class, "date")).isNull();
        // 2026-12-28（LegacyApp 8.5.7.2）：null 按 EL 规范向目标类型强制转换——String → ""、primitive → 默认值
        // （boolean false / 数值 0 / char 0），wrapper 目标仍为 null。JSTL c:if test="${item.flag}" 不能抛错；
        // <e:category code="${item.checkStatus}"> 在 Tomcat 上收到 "" 而非 null（否则 CategoryTag write(null) NPE）。
        assertThat(TagRuntime.coerce(null, String.class, "s")).isEqualTo("");
        assertThat(TagRuntime.coerce(null, boolean.class, "b")).isEqualTo(Boolean.FALSE);
        assertThat(TagRuntime.coerce(null, int.class, "n")).isEqualTo(0);
        assertThat(TagRuntime.coerce(null, long.class, "l")).isEqualTo(0L);
        assertThat(TagRuntime.coerce(null, char.class, "c")).isEqualTo((char) 0);
        assertThat(TagRuntime.coerce(null, Boolean.class, "bw")).isNull();
        assertThat(TagRuntime.coerce(null, Integer.class, "nw")).isNull();
    }

    @Test
    void plainUriNamespaceInXmlIsTemplateTextNotTaglibError() throws Exception {
        String xml = """
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page"
                          xmlns:invalid1="http://java.sun.com/tcks/invalid1" version="2.0">
                  <jsp:output omit-xml-declaration="no"/>
                  <body xmlns:invalid2="http://java.sun.com/tcks/invalid2">
                    <invalid1:ok/>
                    <invalid2:ok/>
                  </body>
                </jsp:root>
                """;
        String converted = JspXmlConverter.toJspText(xml, "/invalidPlainURI.jsp", uri -> false);
        assertThat(converted).doesNotContain("<%@ taglib").contains("<invalid1:ok/>");
        // 未解析前缀在既有扫描器中按模板文本处理 → 可编译（不抛 translation error）。
        JspCompiler.CompiledJsp compiled = compiler("work-plain").compile("/invalidPlainURI.jsp", converted,
                (current, file) -> "");
        assertThat(compiled.servletClass()).isNotNull();
    }

    @Test
    void xmlPreludeAndCodaAreInjectedInsideRootAndProcessedAsClassicFragments() throws Exception {
        String xml = """
                <?xml version="1.0"?>
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="2.0">
                  <jsp:output omit-xml-declaration="yes"/>
                  <body>
                    JSP Body 3
                  </body>
                </jsp:root>
                """;
        String injected = JspXmlConverter.injectRootIncludes(xml,
                List.of("Prelude2\n", "Prelude3\n"),
                List.of("<%-- classic coda comment --%>\nCoda2\n", "Coda3\n"),
                "/three/Includes3Test.jspx");
        assertThat(injected).contains("Prelude2").contains("Coda3");
        JspCompiler.CompiledJsp compiled = new JspCompiler(tempDir.resolve("work-prelude"),
                getClass().getClassLoader(), taglibOptions().toBuilder().isXml(true).build(), null)
                .compile("/three/Includes3Test.jspx", injected, (current, file) -> "");
        String java = compiled.javaSource();
        assertThat(java).contains("Prelude2").contains("Prelude3").contains("JSP Body 3")
                .contains("Coda2").contains("Coda3").doesNotContain("classic coda comment");
        assertThat(java.indexOf("Prelude2")).isLessThan(java.indexOf("JSP Body 3"));
        assertThat(java.indexOf("JSP Body 3")).isLessThan(java.indexOf("Coda2"));
        assertThat(java.indexOf("Coda2")).isLessThan(java.indexOf("Coda3"));
    }

    @Test
    void jspParamRequiresValueAndRejectsRuntimeOrElName() throws Exception {
        String include = """
                <%@ page contentType="text/plain" %>
                <jsp:include page="Resource.jsp">
                    <jsp:param name="param1" />
                </jsp:include>
                """;
        assertThatThrownBy(() -> compiler("work-param1").compile("/JspParamNoValueAttributeTest.jsp",
                include, (current, file) -> ""))
                .isInstanceOf(JspCompilationException.class)
                .hasMessageContaining("requires value");
        assertThatThrownBy(() -> compiler("work-param2").compile("/JspParamNameElValuesTest.jsp", """
                <jsp:include page="Resource.jsp">
                    <jsp:param name="${'param1'}" value="value1" />
                </jsp:include>
                """, (current, file) -> ""))
                .isInstanceOf(JspCompilationException.class)
                .hasMessageContaining("static value");
        assertThatThrownBy(() -> compiler("work-param3").compile("/JspParamNameRtValuesTest.jsp", """
                <jsp:include page="Resource.jsp">
                    <jsp:param name='<%= "param1" %>' value="value1" />
                </jsp:include>
                """, (current, file) -> ""))
                .isInstanceOf(JspCompilationException.class)
                .hasMessageContaining("static value");
        // 正向：value 可用 EL / RT 表达式、name 可用 jsp:attribute。
        JspCompiler.CompiledJsp ok = compiler("work-param4").compile("/JspParamAttributesTest.jsp", """
                <jsp:include page="Resource.jsp">
                    <jsp:param name="param1" value="${'value2'}" />
                    <jsp:param value="value2"><jsp:attribute name="name">param1</jsp:attribute></jsp:param>
                </jsp:include>
                """, (current, file) -> "");
        assertThat(ok.servletClass()).isNotNull();
    }

    @Test
    void templateEscapeSequencesAreUnescaped() {
        JspTranslator.Result r = JspTranslator.translate("/positiveEscapingTest.jsp", """
                Joe said <\\%
                Joe said %\\>
                """, null, taglibOptions(), null);
        assertThat(r.javaSource()).contains("Joe said <%").contains("Joe said %>")
                .doesNotContain("<\\\\%").doesNotContain("%\\\\>");
    }

    @Test
    void ebcdicXmlDeclarationAndDirectiveAreDetected() {
        Charset ibm871 = Charset.forName("IBM871");
        byte[] xml = "<?xml version=\"1.0\" encoding=\"IBM871\"?>\n<root>Test PASSED</root>"
                .getBytes(ibm871);
        assertThat(JspEncoding.detectXmlDeclarationEncoding(xml)).isEqualTo("IBM871");
        assertThat(JspEncoding.resolveCharset(xml, null, "/x.jspx", true)).isEqualTo(ibm871);

        Charset ibm500 = Charset.forName("IBM500");
        byte[] classic = "<%@ page pageEncoding=\"IBM500\" %>\nok".getBytes(ibm500);
        assertThat(JspEncoding.detectPageEncoding(classic)).isEqualTo("IBM500");
        assertThat(JspEncoding.resolveCharset(classic, null, "/x.jsp", false)).isEqualTo(ibm500);
    }

    @Test
    void includedFragmentCharsetUsesXmlDeclarationAndBom() {
        Charset utf16le = StandardCharsets.UTF_16LE;
        byte[] fragment = "<?xml version=\"1.0\" encoding=\"UTF-16LE\"?>\n<included>Included Content</included>"
                .getBytes(utf16le);
        assertThat(JspEncoding.resolveFragmentCharset(fragment, StandardCharsets.UTF_16BE,
                "/inclusion_utf-16LE.jspx")).isEqualTo(utf16le);
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'o', 'k'};
        assertThat(JspEncoding.resolveFragmentCharset(bom, StandardCharsets.UTF_16BE, "/frag.jspf"))
                .isEqualTo(StandardCharsets.UTF_8);
    }

    @Test
    void unbufferedJspWriterWritesThroughAndClearThrowsIllegalState() throws Exception {
        StringWriter sink = new StringWriter();
        JspWriterImpl out = new JspWriterImpl(sink, 0, true);
        assertThat(out.getBufferSize()).isZero();
        out.write("Joe said ");
        out.print("hi");
        assertThat(sink.toString()).isEqualTo("Joe said hi");
        assertThatThrownBy(out::clear).isInstanceOf(IllegalStateException.class);
        out.clearBuffer(); // clearBuffer 不因未缓冲/已写抛异常
        out.close();
    }
}
