package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * jsp-property-group 补全（2026-12-26）的单元测试：编码解析优先级、trim 预处理、多 group 合并。
 */
class JspPropertyGroupSupportTest {

    // ------------------------------------------------------------------
    // JspEncoding
    // ------------------------------------------------------------------

    @Test
    void charsetPriorityIsPageEncodingThenContentTypeThenGroupThenIso88591() {
        byte[] utf8 = "<%@ page pageEncoding=\"UTF-8\" contentType=\"text/plain;charset=ISO-8859-1\" %>x"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(JspEncoding.resolveCharset(utf8, "UTF-8", "/a.jsp")).isEqualTo(StandardCharsets.UTF_8);

        byte[] ct = "<%@ page contentType=\"text/plain;charset=ISO-8859-1\" %>x"
                .getBytes(StandardCharsets.ISO_8859_1);
        assertThat(JspEncoding.resolveCharset(ct, "GBK", "/a.jsp")).isEqualTo(StandardCharsets.ISO_8859_1);

        byte[] plain = "plain text".getBytes(StandardCharsets.UTF_8);
        assertThat(JspEncoding.resolveCharset(plain, "GBK", "/a.jsp")).isEqualTo(Charset.forName("GBK"));
        // JSP 3.1 JSP.4.2：未声明编码时默认 ISO-8859-1（不是 UTF-8）。
        assertThat(JspEncoding.resolveCharset(plain, "", "/a.jsp")).isEqualTo(StandardCharsets.ISO_8859_1);
    }

