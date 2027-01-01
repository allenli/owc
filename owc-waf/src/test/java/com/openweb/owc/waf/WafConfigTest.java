package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

class WafConfigTest {

    @TempDir
    Path tempDir;

    private ConfigNode node(String json) throws Exception {
        Path f = tempDir.resolve("cfg-" + System.nanoTime() + ".json");
        Files.writeString(f, json);
        return JsonConfigManager.create(f).root();
    }

    @Test
    void defaultsWhenNoWafSection() throws Exception {
        WafConfig c = WafConfig.from(node("{}"), tempDir);
        assertThat(c.enabled()).isFalse();
        assertThat(c.mode()).isEqualTo(WafMode.DETECT);
        assertThat(c.paranoiaLevel()).isEqualTo(1);
        assertThat(c.anomalyThreshold()).isEqualTo(5);
        assertThat(c.failMode()).isEqualTo(WafFailMode.OPEN);
        assertThat(c.rulesDir()).isEqualTo(tempDir.resolve("conf/waf").normalize());
        assertThat(c.ruleset()).isEqualTo("owc-crs");
        assertThat(c.maxInspectBodyBytes()).isEqualTo(131072L);
        assertThat(c.maxArgs()).isEqualTo(10_000); // R9-WAF-04：默认与容器 maxParameterCount 对齐
        assertThat(c.scanBudgetMs()).isEqualTo(50L);
        assertThat(c.maxInspectValueChars()).isEqualTo(1024);
        assertThat(c.ruleSoftTimeoutMs()).isEqualTo(2L);
        assertThat(c.blockStatus()).isEqualTo(403);
        assertThat(c.addHeader()).isTrue();
        assertThat(c.defaultExclusions()).isTrue();
        assertThat(c.logEnabled()).isTrue();
        assertThat(c.logFile()).isEqualTo(tempDir.resolve("logs/waf.log").normalize());
        assertThat(c.logMaxBytes()).isEqualTo(WafEventLogger.DEFAULT_MAX_BYTES);
        assertThat(c.logKeepFiles()).isEqualTo(WafEventLogger.DEFAULT_KEEP_FILES);
        assertThat(c.logMaxBytes()).isEqualTo(10L * 1024 * 1024);
        assertThat(c.logKeepFiles()).isEqualTo(5);
    }

    @Test
    void parsesExplicitWafKeys() throws Exception {
        ConfigNode n = node("""
                { "waf": { "enabled": true, "mode": "BLOCK", "paranoiaLevel": 9, "anomalyThreshold": 0,
                  "failMode": "closed", "rulesDir": "custom-waf", "ruleset": "my-crs",
                  "maxInspectBodyBytes": 2048, "maxArgs": 50, "scanBudgetMs": 7,
                  "block": { "status": 406 }, "addHeader": false, "defaultExclusions": false,
                  "log": { "enabled": false, "file": "logs/x.log", "includeQuery": true, "includeBodyBytes": 64,
                           "maxBytes": 2048, "keepFiles": 2 } } }
                """);
        WafConfig c = WafConfig.from(n, tempDir);
        assertThat(c.enabled()).isTrue();
        assertThat(c.mode()).isEqualTo(WafMode.BLOCK);
        assertThat(c.paranoiaLevel()).isEqualTo(4); // clamp 1..4
        assertThat(c.anomalyThreshold()).isEqualTo(1); // min 1
        assertThat(c.failMode()).isEqualTo(WafFailMode.CLOSED);
        assertThat(c.rulesDir()).isEqualTo(tempDir.resolve("custom-waf").normalize());
        assertThat(c.ruleset()).isEqualTo("my-crs");
        assertThat(c.maxInspectBodyBytes()).isEqualTo(2048L);
        assertThat(c.maxArgs()).isEqualTo(50);
        assertThat(c.scanBudgetMs()).isEqualTo(7L);
        assertThat(c.blockStatus()).isEqualTo(406);
        assertThat(c.addHeader()).isFalse();
        assertThat(c.defaultExclusions()).isFalse();
        assertThat(c.logEnabled()).isFalse();
        assertThat(c.logFile()).isEqualTo(tempDir.resolve("logs/x.log").normalize());
        assertThat(c.logIncludeQuery()).isTrue();
        assertThat(c.logIncludeBodyBytes()).isEqualTo(64);
        assertThat(c.logMaxBytes()).isEqualTo(2048L);
        assertThat(c.logKeepFiles()).isEqualTo(2);
    }

