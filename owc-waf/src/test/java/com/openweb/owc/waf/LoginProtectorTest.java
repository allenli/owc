package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

class LoginProtectorTest {

    @TempDir
    Path tempDir;

    private static WafFeatureConfig feats(Path dir, String loginJson) throws Exception {
        Path f = dir.resolve("cfg-" + System.nanoTime() + ".json");
        Files.writeString(f, "{\"waf\": {\"login\": " + loginJson + "}}");
        ConfigNode root = JsonConfigManager.create(f).root();
        return WafFeatureConfig.from(root.child("waf"), dir);
    }

    private static WafRequestContext login(String account, String remote, String xff) {
        Map<String, List<String>> h = new java.util.LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        h.put("Content-Type", List.of("application/x-www-form-urlencoded"));
        if (xff != null) {
            h.put("X-Forwarded-For", List.of(xff));
        }
        return WafRequestContext.forTest("POST", "/userAction!do_login.action", null,
                "account=" + account + "&password=Abc%40123456", h, remote);
    }

    @Test
    void nonLoginPathIgnored() throws Exception {
        LoginProtector lp = new LoginProtector(feats(tempDir,
                "{\"enabled\": true, \"paths\": [\"/userAction!do_login.action\"]}").login);
        WafRequestContext c = WafRequestContext.forTest("POST", "/other", null, "account=x", Map.of(), "1.1.1.1");
        assertThat(lp.check(c).matched()).isFalse();
    }

    @Test
    void ipAttemptRateBlocksWith429AndRetryAfter() throws Exception {
        LoginProtector lp = new LoginProtector(feats(tempDir,
                "{\"enabled\": true, \"paths\": [\"/userAction!do_login.action\"], \"ip\": {\"maxAttempts\": 3, \"windowSeconds\": 60, \"blockSeconds\": 120}, \"account\": {\"maxAttempts\": 100}}").login);
        assertThat(lp.check(login("u1", "1.2.3.4", null)).matched()).isFalse();
        assertThat(lp.check(login("u2", "1.2.3.4", null)).matched()).isFalse();
        LoginProtector.Decision d = lp.check(login("u3", "1.2.3.4", null));
        assertThat(d.matched()).isTrue();
        assertThat(d.block()).isTrue();
        assertThat(d.status()).isEqualTo(429);
        assertThat(d.retryAfterSeconds()).isEqualTo(120);
        assertThat(d.code()).isEqualTo("LOGIN-IP-RATE");
        // 不同 IP 不受影响
        assertThat(lp.check(login("u1", "5.6.7.8", null)).matched()).isFalse();
        // 封禁期内新请求直接 blocked
        LoginProtector.Decision again = lp.check(login("zz", "1.2.3.4", null));
        assertThat(again.matched()).isTrue();
        assertThat(again.code()).isEqualTo("LOGIN-BLOCKED");
    }

    @Test
    void accountAttemptRateCountsAcrossIps() throws Exception {
        LoginProtector lp = new LoginProtector(feats(tempDir,
                "{\"enabled\": true, \"paths\": [\"/userAction!do_login.action\"], \"ip\": {\"maxAttempts\": 100, \"maxDistinctAccounts\": 100}, \"account\": {\"maxAttempts\": 3, \"windowSeconds\": 300, \"blockSeconds\": 900}}").login);
        assertThat(lp.check(login("victim", "1.1.1.1", null)).matched()).isFalse();
        assertThat(lp.check(login("victim", "2.2.2.2", null)).matched()).isFalse();
        LoginProtector.Decision d = lp.check(login("victim", "3.3.3.3", null));
        assertThat(d.matched()).isTrue();
        assertThat(d.code()).isEqualTo("LOGIN-ACCOUNT-RATE");
        assertThat(d.retryAfterSeconds()).isEqualTo(900);
    }

    @Test
    void manyDistinctAccountsFromOneIpIsBlocked() throws Exception {
        LoginProtector lp = new LoginProtector(feats(tempDir,
                "{\"enabled\": true, \"paths\": [\"/userAction!do_login.action\"], \"ip\": {\"maxAttempts\": 100, \"maxDistinctAccounts\": 3, \"distinctWindowSeconds\": 60}, \"account\": {\"maxAttempts\": 100}}").login);
        assertThat(lp.check(login("a1", "1.2.3.4", null)).matched()).isFalse();
        assertThat(lp.check(login("a2", "1.2.3.4", null)).matched()).isFalse();
        LoginProtector.Decision d = lp.check(login("a3", "1.2.3.4", null));
        assertThat(d.matched()).isTrue();
        assertThat(d.code()).isEqualTo("LOGIN-IP-DISTINCT-ACCOUNTS");
    }

    @Test
    void manyDistinctIpsForOneAccountIsBlocked() throws Exception {
        LoginProtector lp = new LoginProtector(feats(tempDir,
                "{\"enabled\": true, \"paths\": [\"/userAction!do_login.action\"], \"ip\": {\"maxAttempts\": 100}, \"account\": {\"maxAttempts\": 100, \"maxDistinctIps\": 3, \"distinctWindowSeconds\": 300}}").login);
        assertThat(lp.check(login("victim", "1.1.1.1", null)).matched()).isFalse();
        assertThat(lp.check(login("victim", "2.2.2.2", null)).matched()).isFalse();
        LoginProtector.Decision d = lp.check(login("victim", "3.3.3.3", null));
        assertThat(d.matched()).isTrue();
        assertThat(d.code()).isEqualTo("LOGIN-ACCOUNT-DISTINCT-IPS");
    }

    @Test
    void trustedProxyClientIpAndSpoofedXffIgnored() throws Exception {
        LoginProtector lp = new LoginProtector(feats(tempDir,
                "{\"enabled\": true, \"paths\": [\"/userAction!do_login.action\"], \"trustedProxies\": [\"10.0.0.0/8\"]}").login);
        // 直连（非受信代理）：XFF 伪造不生效
        assertThat(lp.clientIp(login("u", "203.0.113.9", "1.2.3.4"))).isEqualTo("203.0.113.9");
        // 来自受信代理：取 XFF 右侧首个非代理
        assertThat(lp.clientIp(login("u", "10.1.2.3", "1.2.3.4, 10.0.0.5"))).isEqualTo("1.2.3.4");
    }

    @Test
    void actionLogNeverBlocks() throws Exception {
        LoginProtector lp = new LoginProtector(feats(tempDir,
                "{\"enabled\": true, \"paths\": [\"/userAction!do_login.action\"], \"action\": \"log\", \"ip\": {\"maxAttempts\": 2}}").login);
        assertThat(lp.check(login("u", "1.1.1.1", null)).matched()).isFalse();
        LoginProtector.Decision d = lp.check(login("u", "1.1.1.1", null));
        assertThat(d.matched()).isTrue();
        assertThat(d.block()).isFalse();
    }
}
