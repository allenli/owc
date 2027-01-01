package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WafEngineTest {

    @TempDir
    static Path tempDir;

    static WafEngine engine;

    @BeforeAll
    static void load() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        engine = new WafEngine(rs, WafExclusions.empty(), 1, 5, 2000);
        System.out.println("engine rules=" + rs.includedCount() + " skipped=" + rs.skippedCount());
    }

    private static WafRequestContext ctx(String method, String path, String query, String body) {
        Map<String, List<String>> h = new java.util.LinkedHashMap<>();
        if (body != null) {
            h.put("Content-Type", List.of("application/x-www-form-urlencoded"));
        }
        return WafRequestContext.forTest(method, path, query, body, h, "203.0.113.9");
    }

    private static void show(String label, WafVerdict v) {
        System.out.println("== " + label + " -> matched=" + v.matched() + " score=" + v.score()
                + " blocked=" + v.blocked() + " direct=" + v.directDeny());
        v.matches().stream().limit(8).forEach(m -> System.out.println("   " + m.ruleId() + " ["
                + m.severity() + "] " + m.msg() + " var=" + m.matchedVar()));
    }

    @Test
    void sqliPayloadHit() {
        WafVerdict v = engine.evaluate(ctx("GET", "/search", "id=1' OR '1'='1", null));
        show("sqli classic", v);
        assertThat(v.matched()).isTrue();
    }

    @Test
    void sqliUnionHit() {
        WafVerdict v = engine.evaluate(ctx("GET", "/item", "id=1 UNION SELECT username,password FROM users", null));
        show("sqli union", v);
        assertThat(v.matched()).isTrue();
    }

    @Test
    void xssPayloadHit() {
        WafVerdict v = engine.evaluate(ctx("GET", "/greet", "q=<script>alert(1)</script>", null));
        show("xss script", v);
        assertThat(v.matched()).isTrue();
    }

    @Test
    void xssImgOnError() {
        WafVerdict v = engine.evaluate(ctx("GET", "/greet", "q=<img src=x onerror=alert(1)>", null));
        show("xss img", v);
        assertThat(v.matched()).isTrue();
    }

    @Test
    void sensitivePathDeny() {
        WafVerdict v = engine.evaluate(ctx("GET", "/.git/config", null, null));
        show("git config", v);
        assertThat(v.blocked()).isTrue();
        assertThat(v.directDeny()).isTrue();
    }

    @Test
    void benignRequestsPass() {
        for (String[] c : new String[][] {
                {"/", null, null},
                {"/search", "q=hello+world", null},
                {"/user/123", "name=%E5%BC%A0%E4%B8%89&page=2&sort=asc", null},
                {"/article", "title=Spring+Boot+%E5%85%A5%E9%97%A8%E6%95%99%E7%A8%8B", null},
                {"/api/list", "type=BOOK&keyword=java", null}}) {
            WafVerdict v = engine.evaluate(ctx("GET", c[0], c[1], null));
            show("benign " + c[0] + "?" + c[1], v);
            assertThat(v.matched()).as("benign " + c[0] + " " + c[1]).isFalse();
        }
    }

    @Test
    void benignPostFormPasses() {
        WafVerdict v = engine.evaluate(ctx("POST", "/login", null,
                "account=001&password=Abc%40123456&checkDigit=1234"));
        show("login form", v);
        assertThat(v.matched()).isFalse();
    }

    @Test
    void owcSqliHeuristics() {
        assertThat(OwcSqli.detect("1' OR '1'='1")).isTrue();
        assertThat(OwcSqli.detect("1 UNION SELECT * FROM users")).isTrue();
        assertThat(OwcSqli.detect("admin'-- ")).isTrue();
        assertThat(OwcSqli.detect("hello world")).isFalse();
        assertThat(OwcSqli.detect("select the color from the list")).isFalse();
    }

    @Test
    void owcXssHeuristics() {
        assertThat(OwcXss.detect("<script>alert(1)</script>")).isTrue();
        assertThat(OwcXss.detect("<img src=x onerror=alert(1)>")).isTrue();
        assertThat(OwcXss.detect("javascript:alert(1)")).isTrue();
        assertThat(OwcXss.detect("hello <b>bold</b> world")).isFalse();
    }
}
