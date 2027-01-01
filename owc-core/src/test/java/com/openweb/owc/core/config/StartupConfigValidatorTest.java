package com.openweb.owc.core.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWC-CONFIG2 P0：{@link StartupConfigValidator}（{@code OwcServer} 与 {@code owc check} 共用）。
 */
class StartupConfigValidatorTest {

    @TempDir
    Path tempDir;

    private List<StartupConfigValidator.Violation> validate(String json) throws Exception {
        Path file = Files.createTempFile(tempDir, "cfg-", ".json");
        Files.writeString(file, json);
        return StartupConfigValidator.validate(JsonConfigManager.create(file).root());
    }

    private static List<StartupConfigValidator.Violation> ofField(List<StartupConfigValidator.Violation> all,
            String field) {
        return all.stream().filter(v -> v.field().equals(field)).toList();
    }

    @Test
    void emptyAndDefaultConfigPasses() throws Exception {
        assertThat(validate("{}")).isEmpty();
        // 缺文件 → 空配置（全部默认值）
        assertThat(StartupConfigValidator.validate(
                JsonConfigManager.create(tempDir.resolve("no-such.json")).root())).isEmpty();
        // 模板等价默认值（含全部合法边界）
        assertThat(validate("""
                { "server": { "name": "OpenWeb Container", "shutdownGracePeriodSec": 30 },
                  "limits": { "maxThreads": 128, "maxConnections": 8192, "maxRequestBodySize": 10485760,
                              "maxHeaderSize": 16384, "maxRequestLineSize": 8192 },
                  "host": { "name": "localhost", "unpackWars": true, "deployCheckIntervalSec": 10 },
                  "engine": { "defaultHost": "localhost" },
                  "session": { "timeoutMin": 30, "cookieName": "JSESSIONID", "sameSite": "Lax",
                               "maxSessionsPerContext": 10000, "persistence": "memory" },
                  "management": { "auth": "token" } }
                """)).isEmpty();
    }

    @Test
    void h09LimitsAndShutdownRangeAreValidated() throws Exception {
        for (String[] c : new String[][] {
                {"{\"limits\":{\"maxThreads\":0}}", "limits.maxThreads", "limits.maxThreads must be >= 1"},
                {"{\"limits\":{\"maxConnections\":0}}", "limits.maxConnections", "must be >= 1"},
                {"{\"limits\":{\"maxRequestBodySize\":-1}}", "limits.maxRequestBodySize", "must be >= 0"},
                {"{\"server\":{\"shutdownGracePeriodSec\":-1}}", "server.shutdownGracePeriodSec", "must be >= 0"},
                {"{\"limits\":{\"maxHeaderSize\":63}}", "limits.maxHeaderSize", "must be >= 64"},
                {"{\"limits\":{\"maxRequestLineSize\":63}}", "limits.maxRequestLineSize", "must be >= 64"},
                {"{\"limits\":{\"maxThreads\":\"abc\"}}", "limits.maxThreads", "expected integer"},
        }) {
            List<StartupConfigValidator.Violation> all = validate(c[0]);
            List<StartupConfigValidator.Violation> mine = ofField(all, c[1]);
            assertThat(mine).as("json=%s", c[0]).hasSize(1);
            assertThat(mine.get(0).message()).as("json=%s", c[0]).contains(c[2]);
        }
    }

    @Test
    void h10ServerNameAndHostConsistency() throws Exception {
        for (String[] c : new String[][] {
                {"{\"server\":{\"name\":\"\"}}", "server.name", "server.name must be 1..128 characters"},
                {"{\"server\":{\"name\":\"" + "x".repeat(129) + "\"}}", "server.name", "1..128"},
                {"{\"server\":{\"name\":\"bad\\u0001name\"}}", "server.name", "control character"},
                {"{\"host\":{\"name\":\"a.example\"},\"engine\":{\"defaultHost\":\"b.example\"}}", "host.name",
                        "must be equal non-empty host names"},
                {"{\"host\":{\"name\":\"\"},\"engine\":{\"defaultHost\":\"\"}}", "host.name", "equal non-empty"},
        }) {
            List<StartupConfigValidator.Violation> all = validate(c[0]);
            List<StartupConfigValidator.Violation> mine = ofField(all, c[1]);
            assertThat(mine).as("json=%s", c[0]).hasSize(1);
            assertThat(mine.get(0).message()).as("json=%s", c[0]).contains(c[2]);
        }
        // 只写其一 → 互推默认，合法
        assertThat(validate("{\"host\":{\"name\":\"app.example\"}}")).isEmpty();
        assertThat(validate("{\"engine\":{\"defaultHost\":\"app.example\"}}")).isEmpty();
    }