    @Test
    void withScanBudgetMsOverridesDefault() throws Exception {
        WafConfig c = WafConfig.defaults(tempDir).withScanBudgetMs(2000L);
        assertThat(c.scanBudgetMs()).isEqualTo(2000L);
        assertThat(c.enabled()).isFalse();
        assertThat(c.maxInspectBodyBytes()).isEqualTo(131072L);
    }

    @Test
    void logRotationKeysFallBackAndAllowZeroKeepFiles() throws Exception {
        WafConfig fallback = WafConfig.from(node("""
                { "waf": { "log": { "maxBytes": 0, "keepFiles": -5 } } }
                """), tempDir);
        assertThat(fallback.logMaxBytes()).isEqualTo(WafEventLogger.DEFAULT_MAX_BYTES);
        assertThat(fallback.logKeepFiles()).isEqualTo(WafEventLogger.DEFAULT_KEEP_FILES);

        WafConfig zeroKeep = WafConfig.from(node("""
                { "waf": { "log": { "maxBytes": 1048576, "keepFiles": 0 } } }
                """), tempDir);
        assertThat(zeroKeep.logMaxBytes()).isEqualTo(1024L * 1024);
        assertThat(zeroKeep.logKeepFiles()).isZero();
    }

    @Test
    void crsTxDefaultsConfigKeysAndZeroMeansUnlimited() throws Exception {
        WafConfig d = WafConfig.from(node("{}"), tempDir);
        // §18.10/§18.11/§18.12：CRS 参数限额默认启用（示例值 255/100/400/64000）；文件限额默认启用
        // （CRS 示例值 1048576 = 1 MiB）；UTF-8 校验默认关（CRS 默认 0）；XML 属性检查默认开。
        assertThat(d.crs()).isEqualTo(new WafConfig.CrsOptions(
                255, 100, 400, 64_000, 1_048_576, 1_048_576, false, true));
        assertThat(d.crs().txDefaults())
                .containsEntry("max_num_args", "255")
                .containsEntry("arg_name_length", "100")
                .containsEntry("arg_length", "400")
                .containsEntry("total_arg_length", "64000")
                .containsEntry("max_file_size", "1048576")
                .containsEntry("combined_file_sizes", "1048576")
                .containsEntry("crs_validate_utf8_encoding", "0")
                .containsEntry("crs_xml_attr_inspect", "1");
        assertThat(d.crs().activeTxGatedRules())
                .containsExactly(920360, 920370, 920380, 920390, 920400, 920410);
        assertThat(d.crs().toMap())
                .containsEntry("totalArgLength", 64_000)
                .containsEntry("maxFileSize", 1_048_576)
                .containsEntry("combinedFileSizes", 1_048_576);

        WafConfig c = WafConfig.from(node("""
                { "waf": { "crs": { "maxNumArgs": 0, "argNameLength": -1, "argLength": 0, "totalArgLength": 0,
                                    "maxFileSize": 0, "combinedFileSizes": 0,
                                    "validateUtf8Encoding": true, "xmlAttrInspect": false } } }
                """), tempDir);
        assertThat(c.crs().maxNumArgs()).isZero();
        assertThat(c.crs().argNameLength()).isZero();
        assertThat(c.crs().argLength()).isZero();
        assertThat(c.crs().totalArgLength()).isZero();
        assertThat(c.crs().maxFileSize()).isZero();
        assertThat(c.crs().combinedFileSizes()).isZero();
        assertThat(c.crs().validateUtf8Encoding()).isTrue();
        assertThat(c.crs().xmlAttrInspect()).isFalse();
        // 限额 <=0 = 不写 TX（CRS unlimited 语义），门控规则保持惰性；UTF-8 开启 → 写 1；XML 属性检查关 → 写 0
        assertThat(c.crs().txDefaults())
                .doesNotContainKeys("max_num_args", "arg_name_length", "arg_length", "total_arg_length",
                        "max_file_size", "combined_file_sizes")
                .containsEntry("crs_validate_utf8_encoding", "1")
                .containsEntry("crs_xml_attr_inspect", "0");
        assertThat(c.crs().activeTxGatedRules()).containsExactly(920250);
    }

