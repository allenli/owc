package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code chain} 链式规则：parser 组链（见 SecRuleParserTest）+ 引擎按序匹配语义：
 * 全部链节命中才算命中；capture/TX 对后续链节可见；命中后按序应用 setvar；失败回滚 TX（不留半截状态）；
 * MATCHED_VARS/MATCHED_VAR 暴露上一节命中值；算子参数宏 %{ARGS.x}/%{request_headers.host}；
 * 以及内置 CRS chain 规则（920170/920190/920450/943120/944110/954130）在 PL1 实际生效。
 */
class WafChainRulesTest {

    @TempDir
    Path tempDir;

    private static WafEngine engine(String conf, int threshold) {
        SecRuleParser.Result r = SecRuleParser.parse("custom.conf", conf, null);
        assertThat(r.skipped).as("custom rules should parse: %s", r.skipped).isEmpty();
        WafRuleSet rs = new WafRuleSet("custom", "1", "test", "", "", "test", List.of("custom.conf"),
                r.rules, r.skipped, r.warnings, System.currentTimeMillis(), false);
        return new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000, 1024, -1L, 2);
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

    private static boolean hasRule(WafVerdict v, int id) {
        return v.matches().stream().anyMatch(m -> m.ruleId() == id);
    }

    /** 表单 body：args 个参数（名固定 4 字符 f000…；值 valueLen 个 x）→ ARGS_COMBINED_SIZE = args*(4+valueLen)。 */
    private static String formBody(int args, int valueLen) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args; i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(String.format("f%03d=", i)).append("x".repeat(valueLen));
        }
        return sb.toString();
    }

    // ================================================================== 引擎语义（自定义规则）

    @Test
    void chainMatchesOnlyWhenHeadAndAllChildrenMatch() {
        WafEngine e = engine("""
                SecRule ARGS:q "@rx attack" "id:990101,phase:2,block,t:none,msg:'chain hit',chain"
                SecRule ARGS:mode "@streq on" "t:none,setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}'"
                """, 5);
        WafVerdict both = e.evaluate(ctx("GET", "/x", "q=attack&mode=on", null));
        assertThat(both.matched()).isTrue();
        assertThat(both.score()).isEqualTo(5);
        assertThat(both.blocked()).isTrue();
        assertThat(hasRule(both, 990101)).isTrue();
        WafMatch m = both.matches().stream().filter(x -> x.ruleId() == 990101).findFirst().orElseThrow();
        assertThat(m.matchedVar()).isEqualTo("ARGS:q");
        assertThat(m.msg()).isEqualTo("chain hit");

        // 子规则不命中 → 整条链不命中（即使首规则命中）
        assertThat(e.evaluate(ctx("GET", "/x", "q=attack&mode=off", null)).matched()).isFalse();
        // 首规则不命中 → 整条链不命中
        assertThat(e.evaluate(ctx("GET", "/x", "q=safe&mode=on", null)).matched()).isFalse();
    }

    @Test
    void captureAndTxAreVisibleToChildrenAndRolledBackWhenChainFails() {
        WafEngine e = engine("""
                SecRule ARGS:q "@rx ^(\\w+):(\\w+)$" "id:990111,phase:2,block,capture,t:none,msg:'pair',chain"
                SecRule TX:2 "@streq expected" "t:none,setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}'"
                SecRule TX:1 "@rx ^foo$" "id:990112,phase:2,deny,t:none,msg:'stale capture leaked'"
                """, 5);
        // 链命中：TX:2=expected → 子规则命中 → critical 5
        WafVerdict hit = e.evaluate(ctx("GET", "/x", "q=foo:expected", null));
        assertThat(hit.matched()).isTrue();
        assertThat(hit.blocked()).isTrue();
        assertThat(hasRule(hit, 990111)).isTrue();
        assertThat(hit.score()).isEqualTo(5);

        // 链失败：head 已 capture TX:1=foo、TX:2=bar，但子规则 @streq expected 不命中 → TX 必须回滚，
        // 否则后面的 990112（TX:1 @rx ^foo$）会因半截 capture 误命中。
        WafVerdict miss = e.evaluate(ctx("GET", "/x", "q=foo:bar", null));
        assertThat(miss.matched()).as("failed chain must roll back capture TX").isFalse();
        assertThat(miss.score()).isZero();
    }

    @Test
    void matchedVarsExposesPreviousChainLinkHits() {
        WafEngine e = engine("""
                SecRule ARGS:q "@rx secret(\\d+)" "id:990121,phase:2,block,capture,t:none,t:lowercase,msg:'mv',chain"
                SecRule MATCHED_VARS "@rx ^[a-z]+123$" "t:none,setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}'"
                SecRule ARGS:q "@rx ^token-(\\d+)$" "id:990122,phase:2,block,t:none,msg:'mv1',chain"
                SecRule MATCHED_VAR "@rx ^token-42$" "t:none,setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}'"
                """, 5);
        // MATCHED_VARS 是 head 变换后的命中值（t:lowercase → secret123）
        WafVerdict hit = e.evaluate(ctx("GET", "/x", "q=SECRET123", null));
        assertThat(hit.matched()).isTrue();
        assertThat(hasRule(hit, 990121)).isTrue();
        assertThat(hit.score()).isEqualTo(5);
        // 子规则不命中
        assertThat(e.evaluate(ctx("GET", "/x", "q=SECRET999", null)).matched()).isFalse();

        // MATCHED_VAR（单值）同样来自上一链节
        WafVerdict hit2 = e.evaluate(ctx("GET", "/x", "q=token-42", null));
        assertThat(hit2.matched()).isTrue();
        assertThat(hasRule(hit2, 990122)).isTrue();
        assertThat(e.evaluate(ctx("GET", "/x", "q=token-41", null)).matched()).isFalse();
    }

    @Test
    void setVarsApplyOnlyWhenWholeChainMatches() {
        WafEngine e = engine("""
                SecRule ARGS:q "@streq trigger" "id:990131,phase:2,pass,t:none,setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}',chain"
                SecRule ARGS:mode "@streq on" "t:none,setvar:'tx.chain_extra=hit'"
                SecRule TX:chain_extra "@streq hit" "id:990132,phase:2,deny,t:none,msg:'extra applied'"
                """, 5);
        // 链失败：head 的 setvar 不得应用，子规则的 setvar 也不得应用 → 后续 990132 不命中
        WafVerdict miss = e.evaluate(ctx("GET", "/x", "q=trigger&mode=off", null));
        assertThat(miss.matched()).isFalse();
        assertThat(miss.score()).isZero();
        // 链命中：head + child 的 setvar 生效 → score 5 且 990132 命中（deny）
        WafVerdict hit = e.evaluate(ctx("GET", "/x", "q=trigger&mode=on", null));
        assertThat(hit.score()).isEqualTo(5);
        assertThat(hit.blocked()).isTrue();
        assertThat(hit.directDeny()).isTrue();
        assertThat(hasRule(hit, 990132)).isTrue();
    }

    @Test
    void operatorArgMacrosResolveRequestHeadersAndArgs() {
        // %{request_headers.host}：Referer 主机不以 .<host> 结尾 → 命中（对应 CRS 943110 的语义）
        WafEngine e = engine("""
                SecRule REQUEST_HEADERS:Referer "@rx ^https?://([^/]+)/" "id:990141,phase:1,block,capture,t:none,msg:'ref',chain"
                SecRule TX:1 "!@endsWith .%{request_headers.host}" "t:none,setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}'"
                """, 5);
        WafVerdict ext = e.evaluate(ctx("GET", "/x", null, null,
                "Host", "example.test", "Referer", "https://evil.example/page"));
        assertThat(ext.matched()).isTrue();
        assertThat(hasRule(ext, 990141)).isTrue();
        // 子域 .example.test 结尾 → 视为同域 → 不命中
        WafVerdict same = e.evaluate(ctx("GET", "/x", null, null,
                "Host", "example.test", "Referer", "https://sub.example.test/page"));
        assertThat(same.matched()).isFalse();

        // %{ARGS._method}：方法不等于 _method 参数值 → 命中；相等 → 不命中（对应 CRS 920650 的语义）
        WafEngine m = engine("""
                SecRule ARGS:q "@rx ^override:(.+)$" "id:990142,phase:2,block,t:none,msg:'override',chain"
                SecRule REQUEST_METHOD "!@streq %{ARGS._method}" "t:none,setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}'"
                """, 5);
        WafVerdict diff = m.evaluate(ctx("GET", "/x", "q=override:x&_method=delete", null));
        assertThat(diff.matched()).isTrue();
        assertThat(hasRule(diff, 990142)).isTrue();
        // DELETE + _method=delete：真实 ModSecurity 语义为「方法已被覆盖为同一方法」→ 不命中；
        // 若无 ARGS 宏展开（字面比较），这里会误报。
        WafVerdict sameMethod = m.evaluate(ctx("DELETE", "/x", "q=override:x&_method=delete", null));
        assertThat(sameMethod.matched()).isFalse();
    }

    // ================================================================== 内置 CRS chain 规则实际生效（PL1）

    private WafEngine builtin() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        return new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000);
    }

    private WafEngine builtin(WafConfig.CrsOptions crs) throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        return new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000, 1024, -1L, 2, crs);
    }

    @Test
    void builtinProtocolChainsFireOnGetWithBodyAndInvalidRangeAndRestrictedHeader() throws Exception {
        WafEngine e = builtin();

        // 920170: GET/HEAD with non-zero Content-Length（链：GET + Content-Length 非 0）
        WafVerdict getBody = e.evaluate(ctx("GET", "/echo", null, "a=b"));
        assertThat(getBody.matched()).as("920170 GET with body").isTrue();
        assertThat(hasRule(getBody, 920170)).isTrue();
        assertThat(getBody.score()).isEqualTo(5);

        // 920190: Range 末字节 < 首字节（head capture TX:1/TX:2 → child TX:2 @lt %{tx.1}）
        WafVerdict range = e.evaluate(ctx("GET", "/download", null, null, "Range", "bytes=100-50"));
        assertThat(range.matched()).as("920190 invalid range").isTrue();
        assertThat(hasRule(range, 920190)).isTrue();
        // 正常 Range 不应命中
        WafVerdict okRange = e.evaluate(ctx("GET", "/download", null, null, "Range", "bytes=0-50"));
        assertThat(hasRule(okRange, 920190)).isFalse();

        // 920450: 受限请求头 Content-Encoding（head REQUEST_HEADERS_NAMES capture → TX 正则集合 → child @within）
        WafVerdict header = e.evaluate(ctx("GET", "/", null, null, "Content-Encoding", "gzip"));
        assertThat(header.matched()).as("920450 restricted header").isTrue();
        assertThat(hasRule(header, 920450)).isTrue();
        // 普通头不命中
        WafVerdict normal = e.evaluate(ctx("GET", "/", null, null, "X-Custom", "hello"));
        assertThat(hasRule(normal, 920450)).isFalse();
    }

    @Test
    void builtinSessionFixationAndJavaRceChainsFire() throws Exception {
        WafEngine e = builtin();
        // 943120: session id 参数名 + 无 Referer（子规则 &REQUEST_HEADERS:Referer @eq 0）
        WafVerdict fix = e.evaluate(ctx("GET", "/login", "jsessionid=abc123", null));
        assertThat(fix.matched()).as("943120 session fixation").isTrue();
        assertThat(hasRule(fix, 943120)).isTrue();
        assertThat(fix.blocked()).isTrue();
        // 普通参数名不命中
        assertThat(e.evaluate(ctx("GET", "/login", "q=hello", null)).matched()).isFalse();

        // 944110: Java 进程创建链（head @rx runtime/processbuilder；child MATCHED_VARS @rx java.）
        WafVerdict java = e.evaluate(ctx("GET", "/x", "q=java.lang.Runtime", null));
        assertThat(java.matched()).as("944110 Java RCE chain").isTrue();
        assertThat(hasRule(java, 944110)).isTrue();
        // 只含关键字但无可疑前缀（java.）→ 子规则不命中 → 不报（MATCHED_VARS 链语义）
        assertThat(hasRule(e.evaluate(ctx("GET", "/x", "q=Runtime", null)), 944110)).isFalse();
    }

    @Test
    void builtinResponseChainDetectsIisErrorPage() throws Exception {
        WafEngine e = builtin();
        WafRequestContext rc = ctx("GET", "/page", null, null);
        rc.attachResponse(500, Map.of("Content-Type", List.of("text/html;charset=UTF-8")),
                "Server Error in '/' Application.<hr>".getBytes(StandardCharsets.UTF_8),
                "text/html;charset=UTF-8", 65536);
        WafVerdict v = e.evaluateResponse(rc);
        assertThat(v.matched()).as("954130 IIS leak chain").isTrue();
        assertThat(hasRule(v, 954130)).isTrue();
        // 404 不命中（子规则 head RESPONSE_STATUS !@rx ^404$）
        WafRequestContext rc404 = ctx("GET", "/page", null, null);
        rc404.attachResponse(404, Map.of("Content-Type", List.of("text/html;charset=UTF-8")),
                "Server Error in '/' Application.<hr>".getBytes(StandardCharsets.UTF_8),
                "text/html;charset=UTF-8", 65536);
        assertThat(hasRule(e.evaluateResponse(rc404), 954130)).isFalse();
    }

    @Test
    void builtinRulesetChainAccounting() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        long chains = rs.rules().stream().filter(r -> !r.chainRules.isEmpty()).count();
        assertThat(chains).as("50 条 CRS chain 规则纳入（含 920390 + §18.12 的 920400/920410/920240/932180 + 第五轮 901320/901350/920480）")
                .isEqualTo(50);
        // 子规则不单独进入规则集：所有 rules 条目都有 id（链子规则无 id 不会泄漏为独立规则）
        assertThat(rs.rules()).allMatch(r -> r.isMarker() || r.id >= 0);
        assertThat(rs.rules().stream().filter(r -> !r.chainRules.isEmpty()).allMatch(r -> r.chainRules.size() >= 1))
                .isTrue();
        // 剩余 chain skipped 原因清晰（无泛化的「P1 不支持链式规则」）
        assertThat(rs.skipped()).noneMatch(s -> s.reason().contains("不支持链式规则"));
        assertThat(rs.skipped()).filteredOn(s -> s.reason().startsWith("chain"))
                .allMatch(s -> s.reason().contains("不支持") || s.reason().contains("chain 子规则"));
        long skippedChains = rs.skipped().stream().filter(s -> s.reason().startsWith("chain")).count();
        assertThat(skippedChains).as("第五轮 ctl 子集 + initcol 后：无 skipped chain（901320/901350/920480 已纳入）")
                .isZero();
    }

    // ================================================================== §18.10/§18.11 TX 门控 chain（crs-setup 默认）

    @Test
    void builtinArgLimitChainsFireOnLongNameLongValueAndTooManyArgs() throws Exception {
        WafEngine e = builtin();
        assertThat(e.evaluate(ctx("GET", "/x", "q=hello", null)).matched()).isFalse();

        // 920370：参数值长度 > tx.arg_length（默认 400）
        WafVerdict longValue = e.evaluate(ctx("GET", "/x", "q=" + "a".repeat(401), null));
        assertThat(longValue.matched()).as("920370 long arg value").isTrue();
        assertThat(hasRule(longValue, 920370)).isTrue();
        assertThat(longValue.blocked()).isTrue(); // CRITICAL 5 ≥ threshold 5
        // 恰好 400 → 不命中（@gt，不含等于）
        assertThat(hasRule(e.evaluate(ctx("GET", "/x", "q=" + "a".repeat(400), null)), 920370)).isFalse();

        // 920360：参数名长度 > tx.arg_name_length（默认 100；CRS 4.25.2 示例值）
        String longName = "n".repeat(101);
        WafVerdict longNameV = e.evaluate(ctx("GET", "/x", longName + "=v", null));
        assertThat(longNameV.matched()).as("920360 long arg name").isTrue();
        assertThat(hasRule(longNameV, 920360)).isTrue();
        assertThat(longNameV.blocked()).isTrue();
        assertThat(hasRule(e.evaluate(ctx("GET", "/x", "n".repeat(100) + "=v", null)), 920360)).isFalse();

        // 920380：参数个数 > tx.max_num_args（默认 255）
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            if (i > 0) {
                many.append('&');
            }
            many.append('a').append(i).append("=1");
        }
        WafVerdict tooMany = e.evaluate(ctx("GET", "/x", many.toString(), null));
        assertThat(tooMany.matched()).as("920380 too many args").isTrue();
        assertThat(hasRule(tooMany, 920380)).isTrue();
        assertThat(hasRule(e.evaluate(ctx("GET", "/x", many.substring(0, many.lastIndexOf("&")), null)), 920380))
                .as("255 args 不命中 920380").isFalse();

        // 920390（§18.11）：ARGS_COMBINED_SIZE（所有参数名+值长度之和）> tx.total_arg_length（默认 64000）
        // 200 个参数 × (4 字符名 + 316 字符值) = 64000（恰好等于 → 不命中）；值 317 → 64200 → 命中。
        // 单值 < 400、参数名 < 100、参数数 200 < 255 → 不触发 920360/920370/920380，仅 920390。
        WafVerdict atTotal = e.evaluate(ctx("POST", "/x", null, formBody(200, 316)));
        assertThat(hasRule(atTotal, 920390)).as("64000 exactly must not exceed @gt").isFalse();
        assertThat(atTotal.matched()).isFalse();
        WafVerdict overTotal = e.evaluate(ctx("POST", "/x", null, formBody(200, 317)));
        assertThat(overTotal.matched()).as("920390 total arguments size exceeded").isTrue();
        assertThat(hasRule(overTotal, 920390)).isTrue();
        assertThat(overTotal.blocked()).isTrue();
        assertThat(overTotal.score()).isEqualTo(5);
        assertThat(hasRule(overTotal, 920360)).isFalse();
        assertThat(hasRule(overTotal, 920370)).isFalse();
        assertThat(hasRule(overTotal, 920380)).isFalse();
        // 互操作：超长单值（920370）但总长小 → 不命中 920390；参数多（920380）但总长小 → 不命中 920390
        assertThat(hasRule(e.evaluate(ctx("GET", "/x", "q=" + "a".repeat(401), null)), 920390)).isFalse();
        WafVerdict manyShort = e.evaluate(ctx("GET", "/x", many.toString(), null));
        assertThat(hasRule(manyShort, 920380)).isTrue();
        assertThat(hasRule(manyShort, 920390)).isFalse();
    }

    @Test
    void argLimitChainsStayDormantWhenTxLimitsDisabledAndUtf8IsOptIn() throws Exception {
        // 关闭四条限额（0 = 不写 TX，回到 CRS 的 unlimited 默认）→ 920360/920370/920380/920390 保持惰性
        WafEngine noLimits = builtin(new WafConfig.CrsOptions(0, 0, 0, 0, false, true));
        assertThat(hasRule(noLimits.evaluate(ctx("GET", "/x", "q=" + "a".repeat(401), null)), 920370)).isFalse();
        assertThat(hasRule(noLimits.evaluate(ctx("GET", "/x", "n".repeat(101) + "=v", null)), 920360)).isFalse();
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            if (i > 0) {
                many.append('&');
            }
            many.append('a').append(i).append("=1");
        }
        assertThat(hasRule(noLimits.evaluate(ctx("GET", "/x", many.toString(), null)), 920380)).isFalse();
        // 总长 64200 的请求：totalArgLength=0 → 920390 惰性
        assertThat(hasRule(noLimits.evaluate(ctx("POST", "/x", null, formBody(200, 317))), 920390)).isFalse();

        // 920250：CRS 默认 crs_validate_utf8_encoding=0 → 默认惰性；显式开启后非法 UTF-8（%FF → U+FFFD）命中
        WafEngine def = builtin();
        assertThat(hasRule(def.evaluate(ctx("GET", "/x", "q=%FF", null)), 920250)).isFalse();
        WafEngine utf8 = builtin(new WafConfig.CrsOptions(255, 100, 400, 64_000, true, true));
        WafVerdict bad = utf8.evaluate(ctx("GET", "/x", "q=%FF", null));
        assertThat(bad.matched()).as("920250 invalid utf8 when enabled").isTrue();
        assertThat(hasRule(bad, 920250)).isTrue();
        // 合法 UTF-8（含中文）不命中
        assertThat(hasRule(utf8.evaluate(ctx("GET", "/x", "q=%E5%BC%A0%E4%B8%89", null)), 920250)).isFalse();
    }

    // ================================================================== §18.10 %{MATCHED_VAR*} 宏

    @Test
    void matchedVarAndNameMacrosExpandInMsgAndSetvar() {
        WafEngine e = engine("""
                SecRule ARGS:q "@rx ^user-(\\w+)$" "id:990151,phase:2,deny,capture,t:none,msg:'hit %{MATCHED_VAR_NAME}=%{MATCHED_VAR}',setvar:'tx.mv=%{MATCHED_VAR}',setvar:'tx.mv_name=%{MATCHED_VAR_NAME}'"
                SecRule TX:mv "@streq user-alice" "id:990152,phase:2,deny,t:none,msg:'mv ok %{MATCHED_VAR}'"
                SecRule TX:mv_name "@streq ARGS:q" "id:990153,phase:2,deny,t:none,msg:'mvname ok'"
                """, 5);
        WafVerdict v = e.evaluate(ctx("GET", "/x", "q=user-alice", null));
        assertThat(v.matched()).isTrue();
        assertThat(hasRule(v, 990151)).isTrue();
        assertThat(hasRule(v, 990152)).as("tx.mv set from MATCHED_VAR").isTrue();
        assertThat(hasRule(v, 990153)).as("tx.mv_name set from MATCHED_VAR_NAME").isTrue();
        WafMatch m = v.matches().stream().filter(x -> x.ruleId() == 990151).findFirst().orElseThrow();
        assertThat(m.msg()).isEqualTo("hit ARGS:q=user-alice");
        WafMatch m2 = v.matches().stream().filter(x -> x.ruleId() == 990152).findFirst().orElseThrow();
        assertThat(m2.msg()).isEqualTo("mv ok user-alice");
        // 不命中 → 无匹配（宏为空不影响其它请求）
        assertThat(e.evaluate(ctx("GET", "/x", "q=other", null)).matched()).isFalse();
    }

    @Test
    void matchedVarNameInSetvarNameAppliesPerMatchedValue() {
        // 921170 的等价：非链规则 setvar 名称带 %{MATCHED_VAR_NAME} → 对每个命中参数名分别累加；
        // 同名参数出现两次 → counter=2 → 后续 TX regex 规则命中（HPP 计数基础）。
        WafEngine e = engine("""
                SecRule ARGS_NAMES "@rx ." "id:990161,phase:2,pass,nolog,t:none,setvar:'tx.counter_%{MATCHED_VAR_NAME}=+1'"
                SecRule TX:/counter_.*/ "@gt 1" "id:990162,phase:2,deny,t:none,msg:'dup %{MATCHED_VAR_NAME}'"
                """, 5);
        WafVerdict dup = e.evaluate(ctx("GET", "/x", "foo=1&foo=2", null));
        assertThat(dup.matched()).as("per-value setvar counts duplicate param names").isTrue();
        assertThat(hasRule(dup, 990162)).isTrue();
        WafMatch m = dup.matches().stream().filter(x -> x.ruleId() == 990162).findFirst().orElseThrow();
        // TX 变量名大小写不敏感（OWC 统一小写存储）→ MATCHED_VAR_NAME 展开后进入 TX 键为小写
        assertThat(m.msg()).contains("dup TX:counter_args_names:foo");
        // 不同参数名各计 1 次 → 不命中
        assertThat(e.evaluate(ctx("GET", "/x", "foo=1&bar=2", null)).matched()).isFalse();
    }

    @Test
    void chainHeadSetvarSeesItsOwnMatchedVarNotLastChainLink() {
        WafEngine e = engine("""
                SecRule ARGS:q "@rx ^(\\w+)=\\1$" "id:990171,phase:2,block,capture,t:none,msg:'taut',setvar:'tx.orig=%{MATCHED_VAR_NAME}',chain"
                SecRule TX:1 "@rx ^foo$" "t:none,setvar:'tx.inbound_anomaly_score_pl1=+%{tx.critical_anomaly_score}'"
                SecRule TX:orig "@streq ARGS:q" "id:990172,phase:2,deny,t:none,msg:'orig ok'"
                """, 5);
        WafVerdict v = e.evaluate(ctx("GET", "/x", "q=foo=foo", null));
        assertThat(v.matched()).isTrue();
        assertThat(hasRule(v, 990171)).isTrue();
        // 链首的 tx.orig 必须是 ARGS:q（链首命中变量），不是链尾的 TX:1；否则 990172 不命中
        assertThat(hasRule(v, 990172)).as("chain head setvar MATCHED_VAR_NAME = its own matched variable").isTrue();
        // 链失败 → 链首 setvar 回滚（990172 不会因半截 TX 命中）
        assertThat(e.evaluate(ctx("GET", "/x", "q=bar=bar", null)).matched()).isFalse();
    }

    @Test
    void builtinHppRuleFiresAtPl3ViaMatchedVarNameCounters() throws Exception {
        // 921170（PL1）为每个 ARGS_NAMES 命中累加 tx.paramcounter_<name>；921180（PL3）用 TX regex 集合检 >1。
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        WafEngine e = new WafEngine(rs, WafExclusions.empty(), 3, 5, 3000);
        WafVerdict hpp = e.evaluate(ctx("GET", "/", "pineapple=pizza&pineapple=aint-pizza", null));
        assertThat(hasRule(hpp, 921180)).as("HPP 921180 via 921170 counters: %s", hpp.matches()).isTrue();
        assertThat(hpp.matched()).isTrue();
        assertThat(hasRule(e.evaluate(ctx("GET", "/", "pineapple=pizza&other=aint-pizza", null)), 921180)).isFalse();
    }

    // ================================================================== §18.11 ARGS_COMBINED_SIZE / 920390

    @Test
    void argsCombinedSizeCountsNamesAndValuesAcrossQueryFormAndJson() {
        WafEngine e = engine("""
                SecRule ARGS_COMBINED_SIZE "@gt 10" "id:990181,phase:2,deny,t:none,msg:'combined=%{ARGS_COMBINED_SIZE}'"
                """, 5);
        // 无参数 → 0（变量仍有一个值 "0"，@gt 不命中）
        assertThat(e.evaluate(ctx("GET", "/x", null, null)).matched()).isFalse();

        // 参数名长度 + 参数值长度都计入；GET 与 POST 合计：q=12345678 (1+8=9) + a=1 (1+1=2) = 11 > 10
        WafVerdict hit = e.evaluate(ctx("POST", "/x", "q=12345678", "a=1"));
        assertThat(hit.matched()).isTrue();
        assertThat(hasRule(hit, 990181)).isTrue();
        WafMatch m = hit.matches().stream().filter(x -> x.ruleId() == 990181).findFirst().orElseThrow();
        assertThat(m.msg()).as("%{ARGS_COMBINED_SIZE} macro").isEqualTo("combined=11");
        assertThat(m.matchedVar()).isEqualTo("ARGS_COMBINED_SIZE");
        // 仅 GET（9）或仅 POST（2）→ 都 ≤ 10，不命中
        assertThat(e.evaluate(ctx("GET", "/x", "q=12345678", null)).matched()).isFalse();
        assertThat(e.evaluate(ctx("POST", "/x", null, "a=1")).matched()).isFalse();

        // 名字长度同样计入：longname (8) + v (1) + ab (2) + 123456 (6) = 17
        WafVerdict names = e.evaluate(ctx("GET", "/x", "longname=v&ab=123456", null));
        assertThat(names.matched()).isTrue();
        WafMatch nm = names.matches().stream().filter(x -> x.ruleId() == 990181).findFirst().orElseThrow();
        assertThat(nm.msg()).isEqualTo("combined=17");

        // JSON 字符串参数按 OWC 的 ARGS 视图计入：{"ab":"123456789"} → 2 + 9 = 11
        Map<String, List<String>> jh = new LinkedHashMap<>();
        jh.put("Content-Type", List.of("application/json"));
        WafRequestContext jsonCtx = WafRequestContext.forTest("POST", "/x", null,
                "{\"ab\":\"123456789\"}", jh, "203.0.113.9");
        WafVerdict jv = e.evaluate(jsonCtx);
        assertThat(jv.matched()).as("JSON args counted in ARGS_COMBINED_SIZE").isTrue();
        assertThat(jv.matches().stream().filter(x -> x.ruleId() == 990181).findFirst().orElseThrow().msg())
                .isEqualTo("combined=11");
    }

    @Test
    void builtinTotalArgLengthChainHonorsConfiguredThresholdAndZeroDisablesIt() throws Exception {
        // §18.11：waf.crs.totalArgLength 自定义阈值（其余限额关闭以隔离 920390）→ 恰好 1000 不命中，1001 命中。
        WafEngine small = builtin(new WafConfig.CrsOptions(0, 0, 0, 1000, false, true));
        assertThat(small.evaluate(ctx("POST", "/x", null, "a=" + "x".repeat(999))).matched())
                .as("a= + 999 chars = 1000 exactly → not exceeded").isFalse();
        WafVerdict over = small.evaluate(ctx("POST", "/x", null, "a=" + "x".repeat(1000)));
        assertThat(over.matched()).as("1001 > total_arg_length=1000").isTrue();
        assertThat(hasRule(over, 920390)).isTrue();
        assertThat(over.blocked()).isTrue();
        assertThat(over.score()).isEqualTo(5);

        // 关闭（0 = 不写 TX → 门控不成立）：即使总长 10 万 + 也不命中 920390
        WafEngine off = builtin(new WafConfig.CrsOptions(0, 0, 0, 0, false, true));
        WafVerdict huge = off.evaluate(ctx("POST", "/x", null, "a=" + "x".repeat(100_000)));
        assertThat(hasRule(huge, 920390)).as("totalArgLength=0 → 920390 dormant").isFalse();
        assertThat(hasRule(huge, 920370)).isFalse();

        // 默认 64000 与其它 TX 门控共存：同一请求可同时命中 920370（值 401 > 400）与 920390（总长 81000 > 64000）
        WafEngine e = builtin();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(String.format("f%03d=", i)).append("x".repeat(401));
        }
        WafVerdict both = e.evaluate(ctx("POST", "/x", null, sb.toString()));
        assertThat(hasRule(both, 920370)).isTrue();
        assertThat(hasRule(both, 920390)).isTrue();
        assertThat(hasRule(both, 920360)).isFalse();
        assertThat(hasRule(both, 920380)).isFalse();
    }
}
