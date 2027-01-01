package com.openweb.owc.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

class SecurityChecklistTest {

    @TempDir
    Path tempDir;

    private ConfigNode config(String json) throws Exception {
        Path file = tempDir.resolve("cfg-" + System.nanoTime() + ".json");
        Files.writeString(file, json);
        return JsonConfigManager.create(file).root();
    }

    private void goodBaseDir() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.setPosixFilePermissions(conf, EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        Path users = conf.resolve("mgmt-users");
        Files.writeString(users, "admin:admin:pbkdf2$500$AA$BB\n");
        Files.setPosixFilePermissions(users, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
    }

    private static boolean passed(List<CheckResult> results, String id) {
        return results.stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow().passed();
    }

    private static List<String> blockingIds(List<CheckResult> results) {
        return results.stream().filter(CheckResult::blocking).map(CheckResult::id).toList();
    }

    private static List<String> warningIds(List<CheckResult> results) {
        return results.stream().filter(CheckResult::warning).map(CheckResult::id).toList();
    }

    private static final String GOOD_CONFIG = """
            {
              "server": { "name": "OpenWeb Container", "showServerInfo": false, "development": false },
              "connectors": [ { "name": "http", "port": 8080, "bind": "0.0.0.0", "protocol": "HTTP/1.1" } ],
              "limits": { "maxConnections": 8192, "acceptCount": 100, "maxThreads": 200,
                          "connectionTimeoutMs": 60000, "headerTimeoutMs": 20000, "writeTimeoutMs": 60000,
                          "maxKeepAliveRequests": 100, "maxRequestLineSize": 8192, "maxHeaderSize": 16384,
                          "maxHeaderCount": 100, "maxRequestBodySize": 10485760 },
              "session": { "cookieName": "JSESSIONID", "timeoutMin": 30, "httpOnly": true, "sameSite": "Lax" },
              "management": { "bind": "127.0.0.1", "port": 9080, "auth": "token", "rateLimitPerSec": 10, "audit": true }
            }
            """;

    @Test
    void secureDefaultConfigurationPassesAllChecks() throws Exception {
        goodBaseDir();
        List<CheckResult> results = SecurityChecklist.evaluate(config(GOOD_CONFIG), tempDir);

        assertThat(blockingIds(results)).isEmpty();
        assertThat(warningIds(results)).isEmpty();
        assertThat(results).isNotEmpty();
        assertThat(results.stream().map(CheckResult::id))
                .contains("M-01", "M-02", "M-03", "M-04", "M-05", "M-06",
                        "H-01", "H-02", "H-03", "H-04", "H-07", "H-08", "H-09", "H-10",
                        "S-01", "S-02", "S-03", "S-04", "S-05", "S-06", "D-01", "D-06");
        assertThat(passed(results, "M-01")).isTrue();
        assertThat(passed(results, "S-01")).isTrue();
    }

    @Test
    void insecureConfigurationProducesBlockingErrors() throws Exception {
        Files.createDirectories(tempDir.resolve("conf")); // 无 mgmt-users → M-03 也应阻断
        String bad = """
                {
                  "server": { "development": true, "showServerInfo": true, "allowTrace": true, "directoryListing": true },
                  "limits": { "headerTimeoutMs": 0, "writeTimeoutMs": 0, "maxThreads": 0, "maxConnections": 0 },
                  "session": { "httpOnly": false, "timeoutMin": 0, "sameSite": "None" },
                  "management": { "bind": "0.0.0.0", "auth": "none", "audit": false, "rateLimitPerSec": 0 },
                  "connectors": [ { "name": "http", "port": 8080, "bind": "0.0.0.0" } ]
                }
                """;
        List<CheckResult> results = SecurityChecklist.evaluate(config(bad), tempDir);
        List<String> blocking = blockingIds(results);

        // OWC-CONFIG2：H-04/H-07/S-04 为恒定校验（删键后不可关闭）；H-08 降为 WARN（D3 诊断模式）；
        // H-09/H-10/D-06/S-05/S-06 来自共享 StartupConfigValidator。
        assertThat(blocking).contains("M-01", "M-02", "M-03", "M-05", "H-02", "H-03", "H-09",
                "S-01", "S-03", "S-06");
        assertThat(blocking).doesNotContain("H-04", "H-07", "H-08", "S-04");
        assertThat(warningIds(results)).contains("M-04", "M-06", "H-05", "H-08", "S-02");
    }

    @Test
    void remoteManagementWithTlsIsAccepted() throws Exception {
        goodBaseDir();
        // OWC-CONFIG2 P0（M-04 修正）：只认真实 management.tls.keyStore，不再认伪键 tls.enabled。
        String json = GOOD_CONFIG.replace("\"bind\": \"127.0.0.1\"",
                "\"bind\": \"0.0.0.0\", \"allowRemote\": true, \"tls\": { \"keyStore\": \"conf/mgmt.p12\" }");
        List<CheckResult> results = SecurityChecklist.evaluate(config(json), tempDir);
        assertThat(passed(results, "M-01")).isTrue();
        assertThat(passed(results, "M-04")).isTrue();
        assertThat(blockingIds(results)).isEmpty();
    }

    @Test
    void tlsConnectorWithWeakSettingsIsBlocked() throws Exception {
        goodBaseDir();
        String badTls = GOOD_CONFIG.replace(
                "\"connectors\": [ { \"name\": \"http\", \"port\": 8080, \"bind\": \"0.0.0.0\", \"protocol\": \"HTTP/1.1\" } ]",
                "\"connectors\": [ { \"name\": \"https\", \"port\": 8443, \"bind\": \"0.0.0.0\", \"protocol\": \"HTTP/1.1\","
                        + " \"tls\": { \"keyStore\": \"conf/keystore.p12\", \"keyStorePassword\": \"changeit\","
                        + " \"protocols\": [\"TLSv1.0\", \"TLSv1.2\"], \"hsts\": false } } ]");
        List<CheckResult> results = SecurityChecklist.evaluate(config(badTls), tempDir);

        assertThat(passed(results, "T-01")).isFalse();
        assertThat(passed(results, "T-03")).isFalse();
        assertThat(passed(results, "T-06")).isFalse();
        assertThat(blockingIds(results)).contains("T-01", "T-03");
        assertThat(warningIds(results)).contains("T-06");
    }

    @Test
    void tlsConnectorWithValidKeystorePasses() throws Exception {
        goodBaseDir();
        Path conf = tempDir.resolve("conf");
        Path keystore = conf.resolve("keystore.p12");
        TestKeyStores.generate(keystore, "S3cure-Passw0rd!");
        Files.setPosixFilePermissions(keystore, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));

        String goodTls = GOOD_CONFIG.replace(
                "\"connectors\": [ { \"name\": \"http\", \"port\": 8080, \"bind\": \"0.0.0.0\", \"protocol\": \"HTTP/1.1\" } ]",
                "\"connectors\": [ { \"name\": \"https\", \"port\": 8443, \"bind\": \"0.0.0.0\", \"protocol\": \"HTTP/1.1\","
                        + " \"tls\": { \"keyStore\": \"conf/keystore.p12\", \"keyStorePassword\": \"S3cure-Passw0rd!\","
                        + " \"protocols\": [\"TLSv1.2\", \"TLSv1.3\"], \"hsts\": true } } ]");
        List<CheckResult> results = SecurityChecklist.evaluate(config(goodTls), tempDir);

        assertThat(blockingIds(results)).isEmpty();
        assertThat(warningIds(results)).isEmpty();
        assertThat(passed(results, "T-01")).isTrue();
        assertThat(passed(results, "T-05")).isTrue();
    }

