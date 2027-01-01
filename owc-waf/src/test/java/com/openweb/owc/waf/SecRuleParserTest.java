package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class SecRuleParserTest {

    @Test
    void parsesBasicRuleAndActions() {
        String conf = """
                SecRule ARGS "@rx (?:union\\s+select)" "id:990001,phase:2,block,t:none,t:lowercase,msg:'SQLi test',tag:'x',severity:'CRITICAL',setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}'"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.rules).hasSize(1);
        WafRule rule = r.rules.get(0);
        assertThat(rule.id).isEqualTo(990001);
        assertThat(rule.phase).isEqualTo(2);
        assertThat(rule.blockMark).isTrue();
        assertThat(rule.deny).isFalse();
        assertThat(rule.variables).containsExactly("ARGS");
        assertThat(rule.operator).isEqualTo("rx");
        assertThat(rule.operatorArg).contains("union");
        assertThat(rule.transforms).containsExactly("lowercase");
        assertThat(rule.msg).isEqualTo("SQLi test");
        assertThat(rule.severity).isEqualTo("CRITICAL");
        assertThat(rule.setVars).hasSize(1);
        assertThat(rule.setVars.get(0).name).isEqualTo("tx.inbound_anomaly_score_pl1");
        assertThat(rule.setVars.get(0).op).isEqualTo("+");
    }

    @Test
    void chainRulesAreGroupedIntoHeadRule() {
        String conf = """
                SecRule ARGS "@rx a" "id:990010,phase:1,pass,block,chain"
                SecRule ARGS_NAMES "@rx b" "t:none,chain"
                SecRule REQUEST_METHOD "@streq POST" "t:none"
                SecRule ARGS "@rx c" "id:990011,phase:1,pass,deny"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.skipped).isEmpty();
        assertThat(r.rules).extracting(x -> x.id).containsExactly(990010, 990011);
        WafRule head = r.rules.get(0);
        assertThat(head.chain).isTrue();
        assertThat(head.chainRules).hasSize(2);
        assertThat(head.chainRules.get(0).operator).isEqualTo("rx");
        assertThat(head.chainRules.get(0).variables).containsExactly("ARGS_NAMES");
        assertThat(head.chainRules.get(1).operator).isEqualTo("streq");
        assertThat(head.chainRules.get(1).operatorArg).isEqualTo("POST");
        // 子规则继承链首 phase；子规则不单独进入规则集
        assertThat(head.chainRules).allMatch(c -> c.phase == 1);
        assertThat(r.ruleCount).isEqualTo(4);
        assertThat(r.rules.get(1).chainRules).isEmpty();
    }

    @Test
    void unsupportedChainChildSkipsWholeChainWithReason() {
        String conf = """
                SecRule ARGS "@rx a" "id:990012,phase:2,block,chain"
                SecRule ARGS "@detectSQLi" "chain"
                SecRule ARGS "@rx c" "setvar:'tx.x=1'"
                SecRule ARGS "@rx ok" "id:990013,phase:1,deny"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.rules).extracting(x -> x.id).containsExactly(990013);
        // 整条链只记一条 skipped（不是把子规则当独立规则 / 重复报错）
        assertThat(r.skipped).hasSize(1);
        assertThat(r.skipped.get(0).id()).isEqualTo("990012");
        assertThat(r.skipped.get(0).reason()).contains("chain 子规则").contains("@detectSQLi");
    }

    @Test
    void unsupportedChainVariableSkipsWholeChainWithReason() {
        String conf = """
                SecRule ARGS "@rx a" "id:990014,phase:1,pass,chain"
                SecRule REQBODY_ERROR "@streq 1" "setvar:'tx.a=1'"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, name -> List.of("x"));
        assertThat(r.rules).isEmpty();
        assertThat(r.skipped).hasSize(1);
        assertThat(r.skipped.get(0).id()).isEqualTo("990014");
        assertThat(r.skipped.get(0).reason()).contains("chain 使用不支持的变量: REQBODY_ERROR");
    }

    @Test
    void incompleteChainAtEndOfFileIsSkipped() {
        String conf = """
                SecRule ARGS "@rx a" "id:990010,phase:1,pass,chain"
                SecRule ARGS_NAMES "@rx b" "chain"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.rules).isEmpty();
        assertThat(r.skipped).hasSize(1);
        assertThat(r.skipped.get(0).id()).isEqualTo("990010");
        assertThat(r.skipped.get(0).reason()).contains("chain").contains("不完整");
    }

    @Test
    void unsupportedOperatorsAndActionsAreSkippedWithReason() {
        String conf = """
                SecRule ARGS "@detectSQLi" "id:990020,phase:2,block"
                SecRule ARGS "@detectXSS" "id:990021,phase:2,block"
                SecRule ARGS "@rx x" "id:990022,phase:2,ctl:unknownCtl=1"
                SecRule ARGS "@rx x" "id:990023,phase:2,block,t:unknownTransform"
                SecRule ARGS "@rx x" "id:990024,phase:2,block,unknownAction"
                SecRule ARGS "@rx x" "id:990025,phase:5,block"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.rules).isEmpty();
        assertThat(r.skipped).hasSize(6);
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990020") && s.reason().contains("@detectSQLi"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990021") && s.reason().contains("@detectXSS"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990022") && s.reason().contains("ctl"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990023") && s.reason().contains("unknownTransform"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990024") && s.reason().contains("unknownAction"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990025") && s.reason().contains("phase 5"));
    }

    @Test
    void variableNegationBecomesExcludeVariables() {
        String conf = """
                SecRule REQUEST_HEADERS|!REQUEST_HEADERS:Cookie|!REQUEST_HEADERS:Referer "@rx evil" "id:990030,phase:1,block"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.rules).hasSize(1);
        assertThat(r.rules.get(0).variables).containsExactly("REQUEST_HEADERS");
        assertThat(r.rules.get(0).excludeVariables).containsExactly("REQUEST_HEADERS:Cookie", "REQUEST_HEADERS:Referer");
    }

    @Test
    void regexSelectorWithPipeIsNotSplit() {
        String conf = """
                SecRule ARGS:/^(?:redirect|next|goto)$/ "@rx ^//" "id:990040,phase:2,block"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.rules).hasSize(1);
        assertThat(r.rules.get(0).variables).containsExactly("ARGS:/^(?:redirect|next|goto)$/");
    }

    @Test
    void markersAreUnquotedAndManualMarkersSupported() {
        String conf = """
                SecRule ARGS "@rx x" "id:990050,phase:1,pass,nolog,skipAfter:END-X"
                SecMarker "END-X"
                SecRule ARGS "@rx y" "id:990051,phase:1,deny"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.rules).hasSize(3);
        assertThat(r.rules.get(1).isMarker()).isTrue();
        assertThat(r.rules.get(1).marker).isEqualTo("END-X");
    }

    @Test
    void setVarVariants() {
        WafRule r = new WafRule();
        String reason = SecRuleParser.parseActions(
                "setvar:'tx.a=1',setvar:'tx.b=+%{tx.a}',setvar:'tx.c=-2',setvar:'!tx.d'", r, false);
        assertThat(reason).isNull();
        assertThat(r.setVars).hasSize(4);
        assertThat(r.setVars.get(0).op).isEqualTo("=");
        assertThat(r.setVars.get(1).op).isEqualTo("+");
        assertThat(r.setVars.get(2).op).isEqualTo("-");
        assertThat(r.setVars.get(3).delete).isTrue();
    }

    @Test
    void pmFromFileResolvesDataAndMissingFileSkips() {
        String conf = """
                SecRule ARGS "@pmFromFile words.data" "id:990060,phase:2,block"
                SecRule ARGS "@pmFromFile missing.data" "id:990061,phase:2,block"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf,
                name -> "words.data".equals(name) ? List.of("evil", "bad") : null);
        assertThat(r.rules).hasSize(1);
        assertThat(r.rules.get(0).phrases).containsExactly("evil", "bad");
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990061") && s.reason().contains("缺失"));
    }

    @Test
    void splitVariablesKeepsXmlXPathSelectorsAndRegexSelectorsIntact() {
        // §18.10：XML:/* 与 XML://@* 是 XPath selector（以 / 开头），不能被当成 /regex/ 而吞掉后面的 |；
        // 真正的 /regex/ selector（如 TX:/paramcounter_.*/）仍保持既有解析。
        assertThat(SecRuleParser.splitVariables("ARGS|XML:/*|XML://@*|TX:/paramcounter_.*/|REQUEST_URI"))
                .containsExactly("ARGS", "XML:/*", "XML://@*", "TX:/paramcounter_.*/", "REQUEST_URI");
        assertThat(SecRuleParser.splitVariables("XML:/*|XML://@*"))
                .containsExactly("XML:/*", "XML://@*");
        assertThat(SecRuleParser.splitVariables("ARGS:/^(a|b)$/|ARGS:x"))
                .containsExactly("ARGS:/^(a|b)$/", "ARGS:x");
        assertThat(SecRuleParser.splitVariables("TX:/^header_name_920450_/"))
                .containsExactly("TX:/^header_name_920450_/");
        assertThat(SecRuleParser.splitVariables("!XML:/*|ARGS"))
                .containsExactly("!XML:/*", "ARGS");

        // 解析含 XML 目标的规则：变量列表完整（非合并成一个非法 XPath）
        String conf = """
                SecRule REQUEST_COOKIES|ARGS|XML:/*|XML://@* "@rx attack" "id:990071,phase:2,block,msg:'xml target'"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.skipped).isEmpty();
        assertThat(r.rules).hasSize(1);
        assertThat(r.rules.get(0).variables)
                .containsExactly("REQUEST_COOKIES", "ARGS", "XML:/*", "XML://@*");
    }

    @Test
    void ruleMetadataAndXmlnsActionsAreParsed() {
        // §18.11：rev/maturity/accuracy 元数据（%{RULE.*} 用）与 xmlns:prefix=uri（XPath 命名空间绑定）
        String conf = """
                SecRule XML:/xq:root/xq:item/text() "@rx attack" "id:990080,phase:2,block,rev:'3',maturity:'8',accuracy:'9',ver:'OWC-TEST/1.2',severity:'CRITICAL',xmlns:xq=http://www.example.com/ns,msg:'ns rule'"
                SecRule ARGS "@rx x" "id:990081,phase:2,block,xmlns:bad"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.skipped).hasSize(1);
        assertThat(r.rules).hasSize(1);
        WafRule rule = r.rules.get(0);
        assertThat(rule.rev).isEqualTo("3");
        assertThat(rule.maturity).isEqualTo("8");
        assertThat(rule.accuracy).isEqualTo("9");
        assertThat(rule.ver).isEqualTo("OWC-TEST/1.2");
        assertThat(rule.severity).isEqualTo("CRITICAL");
        assertThat(rule.namespaces).containsExactly(Map.entry("xq", "http://www.example.com/ns"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990081") && s.reason().contains("xmlns"));
    }

    @Test
    void splitVariablesSupportsEscapedXPathUnionWhileUnescapedPipeRemainsSeparator() {
        // §18.11：\| 转义 → 单个 selector（XPath union）；未转义 | 仍是变量分隔符（CRS 的 XML:/*|XML://@*）
        assertThat(SecRuleParser.splitVariables("XML://item\\|//other"))
                .containsExactly("XML://item|//other");
        assertThat(SecRuleParser.splitVariables("XML://item\\|//other|ARGS"))
                .containsExactly("XML://item|//other", "ARGS");
        assertThat(SecRuleParser.splitVariables("XML:/*|XML://@*"))
                .containsExactly("XML:/*", "XML://@*");
        // 解析含 union 的规则：单个 XML 目标，selector 已还原为 |
        String conf = """
                SecRule XML://item\\|//other "@rx attack" "id:990082,phase:2,block,msg:'union'"
                """;
        SecRuleParser.Result r = SecRuleParser.parse("t.conf", conf, null);
        assertThat(r.skipped).isEmpty();
        assertThat(r.rules).hasSize(1);
        assertThat(r.rules.get(0).variables).containsExactly("XML://item|//other");
    }
}
