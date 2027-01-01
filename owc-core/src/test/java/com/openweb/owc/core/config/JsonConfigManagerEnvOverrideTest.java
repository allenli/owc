package com.openweb.owc.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWC_ 前缀环境变量直映射覆盖（{@link JsonConfigManager#create(Path, Map)} 注入 env 表）。
 *
 * <p>映射规则：OWC_ 前缀 → 按 _ 分段 → 对象键忽略大小写/下划线/连字符匹配（camelCase、kebab-case 均可）、
 * 数组用数字下标；只覆盖已存在的标量键；目标类型由 JSON 原值决定；未知键/非法值/对象数组目标 fail-fast。</p>
 */
class JsonConfigManagerEnvOverrideTest {

    @TempDir
    Path tempDir;

    private static final String BASE_JSON = """
            {
              "server": { "name": "base", "port": 8080, "development": false, "shutdownGracePeriodSec": 30 },
              "connectors": [
                { "name": "http", "port": 8080, "bind": "0.0.0.0" },
                { "name": "https", "port": 8443 }
              ],
              "host": { "autoDeploy": true, "deployCheckIntervalSec": 10, "unpackWars": true },
              "management": { "enabled": false, "port": 9080, "tls": { "keyStore": "conf/a.p12" } },
              "jsp": { "taglib": { "max-tld-bytes": 1048576 } },
              "waf": { "enabled": false, "block": { "status": 403 } },
              "session": { "timeoutMin": 30 },
              "limits": { "maxThreads": 200, "ratio": 1.5 }
            }
            """;

    private Path write(String content) throws Exception {
        Path file = tempDir.resolve("server.json");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    void overridesScalarKeysWithJsonOriginalTypes() throws Exception {
        Path file = write(BASE_JSON);
        Map<String, String> env = new HashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("OWC_SERVER_NAME", "prod-1");
        env.put("OWC_SERVER_PORT", "9090");
        env.put("OWC_SERVER_DEVELOPMENT", "true");
        env.put("OWC_SERVER_SHUTDOWN_GRACE_PERIOD_SEC", "45");
        env.put("OWC_CONNECTORS_0_PORT", "8181");
        env.put("OWC_CONNECTORS_1_PORT", "8787");
        env.put("OWC_HOST_AUTO_DEPLOY", "false");
        env.put("OWC_WAF_ENABLED", "true");
        env.put("OWC_WAF_BLOCK_STATUS", "418");
        env.put("OWC_JSP_TAGLIB_MAX_TLD_BYTES", "2048");
        env.put("OWC_LIMITS_RATIO", "2.25");
        env.put("OWC_SESSION_TIMEOUT_MIN", "60");
        env.put("OWC_MANAGEMENT_TLS_KEY_STORE", "conf/b.p12");
        env.put("OWC_MANAGEMENT_ENABLED", "TRUE");

        ConfigNode root = JsonConfigManager.create(file, env).root();

        assertThat(root.text("server.name", null)).isEqualTo("prod-1");
        assertThat(root.number("server.port", -1)).isEqualTo(9090);
        assertThat(root.flag("server.development", false)).isTrue();
        assertThat(root.number("server.shutdownGracePeriodSec", -1)).isEqualTo(45);
        List<ConfigNode> connectors = root.children("connectors");
        assertThat(connectors).hasSize(2);
        assertThat(connectors.get(0).number("port", -1)).isEqualTo(8181);
        assertThat(connectors.get(1).number("port", -1)).isEqualTo(8787);
        assertThat(connectors.get(0).text("bind", null)).isEqualTo("0.0.0.0");
        assertThat(root.flag("host.autoDeploy", true)).isFalse();
        assertThat(root.number("host.deployCheckIntervalSec", -1)).isEqualTo(10);
        assertThat(root.flag("waf.enabled", false)).isTrue();
        assertThat(root.number("waf.block.status", -1)).isEqualTo(418);
        assertThat(root.number("jsp.taglib.max-tld-bytes", -1)).isEqualTo(2048);
        assertThat(root.child("limits").doubleNumber("ratio", 0)).isEqualTo(2.25);
        assertThat(root.number("session.timeoutMin", -1)).isEqualTo(60);
        assertThat(root.text("management.tls.keyStore", null)).isEqualTo("conf/b.p12");
        assertThat(root.flag("management.enabled", false)).isTrue();
    }

    @Test
    void envOverridesWinOverFileAndInterpolationOrderIsDefined() throws Exception {
        String json = """
                {
                  "server": { "name": "${ENV:MISSING_XYZ}", "port": 8080 },
                  "connectors": [ { "name": "${ENV:MISSING_ABC}", "port": 8080 } ],
                  "session": { "timeoutMin": 30 }
                }
                """;
        Path file = write(json);
        Map<String, String> env = new HashMap<>();
        env.put("OWC_SERVER_NAME", "from-env");
        // OWC_ 覆盖后的字符串仍会走 ${ENV:...} 插值（取自同一 env 表）
        env.put("OWC_CONNECTORS_0_NAME", "${ENV:OTHER}");
        env.put("OTHER", "resolved");
        // 未被 OWC_ 覆盖的 ${ENV:...} 照常插值
        env.put("SESSION_TIMEOUT_IGNORED", "30");

        ConfigNode root = JsonConfigManager.create(file, env).root();

        assertThat(root.text("server.name", null)).isEqualTo("from-env");
        assertThat(root.children("connectors").get(0).text("name", null)).isEqualTo("resolved");
    }

    @Test
    void stringTargetsAreNotTypeSniffed() throws Exception {
        Path file = write(BASE_JSON);
        Map<String, String> env = Map.of(
                "OWC_SERVER_NAME", "123",
                "OWC_MANAGEMENT_TLS_KEY_STORE", "true");
        ConfigNode root = JsonConfigManager.create(file, env).root();
        assertThat(root.text("server.name", null)).isEqualTo("123");
        assertThat(root.text("management.tls.keyStore", null)).isEqualTo("true");
    }

    @Test
    void nonOwcAndReservedRuntimeEnvAreIgnored() throws Exception {
        Path file = write(BASE_JSON);
        Map<String, String> env = new HashMap<>();
        env.put("SERVER_PORT", "1234");
        env.put("OWC", "not-a-config-key");
        env.put("OWC_TOKEN", "cli-token");
        env.put("OWC_MGMT_URL", "http://127.0.0.1:9080");
        env.put("OWC_HOME", "/opt/owc");
        env.put("OWC_JAVA_HOME", "/opt/java");
        env.put("OWC_MAVEN_HOME", "/opt/maven");
        env.put("OWC_SKIP_ADMIN_HINT", "1");
        env.put("OWC_CODESIGN_IDENTITY", "Developer ID");
        env.put("UNRELATED_OWC_SERVER_PORT", "1");
        ConfigNode root = JsonConfigManager.create(file, env).root();
        assertThat(root.number("server.port", -1)).isEqualTo(8080);
        assertThat(root.text("server.name", null)).isEqualTo("base");
    }

    @Test
    void unknownKeyFailsFast() throws Exception {
        Path file = write(BASE_JSON);
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_SERVER_POTR", "1")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("OWC_SERVER_POTR")
                .hasMessageContaining("no existing config key matches");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_FOO_BAR", "1")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("OWC_FOO_BAR");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_", "1")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("OWC_");
    }

    @Test
    void arrayIndexMustExistAndBeNumeric() throws Exception {
        Path file = write(BASE_JSON);
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_CONNECTORS_5_PORT", "1")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("OWC_CONNECTORS_5_PORT")
                .hasMessageContaining("array index");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_CONNECTORS_PORT", "1")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("OWC_CONNECTORS_PORT");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_CONNECTORS__PORT", "1")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("OWC_CONNECTORS__PORT");
    }

    @Test
    void containerAndNullTargetsFailFast() throws Exception {
        Path file = write(BASE_JSON);
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_WAF_BLOCK", "1")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("cannot override an object/array");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_CONNECTORS_0", "1")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("cannot override an object/array");
        Path nullFile = write("{ \"server\": { \"name\": null } }");
        assertThatThrownBy(() -> JsonConfigManager.create(nullFile, Map.of("OWC_SERVER_NAME", "x")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("null value");
    }

    @Test
    void invalidTypedValuesFailFast() throws Exception {
        Path file = write(BASE_JSON);
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_SERVER_PORT", "not-a-number")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("expected integer");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_SERVER_PORT", "99999999999")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("expected integer");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_SERVER_DEVELOPMENT", "yes")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("expected boolean");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_LIMITS_RATIO", "NaN")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("expected number");
        assertThatThrownBy(() -> JsonConfigManager.create(file, Map.of("OWC_SERVER_PORT", "")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("expected integer");
    }

    @Test
    void reloadReappliesEnvOverrides() throws Exception {
        Path file = write(BASE_JSON);
        Map<String, String> env = new HashMap<>();
        env.put("OWC_SERVER_PORT", "7070");
        JsonConfigManager manager = JsonConfigManager.create(file, env);
        assertThat(manager.root().number("server.port", -1)).isEqualTo(7070);

        env.put("OWC_SERVER_PORT", "7171");
        Files.writeString(file, BASE_JSON.replace("8080", "9090"), StandardCharsets.UTF_8);
        manager.reload();
        assertThat(manager.root().number("server.port", -1)).isEqualTo(7171);

        env.clear();
        manager.reload();
        assertThat(manager.root().number("server.port", -1)).isEqualTo(9090);
    }

    @Test
    void withoutOwcEnvFileValuesAreUnchanged() throws Exception {
        Path file = write(BASE_JSON);
        ConfigNode root = JsonConfigManager.create(file, Map.of("PATH", "/usr/bin")).root();
        assertThat(root.number("server.port", -1)).isEqualTo(8080);
        assertThat(root.flag("host.unpackWars", false)).isTrue();
    }
}
