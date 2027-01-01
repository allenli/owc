package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.connector.ConnectorConfig;
import com.openweb.owc.core.config.JsonConfigManager;

/**
 * HTTP/2 流级限制配置单元测试（2026-12-26）：
 * {@code connectors[0].http2.maxHeaderListSize} / {@code maxConcurrentStreams} / {@code streamReadTimeoutMs}
 * 的默认值、独立配置、夹取规则与 builder 行为。
 */
class Http2StreamLimitsConfigTest {

    @TempDir
    Path tempDir;

    private ConnectorConfig load(String json) throws Exception {
        Path file = tempDir.resolve("server.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return ConnectorConfig.fromConfig(JsonConfigManager.create(file).root(), -1);
    }

    @Test
    void streamLimitDefaults() throws Exception {
        ConnectorConfig cfg = load("{}");
        assertThat(cfg.http2MaxHeaderListSize()).isEqualTo(16384);
        assertThat(cfg.http2MaxConcurrentStreams()).isEqualTo(128);
        assertThat(cfg.http2StreamReadTimeoutMs()).isEqualTo(30000);
    }

    @Test
    void streamLimitsCanBeConfiguredIndependently() throws Exception {
        ConnectorConfig cfg = load("""
                {
                  "connectors": [ { "port": 8080, "http2": {
                      "maxHeaderListSize": 2048, "maxConcurrentStreams": 7, "streamReadTimeoutMs": 4321 } } ]
                }
                """);
        assertThat(cfg.http2MaxHeaderListSize()).isEqualTo(2048);
        assertThat(cfg.http2MaxConcurrentStreams()).isEqualTo(7);
        assertThat(cfg.http2StreamReadTimeoutMs()).isEqualTo(4321);
        // 与既有 idleTimeoutMs 互不影响
        assertThat(cfg.http2IdleTimeoutMs()).isEqualTo(30000);
    }

    @Test
    void zeroOrNegativeValuesAreNormalized() throws Exception {
        // maxHeaderListSize <= 0 → 回落默认 16384（安全上限不可关闭）
        assertThat(load("{\"connectors\": [{\"http2\": {\"maxHeaderListSize\": 0}}]}")
                .http2MaxHeaderListSize()).isEqualTo(16384);
        assertThat(load("{\"connectors\": [{\"http2\": {\"maxHeaderListSize\": -5}}]}")
                .http2MaxHeaderListSize()).isEqualTo(16384);
        // maxConcurrentStreams <= 0 → 夹到 1
        assertThat(load("{\"connectors\": [{\"http2\": {\"maxConcurrentStreams\": 0}}]}")
                .http2MaxConcurrentStreams()).isEqualTo(1);
        assertThat(load("{\"connectors\": [{\"http2\": {\"maxConcurrentStreams\": -3}}]}")
                .http2MaxConcurrentStreams()).isEqualTo(1);
        // streamReadTimeoutMs <= 0 → 禁用
        assertThat(load("{\"connectors\": [{\"http2\": {\"streamReadTimeoutMs\": 0}}]}")
                .http2StreamReadTimeoutMs()).isZero();
        assertThat(load("{\"connectors\": [{\"http2\": {\"streamReadTimeoutMs\": -9}}]}")
                .http2StreamReadTimeoutMs()).isZero();
    }

    @Test
    void programmaticBuilderStreamLimits() {
        ConnectorConfig defaults = ConnectorConfig.builder().build();
        assertThat(defaults.http2MaxHeaderListSize()).isEqualTo(16384);
        assertThat(defaults.http2MaxConcurrentStreams()).isEqualTo(128);
        assertThat(defaults.http2StreamReadTimeoutMs()).isEqualTo(30000);

        ConnectorConfig overridden = ConnectorConfig.builder()
                .http2MaxHeaderListSize(4096)
                .http2MaxConcurrentStreams(3)
                .http2StreamReadTimeoutMs(1500)
                .build();
        assertThat(overridden.http2MaxHeaderListSize()).isEqualTo(4096);
        assertThat(overridden.http2MaxConcurrentStreams()).isEqualTo(3);
        assertThat(overridden.http2StreamReadTimeoutMs()).isEqualTo(1500);

        assertThat(ConnectorConfig.builder().http2MaxHeaderListSize(0).build().http2MaxHeaderListSize())
                .isEqualTo(16384);
        assertThat(ConnectorConfig.builder().http2MaxConcurrentStreams(0).build().http2MaxConcurrentStreams())
                .isEqualTo(1);
        assertThat(ConnectorConfig.builder().http2StreamReadTimeoutMs(-1).build().http2StreamReadTimeoutMs())
                .isZero();
    }
}
