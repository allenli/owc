package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;

import com.openweb.owc.servlet.ResponseImpl;

/**
 * 2026-12-26 性能优化（Tier 1）等价性：{@code ResponseImpl.setContentType} 的 charset 解析
 * （{@code indexOfIgnoreCase} 快路径 + 非 ASCII 回退）必须与旧实现
 * {@code type.toLowerCase(Locale.ROOT).indexOf("charset=")} 逐例一致。
 *
 * <p>覆盖独立审查 M1：纯 ASCII 走零分配快路径；含非 ASCII（U+017F/U+0130 等 Unicode 折叠差异）回退旧表达式。</p>
 */
class ResponseContentTypeEquivalenceTest {

    /** 旧实现（优化前）的 charset 解析；{@code null} 表示未设置（getCharacterEncoding() 回退 ISO-8859-1）。 */
    private static String legacyCharset(String type) {
        int idx = type.toLowerCase(Locale.ROOT).indexOf("charset=");
        if (idx < 0) {
            return null;
        }
        String cs = type.substring(idx + "charset=".length()).trim();
        int semi = cs.indexOf(';');
        if (semi >= 0) {
            cs = cs.substring(0, semi).trim();
        }
        return cs.isEmpty() ? null : cs;
    }

    @Test
    void setContentTypeCharsetParsingMatchesLegacyForCorpus() {
        List<String> types = List.of(
                "text/plain; charset=utf-8",
                "TEXT/HTML; CHARSET=ISO-8859-1",
                "text/plain",
                "text/plain; charset=\"utf-8\"",
                "text/plain; charset =utf-8",
                "text/plain; charset=utf-8; boundary=x",
                "a; charset=utf-8; charset=gbk",
                "application/json;charset=UTF-16",
                "text/plain; Charset=GBK;foo=bar",
                "text/plain; charset=",
                "text/plain; charset=   ",
                "text/plain; charset=ISO-8859-1 ; x=y",
                "text/plain; CHARS\u0130ET=utf-8",
                // M1 Unicode 折叠差异（旧 toLowerCase(ROOT).indexOf 的非常规结果也必须保持一致）
                "text/html; CHAR\u017fET=UTF-8",
                "t\u0130tle; charset=utf-8",
                "\u4e2d\u6587; charset=utf-8",
                "text/html; CHARSET=UTF-8; x=\u00e9",
                "");
        for (String type : types) {
            ResponseImpl r = new ResponseImpl();
            r.setContentType(type);
            String expected = legacyCharset(type);
            if (expected == null) {
                expected = "ISO-8859-1";
            }
            assertThat(r.getCharacterEncoding()).as("setContentType(%s)", type).isEqualTo(expected);
            assertThat(r.getContentType()).as("getContentType(%s)", type).isEqualTo(type);
        }
    }

    @Test
    void asciiFastPathMatchesLegacyWithoutAllocationSemantics() {
        // 快路径与旧表达式对纯 ASCII 的所有常见大小写变体一致
        for (String type : List.of("text/plain; charset=utf-8", "text/plain; ChArSeT=UTF-8", "text/plain;charset=GBK")) {
            ResponseImpl r = new ResponseImpl();
            r.setContentType(type);
            assertThat(r.getCharacterEncoding()).isEqualTo(legacyCharset(type));
        }
    }
}
