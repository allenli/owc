package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

class RuleUpdaterTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private WafManager manager;
    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        if (manager != null) {
            manager.close();
        }
        if (server != null) {
            server.stop(0);
        }
    }

    private static String ruleBody() {
        return "SecRule ARGS \"@rx evil-test\" \"id:990900,phase:2,deny,t:none,msg:'Test update rule',tag:'OWC-WAF',severity:'CRITICAL'\"\n";
    }

    private byte[] zip(String version, String ruleText) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.putNextEntry(new ZipEntry("owc-crs-" + version + "/rules/OWC-WAF-test.conf"));
            zos.write(ruleText.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("owc-crs-" + version + "/LICENSE"));
            zos.write("Apache-2.0 test\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("owc-crs-" + version + "/tests/evil.sh"));
            zos.write("echo should-be-ignored\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return bos.toByteArray();
    }

    private WafConfig config(String baseUrl, String verify, String pubKey) throws Exception {
        Path cfg = tempDir.resolve("conf/server.json");
        Files.createDirectories(cfg.getParent());
        // D2：waf.update.onFailure 已删除，但旧配置仍可能保留该键；统一写入以覆盖"旧键被忽略"的兼容路径，
        // 失败仍固定保留旧版（等价 rollback），与 onFailure 取值无关。
        String update = "{\"enabled\": true, \"feed\": \"url\", \"feedUrl\": \"" + baseUrl + "/feed.json\", "
                + "\"verify\": \"" + verify + "\", \"autoApply\": true, \"intervalHours\": 24, \"keepVersions\": 2"
                + (pubKey == null ? "" : ", \"publicKey\": \"" + pubKey + "\"")
                + ", \"onFailure\": \"ignore\"}";
        Files.writeString(cfg, "{\"waf\": {\"enabled\": true, \"mode\": \"block\", \"update\": " + update + "}}");
        ConfigNode root = JsonConfigManager.create(cfg).root();
        return WafConfig.from(root, tempDir);
    }

    private record Feed(String version, String sha, byte[] pkg) {
    }

    private void startServer(Feed feed, String sigBase64) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/feed.json", ex -> {
            String body = "{\"schema\":1,\"channel\":\"lts\",\"latest\":{\"version\":\"" + feed.version
                    + "\",\"engineMin\":\"0.8.4\",\"url\":\"http://127.0.0.1:" + server.getAddress().getPort()
                    + "/pkg.zip\",\"sha256\":\"" + feed.sha + "\",\"size\":" + feed.pkg.length + "}}";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/feed.json.sig", ex -> {
            byte[] b = sigBase64.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/pkg.zip", ex -> {
            ex.sendResponseHeaders(200, feed.pkg.length);
            ex.getResponseBody().write(feed.pkg);
            ex.close();
        });
        server.start();
    }

    private void prepare() throws Exception {
        byte[] pkg = zip("9.9.9", ruleBody());
        String sha = RuleUpdater.sha256(pkg);
        startServer(new Feed("9.9.9", sha, pkg), "");
        WafConfig cfg = config("http://127.0.0.1:" + server.getAddress().getPort(), "sha256", null);
        manager = new WafManager(cfg, null);
    }

    @Test
    void checkUpdateActivateAndRollback() throws Exception {
        prepare();
        RuleUpdater ru = new RuleUpdater(manager, manager.config(), null);
        Map<String, Object> chk = ru.checkNow();
        assertThat(chk.get("ok")).isEqualTo(true);
        assertThat(chk.get("available")).isEqualTo(true);
        assertThat(chk.get("latest")).isEqualTo("9.9.9");

        Map<String, Object> upd = ru.updateNow(true);
        assertThat(upd.get("updated")).isEqualTo(true);
        assertThat(upd.get("ok")).isEqualTo(true);
        assertThat(upd.get("activeRuleset")).isEqualTo("owc-crs-9.9.9");

        Map<String, Object> st = manager.status();
        @SuppressWarnings("unchecked")
        Map<String, Object> rs = (Map<String, Object>) st.get("ruleset");
        assertThat(rs.get("name")).isEqualTo("owc-crs-9.9.9");
        assertThat(rs.get("version")).isEqualTo("9.9.9");
        assertThat(((Number) rs.get("included")).intValue()).isGreaterThanOrEqualTo(1);

        // 新规则生效：evil-test 命中，正常请求不命中
        WafRequestContext hit = WafRequestContext.forTest("GET", "/x", "a=evil-test", null,
                Map.of("Host", List.of("localhost")), "127.0.0.1");
        assertThat(manager.evaluate(hit).matched()).isTrue();
        WafRequestContext ok = WafRequestContext.forTest("GET", "/x", "a=hello", null,
                Map.of("Host", List.of("localhost")), "127.0.0.1");
        assertThat(manager.evaluate(ok).matched()).isFalse();

        // 回滚到上一（内置 owc-crs）
        Map<String, Object> rb = ru.rollback(null);
        assertThat(rb.get("ok")).isEqualTo(true);
        assertThat(rb.get("activeRuleset")).isEqualTo("owc-crs");
        @SuppressWarnings("unchecked")
        Map<String, Object> rs2 = (Map<String, Object>) manager.status().get("ruleset");
        assertThat(rs2.get("version")).isEqualTo("4.25.2");
        assertThat(manager.evaluate(hit).matched()).isFalse();
    }

    @Test
    void dryRunDownloadsButDoesNotSwitch() throws Exception {
        prepare();
        RuleUpdater ru = new RuleUpdater(manager, manager.config(), null);
        Map<String, Object> upd = ru.updateNow(false);
        assertThat(upd.get("updated")).isEqualTo(false);
        assertThat(upd.get("downloaded")).isEqualTo(true);
        assertThat(upd.get("stagedRuleset")).isEqualTo("owc-crs-9.9.9");
        @SuppressWarnings("unchecked")
        Map<String, Object> rs = (Map<String, Object>) manager.status().get("ruleset");
        assertThat(rs.get("version")).isEqualTo("4.25.2");
        // 文件已落盘但未激活
        assertThat(Files.isDirectory(tempDir.resolve("conf/waf/rulesets/owc-crs-9.9.9"))).isTrue();
    }

    @Test
    void tamperedPackageShaFailsAndKeepsOldRuleset() throws Exception {
        byte[] pkg = zip("9.9.9", ruleBody());
        String wrongSha = "0".repeat(64);
        startServer(new Feed("9.9.9", wrongSha, pkg), "");
        WafConfig cfg = config("http://127.0.0.1:" + server.getAddress().getPort(), "sha256", null);
        manager = new WafManager(cfg, null);
        RuleUpdater ru = new RuleUpdater(manager, cfg, null);
        Map<String, Object> upd = ru.updateNow(true);
        assertThat(upd.get("updated")).isEqualTo(false);
        assertThat(upd.get("ok")).isEqualTo(false);
        assertThat(String.valueOf(upd.get("message"))).contains("sha256 校验失败");
        @SuppressWarnings("unchecked")
        Map<String, Object> rs = (Map<String, Object>) manager.status().get("ruleset");
        assertThat(rs.get("version")).isEqualTo("4.25.2");
        // 旧 onFailure=ignore 不改变失败语义：仍保留旧版，且状态不暴露 onFailure 字段。
        assertThat(rs.get("name")).isEqualTo("owc-crs");
        assertThat(ru.status()).doesNotContainKey("onFailure");
    }

    @Test
    void ed25519SignedFeedVerifies() throws Exception {
        byte[] pkg = zip("9.9.9", ruleBody());
        String sha = RuleUpdater.sha256(pkg);
        java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("Ed25519");
        java.security.KeyPair kp = kpg.generateKeyPair();
        String pub = java.util.Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String manifest = "{\"schema\":1,\"channel\":\"lts\",\"latest\":{\"version\":\"9.9.9\",\"engineMin\":\"0.8.4\","
                + "\"url\":\"http://127.0.0.1:" + port + "/pkg.zip\",\"sha256\":\"" + sha + "\",\"size\":"
                + pkg.length + "}}";
        java.security.Signature signer = java.security.Signature.getInstance("Ed25519");
        signer.initSign(kp.getPrivate());
        signer.update(manifest.getBytes(StandardCharsets.UTF_8));
        String sig = java.util.Base64.getEncoder().encodeToString(signer.sign());
        server.createContext("/feed.json", ex -> {
            byte[] b = manifest.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/feed.json.sig", ex -> {
            byte[] b = sig.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/pkg.zip", ex -> {
            ex.sendResponseHeaders(200, pkg.length);
            ex.getResponseBody().write(pkg);
            ex.close();
        });
        server.start();
        WafConfig cfg = config("http://127.0.0.1:" + port, "sha256+ed25519", pub);
        manager = new WafManager(cfg, null);
        RuleUpdater ru = new RuleUpdater(manager, cfg, null);
        Map<String, Object> upd = ru.updateNow(true);
        assertThat(upd.get("updated")).as(String.valueOf(upd.get("message"))).isEqualTo(true);
    }

    @Test
    void ed25519BadSignatureIsRejected() throws Exception {
        byte[] pkg = zip("9.9.9", ruleBody());
        String sha = RuleUpdater.sha256(pkg);
        java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("Ed25519");
        java.security.KeyPair kp = kpg.generateKeyPair();
        String pub = java.util.Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String manifest = "{\"schema\":1,\"channel\":\"lts\",\"latest\":{\"version\":\"9.9.9\",\"engineMin\":\"0.8.4\","
                + "\"url\":\"http://127.0.0.1:" + port + "/pkg.zip\",\"sha256\":\"" + sha + "\",\"size\":"
                + pkg.length + "}}";
        server.createContext("/feed.json", ex -> {
            byte[] b = manifest.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/feed.json.sig", ex -> {
            byte[] b = java.util.Base64.getEncoder().encodeToString(new byte[64]).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/pkg.zip", ex -> {
            ex.sendResponseHeaders(200, pkg.length);
            ex.getResponseBody().write(pkg);
            ex.close();
        });
        server.start();
        WafConfig cfg = config("http://127.0.0.1:" + port, "sha256+ed25519", pub);
        manager = new WafManager(cfg, null);
        RuleUpdater ru = new RuleUpdater(manager, cfg, null);
        Map<String, Object> upd = ru.updateNow(true);
        assertThat(upd.get("updated")).isEqualTo(false);
        assertThat(String.valueOf(upd.get("message"))).contains("Ed25519");
    }
}