    @Test
    void encodingMismatchBetweenPageDirectiveAndPropertyGroupIsTranslationError() {
        byte[] page = "<%@ page pageEncoding=\"ISO-8859-1\" %>x".getBytes(StandardCharsets.ISO_8859_1);
        assertThatThrownBy(() -> JspEncoding.resolveCharset(page, "UTF-8", "/diff.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Encoding mismatch")
                .hasMessageContaining("/diff.jsp");
        // 相同编码合法。
        byte[] same = "<%@ page pageEncoding=\"UTF-8\" %>x".getBytes(StandardCharsets.UTF_8);
        assertThat(JspEncoding.resolveCharset(same, "UTF-8", "/same.jsp"))
                .isEqualTo(StandardCharsets.UTF_8);
    }

    @Test
    void bomDeterminesEncodingAndMismatchIsTranslationError() {
        byte[] bodyUtf8 = "this is a test".getBytes(StandardCharsets.UTF_8);
        byte[] bomUtf8 = new byte[3 + bodyUtf8.length];
        bomUtf8[0] = (byte) 0xEF;
        bomUtf8[1] = (byte) 0xBB;
        bomUtf8[2] = (byte) 0xBF;
        System.arraycopy(bodyUtf8, 0, bomUtf8, 3, bodyUtf8.length);
        assertThat(JspEncoding.resolveCharset(bomUtf8, "", "/bom8.jsp")).isEqualTo(StandardCharsets.UTF_8);
        assertThat(JspEncoding.decode(bomUtf8, StandardCharsets.UTF_8))
                .isEqualTo("this is a test"); // BOM 不进入 JSP 源

        // UTF-16BE BOM + 兼容的 group page-encoding=UTF-16 → 以 BOM 的 UTF-16BE 为准（response charset）。
        byte[] bomBe = "this is a test".getBytes(StandardCharsets.UTF_16BE);
        byte[] withBom = new byte[2 + bomBe.length];
        withBom[0] = (byte) 0xFE;
        withBom[1] = (byte) 0xFF;
        System.arraycopy(bomBe, 0, withBom, 2, bomBe.length);
        assertThat(JspEncoding.resolveCharset(withBom, "UTF-16", "/bom16.jsp"))
                .isEqualTo(StandardCharsets.UTF_16BE);
        assertThat(JspEncoding.decode(withBom, StandardCharsets.UTF_16BE)).isEqualTo("this is a test");

        // UTF-8 BOM + group page-encoding=UTF-16 → 翻译期错误（i18nBomErrorReportingTest1）。
        assertThatThrownBy(() -> JspEncoding.resolveCharset(bomUtf8, "UTF-16", "/bom8-bad.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Encoding mismatch");

        // UTF-16 BOM + pageEncoding=UTF-8 → 翻译期错误（i18nBomErrorReportingTest2）。
        byte[] badPage = "<%@ page pageEncoding=\"UTF-8\" %>this is a test"
                .getBytes(StandardCharsets.UTF_16LE);
        byte[] badWithBom = new byte[2 + badPage.length];
        badWithBom[0] = (byte) 0xFF;
        badWithBom[1] = (byte) 0xFE;
        System.arraycopy(badPage, 0, badWithBom, 2, badPage.length);
        assertThatThrownBy(() -> JspEncoding.resolveCharset(badWithBom, "", "/bom16-bad.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Encoding mismatch");
    }

    @Test
    void invalidEncodingNamesFailWithClearError() {
        byte[] plain = "x".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> JspEncoding.resolveCharset(plain, "NO-SUCH-ENCODING", "/a.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid page-encoding [NO-SUCH-ENCODING]")
                .hasMessageContaining("/a.jsp");
        byte[] badDirective = "<%@ page pageEncoding=\"ALSO-NOT-AN-ENCODING\" %>x"
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> JspEncoding.resolveCharset(badDirective, "", "/b.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pageEncoding directive");
    }

    @Test
    void tagFileEncodingUsesTagDirectiveAndTagDirectiveIsNotConfusedWithPage() {
        byte[] tag = "<%@ tag body-content=\"empty\" pageEncoding=\"GBK\" %>标签".getBytes(Charset.forName("GBK"));
        assertThat(JspEncoding.resolveTagFileCharset(tag, "/WEB-INF/tags/t.tag")).isEqualTo(Charset.forName("GBK"));
        byte[] plainTag = "<%@ tag body-content=\"scriptless\" %>plain".getBytes(StandardCharsets.UTF_8);
        assertThat(JspEncoding.resolveTagFileCharset(plainTag, "/WEB-INF/tags/t.tag"))
                .isEqualTo(StandardCharsets.UTF_8);
        // 普通页面里的 <%@ tag %> 不算页面编码声明（仍走组编码 / 默认）
        byte[] page = "<%@ tag body-content=\"empty\" pageEncoding=\"GBK\" %>x".getBytes(StandardCharsets.UTF_8);
        assertThat(JspEncoding.resolveCharset(page, "ISO-8859-1", "/p.jsp")).isEqualTo(Charset.forName("ISO-8859-1"));
    }

    @Test
    void xmlPageEncodingComesFromXmlDirectiveOrDeclaration() {
        byte[] withDirective = ("<?xml version=\"1.0\"?><jsp:root xmlns:jsp=\"http://java.sun.com/JSP/Page\">"
                + "<jsp:directive.page pageEncoding=\"ISO-8859-1\"/><jsp:text>x</jsp:text></jsp:root>")
                .getBytes(StandardCharsets.UTF_8);
        assertThat(JspEncoding.resolveCharset(withDirective, "ISO-8859-1", "/x.jsp", true))
                .isEqualTo(Charset.forName("ISO-8859-1"));
        byte[] withDecl = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><jsp:root/>"
                .getBytes(StandardCharsets.ISO_8859_1);
        assertThat(JspEncoding.resolveCharset(withDecl, "", "/y.jsp", true))
                .isEqualTo(Charset.forName("ISO-8859-1"));
        // is-xml 且页面未声明 → 组编码
        byte[] plainXml = "<jsp:root/>".getBytes(StandardCharsets.UTF_8);
        assertThat(JspEncoding.resolveCharset(plainXml, "GBK", "/z.jsp", true)).isEqualTo(Charset.forName("GBK"));
        // XML 声明与 group page-encoding 不一致 → 翻译期错误（i18nEncodingMismatchTest /
        // jspConfigurationDifferentEncodingTest.jspx）。
        assertThatThrownBy(() -> JspEncoding.resolveCharset(withDecl, "UTF-8", "/y.jsp", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Encoding mismatch");
        // XML 声明与 jsp:directive.page pageEncoding 不一致 → 翻译期错误。
        byte[] decl8Directive16 = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?><jsp:root "
                + "xmlns:jsp=\"http://java.sun.com/JSP/Page\"><jsp:directive.page pageEncoding=\"UTF-16\"/>"
                + "</jsp:root>").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> JspEncoding.resolveCharset(decl8Directive16, "", "/m.jspx", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Encoding mismatch");
    }

    // ------------------------------------------------------------------
    // JspWhitespaceTrimmer
    // ------------------------------------------------------------------

    @Test
    void trimRemovesOnlyJspElementOnlyLines() {
        String src = "A\n<%@ page contentType=\"text/plain\" %>\nB\n<% out.print(\"S\"); %>\nC\n<%-- c --%>\nD";
        // 元素本身保留（仍会被翻译/执行），只删该行的模板空白（含行尾换行）
        assertThat(JspWhitespaceTrimmer.trim(src))
                .isEqualTo("A\n<%@ page contentType=\"text/plain\" %>B\n<% out.print(\"S\"); %>C\n<%-- c --%>D");
    }

    @Test
    void trimKeepsMixedLinesBlankLinesAndMultilineElementsIntact() {
        assertThat(JspWhitespaceTrimmer.trim("A\n\nB")).isEqualTo("A\n\nB");
        assertThat(JspWhitespaceTrimmer.trim("<%@ page %> text\nnext")).isEqualTo("<%@ page %> text\nnext");
        String multi = "X\n<%@ page\n contentType=\"text/plain\" %>\nY";
        assertThat(JspWhitespaceTrimmer.trim(multi)).isEqualTo("X\n<%@ page\n contentType=\"text/plain\" %>Y");
        // 元素内容原样保留（含其内部空白）；该行无其它模板文本 → 仅行尾模板空白被删
        String script = "P\n<%  int z = 1;\n    z++;  %>\nQ";
        assertThat(JspWhitespaceTrimmer.trim(script)).isEqualTo("P\n<%  int z = 1;\n    z++;  %>Q");
    }

    // ------------------------------------------------------------------
    // JspPropertyGroup.resolve
    // ------------------------------------------------------------------

    @Test
    void mostSpecificGroupWinsFlagsAndEncodingWhilePreludesAndCodasAccumulate() {
        JspOptions base = JspOptions.builder().build();
        JspPropertyGroup g1 = new JspPropertyGroup(List.of("/m/*"), true, false, "GBK", false,
                List.of("/p/a.jspf"), List.of(), false);
        JspPropertyGroup g2 = new JspPropertyGroup(List.of("/m/page/*"), false, true, "UTF-8", true,
                List.of("/p/b.jspf"), List.of("/c/b.jspf"), true);
        JspPropertyGroup g3 = new JspPropertyGroup(List.of("/m/page/exact.jsp"), false, false, "", false,
                List.of("/p/c.jspf"), List.of("/c/c.jspf"), false);
        JspPropertyGroup other = new JspPropertyGroup(List.of("/other/*"), false, false, "ISO-8859-1", true,
                List.of("/p/x.jspf"), List.of("/c/x.jspf"), true);

        // 最具体（exact）group 决定 flag；page-encoding 取最具体且声明了非空值的 group；
        // prelude/coda 累加所有匹配 group（声明顺序）。
        JspPropertyGroup.Resolved exact = JspPropertyGroup.resolve(base, "/m/page/exact.jsp",
                List.of(g1, g2, g3, other));
        assertThat(exact.options().elIgnored()).isFalse(); // g1=true 被更具体的 g3 覆盖（非 OR）
        assertThat(exact.options().scriptingInvalid()).isFalse(); // g2=true 被 g3 覆盖
        assertThat(exact.options().trimDirectiveWhitespaces()).isFalse();
        assertThat(exact.options().isXml()).isFalse();
        assertThat(exact.pageEncoding()).isEqualTo("UTF-8");
        assertThat(exact.preludes()).containsExactly("/p/a.jspf", "/p/b.jspf", "/p/c.jspf");
        assertThat(exact.codas()).containsExactly("/c/b.jspf", "/c/c.jspf");

        // /m/page/other.jsp：最具体匹配是 g2（前缀 /m/page/* 比 /m/* 更具体）。
        JspPropertyGroup.Resolved page = JspPropertyGroup.resolve(base, "/m/page/other.jsp",
                List.of(g1, g2, g3, other));
        assertThat(page.options().elIgnored()).isFalse();
        assertThat(page.options().scriptingInvalid()).isTrue();
        assertThat(page.options().trimDirectiveWhitespaces()).isTrue();
        assertThat(page.options().isXml()).isTrue();
        assertThat(page.pageEncoding()).isEqualTo("UTF-8");
        assertThat(page.preludes()).containsExactly("/p/a.jspf", "/p/b.jspf");
        assertThat(page.codas()).containsExactly("/c/b.jspf");

        // /m/x.jsp：只匹配 g1。
        JspPropertyGroup.Resolved shallow = JspPropertyGroup.resolve(base, "/m/x.jsp", List.of(g1, g2, g3, other));
        assertThat(shallow.options().elIgnored()).isTrue();
        assertThat(shallow.pageEncoding()).isEqualTo("GBK");
        assertThat(shallow.preludes()).containsExactly("/p/a.jspf");

        // 未匹配 → 基础 options 保持不变，无片段
        JspPropertyGroup.Resolved none = JspPropertyGroup.resolve(base, "/nomatch.jsp", List.of(g1, g3));
        assertThat(none.options()).isSameAs(base);
        assertThat(none.hasFragments()).isFalse();
        assertThat(none.pageEncoding()).isEmpty();
    }
}