    @Test
    void crsTotalArgLengthCanBeTunedCappedAndDisabled() throws Exception {
        // §18.11：waf.crs.totalArgLength（默认 64000；<=0 → 不写 TX，920390 惰性；上限 1e8）
        WafConfig custom = WafConfig.from(node("""
                { "waf": { "crs": { "totalArgLength": 1234 } } }
                """), tempDir);
        assertThat(custom.crs().totalArgLength()).isEqualTo(1234);
        assertThat(custom.crs().txDefaults()).containsEntry("total_arg_length", "1234");
        assertThat(custom.crs().activeTxGatedRules())
                .containsExactly(920360, 920370, 920380, 920390, 920400, 920410);
        assertThat(custom.crs().toMap()).containsEntry("totalArgLength", 1234);

        WafConfig capped = WafConfig.from(node("""
                { "waf": { "crs": { "totalArgLength": 999999999 } } }
                """), tempDir);
        assertThat(capped.crs().totalArgLength()).isEqualTo(100_000_000);

        WafConfig off = WafConfig.from(node("""
                { "waf": { "crs": { "totalArgLength": -5 } } }
                """), tempDir);
        assertThat(off.crs().totalArgLength()).isZero();
        assertThat(off.crs().txDefaults()).doesNotContainKey("total_arg_length");
        assertThat(off.crs().activeTxGatedRules()).doesNotContain(920390);
    }

    @Test
    void crsFileLimitsCanBeTunedCappedAndDisabled() throws Exception {
        // §18.12：waf.crs.maxFileSize / combinedFileSizes（默认 1048576；<=0 → 不写 TX，920400/920410 惰性；上限 1 GiB）
        WafConfig custom = WafConfig.from(node("""
                { "waf": { "crs": { "maxFileSize": 2048, "combinedFileSizes": 4096 } } }
                """), tempDir);
        assertThat(custom.crs().maxFileSize()).isEqualTo(2048);
        assertThat(custom.crs().combinedFileSizes()).isEqualTo(4096);
        assertThat(custom.crs().txDefaults())
                .containsEntry("max_file_size", "2048")
                .containsEntry("combined_file_sizes", "4096");
        assertThat(custom.crs().activeTxGatedRules()).contains(920400, 920410);
        assertThat(custom.crs().toMap())
                .containsEntry("maxFileSize", 2048)
                .containsEntry("combinedFileSizes", 4096);

        WafConfig capped = WafConfig.from(node("""
                { "waf": { "crs": { "maxFileSize": 1500000000, "combinedFileSizes": 1500000000 } } }
                """), tempDir);
        assertThat(capped.crs().maxFileSize()).isEqualTo(1_073_741_824);
        assertThat(capped.crs().combinedFileSizes()).isEqualTo(1_073_741_824);

        WafConfig off = WafConfig.from(node("""
                { "waf": { "crs": { "maxFileSize": -1, "combinedFileSizes": 0 } } }
                """), tempDir);
        assertThat(off.crs().maxFileSize()).isZero();
        assertThat(off.crs().combinedFileSizes()).isZero();
        assertThat(off.crs().txDefaults())
                .doesNotContainKey("max_file_size")
                .doesNotContainKey("combined_file_sizes");
        assertThat(off.crs().activeTxGatedRules()).doesNotContain(920400, 920410);
    }

