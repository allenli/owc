package com.openweb.owc.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

/**
 * R7-R1-04 / R6 F-m3 回归：{@link SecurityChecklist} H-03 在空配置/缺 {@code limits} 时使用与
 * {@code ConnectorConfig} 一致的默认值（{@code maxThreads=128}、{@code maxQueueSize=200}），
 * 且 0/负数/越界等非法配置仍按现有语义阻断（ERROR → blocking）。
 */
class R7SecurityChecklistDefaultsTest {

    @TempDir
    Path tempDir;

    private ConfigNode config(String json) throws Exception {
        Path file = Files.createTempFile(tempDir, "cfg-", ".json");
        Files.writeString(file, json);
        return JsonConfigManager.create(file).root();
    }

    /** 配置文件不存在 → JsonConfigManager 使用空配置（全默认值）。 */
    private ConfigNode missingFileConfig() throws Exception {
        return JsonConfigManager.create(tempDir.resolve("no-such-config.json")).root();
    }

    private static CheckResult result(List<CheckResult> results, String id) {
        return results.stream().filter(r -> r.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("missing check result " + id));
    }

    private static List<String> blockingIds(List<CheckResult> results) {
        return results.stream().filter(CheckResult::blocking).map(CheckResult::id).toList();
    }

    private static List<String> warningIds(List<CheckResult> results) {
        return results.stream().filter(CheckResult::warning).map(CheckResult::id).toList();
    }

    @Test
    void emptyConfigDefaultsH03ToThreads128AndQueue200() throws Exception {
        // baseDir=null 跳过文件类检查，只验证默认值语义
        List<CheckResult> results = SecurityChecklist.evaluate(missingFileConfig(), null);
        CheckResult h03 = result(results, "H-03");

        assertThat(h03.severity()).isEqualTo(Severity.ERROR);
        assertThat(h03.passed()).as("H-03 detail=%s", h03.detail()).isTrue();
        assertThat(h03.detail())
                .as("空配置 H-03 应采用 ConnectorConfig 默认值")
                .contains("maxConnections=8192")
                .contains("acceptCount=100")
                .contains("maxThreads=128")
                .contains("maxQueueSize=200");
        // 纯默认配置（无 TLS、无 WAF）不应产生阻断或告警
        assertThat(blockingIds(results)).isEmpty();
        assertThat(warningIds(results)).isEmpty();
    }

    @Test
    void missingOrEmptyLimitsSectionStillUsesH03Defaults() throws Exception {
        List<String> configs = List.of(
                "{}",
                "{\"server\":{\"name\":\"owc\"},\"session\":{\"httpOnly\":true}}",
                "{\"limits\":{},\"management\":{\"bind\":\"127.0.0.1\"}}");
        for (String json : configs) {
            List<CheckResult> results = SecurityChecklist.evaluate(config(json), null);
            CheckResult h03 = result(results, "H-03");

            assertThat(h03.passed()).as("json=%s detail=%s", json, h03.detail()).isTrue();
            assertThat(h03.detail()).as("json=%s", json)
                    .contains("maxThreads=128")
                    .contains("maxQueueSize=200");
            assertThat(blockingIds(results)).as("json=%s", json).isEmpty();
        }
    }

    @Test
    void explicitH03ValuesAreReflectedInDetail() throws Exception {
        List<CheckResult> results = SecurityChecklist.evaluate(config(
                "{\"limits\":{\"maxConnections\":4096,\"acceptCount\":50,"
                        + "\"maxThreads\":64,\"maxQueueSize\":32}}"), null);
        CheckResult h03 = result(results, "H-03");

        assertThat(h03.passed()).as("detail=%s", h03.detail()).isTrue();
        assertThat(h03.detail())
                .contains("maxConnections=4096")
                .contains("acceptCount=50")
                .contains("maxThreads=64")
                .contains("maxQueueSize=32")
                .doesNotContain("maxThreads=128")
                .doesNotContain("maxQueueSize=200");
    }

    @Test
    void zeroAndNegativeH03ValuesAreStillBlockingErrors() throws Exception {
        String[] invalid = {
                "{\"limits\":{\"maxConnections\":0}}",
                "{\"limits\":{\"maxConnections\":-1}}",
                "{\"limits\":{\"acceptCount\":0}}",
                "{\"limits\":{\"acceptCount\":-1}}",
                "{\"limits\":{\"maxThreads\":0}}",
                "{\"limits\":{\"maxThreads\":-1}}",
                "{\"limits\":{\"maxQueueSize\":0}}",
                "{\"limits\":{\"maxQueueSize\":-1}}"
        };
        for (String json : invalid) {
            List<CheckResult> results = SecurityChecklist.evaluate(config(json), null);
            CheckResult h03 = result(results, "H-03");

            assertThat(h03.severity()).as("json=%s", json).isEqualTo(Severity.ERROR);
            assertThat(h03.passed()).as("json=%s detail=%s", json, h03.detail()).isFalse();
            assertThat(h03.detail()).as("json=%s", json).contains("存在无界/非有限值");
            assertThat(blockingIds(results)).as("json=%s", json).contains("H-03");
        }
    }

    @Test
    void upperBoundsOfH03StillFollowExistingSemantics() throws Exception {
        // 现行上限边界（maxConnections<=1_000_000、maxThreads<=10_000）内通过
        List<CheckResult> ok = SecurityChecklist.evaluate(config(
                "{\"limits\":{\"maxConnections\":1000000,\"maxThreads\":10000}}"), null);
        assertThat(result(ok, "H-03").passed())
                .as("detail=%s", result(ok, "H-03").detail()).isTrue();

        // 超过上限仍阻断
        for (String json : List.of(
                "{\"limits\":{\"maxThreads\":10001}}",
                "{\"limits\":{\"maxConnections\":1000001}}")) {
            List<CheckResult> results = SecurityChecklist.evaluate(config(json), null);
            CheckResult h03 = result(results, "H-03");
            assertThat(h03.passed()).as("json=%s detail=%s", json, h03.detail()).isFalse();
            assertThat(blockingIds(results)).as("json=%s", json).contains("H-03");
        }
    }
}
