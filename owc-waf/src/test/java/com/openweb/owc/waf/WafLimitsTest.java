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
 * 性能限额语义（2026-12-25 审计）：
 * <ul>
 *   <li>{@code waf.maxInspectValueChars}：请求单值超出截断后匹配（长文本尾部不检查；可配置）；</li>
 *   <li>响应体 **不** 受单值上限截断（只受 {@code response.maxInspectBodyBytes} 限制）；</li>
 *   <li>{@code ruleSoftTimeoutMs}：慢规则在大表单上触发软时间片（值循环级）并计数，整请求不失败。</li>
 *   <li>§18.10 起 CRS 参数限额默认启用（{@code tx.arg_length=400} → 920370）：超长值会额外命中 920370
 *       （CRITICAL 5），所以「尾部 SQLi 不被检查」的断言改为只看 SQLi 规则（980002/942xxx），不再断言整条
 *       verdict 为空；同时验证纯超长无攻击值只命中 920370。</li>
 * </ul>
 */
class WafLimitsTest {

    @TempDir
    Path tempDir;

    private static WafRequestContext post(String body) {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        h.put("Content-Type", List.of("application/x-www-form-urlencoded"));
        return WafRequestContext.forTest("POST", "/search", null, body, h, "203.0.113.9");
    }

    @Test
    void longValueIsTruncatedForRequestMatchingButCanBeEnabledByRaisingLimit() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        String sqli = "1%27%20OR%20%271%27%3D%271";
        // POST body：避免超长 query 触发 920100（超长 HTTP 请求行）干扰
        String far = "field=" + "a".repeat(2000) + "%20" + sqli;
        String near = "field=" + sqli;
        String farBenign = "field=" + "a".repeat(2000);
        java.util.function.Predicate<Integer> sqliRule =
                id -> id == 980002 || (id >= 942000 && id < 943000);

        WafEngine capped = new WafEngine(rs, WafExclusions.empty(), 1, 5, 5000); // default cap 1024
        assertThat(capped.evaluate(post(near)).matched()).isTrue();
        // §18.10：tx.arg_length=400 默认启用 → 超长值（>400）命中 920370 限额规则（CRITICAL 5）；
        // 但 SQLi 位于 1024 截断窗口之后，仍不得被 SQLi 规则命中（值截断语义未变）。
        WafVerdict farV = capped.evaluate(post(far));
        assertThat(farV.matches()).extracting(WafMatch::ruleId).contains(920370);
        assertThat(farV.matches()).extracting(WafMatch::ruleId).noneMatch(sqliRule);
        // 纯超长无攻击值：只命中 920370，不误报 SQLi
        WafVerdict farBenignV = capped.evaluate(post(farBenign));
        assertThat(farBenignV.matches()).extracting(WafMatch::ruleId).contains(920370).noneMatch(sqliRule);

        WafEngine uncapped = new WafEngine(rs, WafExclusions.empty(), 1, 5, 5000, 0, 5000, 2); // cap=0 → 不截断
        WafVerdict uncappedFar = uncapped.evaluate(post(far));
        assertThat(uncappedFar.matched()).isTrue();
        assertThat(uncappedFar.matches()).extracting(WafMatch::ruleId).anyMatch(sqliRule); // 尾部 SQLi 被检查
    }

    @Test
    void responseBodyIsNotTruncatedByRequestValueCap() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        WafEngine engine = new WafEngine(rs, WafExclusions.empty(), 1, 5, 5000); // cap=1024
        Map<String, List<String>> h = Map.of("Host", List.of("example.test"));
        WafRequestContext rc = WafRequestContext.forTest("GET", "/page", null, null, h, "203.0.113.9");
        String html = "<html><head><title>Index of /secret</title></head><body><h1>Index of /secret</h1></body></html>";
        String padded = "<html><body>" + "x".repeat(5000) + html + "</body></html>";
        rc.attachResponse(200, Map.of("Content-Type", List.of("text/html;charset=UTF-8")),
                padded.getBytes(StandardCharsets.UTF_8), "text/html;charset=UTF-8", 262144);
        WafVerdict v = engine.evaluateResponse(rc);
        assertThat(v.matched()).isTrue();
        assertThat(v.matches()).extracting(WafMatch::ruleId).contains(950130);
    }

    @Test
    void softTimeSliceCapsSlowRulesOnLargeFormsWithoutFailingRequest() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        WafEngine engine = new WafEngine(rs, WafExclusions.empty(), 1, 5, 500);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append("field").append(i).append('=').append("x".repeat(188)).append(i);
        }
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        h.put("Content-Type", List.of("application/x-www-form-urlencoded"));
        WafRequestContext big = WafRequestContext.forTest("POST", "/business/zXProjectAction!to_add.action",
                "ck=6FKQOLDJI2OIN2U4CL7UIRYJJ7XRRTKP", sb.toString(), h, "203.0.113.9");
        for (int i = 0; i < 6; i++) {
            engine.evaluate(big); // 暖机/触发慢规则标记
        }
        assertThat(engine.costlyRuleIds()).isNotEmpty();
        assertThat(engine.softTimeoutCount()).isGreaterThan(0);
        // 软时间片不会抛预算异常：再来一次仍正常返回
        assertThat(engine.evaluate(big)).isNotNull();
    }
}
