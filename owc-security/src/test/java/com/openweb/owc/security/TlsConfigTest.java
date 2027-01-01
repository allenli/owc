package com.openweb.owc.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * {@link TlsConfig} 访问器归一化（OWC-CONFIG2 §3.1）：keyPassword 空串/纯空白回退 keyStorePassword，
 * 非空口令原样保留（不 trim）。
 */
class TlsConfigTest {

    private static final String STORE_PASS = "S3cure-Passw0rd!";

    private TlsConfig withKeyPassword(String keyPassword) {
        return TlsConfig.builder()
                .keyStorePath("keystore.p12")
                .keyStorePassword(STORE_PASS)
                .keyPassword(keyPassword)
                .build();
    }

    @Test
    void keyPasswordFallsBackToKeyStorePasswordWhenNullOrBlank() {
        assertThat(withKeyPassword(null).keyPassword()).isEqualTo(STORE_PASS);
        assertThat(withKeyPassword("").keyPassword()).isEqualTo(STORE_PASS);
        assertThat(withKeyPassword("   ").keyPassword()).isEqualTo(STORE_PASS);
        assertThat(withKeyPassword("\t\n ").keyPassword()).isEqualTo(STORE_PASS);
    }

    @Test
    void nonBlankKeyPasswordIsKeptVerbatimWithoutTrimming() {
        assertThat(withKeyPassword("  Spaced Key  ").keyPassword()).isEqualTo("  Spaced Key  ");
        assertThat(withKeyPassword("wrong-pass").keyPassword()).isEqualTo("wrong-pass");
    }
}
