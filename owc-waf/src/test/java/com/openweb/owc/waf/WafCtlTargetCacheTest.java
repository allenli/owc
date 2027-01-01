package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * R7-R1-01 回归：ctl:ruleRemoveTargetById/ByTag 的值级过滤依赖当前规则上下文，不能经 spec 级 raw/trans
 * 缓存污染同 spec 的其它规则（byId/byTag、目标规则先/后求值、& 计数、names、regex、transform）。
 */
class WafCtlTargetCacheTest {

    private static WafEngine engine(String conf) {
        SecRuleParser.Result r = SecRuleParser.parse("probe.conf", conf, null);
        if (!r.skipped.isEmpty()) {
            throw new IllegalStateException("skipped: " + r.skipped);
        }
        WafRuleSet rs = new WafRuleSet("probe", "1", "test", "", "", "test", List.of("probe.conf"),
                r.rules, r.skipped, r.warnings, System.currentTimeMillis(), false);
        return new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000, 1024, -1L, 2);
    }

    private static WafRequestContext ctx(String query) {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("localhost"));
        return WafRequestContext.forTest("GET", "/x", query, null, h, "203.0.113.9");
    }

    private static List<Integer> ids(WafVerdict v) {
        return v.matches().stream().map(WafMatch::ruleId).toList();
    }

    @Test
    void combinedSpecTargetRemovalStillWorks() {
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:991100,phase:1,pass,ctl:ruleRemoveTargetByTag=tgt;ARGS:secret,ctl:ruleRemoveTargetById=991102;ARGS:secret"
                SecRule ARGS|ARGS_NAMES "@rx evil" "id:991101,phase:2,deny,tag:'tgt',msg:'combined-spec'"
                SecRule ARGS|ARGS_NAMES "@rx evil" "id:991102,phase:2,deny,msg:'combined-spec-id'"
                SecRule ARGS:secret "@rx evil" "id:991103,phase:2,deny,tag:'tgt',msg:'exact-spec'"
                """);
        WafVerdict v = e.evaluate(ctx("trigger=yes&secret=evil"));
        assertThat(ids(v)).isEmpty();
        assertThat(v.blocked()).isFalse();
    }

    @Test
    void byIdRemovalDoesNotLeakToUntargetedRuleWhenOtherEvaluatesFirst() {
        // 992201 无移除（应命中 secret=evil）；992202 被 byId 移除 ARGS:secret（不应命中）。
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:992200,phase:1,pass,ctl:ruleRemoveTargetById=992202;ARGS:secret"
                SecRule ARGS "@rx evil" "id:992201,phase:2,deny,msg:'other'"
                SecRule ARGS "@rx evil" "id:992202,phase:2,deny,msg:'target'"
                """);
        WafVerdict v = e.evaluate(ctx("trigger=yes&secret=evil"));
        assertThat(ids(v)).containsExactly(992201);
    }

    @Test
    void byIdRemovalDoesNotLeakFilteredCacheToUntargetedRuleWhenTargetEvaluatesFirst() {
        // 992212 被 byId 移除（不应命中）；992211 无移除（应命中）。
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:992210,phase:1,pass,ctl:ruleRemoveTargetById=992212;ARGS:secret"
                SecRule ARGS "@rx evil" "id:992212,phase:2,deny,msg:'target'"
                SecRule ARGS "@rx evil" "id:992211,phase:2,deny,msg:'other'"
                """);
        WafVerdict v = e.evaluate(ctx("trigger=yes&secret=evil"));
        assertThat(ids(v)).containsExactly(992211);
    }

    @Test
    void byTagRemovalDoesNotLeakToUntaggedRuleThatEvaluatesFirst() {
        // 992222 带 tag tgt（移除 ARGS:secret，不应命中）；992221 无 tag（应命中）。
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:992220,phase:1,pass,ctl:ruleRemoveTargetByTag=tgt;ARGS:secret"
                SecRule ARGS "@rx evil" "id:992221,phase:2,deny,msg:'untagged'"
                SecRule ARGS "@rx evil" "id:992222,phase:2,deny,tag:'tgt',msg:'tagged'"
                """);
        WafVerdict v = e.evaluate(ctx("trigger=yes&secret=evil"));
        assertThat(ids(v)).containsExactly(992221);
    }

    @Test
    void regexNamesCountAndTransformFilteringArePerRuleContext() {
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:992300,phase:1,pass,ctl:ruleRemoveTargetByTag=tgt;ARGS:/^sec/"
                SecRule ARGS "@rx evil" "id:992301,phase:2,deny,tag:'tgt',msg:'args-regex'"
                SecRule ARGS_NAMES "@rx ^secret$" "id:992302,phase:2,deny,tag:'tgt',msg:'names'"
                """);
        assertThat(ids(e.evaluate(ctx("trigger=yes&secret=evil")))).isEmpty();

        WafEngine c = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:992310,phase:1,pass,ctl:ruleRemoveTargetById=992311;ARGS:secret"
                SecRule &ARGS "@eq 1" "id:992311,phase:2,deny,msg:'count'"
                """);
        assertThat(ids(c.evaluate(ctx("trigger=yes&secret=evil")))).containsExactly(992311);

        WafEngine c2 = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:992320,phase:1,pass,ctl:ruleRemoveTargetById=992322;ARGS:secret"
                SecRule &ARGS "@eq 2" "id:992321,phase:2,deny,msg:'untargeted-count'"
                SecRule &ARGS "@eq 1" "id:992322,phase:2,deny,msg:'target-count'"
                """);
        // 992321 无移除：计数 2 命中；992322 过滤 secret 后计数 1 命中。互不污染。
        assertThat(ids(c2.evaluate(ctx("trigger=yes&secret=evil")))).containsExactly(992321, 992322);
    }

    @Test
    void transformCacheIsAlsoRuleContextScoped() {
        // 真正的 transCache 覆盖（R8-R1-01）：目标规则 spec 必须是 ARGS（而不是 ARGS:secret）——
        // 后者会被 isTargetRemoved 整条跳过、从不写 transCache，用例退化为空转。
        // 同一 ARGS spec + 相同 transform 链：目标规则先求值（过滤 secret）后，无移除规则仍应看到 secret 的变换值。
        // secret=EVIL 经 t:lowercase 才变成 evil，确保命中与否确实依赖变换后的值。
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:992400,phase:1,pass,ctl:ruleRemoveTargetById=992402;ARGS:secret"
                SecRule ARGS "@rx evil" "id:992402,phase:2,deny,t:lowercase,msg:'target'"
                SecRule ARGS "@rx evil" "id:992401,phase:2,deny,t:lowercase,msg:'other'"
                """);
        WafVerdict v = e.evaluate(ctx("trigger=yes&secret=EVIL"));
        assertThat(ids(v)).containsExactly(992401);
    }

    @Test
    void transformCacheIsAlsoRuleContextScopedWhenOtherEvaluatesFirst() {
        // 反向顺序（R8-R1-01）：无移除规则先把未过滤的变换值写入 transCache；目标规则之后求值，
        // 仍必须按自己的规则上下文过滤 secret（否则会把 EVIL 变换成 evil 后误命中 992412）。
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:992410,phase:1,pass,ctl:ruleRemoveTargetById=992412;ARGS:secret"
                SecRule ARGS "@rx evil" "id:992411,phase:2,deny,t:lowercase,msg:'other'"
                SecRule ARGS "@rx evil" "id:992412,phase:2,deny,t:lowercase,msg:'target'"
                """);
        WafVerdict v = e.evaluate(ctx("trigger=yes&secret=EVIL"));
        assertThat(ids(v)).containsExactly(992411);
    }
}
