package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.servlet.RequestData;
import com.openweb.owc.servlet.RequestImpl;

class WafExclusionsTest {

    @TempDir
    Path tempDir;

    private static WafRequestContext ctx(String path, String query, String remote) {
        return WafRequestContext.forTest("GET", path, query, null,
                Map.of("Host", List.of("example.test")), remote);
    }

    private static WafRule rule(int id) {
        WafRule r = new WafRule();
        r.id = id;
        return r;
    }

    @Test
    void allowByPathAndByIp() throws Exception {
        Path f = tempDir.resolve("exclusions.json");
        Files.writeString(f, """
                { "allow": [ { "path": "^/health$" }, { "ip": "10.0.0.0/8" } ] }
                """);
        WafExclusions ex = WafExclusions.load(f, true);
        assertThat(ex.allowRequest(ctx("/health", null, "1.2.3.4"))).isTrue();
        assertThat(ex.allowRequest(ctx("/other", null, "10.1.2.3"))).isTrue();
        assertThat(ex.allowRequest(ctx("/other", null, "1.2.3.4"))).isFalse();
    }

    @Test
    void ruleExclusionMatchesIdPathArgAndMethod() throws Exception {
        Path f = tempDir.resolve("exclusions.json");
        Files.writeString(f, """
                { "rules": [
                    { "ruleIds": [942100], "path": "^/api/search$", "arg": "^q$", "method": "POST", "reason": "x" }
                ] }
                """);
        WafExclusions ex = WafExclusions.load(f, false);
        WafRequestContext post = WafRequestContext.forTest("POST", "/api/search", null, "q=1",
                Map.of("Host", List.of("x"), "Content-Type", List.of("application/x-www-form-urlencoded")),
                "1.2.3.4");
        assertThat(ex.excludes(rule(942100), post)).isTrue();
        assertThat(ex.excludes(rule(942200), post)).isFalse(); // id 不匹配
        assertThat(ex.excludes(rule(942100), ctx("/api/search", "q=1", "1.2.3.4"))).isFalse(); // 非 POST
        assertThat(ex.excludes(rule(942100), ctx("/other", "q=1", "1.2.3.4"))).isFalse(); // path 不匹配
    }

    @Test
    void expiredEntriesAreIgnored() throws Exception {
        Path f = tempDir.resolve("exclusions.json");
        Files.writeString(f, """
                { "allow": [ { "path": "^/health$", "expires": "2000-01-01" } ],
                  "rules": [ { "ruleIds": [942100], "path": "^/x$", "expires": "2000-01-01" } ] }
                """);
        WafExclusions ex = WafExclusions.load(f, false);
        assertThat(ex.allowRequest(ctx("/health", null, "1.2.3.4"))).isFalse();
        assertThat(ex.excludes(rule(942100), ctx("/x", null, "1.2.3.4"))).isFalse();
        assertThat(ex.warnings()).anyMatch(w -> w.contains("已过期"));
    }

    @Test
    void builtinDefaultExclusionCovers920350AndCanBeDisabled() throws Exception {
        WafExclusions withDefault = WafExclusions.load(null, true);
        assertThat(withDefault.excludes(rule(920350), ctx("/", null, "1.2.3.4"))).isTrue();
        assertThat(withDefault.builtinExcluded()).contains(920350);
        WafExclusions without = WafExclusions.load(null, false);
        assertThat(without.excludes(rule(920350), ctx("/", null, "1.2.3.4"))).isFalse();
    }

    @Test
    void builtinAllowCoversAdminConsoleApiOnlyAndIsNotCountedInConfiguredAllow() throws Exception {
        WafExclusions ex = WafExclusions.load(null, true);
        // 管理台 API（任意 method，含会触发 CRS 误报的 JSON 写请求）→ 内置 allow 生效
        assertThat(ex.allowRequest(ctx("/admin-console/api/config", null, "127.0.0.1"))).isTrue();
        assertThat(ex.allowRequest(WafRequestContext.forTest("POST", "/admin-console/api/config/raw", null,
                "{\"raw\":\"{\\\"from\\\":\\\"../server.json\\\"}\"}",
                Map.of("Host", List.of("example.test"), "Content-Type", List.of("application/json")),
                "127.0.0.1"))).isTrue();
        // 只匹配 /admin-console/api/ 前缀：页面/静态资源、/waf-demo 攻击路径、相似前缀都不放行
        for (String p : new String[] {"/admin-console/", "/admin-console/index.html", "/admin-console/api",
                "/admin-console/apiary/x", "/waf-demo/sqli", "/waf-demo/", "/admin-console/API/config"}) {
            assertThat(ex.allowRequest(ctx(p, null, "1.2.3.4"))).as("path=%s", p).isFalse();
        }
        // 规范化后的 dot-segment 路径：内置 allow 只看 normalized path，不能借 rawPath 绕过
        RequestImpl traversed = new RequestImpl(RequestData.builder()
                .method("GET").requestURI("/waf-demo/sqli")
                .rawRequestPath("/admin-console/api/../waf-demo/sqli")
                .headers(Map.of("Host", List.of("example.test"))).remoteAddr("1.2.3.4").build(),
                null, null, null);
        assertThat(ex.allowRequest(WafRequestContext.of(traversed, WafConfig.defaults(tempDir)))).isFalse();
        // 不计入 exclusions.json 的 allow 计数
        assertThat(ex.allowCount()).isZero();
        assertThat(ex.builtinAllow()).containsExactly("^/admin-console/api/");

        // waf.defaultExclusions=false → 内置 allow 关闭（可由 exclusions.json 显式 allow 补回）
        WafExclusions off = WafExclusions.load(null, false);
        assertThat(off.allowRequest(ctx("/admin-console/api/config", null, "127.0.0.1"))).isFalse();
        assertThat(off.builtinAllow()).isEmpty();

        // 与配置 allow 并存：allow 计数只算配置文件条目（管理台 smoke 断言 allow==2 不受影响）
        Path f = tempDir.resolve("exclusions.json");
        Files.writeString(f, """
                { "allow": [ { "path": "^/health$" }, { "path": "^/smoke-health$" } ] }
                """);
        WafExclusions both = WafExclusions.load(f, true);
        assertThat(both.allowCount()).isEqualTo(2);
        assertThat(both.allowRequest(ctx("/admin-console/api/config", null, "1.2.3.4"))).isTrue();
        assertThat(both.allowRequest(ctx("/health", null, "1.2.3.4"))).isTrue();
        assertThat(both.allowRequest(ctx("/other", null, "1.2.3.4"))).isFalse();
        assertThat(both.builtinAllow()).containsExactly("^/admin-console/api/");
    }

    @Test
    void malformedFileIsIgnoredWithWarning() throws Exception {
        Path f = tempDir.resolve("bad.json");
        Files.writeString(f, "{bad json");
        WafExclusions ex = WafExclusions.load(f, true);
        assertThat(ex.ruleCount()).isZero();
        assertThat(ex.warnings()).anyMatch(w -> w.contains("解析失败"));
    }
}