    @Test
    void parsesP2P3FeatureSectionsAndStringArrays() throws Exception {
        ConfigNode n = node("""
                { "waf": {
                    "login": { "enabled": true, "paths": ["/login", "^/userAction!do_login"], "accountParams": ["account", "mobile"],
                               "ip": { "maxAttempts": 5, "windowSeconds": 30, "blockSeconds": 60, "maxDistinctAccounts": 7 },
                               "account": { "maxAttempts": 8, "maxDistinctIps": 4 }, "action": "block403",
                               "trustedProxies": ["10.0.0.0/8"] },
                    "upload": { "enabled": true, "paths": ["/upload"], "allowExtensions": [".png", ".jpg"],
                                "contentSniff": false, "webshellHeuristics": false },
                    "update": { "enabled": true, "feed": "url", "feedUrl": "https://feed.example/waf.json",
                                "verify": "sha256+ed25519", "intervalHours": 6, "autoApply": false, "keepVersions": 2 },
                    "response": { "enabled": true, "crs": true, "phishing": true, "maxInspectBodyBytes": 65536,
                                  "csp": { "enabled": true, "policy": "default-src 'self'", "reportOnly": false },
                                  "allowedDomains": ["trusted.example"] },
                    "blocklist": { "enabled": true, "file": "conf/waf/cti.json" },
                    "autoban": { "enabled": true, "threshold": 3, "banSeconds": 120, "countInDetect": true }
                } }
                """);
        WafConfig c = WafConfig.from(n, tempDir);
        WafFeatureConfig f = c.features();
        assertThat(f.login.enabled).isTrue();
        assertThat(f.login.paths).containsExactly("/login", "^/userAction!do_login");
        assertThat(f.login.accountParams).containsExactly("account", "mobile");
        assertThat(f.login.ipMaxAttempts).isEqualTo(5);
        assertThat(f.login.ipWindowSeconds).isEqualTo(30);
        assertThat(f.login.ipMaxDistinctAccounts).isEqualTo(7);
        assertThat(f.login.accountMaxAttempts).isEqualTo(8);
        assertThat(f.login.accountMaxDistinctIps).isEqualTo(4);
        assertThat(f.login.action).isEqualTo("block403");
        assertThat(f.login.trustedProxies).containsExactly("10.0.0.0/8");
        assertThat(f.upload.enabled).isTrue();
        assertThat(f.upload.allowExtensions).containsExactly(".png", ".jpg");
        assertThat(f.upload.contentSniff).isFalse();
        assertThat(f.update.enabled).isTrue();
        assertThat(f.update.feed).isEqualTo("url");
        assertThat(f.update.verify).isEqualTo("sha256+ed25519");
        assertThat(f.update.autoApply).isFalse();
        assertThat(f.response.enabled).isTrue();
        assertThat(f.response.maxInspectBodyBytes).isEqualTo(65536);
        assertThat(f.response.scanBudgetMs).isEqualTo(100);
        assertThat(f.response.cspEnabled).isTrue();
        assertThat(f.response.cspReportOnly).isFalse();
        assertThat(f.response.phishingAllowedDomains).containsExactly("trusted.example");
        assertThat(f.blocklist.enabled).isTrue();
        assertThat(f.blocklist.file).isEqualTo(tempDir.resolve("conf/waf/cti.json").normalize());
        assertThat(f.autoban.enabled).isTrue();
        assertThat(f.autoban.threshold).isEqualTo(3);
        assertThat(f.autoban.countInDetect).isTrue();
        // 默认（无 waf 段）全部关闭
        WafFeatureConfig d = WafConfig.from(node("{}"), tempDir).features();
        assertThat(d.login.enabled).isFalse();
        assertThat(d.upload.enabled).isFalse();
        assertThat(d.update.enabled).isFalse();
        assertThat(d.response.enabled).isFalse();
        assertThat(d.blocklist.enabled).isFalse();
        assertThat(d.autoban.enabled).isFalse();
    }

