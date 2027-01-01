package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WafRuleSetLoaderTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsBuiltinOwcCrsRuleset() throws Exception {
        WafConfig cfg = WafConfig.defaults(tempDir);
        WafRuleSet rs = WafRuleSetLoader.load(cfg);
        System.out.println("=== WAF ruleset: " + rs.name() + " " + rs.version() + " builtin=" + rs.builtin());
        System.out.println("included=" + rs.includedCount() + " skipped=" + rs.skippedCount()
                + " markers=" + rs.markerCount());
        System.out.println("skippedByReason=" + rs.skippedByReason());
        System.out.println("warnings=" + rs.warnings());
        for (SecRuleParser.Skipped s : rs.skipped()) {
            System.out.println("  SKIP " + s.id() + " " + s.file() + " :: " + s.reason());
        }
        assertThat(rs.includedCount()).isGreaterThan(0);
    }
}
