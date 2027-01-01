package com.openweb.owc.connector;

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
 * {@code connectors[].tls.keyPassword} 解析归一化（OWC-CONFIG2 §3.1）：null/空串/纯空白回退
 * {@code keyStorePassword}，非空口令原样保留（不 trim）。
 */
class ConnectorConfigTest {

    private static final String STORE_PASS = "S3cure-Passw0rd!";

    @TempDir
    Path tempDir;

    private ConnectorConfig parse(String tlsJson) throws Exception {
        String json = "{\"connectors\":[{\"port\":8080,\"tls\":" + tlsJson + "}]}";
        Path file = tempDir.resolve("server.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        ConfigNode root = JsonConfigManager.create(file, Map.of()).root();
        return ConnectorConfig.fromConfig(root, -1, tempDir);
    }

    private String tlsKeyPassword(String keyPasswordFragment) throws Exception {
        ConnectorConfig cfg = parse("{\"keyStore\":\"ks.p12\",\"keyStorePassword\":\"" + STORE_PASS + "\""
                + keyPasswordFragment + "}");
        assertThat(cfg.tlsEnabled()).isTrue();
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

    @Test
    void sniKeyPasswordEmptyOrBlankFallsBackToStorePassword() throws Exception {
        String tls = "{\"keyStore\":\"ks.p12\",\"keyStorePassword\":\"" + STORE_PASS + "\",\"sni\":["
                + "{\"host\":\"a.example\",\"keyStore\":\"a.p12\",\"keyStorePassword\":\"" + STORE_PASS
                + "\",\"keyPassword\":\"\"},"
                + "{\"host\":\"b.example\",\"keyStore\":\"b.p12\",\"keyStorePassword\":\"" + STORE_PASS
                + "\",\"keyPassword\":\"   \"},"
                + "{\"host\":\"c.example\",\"keyStore\":\"c.p12\",\"keyStorePassword\":\"" + STORE_PASS
                + "\",\"keyPassword\":null},"
                + "{\"host\":\"d.example\",\"keyStore\":\"d.p12\",\"keyStorePassword\":\"" + STORE_PASS
                + "\"},"
                + "{\"host\":\"e.example\",\"keyStore\":\"e.p12\",\"keyStorePassword\":\"" + STORE_PASS
                + "\",\"keyPassword\":\"  keep  \"}]}";
        ConnectorConfig cfg = parse(tls);
        assertThat(cfg.tls().sni()).hasSize(5);
        for (int i = 0; i < 4; i++) {
            assertThat(cfg.tls().sni().get(i).keyPassword()).as("sni[%d]", i).isEqualTo(STORE_PASS);
        }
        assertThat(cfg.tls().sni().get(4).keyPassword()).isEqualTo("  keep  ");
    }
}
