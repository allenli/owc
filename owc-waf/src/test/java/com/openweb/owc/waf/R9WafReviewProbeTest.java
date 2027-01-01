package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R9-WAF-03 回归（修复后）：RuleUpdater.rollback 拒绝目录逃逸/未安装版本；失败保留旧运行时/旧 state。
 */
class R9WafReviewProbeTest {

    @TempDir
    Path tempDir;

    private static WafRequestContext attack() {
        Map<String, List<String>> h = new java.util.LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        return WafRequestContext.forTest("GET", "/search", "id=1' OR '1'='1", null, h, "203.0.113.9");
    }

    @Test
    void rollbackDotDotIsRejectedAndOldRulesetKeepsBlocking() throws Exception {
        Path rulesDir = tempDir.resolve("conf/waf");
        Files.createDirectories(rulesDir.resolve("rulesets"));
        WafConfig cfg = WafConfig.defaults(tempDir).withEnabled(true).withMode(WafMode.BLOCK);
        WafManager manager = new WafManager(cfg, null);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> rsBefore = (Map<String, Object>) manager.status().get("ruleset");
            assertThat(rsBefore.get("included")).isEqualTo(547);
            assertThat(manager.evaluate(attack()).blocked()).as("baseline: SQLi blocked").isTrue();

            RuleUpdater updater = new RuleUpdater(manager, cfg, null);
            for (String bad : new String[] {"..", ".", "../rulesets", "/etc", "owc-crs/../..", "a..b"}) {
                Map<String, Object> rb = updater.rollback(bad);
                System.out.println("[R9] rollback(\"" + bad + "\") -> " + rb);
                assertThat(rb.get("ok")).as("rollback(" + bad + ") must be rejected").isEqualTo(false);
            }
            // 未安装/不存在的版本也拒绝
            Map<String, Object> missing = updater.rollback("9.9.9-not-installed");
            assertThat(missing.get("ok")).isEqualTo(false);

            @SuppressWarnings("unchecked")
            Map<String, Object> rsAfter = (Map<String, Object>) manager.status().get("ruleset");
            assertThat(rsAfter.get("included")).as("old ruleset must be preserved").isEqualTo(547);
            assertThat(rsAfter.get("name")).isEqualTo("owc-crs");
            assertThat(manager.evaluate(attack()).blocked()).as("SQLi must still be blocked after rejected rollback")
                    .isTrue();
            // state 不得被写成逃逸目标
            if (Files.isRegularFile(rulesDir.resolve("state.json"))) {
                assertThat(Files.readString(rulesDir.resolve("state.json"))).doesNotContain("\"..\"").doesNotContain("\".\"");
            }
        } finally {
            manager.close();
        }
    }

    @Test
    void zeroRuleRulesetActivationIsRejectedAndKeepsOldRuntime() throws Exception {
        Path rulesDir = tempDir.resolve("conf/waf");
        // 手工造一个目录（含 manifest 但无可用规则）——模拟 included=0 的规则集
        Path empty = rulesDir.resolve("rulesets/owc-crs-empty");
        Files.createDirectories(empty);
        Files.writeString(empty.resolve("manifest.json"),
                "{\"name\":\"owc-crs-empty\",\"version\":\"0\",\"files\":[]}");
        WafConfig cfg = WafConfig.defaults(tempDir).withEnabled(true).withMode(WafMode.BLOCK);
        WafManager manager = new WafManager(cfg, null);
        try {
            assertThat(manager.evaluate(attack()).blocked()).isTrue();
            assertThat(manager.status().get("requestActive")).isEqualTo(true);
            boolean rejected = false;
            try {
                manager.activateRuleset("owc-crs-empty");
            } catch (java.io.IOException expected) {
                rejected = true;
            }
            assertThat(rejected).as("included=0 ruleset must not be activated").isTrue();
            @SuppressWarnings("unchecked")
            Map<String, Object> rs = (Map<String, Object>) manager.status().get("ruleset");
            assertThat(rs.get("name")).isEqualTo("owc-crs");
            assertThat(rs.get("included")).isEqualTo(547);
            assertThat(manager.evaluate(attack()).blocked()).as("old runtime must keep blocking").isTrue();
        } finally {
            manager.close();
        }
    }
}
