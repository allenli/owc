package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code ctl} 子集 + {@code initcol}（2026-12-26 第五轮）：解析（支持/拒绝原因）与运行时语义。
 *
 * <p>覆盖：ruleRemoveByTag / ruleRemoveById / ruleRemoveTargetByTag / ruleRemoveTargetById（仅后续规则生效）；
 * ruleEngine=DetectionOnly|Off|On；requestBodyProcessor=URLENCODED|JSON；forceRequestBodyVariable 接受且
 * REQUEST_BODY 可用；initcol global/ip 键模板展开、跨请求持久、setvar 集合写、%{collection.key} 宏读、
 * 引擎实例隔离；未知/非法 ctl → 显式 skipped 原因（不静默降级）。</p>
 */
class WafCtlInitColTest {

    @TempDir
    Path tempDir;

    private static WafEngine engine(String conf) {
        return engine(conf, 5);
    }

    private static WafEngine engine(String conf, int threshold) {
        SecRuleParser.Result r = SecRuleParser.parse("custom.conf", conf, null);
        assertThat(r.skipped).as("custom rules should parse: %s", r.skipped).isEmpty();
        WafRuleSet rs = new WafRuleSet("custom", "1", "test", "", "", "test", List.of("custom.conf"),
                r.rules, r.skipped, r.warnings, System.currentTimeMillis(), false);
        return new WafEngine(rs, WafExclusions.empty(), 1, threshold, 3000, 1024, -1L, 2);
    }

    private static WafRequestContext ctx(String method, String path, String query, String body,
                                         String... headerPairs) {
        Map<String, List<String>> h = new LinkedHashMap<>();
        for (int i = 0; i + 1 < headerPairs.length; i += 2) {
            h.put(headerPairs[i], List.of(headerPairs[i + 1]));
        }
        if (body != null && h.keySet().stream().noneMatch(k -> k.equalsIgnoreCase("Content-Type"))) {
            h.put("Content-Type", List.of("application/x-www-form-urlencoded"));
        }
        return WafRequestContext.forTest(method, path, query, body, h, "203.0.113.9");
    }

    private static List<Integer> matchIds(WafVerdict v) {
        return v.matches().stream().map(WafMatch::ruleId).toList();
    }

    // ------------------------------------------------------------------ 解析

    @Test
    void supportedCtlAndInitColActionsParseIntoRuleModel() {
        SecRuleParser.Result r = SecRuleParser.parse("custom.conf", """
                SecRule ARGS "@rx x" "id:990100,phase:1,pass,ctl:ruleRemoveTargetByTag=t1;ARGS:a,ctl:ruleRemoveTargetById=990101;ARGS:b,ctl:ruleRemoveByTag=t2,ctl:ruleRemoveById=990102,ctl:ruleEngine=DetectionOnly,ctl:forceRequestBodyVariable=On"
                SecRule ARGS "@rx x" "id:990101,phase:1,pass,ctl:requestBodyProcessor=URLENCODED"
                SecRule ARGS "@rx x" "id:990102,phase:1,pass,initcol:global=global,initcol:ip=%{remote_addr}_%{MATCHED_VAR}"
                """, null);
        assertThat(r.skipped).as("all supported ctl/initcol forms parse: %s", r.skipped).isEmpty();
        assertThat(r.rules).hasSize(3);
        WafRule first = r.rules.get(0);
        assertThat(first.ctls).extracting(c -> c.action)
                .containsExactly("ruleremovetargetbytag", "ruleremovetargetbyid", "ruleremovebytag",
                        "ruleremovebyid", "ruleengine", "forcerequestbodyvariable");
        assertThat(first.ctls.get(0).arg).isEqualTo("t1");
        assertThat(first.ctls.get(0).target).isEqualTo("ARGS:a");
        assertThat(first.ctls.get(1).arg).isEqualTo("990101");
        assertThat(first.ctls.get(1).target).isEqualTo("ARGS:b");
        assertThat(first.ctls.get(4).arg).isEqualTo("detectiononly");
        WafRule second = r.rules.get(1);
        assertThat(second.ctls.get(0).action).isEqualTo("requestbodyprocessor");
        assertThat(second.ctls.get(0).arg).isEqualTo("URLENCODED");
        WafRule third = r.rules.get(2);
        assertThat(third.initCols).extracting(ic -> ic.collection).containsExactly("global", "ip");
        assertThat(third.initCols.get(1).keyTemplate).isEqualTo("%{remote_addr}_%{MATCHED_VAR}");
    }

