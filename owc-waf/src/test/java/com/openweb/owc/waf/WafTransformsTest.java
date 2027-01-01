package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class WafTransformsTest {

    @Test
    void urlDecodeUni() {
        assertThat(WafTransforms.apply("urlDecodeUni", "a%20b+c")).isEqualTo("a b c");
        assertThat(WafTransforms.apply("urlDecodeUni", "%3Cscript%3E")).isEqualTo("<script>");
        assertThat(WafTransforms.apply("urlDecodeUni", "%u003cscript%u003e")).isEqualTo("<script>");
        assertThat(WafTransforms.apply("urlDecodeUni", "%E5%BC%A0%E4%B8%89")).isEqualTo("张三");
        // 非法 % 保留
        assertThat(WafTransforms.apply("urlDecodeUni", "100%zz")).isEqualTo("100%zz");
    }

    @Test
    void htmlEntityAndJsAndCssDecode() {
        assertThat(WafTransforms.apply("htmlEntityDecode", "&lt;script&gt;alert(1)&lt;/script&gt;"))
                .isEqualTo("<script>alert(1)</script>");
        assertThat(WafTransforms.apply("htmlEntityDecode", "&#x3c;b&#x3e;")).isEqualTo("<b>");
        assertThat(WafTransforms.apply("jsDecode", "\\x3cscript\\u003e")).isEqualTo("<script>");
        assertThat(WafTransforms.apply("cssDecode", "\\3c script\\3e ")).isEqualTo("<script>");
    }

    @Test
    void miscTransforms() {
        assertThat(WafTransforms.apply("removeNulls", "a\u0000b")).isEqualTo("ab");
        assertThat(WafTransforms.apply("lowercase", "ABC")).isEqualTo("abc");
        assertThat(WafTransforms.apply("uppercase", "abc")).isEqualTo("ABC");
        assertThat(WafTransforms.apply("compressWhitespace", "a   b\t\nc ")).isEqualTo("a b c");
        assertThat(WafTransforms.apply("trim", "  x ")).isEqualTo("x");
        assertThat(WafTransforms.apply("normalizePath", "/a/./b/../c//d/")).isEqualTo("/a/c/d/");
        assertThat(WafTransforms.apply("normalizePathWin", "C:\\\\a\\\\b\\\\..\\\\c")).isEqualTo("/a/c");
        assertThat(WafTransforms.apply("replaceComments", "a/*x*/b")).isEqualTo("a b");
        assertThat(WafTransforms.apply("cmdLine", "c\\\"a^t$ (x)")).isEqualTo("cat x");
        assertThat(WafTransforms.apply("hexDecode", "414243")).isEqualTo("ABC");
        assertThat(WafTransforms.apply("base64Decode", "YWJj")).isEqualTo("abc");
        assertThat(WafTransforms.apply("hexEncode", "AB")).isEqualTo("4142");
        assertThat(WafTransforms.apply("length", "hello")).isEqualTo("5");
        assertThat(WafTransforms.apply("sha1", "abc")).isEqualTo("a9993e364706816aba3e25717850c26c9cd0d89d");
    }

    @Test
    void applyAllInOrder() {
        // 先 html 实体解码再 lowercase
        assertThat(WafTransforms.applyAll(List.of("htmlEntityDecode", "lowercase"), "&lt;SCRIPT&gt;"))
                .isEqualTo("<script>");
    }
}
