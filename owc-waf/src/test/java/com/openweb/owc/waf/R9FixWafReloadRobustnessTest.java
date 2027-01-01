package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R9-D5 独立只读横切审查探针（不修改生产代码）。
 *
 * <p>候选：{@code WafManager.reload()} 不校验重载后的规则集是否为空；磁盘规则集目录仍存在但
 * {@code .conf} 全部缺失/被清空时，{@code WafRuleSetLoader.load} 返回 {@code rules=[]}（included=0）
 * 且不抛错；reload 成功替换 runtime → WAF 状态仍 enabled/block/active 但 0 规则、全部检测静默失效；
 * 对照：整目录删除导致 loader 抛 IOException 时 reload 失败并保留旧规则（last-known-good）。</p>
 */
class R9FixWafReloadRobustnessTest {

    @TempDir
    Path tempDir;

    private static WafRequestContext attack() {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        return WafRequestContext.forTest("GET", "/search", "q=evil", null, h, "203.0.113.9");
    }

    private WafManager managerWithRule() throws Exception {
        Path wafDir = tempDir.resolve("conf/waf");
        Path probe = wafDir.resolve("rulesets/probe");
        Files.createDirectories(probe);
        Files.writeString(probe.resolve("probe.conf"),
                "SecRule ARGS \"@rx evil\" \"id:991500,phase:2,deny,msg:'probe-deny'\"\n",
                StandardCharsets.UTF_8);
        WafConfig cfg = WafConfig.defaults(tempDir).withEnabled(true).withMode(WafMode.BLOCK)
                .withRuleset("probe");
        return new WafManager(cfg, null);
    }

    @Test
    void reloadAcceptsEmptyRulesetDirAndSilentlyDisablesDetection() throws Exception {
        Path probe = tempDir.resolve("conf/waf/rulesets/probe");
        WafManager manager = managerWithRule();
        try {
            WafVerdict before = manager.evaluate(attack());
            System.out.println("[R9-D5] before: matched=" + before.matched() + " blocked=" + before.blocked());
            assertThat(before.matched()).as("baseline custom rule must match").isTrue();

            // 操作员清空/损坏规则集（目录仍在、.conf 被删或改名）：reload 应视为失败并保留旧规则。
            Files.delete(probe.resolve("probe.conf"));
            WafManager.ReloadResult rr = manager.reload();
            Map<String, Object> stAfter = manager.status();
            WafVerdict after = manager.evaluate(attack());
            System.out.println("[R9-D5] reload(empty dir): ok=" + rr.ok() + " msg=" + rr.message()
                    + " status=" + stAfter.get("enabled") + "/" + stAfter.get("mode") + "/active="
                    + stAfter.get("active") + " ruleset=" + stAfter.get("ruleset"));
            System.out.println("[R9-D5] after: matched=" + after.matched() + " blocked=" + after.blocked());
            // 记录缺陷：重载被报告成功、WAF 仍 active/block，但攻击不再命中（0 规则）。
            assertThat(rr.ok()).as("reload of a 0-rule ruleset must fail and keep last-known-good").isFalse();
            assertThat(after.matched()).as("old rule must still match after failed reload").isTrue();
        } finally {
            manager.close();
        }
    }

    @Test
    void missingRulesetDirReloadFailsAndKeepsLastKnownGood() throws Exception {
        Path probe = tempDir.resolve("conf/waf/rulesets/probe");
        WafManager manager = managerWithRule();
        try {
            assertThat(manager.evaluate(attack()).matched()).isTrue();
            Files.delete(probe.resolve("probe.conf"));
            Files.delete(probe);
            WafManager.ReloadResult rr = manager.reload();
            Map<String, Object> st = manager.status();
            WafVerdict after = manager.evaluate(attack());
            System.out.println("[R9-D5] control reload(missing dir): ok=" + rr.ok() + " msg=" + rr.message()
                    + " ruleset=" + st.get("ruleset") + " matched=" + after.matched());
            assertThat(rr.ok()).as("missing ruleset dir: reload must fail").isFalse();
            assertThat(after.matched()).as("missing ruleset dir: last-known-good runtime retained").isTrue();
        } finally {
            manager.close();
        }
    }