    @Test
    void unsupportedCtlAndInitColValuesAreSkippedWithExplicitReason() {
        SecRuleParser.Result r = SecRuleParser.parse("custom.conf", """
                SecRule ARGS "@rx x" "id:990110,phase:1,pass,ctl:requestBodyProcessor=MULTIPART"
                SecRule ARGS "@rx x" "id:990111,phase:1,pass,ctl:ruleEngine=Maybe"
                SecRule ARGS "@rx x" "id:990112,phase:1,pass,ctl:ruleRemoveTargetByTag=t"
                SecRule ARGS "@rx x" "id:990113,phase:1,pass,ctl:ruleRemoveById=abc"
                SecRule ARGS "@rx x" "id:990114,phase:1,pass,initcol:bad-coll=key"
                SecRule ARGS "@rx x" "id:990115,phase:1,pass,initcol:global"
                """, null);
        assertThat(r.rules).isEmpty();
        assertThat(r.skipped).hasSize(6);
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990110") && s.reason().contains("requestBodyProcessor"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990111") && s.reason().contains("ruleEngine"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990112") && s.reason().contains("ruleRemoveTargetByTag"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990113") && s.reason().contains("ruleRemoveById"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990114") && s.reason().contains("initcol"));
        assertThat(r.skipped).anyMatch(s -> s.id().equals("990115") && s.reason().contains("initcol"));
    }

    // ------------------------------------------------------------------ ctl: 规则/target 移除

    @Test
    void ruleRemoveByTagAndByIdSkipSubsequentRulesOnly() {
        WafEngine e = engine("""
                SecRule ARGS:arm "@rx ^1$" "id:990120,phase:1,pass,ctl:ruleRemoveByTag=dropme,ctl:ruleRemoveById=990123"
                SecRule ARGS:trigger "@rx ^yes$" "id:990121,phase:2,deny,tag:'dropme',msg:'tag-dropped'"
                SecRule ARGS:trigger "@rx ^yes$" "id:990122,phase:2,deny,msg:'kept'"
                SecRule ARGS:trigger "@rx ^yes$" "id:990123,phase:2,deny,msg:'id-dropped'"
                """);
        WafVerdict hit = e.evaluate(ctx("GET", "/x", "arm=1&trigger=yes", null));
        assertThat(matchIds(hit)).containsExactly(990122);
        assertThat(hit.blocked()).isTrue();
        // 未触发 ctl（arm 缺失）：990121/990122/990123 全部匹配
        WafVerdict noCtl = e.evaluate(ctx("GET", "/x", "trigger=yes", null));
        assertThat(matchIds(noCtl)).containsExactlyInAnyOrder(990121, 990122, 990123);
        // trigger 缺失：规则条件 ARGS:trigger 不存在 → 不命中
        WafVerdict absent = e.evaluate(ctx("GET", "/x", "arm=1", null));
        assertThat(absent.matched()).isFalse();
    }

