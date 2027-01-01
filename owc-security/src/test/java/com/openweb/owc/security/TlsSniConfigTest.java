package com.openweb.owc.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TLS SNI 多证书配置/匹配/校验（2026-12-26）。
 */
class TlsSniConfigTest {

    private static final String PASS = "S3cure-Passw0rd!";

    @TempDir
    Path tempDir;

    @Test
    void normalizesHostCaseAndTrailingDot() {
        assertThat(TlsSniConfig.normalizeAndValidateHost("A.Example.COM")).isEqualTo("a.example.com");
        assertThat(TlsSniConfig.normalizeAndValidateHost("a.example.com.")).isEqualTo("a.example.com");
        assertThat(TlsSniConfig.normalizeAndValidateHost("*.Example.com")).isEqualTo("*.example.com");
        assertThat(TlsSniConfig.normalizeAndValidateHost("xn--fsqu00a.example")).isEqualTo("xn--fsqu00a.example");
    }

    @Test
    void rejectsInvalidHosts() {
        for (String bad : List.of("", "  ", "bad_host.example", "*.com", "-a.example", "a-.example",
                "a..example", "127.0.0.1", "::1", "a b.example", "例子.example", "*.*.example.com")) {
            assertThatThrownBy(() -> TlsSniConfig.normalizeAndValidateHost(bad))
                    .as("host=" + bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void matchesExactAndSingleLabelWildcard() {
        assertThat(TlsSniConfig.matches("a.example.com", "a.example.com")).isTrue();
        assertThat(TlsSniConfig.matches("a.example.com", "b.example.com")).isFalse();
        assertThat(TlsSniConfig.matches("*.example.com", "a.example.com")).isTrue();
        assertThat(TlsSniConfig.matches("*.example.com", "example.com")).isFalse();
        assertThat(TlsSniConfig.matches("*.example.com", "a.b.example.com")).isFalse();
        assertThat(TlsSniConfig.matches("*.example.com", "notexample.com")).isFalse();
        assertThat(TlsSniConfig.matches("*.a.example.com", "x.a.example.com")).isTrue();
    }

    @Test
    void validateRejectsDuplicateHostsDefaultPasswordAndMissingKeystore() {
        Path def = tempDir.resolve("def.p12");
        Path a = tempDir.resolve("a.p12");
        TlsConfig base = TlsConfig.builder()
                .keyStorePath(def.toString())
                .keyStorePassword(PASS)
                .sni(List.of(TlsSniConfig.builder().host("a.example").keyStorePath(a.toString())
                        .keyStorePassword(PASS).build()))
                .build();
        TlsContextFactory.validate(base); // 静态校验通过（文件存在性由 create 检查）

        TlsConfig duplicate = TlsConfig.builder()
                .keyStorePath(def.toString())
                .keyStorePassword(PASS)
                .sni(List.of(
                        TlsSniConfig.builder().host("a.example").keyStorePath(a.toString())
                                .keyStorePassword(PASS).build(),
                        TlsSniConfig.builder().host("A.Example").keyStorePath(a.toString())
                                .keyStorePassword(PASS).build()))
                .build();
        assertThatThrownBy(() -> TlsContextFactory.validate(duplicate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("重复");

        TlsConfig defaultPass = TlsConfig.builder()
                .keyStorePath(def.toString())
                .keyStorePassword(PASS)
                .sni(List.of(TlsSniConfig.builder().host("a.example").keyStorePath(a.toString())
                        .keyStorePassword("changeit").build()))
                .build();
        assertThatThrownBy(() -> TlsContextFactory.validate(defaultPass))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("默认");

        TlsConfig missingPassword = TlsConfig.builder()
                .keyStorePath(def.toString())
                .keyStorePassword(PASS)
                .sni(List.of(TlsSniConfig.builder().host("a.example").keyStorePath(a.toString()).build()))
                .build();
        assertThatThrownBy(() -> TlsContextFactory.validate(missingPassword))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("keyStorePassword");

        assertThatThrownBy(() -> TlsSniConfig.builder().host("bad_host")
                .keyStorePath(a.toString()).keyStorePassword(PASS).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keyPasswordFallsBackToStorePasswordWhenNullOrBlank() {
        TlsSniConfig absent = TlsSniConfig.builder().host("a.example")
                .keyStorePath("a.p12").keyStorePassword(PASS).build();
        assertThat(absent.keyPassword()).isEqualTo(PASS);
        assertThat(sniWithKeyPassword("").keyPassword()).isEqualTo(PASS);
        assertThat(sniWithKeyPassword("   ").keyPassword()).isEqualTo(PASS);
        assertThat(sniWithKeyPassword("\t\n ").keyPassword()).isEqualTo(PASS);
    }

    @Test
    void nonBlankKeyPasswordIsKeptVerbatimWithoutTrimming() {
        assertThat(sniWithKeyPassword("  Spaced Key  ").keyPassword()).isEqualTo("  Spaced Key  ");
    }

    private static TlsSniConfig sniWithKeyPassword(String keyPassword) {
        return TlsSniConfig.builder().host("a.example")
                .keyStorePath("a.p12").keyStorePassword(PASS).keyPassword(keyPassword).build();
    }

    @Test
    void buildsSslContextWithSniKeyManagers() throws Exception {
        Path def = tempDir.resolve("def.p12");
        Path a = tempDir.resolve("a.p12");
        Path wildcard = tempDir.resolve("wild.p12");
        TestKeyStores.generate(def, PASS, "localhost");
        TestKeyStores.generate(a, PASS, "a.example");
        TestKeyStores.generate(wildcard, PASS, "x.wild.example");

        TlsConfig config = TlsConfig.builder()
                .keyStorePath(def.toString())
                .keyStorePassword(PASS)
                .sni(List.of(
                        TlsSniConfig.builder().host("a.example").keyStorePath(a.toString())
                                .keyStorePassword(PASS).build(),
                        TlsSniConfig.builder().host("*.wild.example").keyStorePath(wildcard.toString())
                                .keyStorePassword(PASS).keyPassword(PASS).build()))
                .build();
        TlsContextFactory.validate(config);
        assertThat(new TlsContextFactory().create(config, tempDir)).isNotNull();
        assertThat(config.sni()).hasSize(2);
        assertThat(config.sni().get(1).wildcard()).isTrue();
    }
}
