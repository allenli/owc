package com.openweb.owc.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JsonConfigManagerTest {

    @TempDir
    Path tempDir;

    private Path write(String content) throws Exception {
        Path file = tempDir.resolve("server.json");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    void loadsTypedValuesAndChildren() throws Exception {
        Path file = write("""
                {
                  "server": { "shutdownGracePeriodSec": 15, "development": true },
                  "limits": { "maxThreads": 100, "maxRequestBodySize": 2048 },
                  "connectors": [ { "port": 8080 }, { "port": 8443 } ]
                }
                """);
        ConfigManager manager = JsonConfigManager.create(file);
        ConfigNode root = manager.root();
        assertThat(root.number("server.shutdownGracePeriodSec", 30)).isEqualTo(15);
        assertThat(root.flag("server.development", false)).isTrue();
        assertThat(root.number("limits.maxThreads", 0)).isEqualTo(100);
        assertThat(root.longNumber("limits.maxRequestBodySize", 0)).isEqualTo(2048L);
        List<ConfigNode> connectors = root.children("connectors");
        assertThat(connectors).hasSize(2);
        assertThat(connectors.get(0).number("port", -1)).isEqualTo(8080);
        assertThat(connectors.get(1).number("port", -1)).isEqualTo(8443);
        assertThat(root.text("server.name", "default")).isEqualTo("default");
    }

    @Test
    void acceptsNumericStrings() throws Exception {
        Path file = write("""
                { "limits": { "maxThreads": "250" }, "server": { "development": "false" } }
                """);
        ConfigManager manager = JsonConfigManager.create(file);
        assertThat(manager.root().number("limits.maxThreads", 0)).isEqualTo(250);
        assertThat(manager.root().flag("server.development", true)).isFalse();
    }

    @Test
    void interpolatesEnvVariables() throws Exception {
        String pathValue = System.getenv("PATH");
        org.junit.jupiter.api.Assumptions.assumeTrue(pathValue != null, "PATH env var required");
        Path file = write("{ \"server\": { \"name\": \"prefix-${ENV:PATH}-suffix\" } }");
        ConfigManager manager = JsonConfigManager.create(file);
        assertThat(manager.root().text("server.name", null))
                .isEqualTo("prefix-" + pathValue + "-suffix");
    }

    @Test
    void missingEnvVariableFailsFast() throws Exception {
        Path file = write("{ \"server\": { \"name\": \"${ENV:OWC_TEST_MISSING_XYZ_123}\" } }");
        assertThatThrownBy(() -> JsonConfigManager.create(file))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("OWC_TEST_MISSING_XYZ_123");
    }

    @Test
    void typeMismatchFailsFast() throws Exception {
        Path file = write("{ \"limits\": { \"maxThreads\": true } }");
        ConfigManager manager = JsonConfigManager.create(file);
        assertThatThrownBy(() -> manager.root().number("limits.maxThreads", 0))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("expected integer");
    }

    @Test
    void missingFileUsesDefaults() throws Exception {
        ConfigManager manager = JsonConfigManager.create(tempDir.resolve("nope.json"));
        assertThat(manager.root().number("limits.maxThreads", 200)).isEqualTo(200);
        assertThat(manager.root().text("server.name", "OpenWeb Container"))
                .isEqualTo("OpenWeb Container");
    }

    @Test
    void malformedJsonFailsFast() throws Exception {
        Path file = write("{ not valid json !!!");
        assertThatThrownBy(() -> JsonConfigManager.create(file))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("Failed to parse");
    }

    @Test
    void reloadPicksUpChanges() throws Exception {
        Path file = write("{ \"limits\": { \"maxThreads\": 10 } }");
        ConfigManager manager = JsonConfigManager.create(file);
        assertThat(manager.root().number("limits.maxThreads", 0)).isEqualTo(10);
        Files.writeString(file, "{ \"limits\": { \"maxThreads\": 20 } }", StandardCharsets.UTF_8);
        manager.reload();
        assertThat(manager.root().number("limits.maxThreads", 0)).isEqualTo(20);
    }

    @Test
    void unknownTopLevelKeyDoesNotFail() throws Exception {
        Path file = write("{ \"futureFeature\": { \"x\": 1 }, \"limits\": { \"maxThreads\": 5 } }");
        ConfigManager manager = JsonConfigManager.create(file);
        assertThat(manager.root().number("limits.maxThreads", 0)).isEqualTo(5);
        assertThat(manager.root().child("futureFeature").number("x", 0)).isEqualTo(1);
    }

    @Test
    void monitorIsNotAKnownTopLevelKeySoItOnlyWarns() throws Exception {
        // D9：monitor.* 明确不支持，已从 KNOWN_TOP_KEYS 移除；warnUnknownTopKeys 仅对不在清单内的顶层键
        // 打 WARN，不抛异常。owc-core 单测类路径无 SLF4J 绑定（NOP logger），故断言告警判定条件与加载行为，
        // 不断言日志文本。
        Field known = JsonConfigManager.class.getDeclaredField("KNOWN_TOP_KEYS");
        known.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> keys = (Set<String>) known.get(null);
        assertThat(keys).doesNotContain("monitor")
                .containsExactlyInAnyOrder("server", "connectors", "limits", "engine", "host", "session",
                        "management", "accessLog", "jsp", "websocket", "waf");
    }

    @Test
    void monitorSectionAndNestedKeysAreIgnoredWithoutFailing() throws Exception {
        Path file = write("""
                {
                  "monitor": { "jmx": { "enabled": true, "port": 9999 }, "prometheus": { "enabled": true } },
                  "limits": { "maxThreads": 7 }
                }
                """);
        ConfigManager manager = JsonConfigManager.create(file);
        ConfigNode root = manager.root();
        // 未知顶层键 monitor 只告警、不阻断；其它已知键仍正常解析。
        assertThat(root.number("limits.maxThreads", 0)).isEqualTo(7);
        // 原样保留在配置树中（仅忽略，不剥离）；容器无运行期消费者读取 monitor.*。
        assertThat(root.child("monitor").child("jmx").flag("enabled", false)).isTrue();
        assertThat(root.child("monitor").child("jmx").number("port", 0)).isEqualTo(9999);
    }

    @Test
    void childOfMissingPathReturnsDefaults() throws Exception {
        Path file = write("{ \"server\": { \"development\": true } }");
        ConfigManager manager = JsonConfigManager.create(file);
        assertThat(manager.root().child("session").flag("httpOnly", true)).isTrue();
        assertThat(manager.root().child("session").exists("httpOnly")).isFalse();
    }
}