    @Test
    void ruleRemoveTargetByTagRemovesOnlyThatTargetForTaggedRules() {
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:990130,phase:1,pass,ctl:ruleRemoveTargetByTag=tgt;ARGS:secret"
                SecRule ARGS:secret "@rx evil" "id:990131,phase:2,deny,tag:'tgt',msg:'secret-hit'"
                SecRule ARGS:other "@rx evil" "id:990132,phase:2,deny,tag:'tgt',msg:'other-hit'"
                """);
        // 无 ctl：secret=evil 命中 990131
        WafVerdict plain = e.evaluate(ctx("GET", "/x", "secret=evil", null));
        assertThat(matchIds(plain)).containsExactly(990131);
        // ctl 生效：secret 目标被移除，仅 other 命中 990132
        WafVerdict removed = e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil&other=evil", null));
        assertThat(matchIds(removed)).containsExactly(990132);
        // 只含被移除目标 → 不匹配
        WafVerdict onlySecret = e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil", null));
        assertThat(onlySecret.matched()).isFalse();
        assertThat(onlySecret.blocked()).isFalse();
    }

    @Test
    void ruleRemoveTargetByIdRemovesOnlyThatTargetForThatRule() {
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:990140,phase:1,pass,ctl:ruleRemoveTargetById=990141;ARGS:secret"
                SecRule ARGS:secret "@rx evil" "id:990141,phase:2,deny,msg:'secret-hit'"
                SecRule ARGS:secret "@rx evil" "id:990142,phase:2,deny,msg:'other-rule-same-target'"
                """);
        WafVerdict plain = e.evaluate(ctx("GET", "/x", "secret=evil", null));
        assertThat(matchIds(plain)).containsExactlyInAnyOrder(990141, 990142);
        WafVerdict removed = e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil", null));
        assertThat(matchIds(removed)).containsExactly(990142);
    }

    @Test
    void ruleRemoveTargetAppliesToArgumentTargetsOnCombinedArgsCollection() {
        // 2026-12-26 R6 审查 F-M1（Major）：规则目标写 ARGS / ARGS|ARGS_NAMES 时，按参数 target（ARGS:secret）
        // 必须从集合值里过滤（旧实现仅整 selector 字符串相等 → 静默无效）。
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:990160,phase:1,pass,ctl:ruleRemoveTargetByTag=tgt;ARGS:secret"
                SecRule ARGS|ARGS_NAMES "@rx evil" "id:990161,phase:2,deny,tag:'tgt',msg:'combined-hit'"
                """);
        // 无 ctl：secret=evil 命中
        assertThat(matchIds(e.evaluate(ctx("GET", "/x", "secret=evil", null)))).containsExactly(990161);
        // ctl 生效：secret 被过滤；仅有 secret=evil 时不再命中
        WafVerdict onlySecret = e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil", null));
        assertThat(onlySecret.matched()).isFalse();
        assertThat(onlySecret.blocked()).isFalse();
        // other=evil 不受影响
        WafVerdict other = e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil&other=evil", null));
        assertThat(matchIds(other)).containsExactly(990161);
    }

    @Test
    void ruleRemoveTargetByTagAppliesRegexSelectorAndNamesCollection() {
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:990170,phase:1,pass,ctl:ruleRemoveTargetByTag=tgt;ARGS:/^sec/"
                SecRule ARGS "@rx evil" "id:990171,phase:2,deny,tag:'tgt',msg:'args-regex'"
                SecRule ARGS_NAMES "@rx ^secret$" "id:990172,phase:2,deny,tag:'tgt',msg:'names'"
                """);
        // /^sec/ 匹配 secret → ARGS 值被过滤；ARGS_NAMES 同样过滤名字 secret
        WafVerdict v = e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil", null));
        assertThat(matchIds(v)).isEmpty();
        // other 仍命中
        assertThat(matchIds(e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil&other=evil", null))))
                .containsExactly(990171);
    }

    @Test
    void ruleRemoveTargetAppliesToCountSpecs() {
        // &ARGS 计数也应用按参数过滤：trigger=yes&secret=evil 原始 2 个参数；secret 被移除后计数 1 → 命中 @eq 1。
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:990180,phase:1,pass,ctl:ruleRemoveTargetById=990181;ARGS:secret"
                SecRule &ARGS "@eq 1" "id:990181,phase:2,deny,msg:'count-after-removal'"
                """);
        assertThat(matchIds(e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil", null))))
                .containsExactly(990181);
        // 无 ctl 时计数为 2 → 不命中
        assertThat(matchIds(e.evaluate(ctx("GET", "/x", "trigger=yes&secret=evil&other=x", null))))
                .doesNotContain(990181);
    }

    // ------------------------------------------------------------------ ctl: ruleEngine

    @Test
    void ruleEngineDetectionOnlyDisablesBlockButStillRecordsMatches() {
        WafEngine e = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:990150,phase:1,pass,ctl:ruleEngine=DetectionOnly"
                SecRule ARGS:attack "@rx evil" "id:990151,phase:2,deny,msg:'attack'"
                """);
        WafVerdict v = e.evaluate(ctx("GET", "/x", "trigger=yes&attack=evil", null));
        assertThat(matchIds(v)).containsExactly(990151);
        assertThat(v.blocked()).as("DetectionOnly：记录但不阻断").isFalse();
        assertThat(v.directDeny()).isFalse();
        // 无 ctl 时照常 deny
        assertThat(e.evaluate(ctx("GET", "/x", "attack=evil", null)).blocked()).isTrue();
    }

    @Test
    void ruleEngineOffStopsSubsequentRulesAndOnCanReEnable() {
        WafEngine off = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:990160,phase:1,pass,ctl:ruleEngine=Off"
                SecRule ARGS:attack "@rx evil" "id:990161,phase:2,deny,msg:'attack'"
                """);
        WafVerdict v = off.evaluate(ctx("GET", "/x", "trigger=yes&attack=evil", null));
        assertThat(v.matched()).as("ruleEngine=Off 后不再求值后续规则").isFalse();
        assertThat(v.blocked()).isFalse();
        assertThat(off.evaluate(ctx("GET", "/x", "attack=evil", null)).blocked()).isTrue();

        WafEngine on = engine("""
                SecRule ARGS:trigger "@rx ^yes$" "id:990162,phase:1,pass,ctl:ruleEngine=DetectionOnly"
                SecRule ARGS:trigger "@rx ^yes$" "id:990163,phase:1,pass,ctl:ruleEngine=On"
                SecRule ARGS:attack "@rx evil" "id:990164,phase:2,deny,msg:'attack'"
                """);
        WafVerdict resumed = on.evaluate(ctx("GET", "/x", "trigger=yes&attack=evil", null));
        assertThat(matchIds(resumed)).containsExactly(990164);
        assertThat(resumed.blocked()).isTrue();
    }

    // ------------------------------------------------------------------ ctl: requestBodyProcessor

    @Test
    void ctlRequestBodyProcessorUrlencodedAndJsonReparseBodyForArgs() {
        String urlencoded = """
                SecRule REQBODY_PROCESSOR "!@rx (?:URLENCODED|MULTIPART|XML|JSON)" "id:990170,phase:1,pass,ctl:requestBodyProcessor=URLENCODED"
                SecRule ARGS:secret "@rx evil" "id:990171,phase:2,deny,msg:'urlencoded-arg'"
                """;
        WafEngine eu = engine(urlencoded);
        WafVerdict vu = eu.evaluate(ctx("POST", "/x", null, "secret=evil",
                "Content-Type", "text/plain"));
        assertThat(matchIds(vu)).as("text/plain body 经 ctl 改为 URLENCODED → ARGS:secret 可见").containsExactly(990171);
        assertThat(vu.blocked()).isTrue();
        // 不带 ctl 的基线：text/plain 不解析为 ARGS → 不匹配
        WafEngine baseline = engine("""
                SecRule ARGS:secret "@rx evil" "id:990172,phase:2,deny,msg:'baseline'"
                """);
        assertThat(baseline.evaluate(ctx("POST", "/x", null, "secret=evil", "Content-Type", "text/plain")).matched())
                .isFalse();

        String json = """
                SecRule REQBODY_PROCESSOR "!@rx (?:URLENCODED|MULTIPART|XML|JSON)" "id:990173,phase:1,pass,ctl:requestBodyProcessor=JSON"
                SecRule ARGS:secret "@rx evil" "id:990174,phase:2,deny,msg:'json-arg'"
                """;
        WafEngine ej = engine(json);
        WafVerdict vj = ej.evaluate(ctx("POST", "/x", null, "{\"secret\":\"evil\"}",
                "Content-Type", "application/x-custom-json"));
        assertThat(matchIds(vj)).as("application/x-custom-json 经 ctl 改为 JSON → ARGS:secret 可见").containsExactly(990174);
        // REQBODY_PROCESSOR 宏/变量反映改写值
        WafEngine processed = engine("""
                SecRule REQBODY_PROCESSOR "!@rx (?:URLENCODED|MULTIPART|XML|JSON)" "id:990175,phase:1,pass,ctl:requestBodyProcessor=JSON"
                SecRule REQBODY_PROCESSOR "@rx ^JSON$" "id:990176,phase:2,deny,msg:'json-processor'"
                """);
        WafVerdict vp = processed.evaluate(ctx("POST", "/x", null, "{\"a\":1}", "Content-Type", "text/plain"));
        assertThat(matchIds(vp)).containsExactly(990176);
    }

    @Test
    void forceRequestBodyVariableIsAcceptedAndRequestBodyIsInspectable() {
        WafEngine e = engine("""
                SecRule REQUEST_HEADERS:X-Probe "@rx ^1$" "id:990180,phase:1,pass,ctl:forceRequestBodyVariable=On"
                SecRule REQUEST_BODY "@rx evil" "id:990181,phase:2,deny,msg:'raw-body'"
                """);
        WafVerdict v = e.evaluate(ctx("POST", "/x", null, "raw evil body", "Content-Type", "application/octet-stream",
                "X-Probe", "1"));
        assertThat(matchIds(v)).containsExactly(990181);
    }

    // ------------------------------------------------------------------ initcol

    @Test
    void initcolGlobalPersistsAcrossRequestsWritesAndMacroReads() {
        WafEngine e = engine("""
                SecRule ARGS:key "@rx ^k$" "id:990200,phase:1,pass,initcol:global=global,setvar:'global.hits=+1'"
                SecRule ARGS:key "@rx ^show$" "id:990201,phase:1,pass,initcol:global=global,setvar:'tx.seen=%{global.hits}'"
                SecRule TX:seen "@eq 2" "id:990202,phase:2,deny,msg:'seen-2'"
                """);
        assertThat(e.evaluate(ctx("GET", "/x", "key=k", null)).matched()).isFalse();
        assertThat(e.evaluate(ctx("GET", "/x", "key=show", null)).matched()).isFalse(); // seen=1
        assertThat(e.evaluate(ctx("GET", "/x", "key=k", null)).matched()).isFalse();    // hits=2
        WafVerdict fourth = e.evaluate(ctx("GET", "/x", "key=show", null));            // seen=2 → deny
        assertThat(matchIds(fourth)).containsExactly(990202);
        assertThat(fourth.blocked()).isTrue();

        // 引擎实例隔离（reload 重建 → 集合清空）
        WafEngine fresh = engine("""
                SecRule ARGS:key "@rx ^show$" "id:990203,phase:1,pass,initcol:global=global,setvar:'tx.seen=%{global.hits}'"
                SecRule TX:seen "@eq 2" "id:990204,phase:2,deny,msg:'should-not-happen'"
                """);
        assertThat(fresh.evaluate(ctx("GET", "/x", "key=show", null)).matched()).isFalse();
    }

    @Test
    void initcolIpKeyTemplateUsesRemoteAddrAndMatchedVar() {
        WafEngine e = engine("""
                SecRule ARGS:key "@rx ^k$" "id:990210,phase:1,pass,initcol:ip=%{remote_addr}_%{MATCHED_VAR},setvar:'ip.cnt=+1'"
                SecRule ARGS:show "@rx ^1$" "id:990211,phase:1,pass,initcol:ip=%{remote_addr}_%{MATCHED_VAR},setvar:'tx.seen=%{ip.cnt}'"
                SecRule TX:seen "@eq 2" "id:990212,phase:2,deny,msg:'ip-2'"
                """);
        // 注意 990211 的 MATCHED_VAR = ARGS:show 的 "1" → key = 203.0.113.9_1；与 990210 的 key = 203.0.113.9_k 不是同一集合键。
        // 改为用固定键的读取规则验证 key 模板：
        WafEngine e2 = engine("""
                SecRule ARGS:key "@rx ^k$" "id:990220,phase:1,pass,initcol:ip=%{remote_addr}_%{MATCHED_VAR},setvar:'ip.cnt=+1'"
                SecRule ARGS:key "@rx ^show$" "id:990221,phase:1,pass,initcol:ip=%{remote_addr}_k,setvar:'tx.seen=%{ip.cnt}'"
                SecRule TX:seen "@eq 2" "id:990222,phase:2,deny,msg:'ip-2'"
                """);
        assertThat(e2.evaluate(ctx("GET", "/x", "key=k", null)).matched()).isFalse();
        assertThat(e2.evaluate(ctx("GET", "/x", "key=show", null)).matched()).isFalse(); // cnt=1
        assertThat(e2.evaluate(ctx("GET", "/x", "key=k", null)).matched()).isFalse();    // cnt=2
        WafVerdict hit = e2.evaluate(ctx("GET", "/x", "key=show", null));               // seen=2
        assertThat(matchIds(hit)).containsExactly(990222);
    }
}
