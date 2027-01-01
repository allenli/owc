package com.openweb.owc.management;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

/**
 * {@code management.tls.keyPassword} 解析归一化（OWC-CONFIG2 §3.1）：null/空串/纯空白回退
 * {@code keyStorePassword}，非空口令原样保留（不 trim）。
 */
class ManagementConfigTest {

    private static final String STORE_PASS = "S3cure-Passw0rd!";

    @TempDir
    Path tempDir;

    private ManagementConfig parse(String tlsJson) throws Exception {
        String json = "{\"management\":{\"tls\":" + tlsJson + "}}";
        Path file = tempDir.resolve("server.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        ConfigNode root = JsonConfigManager.create(file, Map.of()).root();
        return ManagementConfig.from(root, tempDir);
    }

    private String tlsKeyPassword(String keyPasswordFragment) throws Exception {
        ManagementConfig cfg = parse("{\"keyStore\":\"ks.p12\",\"keyStorePassword\":\"" + STORE_PASS + "\""
                + keyPasswordFragment + "}");
        assertThat(cfg.tls()).isNotNull();
        return cfg.tls().keyPassword();
    }

    @Test
    void keyPasswordEmptyOrBlankFallsBackToKeyStorePassword() throws Exception {
        assertThat(tlsKeyPassword("")).isEqualTo(STORE_PASS);
        assertThat(tlsKeyPassword(",\"keyPassword\":null")).isEqualTo(STORE_PASS);
        assertThat(tlsKeyPassword(",\"keyPassword\":\"\"")).isEqualTo(STORE_PASS);
        assertThat(tlsKeyPassword(",\"keyPassword\":\"   \"")).isEqualTo(STORE_PASS);
        assertThat(tlsKeyPassword(",\"keyPassword\":\"\\t\\n \"")).isEqualTo(STORE_PASS);
    }

    @Test
    void nonBlankKeyPasswordIsPreservedWithoutTrimming() throws Exception {
        assertThat(tlsKeyPassword(",\"keyPassword\":\"  Spaced Key  \"")).isEqualTo("  Spaced Key  ");
        assertThat(tlsKeyPassword(",\"keyPassword\":\"wrong-pass\"")).isEqualTo("wrong-pass");
    }
}
