package com.openweb.owc.monitor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigException;
import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

/**
 * {@code management.jmx.*} 配置解析/校验单测（不启动 RMI）。
 */
class RemoteJmxConfigTest {

    @TempDir
    Path tempDir;

    private Path baseDir;

    private void writeFixture(String json) throws Exception {
        baseDir = tempDir.resolve("base");
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("jmx.password"), "admin admin-secret\n", StandardCharsets.UTF_8);
        Files.writeString(conf.resolve("jmx.access"), "admin readwrite\n", StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("server.json"), json, StandardCharsets.UTF_8);
    }

    private RemoteJmxConfig parse() throws Exception {
        ConfigNode root = JsonConfigManager.create(baseDir.resolve("server.json"), Map.of()).root();
        return RemoteJmxConfig.from(root, baseDir);
    }

    @Test
    void disabledByDefault() throws Exception {
        writeFixture("{}");
        RemoteJmxConfig cfg = parse();
        assertThat(cfg.enabled()).isFalse();
    }

    @Test
    void enabledRequiresPasswordAndAccessFiles() throws Exception {
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true}}}");
        assertThatThrownBy(this::parse)
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("management.jmx.passwordFile");

        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"passwordFile\": \"conf/jmx.password\"}}}");
        assertThatThrownBy(this::parse)
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("management.jmx.accessFile");

        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"passwordFile\": \"conf/nope\", "
                + "\"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse)
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("management.jmx.passwordFile")
                .hasMessageContaining("not found");
    }

    @Test
    void validatesPortsAndRmiPort() throws Exception {
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"port\": 0, "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse).isInstanceOf(ConfigException.class).hasMessageContaining("1..65535");

        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"port\": 70000, "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse).isInstanceOf(ConfigException.class).hasMessageContaining("1..65535");

        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"port\": 19099, \"rmiPort\": 19099, "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse)
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("must differ from management.jmx.port");

        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"port\": 19099, \"rmiPort\": 0, "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse).isInstanceOf(ConfigException.class).hasMessageContaining("rmiPort");
    }

    @Test
    void nonLoopbackBindRequiresTls() throws Exception {
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"bind\": \"0.0.0.0\", "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse)
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("non-loopback")
                .hasMessageContaining("management.jmx.ssl=true");
    }

    @Test
    void tlsRequiresKeyStorePasswordAndTrustStoreWhenClientAuthNeed() throws Exception {
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"ssl\": true, "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse).isInstanceOf(ConfigException.class)
                .hasMessageContaining("management.jmx.keyStore");

        Files.writeString(baseDir.resolve("conf").resolve("jmx.p12"), "not-a-keystore");
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"ssl\": true, "
                + "\"keyStore\": \"conf/jmx.p12\", "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse).isInstanceOf(ConfigException.class)
                .hasMessageContaining("management.jmx.keyStorePassword");

        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"ssl\": true, "
                + "\"keyStore\": \"conf/jmx.p12\", \"keyStorePassword\": \"spass\", \"clientAuth\": \"need\", "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse).isInstanceOf(ConfigException.class)
                .hasMessageContaining("trustStore");

        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"ssl\": true, "
                + "\"keyStore\": \"conf/jmx.p12\", \"keyStorePassword\": \"spass\", \"clientAuth\": \"want\", "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        assertThatThrownBy(this::parse).isInstanceOf(ConfigException.class)
                .hasMessageContaining("clientAuth must be none|need");
    }

    @Test
    void resolvesRelativeFilesAndBuildsServiceUrl() throws Exception {
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"bind\": \"127.0.0.1\", "
                + "\"port\": 19099, \"rmiPort\": 19100, "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        RemoteJmxConfig cfg = parse();
        assertThat(cfg.enabled()).isTrue();
        assertThat(cfg.bind()).isEqualTo("127.0.0.1");
        assertThat(cfg.port()).isEqualTo(19099);
        assertThat(cfg.rmiPort()).isEqualTo(19100);
        assertThat(cfg.ssl()).isFalse();
        assertThat(cfg.passwordFile()).isAbsolute().exists();
        assertThat(cfg.accessFile()).isAbsolute().exists();
        assertThat(cfg.passwordFile()).isEqualTo(baseDir.resolve("conf/jmx.password").toAbsolutePath().normalize());
        assertThat(cfg.serviceUrl())
                .isEqualTo("service:jmx:rmi://127.0.0.1:19100/jndi/rmi://127.0.0.1:19099/jmxrmi");
    }

    @Test
    void defaultRmiPortIsPortPlusOneAndWildcardHostUsesLoopbackInUrl() throws Exception {
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"bind\": \"0.0.0.0\", \"ssl\": true, "
                + "\"keyStore\": \"conf/jmx.p12\", \"keyStorePassword\": \"spass\", \"port\": 19099, "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        Files.writeString(baseDir.resolve("conf").resolve("jmx.p12"), "not-a-keystore");
        RemoteJmxConfig cfg = parse();
        assertThat(cfg.rmiPort()).isEqualTo(19100);
        assertThat(cfg.serviceUrl())
                .isEqualTo("service:jmx:rmi://127.0.0.1:19100/jndi/rmi://127.0.0.1:19099/jmxrmi");
    }

    // ------------------------------------------------------------------
    // OWC-CONFIG2 §3.1：keyPassword 空串/纯空白回退 keyStorePassword
    // ------------------------------------------------------------------

    private RemoteJmxConfig parseTlsWithKeyPassword(String keyPasswordFragment) throws Exception {
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"ssl\": true, "
                + "\"keyStore\": \"conf/jmx.p12\", \"keyStorePassword\": \"spass\"" + keyPasswordFragment + ", "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        Files.writeString(baseDir.resolve("conf").resolve("jmx.p12"), "not-a-keystore");
        return parse();
    }

    @Test
    void keyPasswordEmptyOrBlankFallsBackToKeyStorePassword() throws Exception {
        assertThat(parseTlsWithKeyPassword("").keyPassword()).isEqualTo("spass");
        assertThat(parseTlsWithKeyPassword(",\"keyPassword\": null").keyPassword()).isEqualTo("spass");
        assertThat(parseTlsWithKeyPassword(",\"keyPassword\": \"\"").keyPassword()).isEqualTo("spass");
        assertThat(parseTlsWithKeyPassword(",\"keyPassword\": \"   \"").keyPassword()).isEqualTo("spass");
        assertThat(parseTlsWithKeyPassword(",\"keyPassword\": \"\\t\\n \"").keyPassword()).isEqualTo("spass");
    }

    @Test
    void nonBlankKeyPasswordIsPreservedWithoutTrimming() throws Exception {
        assertThat(parseTlsWithKeyPassword(",\"keyPassword\": \"  Spaced Key  \"").keyPassword())
                .isEqualTo("  Spaced Key  ");
        assertThat(parseTlsWithKeyPassword(",\"keyPassword\": \"wrong-pass\"").keyPassword())
                .isEqualTo("wrong-pass");
    }

    @Test
    void blankKeyPasswordDoesNotRelaxRequiredKeyStorePassword() throws Exception {
        writeFixture("{\"management\": {\"jmx\": {\"enabled\": true, \"ssl\": true, "
                + "\"keyStore\": \"conf/jmx.p12\", \"keyPassword\": \"   \", "
                + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}");
        Files.writeString(baseDir.resolve("conf").resolve("jmx.p12"), "not-a-keystore");
        assertThatThrownBy(this::parse).isInstanceOf(ConfigException.class)
                .hasMessageContaining("management.jmx.keyStorePassword");
    }
}
