package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code %{RULE.*}} 宏（§18.11）：规则元数据在 msg / setvar / 算子参数中展开；链式规则取链首字段；
 * severity/maturity/accuracy 与 ModSecurity 一致输出数字；未设置字段/未知字段为空。
 */
class WafRuleMacroTest {

    @TempDir
    Path tempDir;

    private static WafEngine engine(String conf) {
        SecRuleParser.Result r = SecRuleParser.parse("custom.conf", conf, null);
        assertThat(r.skipped).as("custom rules should parse: %s", r.skipped).isEmpty();
        WafRuleSet rs = new WafRuleSet("custom", "1", "test", "", "", "test", List.of("custom.conf"),
                r.rules, r.skipped, r.warnings, System.currentTimeMillis(), false);
        return new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000, 1024, -1L, 2);
    }

    private static WafRequestContext ctx(String path, String query) {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        return WafRequestContext.forTest("GET", path, query, null, h, "203.0.113.9");
    }

    private static boolean hasRule(WafVerdict v, int id) {
        return v.matches().stream().anyMatch(m -> m.ruleId() == id);
    }

    @Test
    void ruleMacrosExpandInMsgSetvarAndOperatorArgs() {
        WafEngine e = engine("""
                SecRule ARGS:q "@streq trigger" "id:990201,phase:2,deny,t:none,severity:'CRITICAL',rev:'3',ver:'OWC-TEST/1.2',maturity:'8',accuracy:'9',tag:'alpha',tag:'beta',logdata:'LD-990201',msg:'rid=%{RULE.id}|rev=%{RULE.rev}|sev=%{RULE.severity}|ver=%{RULE.ver}|mat=%{RULE.maturity}|acc=%{RULE.accuracy}|log=%{RULE.logdata}|tags=%{RULE.tags}|self=own-msg-990201',setvar:'tx.own_msg=%{RULE.msg}',setvar:'tx.rule_meta=%{RULE.id}|%{RULE.severity}|%{RULE.rev}'"
                SecRule TX:rule_meta "@streq 990201|2|3" "id:990202,phase:2,deny,t:none,msg:'setvar RULE meta ok'"
                SecRule TX:own_msg "@contains self=own-msg-990201" "id:990203,phase:2,deny,t:none,msg:'RULE.msg ok'"
                SecRule ARGS:mine "@streq %{RULE.id}" "id:990204,phase:2,deny,t:none,msg:'operator arg RULE.id'"
                SecRule ARGS:plain "@streq plain" "id:990205,phase:2,deny,t:none,msg:'plain sev=%{RULE.severity} rev=[%{RULE.rev}] bogus=[%{RULE.bogus}]'"
                """);
        WafVerdict v = e.evaluate(ctx("/x", "q=trigger&mine=990204&plain=plain"));
        assertThat(v.matched()).isTrue();
        WafMatch meta = v.matches().stream().filter(x -> x.ruleId() == 990201).findFirst().orElseThrow();
        assertThat(meta.msg()).isEqualTo("rid=990201|rev=3|sev=2|ver=OWC-TEST/1.2|mat=8|acc=9|log=LD-990201"
                + "|tags=alpha,beta|self=own-msg-990201");
        assertThat(hasRule(v, 990202)).as("setvar expanded RULE.id/severity/rev").isTrue();
        assertThat(hasRule(v, 990203)).as("RULE.msg (raw rule msg) expanded in setvar").isTrue();
        assertThat(hasRule(v, 990204)).as("operator arg %{RULE.id} = current rule id").isTrue();
        WafMatch plain = v.matches().stream().filter(x -> x.ruleId() == 990205).findFirst().orElseThrow();
        assertThat(plain.msg()).as("default severity NOTICE→5; unset/unknown fields empty")
                .isEqualTo("plain sev=5 rev=[] bogus=[]");

        // 算子参数 %{RULE.id} 取当前规则：mine=990201 不命中 990204
        WafVerdict other = e.evaluate(ctx("/x", "q=trigger&mine=990201"));
        assertThat(hasRule(other, 990204)).as("operator arg RULE.id must be 990204, not 990201").isFalse();
        assertThat(hasRule(other, 990201)).isTrue();
    }

    @Test
    void ruleMacrosInChainUseChainStarterFields() {
        WafEngine e = engine("""
                SecRule ARGS:q "@streq chain-trigger" "id:990210,phase:2,deny,t:none,severity:'WARNING',rev:'7',msg:'chain head',setvar:'tx.head_meta=%{RULE.id}|%{RULE.severity}|%{RULE.rev}',chain"
                SecRule ARGS:mode "@streq on" "t:none,setvar:'tx.child_meta=%{RULE.id}|%{RULE.severity}|%{RULE.msg}'"
                SecRule TX:head_meta "@streq 990210|4|7" "id:990211,phase:2,deny,t:none,msg:'head RULE macros ok'"
                SecRule TX:child_meta "@streq 990210|4|chain head" "id:990212,phase:2,deny,t:none,msg:'child sees chain starter'"
                """);
        WafVerdict hit = e.evaluate(ctx("/x", "q=chain-trigger&mode=on"));
        assertThat(hit.matched()).isTrue();
        assertThat(hasRule(hit, 990210)).isTrue();
        assertThat(hasRule(hit, 990211)).as("head setvar RULE.id/severity/rev").isTrue();
        assertThat(hasRule(hit, 990212)).as("chain child RULE.* = chain starter fields").isTrue();
        // 链子规则不命中 → 整条链不命中 → 后续 TX 规则也不命中
        WafVerdict miss = e.evaluate(ctx("/x", "q=chain-trigger&mode=off"));
        assertThat(miss.matched()).isFalse();
    }
}
