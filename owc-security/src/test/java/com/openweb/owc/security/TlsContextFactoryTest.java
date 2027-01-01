package com.openweb.owc.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TlsContextFactoryTest {

    @TempDir
    Path tempDir;

    private TlsConfig.Builder validConfig(Path keystore) {
        return TlsConfig.builder()
                .keyStorePath(keystore.toString())
                .keyStorePassword("S3cure-Passw0rd!")
                .protocols(List.of("TLSv1.3", "TLSv1.2"));
    }

    @Test
    void buildsSslContextAndServerEngineFromPkcs12() throws Exception {
        Path keystore = tempDir.resolve("keystore.p12");
        TestKeyStores.generate(keystore, "S3cure-Passw0rd!");
        assertThat(Files.size(keystore)).isGreaterThan(0);

        TlsConfig config = validConfig(keystore).hsts(true).build();
        TlsContextFactory.validate(config);
        SSLContext context = new TlsContextFactory().create(config, tempDir);
        assertThat(context).isNotNull();

        SSLEngine engine = TlsContextFactory.createServerEngine(context, config);
        assertThat(engine.getUseClientMode()).isFalse();
        assertThat(engine.getEnabledProtocols()).containsExactlyInAnyOrder("TLSv1.3", "TLSv1.2");
    }

    @Test
    void rejectsProtocolsOutsideWhitelist() {
        TlsConfig config = validConfig(tempDir.resolve("k.p12"))
                .protocols(List.of("TLSv1.1", "TLSv1.2")).build();
        assertThatThrownBy(() -> TlsContextFactory.validate(config))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("协议");
    }

    @Test
    void rejectsWeakCipherSuites() {
        TlsConfig config = validConfig(tempDir.resolve("k.p12"))
                .cipherSuites(List.of("TLS_RSA_WITH_NULL_SHA")).build();
        assertThatThrownBy(() -> TlsContextFactory.validate(config))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("弱算法");
    }

    @Test
    void rejectsDefaultOrMissingPassword() {
        TlsConfig defaultPassword = TlsConfig.builder()
                .keyStorePath(tempDir.resolve("k.p12").toString())
                .keyStorePassword("changeit").build();
        assertThatThrownBy(() -> TlsContextFactory.validate(defaultPassword))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("默认");

        TlsConfig noPassword = TlsConfig.builder()
                .keyStorePath(tempDir.resolve("k.p12").toString()).build();
        assertThatThrownBy(() -> TlsContextFactory.validate(noPassword))
                .isInstanceOf(IllegalArgumentException.class);

        TlsConfig noStore = TlsConfig.builder().keyStorePassword("S3cure-Passw0rd!").build();
        assertThatThrownBy(() -> TlsContextFactory.validate(noStore))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void createFailsForMissingKeystore() {
        TlsConfig config = validConfig(tempDir.resolve("missing.p12")).build();
        assertThatThrownBy(() -> new TlsContextFactory().create(config, tempDir))
                .isInstanceOf(java.io.IOException.class);
    }

    @Test
    void defaultPasswordHeuristics() {
        assertThat(TlsContextFactory.isDefaultPassword("changeit")).isTrue();
        assertThat(TlsContextFactory.isDefaultPassword("password")).isTrue();
        assertThat(TlsContextFactory.isDefaultPassword("")).isTrue();
        assertThat(TlsContextFactory.isDefaultPassword(null)).isTrue();
        assertThat(TlsContextFactory.isDefaultPassword("S3cure-Passw0rd!")).isFalse();
    }

    // ------------------------------------------------------------------
    // OWC-CONFIG2 §3.1：keyPassword 空串/纯空白回退 keyStorePassword
    // ------------------------------------------------------------------

    @Test
    void blankKeyPasswordFallsBackWhenKeypassMatchesStorepass() throws Exception {
        String pass = "S3cure-Passw0rd!";
        Path keystore = tempDir.resolve("same-pass.p12");
        TestKeyStores.generate(keystore, pass);

        for (String blank : new String[] {"", "   ", "\t\n "}) {
            TlsConfig config = validConfig(keystore).keyPassword(blank).build();
            TlsContextFactory.validate(config);
            SSLContext context = new TlsContextFactory().create(config, tempDir);
            assertThat(context).as("keyPassword=%s", quote(blank)).isNotNull();
            assertThat(TlsContextFactory.createServerEngine(context, config)).isNotNull();
        }
    }

    @Test
    void blankKeyPasswordFallsBackForSniKeystores() throws Exception {
        String pass = "S3cure-Passw0rd!";
        Path def = tempDir.resolve("sni-def.p12");
        Path a = tempDir.resolve("sni-a.p12");
        TestKeyStores.generate(def, pass, "localhost");
        TestKeyStores.generate(a, pass, "a.example");

        for (String blank : new String[] {"", "   "}) {
            TlsConfig config = validConfig(def)
                    .sni(List.of(TlsSniConfig.builder().host("a.example").keyStorePath(a.toString())
                            .keyStorePassword(pass).keyPassword(blank).build()))
                    .build();
            TlsContextFactory.validate(config);
            assertThat(new TlsContextFactory().create(config, tempDir))
                    .as("sni keyPassword=%s", quote(blank)).isNotNull();
        }
    }

    @Test
    void explicitWrongNonBlankKeyPasswordStillFails() throws Exception {
        Path keystore = tempDir.resolve("wrong-keypass.p12");
        TestKeyStores.generate(keystore, "S3cure-Passw0rd!");
        TlsConfig config = validConfig(keystore).keyPassword("Wrong-Passw0rd!").build();
        TlsContextFactory.validate(config);
        assertThatThrownBy(() -> new TlsContextFactory().create(config, tempDir))
                .isInstanceOf(java.security.GeneralSecurityException.class);
    }

    @Test
    void nonBlankKeyPasswordWithSpacesIsNotTrimmed() throws Exception {
        String spacedPass = " Spaced Pass ";
        Path keystore = tempDir.resolve("spaced-pass.p12");
        TestKeyStores.generate(keystore, spacedPass);
        TlsConfig config = TlsConfig.builder()
                .keyStorePath(keystore.toString())
                .keyStorePassword(spacedPass)
                .keyPassword(spacedPass)
                .protocols(List.of("TLSv1.3", "TLSv1.2"))
                .build();
        TlsContextFactory.validate(config);
        assertThat(new TlsContextFactory().create(config, tempDir)).isNotNull();
    }

    private static String quote(String value) {
        return "\"" + value.replace("\t", "\\t").replace("\n", "\\n") + "\"";
    }
}