    @Test
    void lackingBaseDirSkipsFileChecksGracefully() throws Exception {
        List<CheckResult> results = SecurityChecklist.evaluate(config(GOOD_CONFIG), null);
        assertThat(blockingIds(results)).isEmpty();
        assertThat(passed(results, "M-03")).isTrue();
    }
    @Test
    void tlsSniEntriesAreCheckedByKeystoreChecks() throws Exception {
        goodBaseDir();
        Path conf = tempDir.resolve("conf");
        Path def = conf.resolve("keystore.p12");
        Path a = conf.resolve("a.p12");
        TestKeyStores.generate(def, "S3cure-Passw0rd!", "localhost");
        TestKeyStores.generate(a, "S3cure-Passw0rd!", "a.example");
        for (Path ks : List.of(def, a)) {
            Files.setPosixFilePermissions(ks, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        }
        String connector = "\"connectors\": [ { \"name\": \"https\", \"port\": 8443, \"bind\": \"0.0.0.0\", "
                + "\"protocol\": \"HTTP/1.1\", \"tls\": { \"keyStore\": \"conf/keystore.p12\", "
                + "\"keyStorePassword\": \"S3cure-Passw0rd!\", \"protocols\": [\"TLSv1.2\", \"TLSv1.3\"], "
                + "\"hsts\": true, \"sni\": [ %s ] } } ]";
        String badConnector = "\"connectors\": [ { \"name\": \"http\", \"port\": 8080, \"bind\": \"0.0.0.0\", \"protocol\": \"HTTP/1.1\" } ]";
        String goodConnector = "\"connectors\": [ { \"name\": \"http\", \"port\": 8080, \"bind\": \"0.0.0.0\", \"protocol\": \"HTTP/1.1\" } ]";

        String goodSni = "{ \"host\": \"a.example\", \"keyStore\": \"conf/a.p12\", "
                + "\"keyStorePassword\": \"S3cure-Passw0rd!\" }";
        String good = GOOD_CONFIG.replace(badConnector, connector.formatted(goodSni));
        List<CheckResult> okResults = SecurityChecklist.evaluate(config(good), tempDir);
        assertThat(blockingIds(okResults)).isEmpty();
        assertThat(passed(okResults, "T-03")).isTrue();
        assertThat(passed(okResults, "T-05")).isTrue();

        // SNI keyStore 缺失 → T-03 阻断
        String missingSni = "{ \"host\": \"b.example\", \"keyStore\": \"conf/missing.p12\", "
                + "\"keyStorePassword\": \"S3cure-Passw0rd!\" }";
        List<CheckResult> missingResults = SecurityChecklist.evaluate(
                config(GOOD_CONFIG.replace(badConnector, connector.formatted(missingSni))), tempDir);
        assertThat(passed(missingResults, "T-03")).isFalse();
        assertThat(passed(missingResults, "T-05")).isFalse();
        assertThat(blockingIds(missingResults)).contains("T-03");

        // SNI host 非法 → T-03 阻断
        String badHostSni = "{ \"host\": \"bad_host.example\", \"keyStore\": \"conf/a.p12\", "
                + "\"keyStorePassword\": \"S3cure-Passw0rd!\" }";
        List<CheckResult> badHostResults = SecurityChecklist.evaluate(
                config(GOOD_CONFIG.replace(badConnector, connector.formatted(badHostSni))), tempDir);
        assertThat(passed(badHostResults, "T-03")).isFalse();
        assertThat(blockingIds(badHostResults)).contains("T-03");
    }

}