    @Test
    void activateRulesetWithMissingDirSilentlyDegradesAndPersistsBadName() throws Exception {
        WafManager manager = managerWithRule();
        try {
            assertThat(manager.evaluate(attack()).matched()).isTrue();
            // R9-D5-02 修复后：activate 缺失规则集必须抛错拒绝，并保留旧 runtime/旧 state。
            boolean rejected = false;
            try {
                manager.activateRuleset("no-such-ruleset");
            } catch (java.io.IOException expected) {
                rejected = true;
            }
            assertThat(rejected).as("activate missing ruleset must be rejected").isTrue();
            Map<String, Object> st = manager.status();
            WafVerdict after = manager.evaluate(attack());
            System.out.println("[R9-D5] activateRuleset(missing): status=" + st.get("enabled") + "/" + st.get("mode")
                    + "/active=" + st.get("active") + " requestActive=" + st.get("requestActive")
                    + " ruleset=" + st.get("ruleset") + " attackMatched=" + after.matched());
            @SuppressWarnings("unchecked")
            Map<String, Object> rs = (Map<String, Object>) st.get("ruleset");
            assertThat(rs.get("name")).isEqualTo("probe");
            assertThat(rs.get("included")).isEqualTo(1);
            assertThat(st.get("requestActive")).as("missing ruleset must not silently degrade to requestActive=false")
                    .isEqualTo(true);
            assertThat(after.matched()).as("last-known-good protection must remain active").isTrue();
            Path stateFile = tempDir.resolve("conf/waf/state.json");
            assertThat(Files.isRegularFile(stateFile) ? Files.readString(stateFile) : "")
                    .as("state.json must not persist a missing ruleset").doesNotContain("no-such-ruleset");
        } finally {
            manager.close();
        }
    }

    @Test
    void rollbackToExistingButUnloadableRulesetSilentlyDisablesWaf() throws Exception {
        WafManager manager = managerWithRule();
        try {
            Path bad = tempDir.resolve("conf/waf/rulesets/bad");
            Files.createDirectories(bad);
            Files.writeString(bad.resolve("bad.conf"), "SecRule ARGS \"@rx zzz\" \"id:991501,phase:2,deny\"\n");
            Files.writeString(bad.resolve("manifest.json"),
                    "{\"version\":\"bad\",\"files\":[\"bad.conf\"],\"engineMin\":\"99.0.0\"}");
            assertThat(manager.evaluate(attack()).matched()).isTrue();
            RuleUpdater updater = new RuleUpdater(manager,
                    WafConfig.defaults(tempDir).withEnabled(true).withMode(WafMode.BLOCK).withRuleset("probe"), null);
            Map<String, Object> rb = updater.rollback("bad");
            Map<String, Object> st = manager.status();
            WafVerdict after = manager.evaluate(attack());
            System.out.println("[R9-D5] rollback(bad engineMin): " + rb);
            System.out.println("[R9-D5] after rollback: enabled=" + st.get("enabled") + " mode=" + st.get("mode")
                    + " active=" + st.get("active") + " requestActive=" + st.get("requestActive")
                    + " ruleset=" + st.get("ruleset") + " attackMatched=" + after.matched());
            assertThat(st.get("requestActive")).as("rollback to unloadable ruleset must not silently disable WAF")
                    .isEqualTo(true);
            assertThat(after.matched()).as("last-known-good protection must remain active").isTrue();
            assertThat(rb.get("ok")).as("rollback must fail when ruleset cannot be loaded").isEqualTo(false);
        } finally {
            manager.close();
        }
    }

    @Test
    void activateBadManifestRulesetIsRejectedAndKeepsStateRuntime() throws Exception {
        WafManager manager = managerWithRule();
        try {
            Path bad = tempDir.resolve("conf/waf/rulesets/bad");
            Files.createDirectories(bad);
            Files.writeString(bad.resolve("bad.conf"), "SecRule ARGS \"@rx zzz\" \"id:991501,phase:2,deny\"\n");
            Files.writeString(bad.resolve("manifest.json"),
                    "{\"version\":\"bad\",\"files\":[\"bad.conf\"],\"engineMin\":\"99.0.0\"}");
            boolean rejected = false;
            try {
                manager.activateRuleset("bad");
            } catch (java.io.IOException expected) {
                rejected = true;
            }
            assertThat(rejected).as("engineMin-incompatible ruleset must be rejected").isTrue();
            @SuppressWarnings("unchecked")
            Map<String, Object> rs = (Map<String, Object>) manager.status().get("ruleset");
            assertThat(rs.get("name")).isEqualTo("probe");
            assertThat(rs.get("included")).isEqualTo(1);
            assertThat(manager.evaluate(attack()).matched()).isTrue();
            Path stateFile = tempDir.resolve("conf/waf/state.json");
            assertThat(Files.isRegularFile(stateFile) ? Files.readString(stateFile) : "").doesNotContain("\"bad\"");
        } finally {
            manager.close();
        }
    }
}