    @Test
    void updateDefaultsAndRemovedOnFailureKeyIsIgnored() throws Exception {
        WafFeatureConfig.Update d = WafFeatureConfig.defaults().update;
        assertThat(d.enabled).isFalse();
        assertThat(d.channel).isEqualTo("lts");
        assertThat(d.feed).isEqualTo("owasp-crs");
        assertThat(d.feedUrl).isEmpty();
        assertThat(d.intervalHours).isEqualTo(24);
        assertThat(d.autoApply).isTrue();
        assertThat(d.verify).isEqualTo("sha256");
        assertThat(d.publicKey).isEmpty();
        assertThat(d.maxPackageBytes).isEqualTo(10 * 1024 * 1024L);
        assertThat(d.keepVersions).isEqualTo(3);
        assertThat(d.jitterSeconds).isEqualTo(300);

        // D2：waf.update.onFailure 已删除。旧 server.json 仍写该键时按未知嵌套键忽略（不解析、不校验、不阻断），
        // 其余 update 键与默认值不受影响；更新失败始终保留旧版（见 RuleUpdaterTest）。
        WafConfig c = WafConfig.from(node("""
                { "waf": { "update": { "enabled": true, "onFailure": "ignore", "intervalHours": 6 } } }
                """), tempDir);
        assertThat(c.features().update.enabled).isTrue();
        assertThat(c.features().update.intervalHours).isEqualTo(6);
        assertThat(c.features().update.autoApply).isTrue();

        // 非字符串值也不再被读取/类型校验（旧实现 u.text("onFailure", ...) 会抛 expected text）
        WafConfig c2 = WafConfig.from(node("""
                { "waf": { "update": { "onFailure": { "mode": "ignore" } } } }
                """), tempDir);
        assertThat(c2.features().update.enabled).isFalse();
        assertThat(c2.features().update.keepVersions).isEqualTo(3);
        assertThat(c2.features().update.jitterSeconds).isEqualTo(300);
    }

    @Test
    void updateRecordNoLongerHasOnFailureField() {
        assertThat(java.util.Arrays.stream(WafFeatureConfig.Update.class.getDeclaredFields())
                .map(java.lang.reflect.Field::getName))
                .doesNotContain("onFailure");
    }

    @Test
    void stateStoreRoundTripWith600PermissionsAndClear() throws Exception {
        Path file = tempDir.resolve("conf/waf/state.json");
        WafStateStore.save(file, new WafStateStore.State(true, WafMode.BLOCK, null));
        WafStateStore.State loaded = WafStateStore.load(file);
        assertThat(loaded.enabled()).isTrue();
        assertThat(loaded.mode()).isEqualTo(WafMode.BLOCK);
        Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
        assertThat(perms).containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        WafStateStore.clear(file);
        assertThat(Files.exists(file)).isFalse();
        assertThat(WafStateStore.load(file).isEmpty()).isTrue();
    }

    @Test
    void createdStateDirIsNotGroupOrWorldWritable() throws Exception {
        // 2026-12-28 裸机实测（Ubuntu 默认 umask 0002）：WafStateStore.save 首次创建 conf/waf 时为 0775，
        // 导致 owc check W-06 自检失败。OWC 自己创建的目录须为 0750（组/其他不可写）。
        Path file = tempDir.resolve("conf-waf-new/state.json");
        WafStateStore.save(file, new WafStateStore.State(true, WafMode.BLOCK, null));
        Set<PosixFilePermission> dirPerms = Files.getPosixFilePermissions(file.getParent());
        assertThat(dirPerms).doesNotContain(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE);
        assertThat(dirPerms).contains(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE);
    }

    @Test
    void stateStoreTolerantOfBadFile() throws Exception {
        Path file = tempDir.resolve("bad-state.json");
        Files.writeString(file, "{not json");
        assertThat(WafStateStore.load(file).isEmpty()).isTrue();
    }

    @Test
    void emptyStringArraysAreAccepted() throws Exception {
        // 回归：发行包默认 server.json 的 "login": {"paths": []} / "upload": {"paths": []}（空数组）
        // 曾被 strList 当作非文本 → ConfigException "expected text but was ARRAY" → WAF 初始化失败。
        ConfigNode n = node("""
                { "waf": { "enabled": false,
                  "login": { "enabled": false, "paths": [], "accountParams": [], "trustedProxies": [] },
                  "upload": { "enabled": false, "paths": [], "blockExtensions": [], "allowExtensions": [] } } }
                """);
        WafConfig c = WafConfig.from(n, tempDir);
        WafFeatureConfig f = c.features();
        assertThat(f.login.enabled).isFalse();
        assertThat(f.login.paths).isEmpty();
        assertThat(f.login.accountParams).isEmpty();
        assertThat(f.login.trustedProxies).isEmpty();
        assertThat(f.upload.enabled).isFalse();
        assertThat(f.upload.paths).isEmpty();
        assertThat(f.upload.allowExtensions).isEmpty();
    }
}
