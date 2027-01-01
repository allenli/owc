package com.openweb.owc.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

/** Phase 10 P1：owc check 的 WAF 检查项 W-01..W-10（仅当配置 waf.* 时产出）。 */
class SecurityChecklistWafTest {

    @TempDir
    Path tempDir;

    private ConfigNode config(String wafJson) throws Exception {
        Path f = tempDir.resolve("cfg-" + System.nanoTime() + ".json");
        Files.writeString(f, """
                {
                  "server": { "name": "OpenWeb Container", "showServerInfo": false, "development": false },
                  "connectors": [ { "name": "http", "port": 8080, "bind": "0.0.0.0", "protocol": "HTTP/1.1" } ],
                  "limits": { "maxConnections": 8192, "acceptCount": 100, "maxThreads": 200,
                              "connectionTimeoutMs": 60000, "headerTimeoutMs": 20000, "writeTimeoutMs": 60000,
                              "maxKeepAliveRequests": 100, "maxRequestLineSize": 8192, "maxHeaderSize": 16384,
                              "maxHeaderCount": 100, "maxRequestBodySize": 10485760 },
                  "session": { "cookieName": "JSESSIONID", "timeoutMin": 30, "httpOnly": true, "sameSite": "Lax" },
                  "management": { "bind": "127.0.0.1", "port": 9080, "auth": "token", "rateLimitPerSec": 10, "audit": true },
                  "waf": %s
                }
                """.formatted(wafJson));
        return JsonConfigManager.create(f).root();
    }

    private void goodBaseDir() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.setPosixFilePermissions(conf, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        Path users = conf.resolve("mgmt-users");
        Files.writeString(users, "admin:admin:pbkdf2$500$AA$BB\n");
        Files.setPosixFilePermissions(users, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
    }

    private static boolean passed(List<CheckResult> rs, String id) {
        return rs.stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow().passed();
    }

    private static List<String> warnings(List<CheckResult> rs) {
        return rs.stream().filter(CheckResult::warning).map(CheckResult::id).toList();
    }

    private static List<String> blocking(List<CheckResult> rs) {
        return rs.stream().filter(CheckResult::blocking).map(CheckResult::id).toList();
    }

    @Test
    void noWafSectionMeansNoWafChecks() throws Exception {
        goodBaseDir();
        List<CheckResult> rs = SecurityChecklist.evaluate(config("null"), tempDir);
        // 无 waf.* 键（waf: null → child 为空节点，exists 为 false）→ 不产出 W-*
        assertThat(rs).noneMatch(r -> r.id().startsWith("W-"));
        assertThat(warnings(rs)).isEmpty();
        assertThat(blocking(rs)).isEmpty();
    }

    @Test
    void enabledBlockModePassesW01W02AndReportsP2Gaps() throws Exception {
        goodBaseDir();
        List<CheckResult> rs = SecurityChecklist.evaluate(config("""
                { "enabled": true, "mode": "block", "failMode": "closed", "maxInspectBodyBytes": 131072,
                  "scanBudgetMs": 20, "maxArgs": 1000 }
                """), tempDir);
        assertThat(passed(rs, "W-01")).isTrue();
        assertThat(passed(rs, "W-02")).isTrue();
        assertThat(passed(rs, "W-03")).isTrue(); // 无 rulesDir → 用内置规则包
        assertThat(passed(rs, "W-05")).isTrue(); // failMode closed
        assertThat(passed(rs, "W-06")).isTrue();
        assertThat(passed(rs, "W-10")).isTrue();
        assertThat(blocking(rs)).isEmpty();
        // P2 功能（自动更新/登录防护/上传防护）尚未实现 → 如实告警
        assertThat(warnings(rs)).contains("W-04", "W-07", "W-08");
    }

    @Test
    void w11StateJsonPermissionsAreChecked() throws Exception {
        goodBaseDir();
        Path wafDir = tempDir.resolve("conf/waf");
        Files.createDirectories(wafDir);
        Files.setPosixFilePermissions(wafDir, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        Path state = wafDir.resolve("state.json");
        Files.writeString(state, "{ \"enabled\": true, \"mode\": \"block\" }");
        Files.setPosixFilePermissions(state, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ));
        List<CheckResult> loose = SecurityChecklist.evaluate(config("{ \"enabled\": false }"), tempDir);
        assertThat(passed(loose, "W-11")).isFalse();
        assertThat(warnings(loose)).contains("W-11");

        Files.setPosixFilePermissions(state, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
        List<CheckResult> tight = SecurityChecklist.evaluate(config("{ \"enabled\": false }"), tempDir);
        assertThat(passed(tight, "W-11")).isTrue();
        assertThat(warnings(tight)).doesNotContain("W-11");
    }

    @Test
    void disabledAndDetectModeWarn() throws Exception {
        goodBaseDir();
        List<CheckResult> rs = SecurityChecklist.evaluate(config("{ \"enabled\": false, \"mode\": \"detect\" }"), tempDir);
        assertThat(passed(rs, "W-01")).isFalse();
        assertThat(passed(rs, "W-02")).isFalse();
        assertThat(warnings(rs)).contains("W-01", "W-02");
    }

    @Test
    void worldWritableRulesDirIsBlockingError() throws Exception {
        goodBaseDir();
        Path wafDir = tempDir.resolve("conf/waf");
        Files.createDirectories(wafDir);
        Files.setPosixFilePermissions(wafDir, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE));
        List<CheckResult> rs = SecurityChecklist.evaluate(config("{ \"enabled\": true, \"mode\": \"detect\" }"), tempDir);
        assertThat(passed(rs, "W-06")).isFalse();
        assertThat(blocking(rs)).contains("W-06");
    }

    @Test
    void insaneCapsWarnW10() throws Exception {
        goodBaseDir();
        List<CheckResult> rs = SecurityChecklist.evaluate(config("""
                { "enabled": true, "mode": "detect", "maxInspectBodyBytes": 99999999, "scanBudgetMs": 5000,
                  "maxArgs": 100000 }
                """), tempDir);
        assertThat(passed(rs, "W-10")).isFalse();
        assertThat(warnings(rs)).contains("W-10");
    }
}
