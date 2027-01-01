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
 * HTTP/2 连接空闲超时配置单元测试（2026-12-26）：
 * {@code connectors[0].http2.idleTimeoutMs}；未配置时继承 {@code limits.keepAliveTimeoutMs}；
 * 0 / 负数 = 禁用。
 */
class Http2IdleTimeoutConfigTest {

    @TempDir
    Path tempDir;

    private ConnectorConfig load(String json) throws Exception {
        Path file = tempDir.resolve("server.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return ConnectorConfig.fromConfig(JsonConfigManager.create(file).root(), -1);
    }

    @Test
    void http2IdleTimeoutDefaultsToKeepAliveTimeout() throws Exception {
        ConnectorConfig defaults = load("{}");
        assertThat(defaults.keepAliveTimeoutMs()).isEqualTo(30000);
        assertThat(defaults.http2IdleTimeoutMs()).isEqualTo(30000);

        ConnectorConfig inherited = load("{\"limits\": {\"keepAliveTimeoutMs\": 4321}}");
        assertThat(inherited.keepAliveTimeoutMs()).isEqualTo(4321);
        assertThat(inherited.http2IdleTimeoutMs()).isEqualTo(4321);
    }

    @Test
    void http2IdleTimeoutCanBeConfiguredIndependently() throws Exception {
        ConnectorConfig cfg = load("""
                {
                  "connectors": [ { "port": 8080, "http2": { "idleTimeoutMs": 1234 } } ],
                  "limits": { "keepAliveTimeoutMs": 4321 }
                }
                """);
        assertThat(cfg.http2IdleTimeoutMs()).isEqualTo(1234);
        assertThat(cfg.keepAliveTimeoutMs()).isEqualTo(4321);
    }

    @Test
    void zeroOrNegativeDisablesHttp2IdleTimeout() throws Exception {
        assertThat(load("{\"connectors\": [{\"http2\": {\"idleTimeoutMs\": 0}}]}")
                .http2IdleTimeoutMs()).isZero();
        assertThat(load("{\"connectors\": [{\"http2\": {\"idleTimeoutMs\": -5}}]}")
                .http2IdleTimeoutMs()).isZero();
    }

    @Test
    void programmaticBuilderInheritsKeepAliveTimeoutUnlessOverridden() {
        ConnectorConfig inherited = ConnectorConfig.builder().keepAliveTimeoutMs(7777).build();
        assertThat(inherited.http2IdleTimeoutMs()).isEqualTo(7777);

        ConnectorConfig overridden = ConnectorConfig.builder().keepAliveTimeoutMs(7777)
                .http2IdleTimeoutMs(500).build();
        assertThat(overridden.http2IdleTimeoutMs()).isEqualTo(500);

        assertThat(ConnectorConfig.builder().http2IdleTimeoutMs(0).build().http2IdleTimeoutMs()).isZero();
    }
}