    @Test
    void d06HostExtendedConstraints() throws Exception {
        for (String[] c : new String[][] {
                {"{\"host\":{\"maxEntries\":0}}", "host.maxEntries", "host.maxEntries must be >= 1"},
                {"{\"host\":{\"maxExtractedBytes\":0}}", "host.maxExtractedBytes", "must be >= 1"},
                {"{\"host\":{\"deployCheckIntervalSec\":0}}", "host.deployCheckIntervalSec", "must be 1..3600"},
                {"{\"host\":{\"deployCheckIntervalSec\":3601}}", "host.deployCheckIntervalSec", "must be 1..3600"},
                {"{\"host\":{\"deployCheckIntervalSec\":\"abc\"}}", "host.deployCheckIntervalSec", "expected integer"},
                {"{\"host\":{\"unpackWars\":\"maybe\"}}", "host.unpackWars", "expected boolean"},
        }) {
            List<StartupConfigValidator.Violation> all = validate(c[0]);
            List<StartupConfigValidator.Violation> mine = ofField(all, c[1]);
            assertThat(mine).as("json=%s", c[0]).hasSize(1);
            assertThat(mine.get(0).message()).as("json=%s", c[0]).contains(c[2]);
        }
        assertThat(validate("{\"host\":{\"deployCheckIntervalSec\":1}}")).isEmpty();
        assertThat(validate("{\"host\":{\"deployCheckIntervalSec\":3600}}")).isEmpty();
        assertThat(validate("{\"host\":{\"unpackWars\":false}}")).isEmpty();
    }

    @Test
    void s05SessionPersistenceAndJdbcUrl() throws Exception {
        List<StartupConfigValidator.Violation> bad = validate("{\"session\":{\"persistence\":\"redis\"}}");
        assertThat(ofField(bad, "session.persistence")).hasSize(1);
        assertThat(ofField(bad, "session.persistence").get(0).message())
                .contains("session.persistence must be one of memory|file|jdbc");

        List<StartupConfigValidator.Violation> noUrl = validate("{\"session\":{\"persistence\":\"jdbc\"}}");
        assertThat(ofField(noUrl, "session.jdbc.url")).hasSize(1);
        assertThat(ofField(noUrl, "session.jdbc.url").get(0).message())
                .contains("session.jdbc.url is required when session.persistence=jdbc");

        assertThat(validate("{\"session\":{\"persistence\":\"JDBC\",\"jdbc\":{\"url\":\" jdbc:h2:mem:x \"}}}")).isEmpty();
        assertThat(validate("{\"session\":{\"persistence\":\"file\"}}")).isEmpty();
    }

    @Test
    void s06SessionDefaultsAreValidated() throws Exception {
        for (String[] c : new String[][] {
                {"{\"session\":{\"timeoutMin\":0}}", "session.timeoutMin", "must be 1..1440"},
                {"{\"session\":{\"timeoutMin\":1441}}", "session.timeoutMin", "must be 1..1440"},
                {"{\"session\":{\"cookieName\":\"\"}}", "session.cookieName", "must be 1..128 characters"},
                {"{\"session\":{\"cookieName\":\"bad name\"}}", "session.cookieName", "illegal cookie-name character"},
                {"{\"session\":{\"sameSite\":\"Maybe\"}}", "session.sameSite", "must be one of Lax|Strict|None"},
                {"{\"session\":{\"maxSessionsPerContext\":0}}", "session.maxSessionsPerContext", "must be >= 1"},
        }) {
            List<StartupConfigValidator.Violation> all = validate(c[0]);
            List<StartupConfigValidator.Violation> mine = ofField(all, c[1]);
            assertThat(mine).as("json=%s", c[0]).hasSize(1);
            assertThat(mine.get(0).message()).as("json=%s", c[0]).contains(c[2]);
        }
        assertThat(validate("{\"session\":{\"timeoutMin\":1440,\"cookieName\":\"SID\",\"sameSite\":\"strict\","
                + "\"maxSessionsPerContext\":1}}")).isEmpty();
    }

    @Test
    void d1ManagementAuthOnlyTokenIsAccepted() throws Exception {
        for (String value : List.of("none", "off", "basic", "", "token2")) {
            List<StartupConfigValidator.Violation> all = validate(
                    "{\"management\":{\"auth\":\"" + value + "\"}}");
            List<StartupConfigValidator.Violation> mine = ofField(all, "management.auth");
            assertThat(mine).as("auth=%s", value).hasSize(1);
            assertThat(mine.get(0).message()).contains("management.auth must be \"token\"");
        }
        assertThat(validate("{\"management\":{\"auth\":\"token\"}}")).isEmpty();
        assertThat(validate("{\"management\":{\"auth\":\" TOKEN \"}}")).isEmpty();
        List<StartupConfigValidator.Violation> typeErr = validate("{\"management\":{\"auth\":123}}");
        assertThat(ofField(typeErr, "management.auth")).hasSize(1);
    }

    @Test
    void multipleViolationsAreAllCollectedInStartupOrder() throws Exception {
        List<StartupConfigValidator.Violation> all = validate("""
                { "server": { "name": "" },
                  "limits": { "maxThreads": 0, "maxHeaderSize": 1 },
                  "host": { "maxEntries": 0 },
                  "session": { "persistence": "redis" },
                  "management": { "auth": "none" } }
                """);
        assertThat(all).extracting(StartupConfigValidator.Violation::field).contains(
                "limits.maxThreads", "limits.maxHeaderSize", "host.maxEntries", "session.persistence",
                "server.name", "management.auth");
    }
}
