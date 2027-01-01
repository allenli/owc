package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 正则安全审查（ReDoS 静态启发式）：拦截经典嵌套量词/超大上界/极长模式；不误杀 CRS 4.25.2 合法模式
 * （由 WafPerformanceTest 断言 491 条 included / 0 条 regex-safety skipped）。
 */
class WafRegexSafetyTest {

    @Test
    void classicExponentialNestedQuantifiersAreRejected() {
        assertThat(WafRegexSafety.check("(a+)+$")).isNotNull();
        assertThat(WafRegexSafety.check("(a*)*")).isNotNull();
        assertThat(WafRegexSafety.check("(?:x+)+")).isNotNull();
        assertThat(WafRegexSafety.check("(\\w+)+")).isNotNull();
        assertThat(WafRegexSafety.check("((a+))+")).isNotNull();
        assertThat(WafRegexSafety.check("(?:a+){2,}")).isNotNull();
        assertThat(WafRegexSafety.check("(.*)*")).isNotNull();
        assertThat(WafRegexSafety.check("^([a-z]+)+$")).isNotNull();
    }

    @Test
    void excessiveBoundsAndExtremelyLongPatternsAreRejected() {
        assertThat(WafRegexSafety.check("a{1,100000}")).isNotNull();
        assertThat(WafRegexSafety.check("x{2000}")).isNotNull();
        assertThat(WafRegexSafety.check("a".repeat(33000))).isNotNull();
    }

    @Test
    void legitimateCrsStylePatternsPass() {
        String[] safe = {
                "^\\d{1,3}(?:\\.\\d{1,3}){3}$",
                "(?:ab){1,3}",
                "^/foo/(bar|baz)$",
                ".*",
                "a{1,500}",
                "(?i)select\\s+.*from",
                "(?:[^:=]+:[^;]+;)*?[^:=]+:url\\(javascript",
                "(?i)\\b(?:assert(?:_options)?|c(?:hr|reate_function)|e(?:val|x(?:ec|p)))(?:/\\*[^\\*]*\\*+(?:[^\\*/][^\\*]*\\*+)*/|[\\s\\x0b\"])*",
                "(?:[^\\*/][^\\*]*\\*+)*",
                "[\\\\.0-:A-Z_a-z]+[\\s\\x0b]*\\([\\s\\x0b]*\\)[\\s\\x0b]*\\{[^\\}]+[&\\|][^\\}]+\\}",
                "(?i)(?:select|union|insert|update|delete)\\s+"
        };
        for (String p : safe) {
            assertThat(WafRegexSafety.check(p)).as("pattern: " + p).isNull();
        }
    }

    @Test
    void parserSkipsUnsafeRegexWithReasonAndKeepsOtherRules() {
        String conf = """
                SecRule ARGS "@rx (a+)+$" "id:990901,phase:2,block,msg:'evil regex'"
                SecRule ARGS "@rx hello" "id:990902,phase:2,block,msg:'ok regex'"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.rules).extracting(x -> x.id).containsExactly(990902);
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990901")
                && s.reason().contains("正则安全审查未通过"));
    }
}
