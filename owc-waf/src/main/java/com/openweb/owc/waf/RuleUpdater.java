package com.openweb.owc.waf;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.core.Version;
import com.openweb.owc.core.scheduler.Scheduler;

/**
 * 规则自动更新/回滚（OWC-DESIGN-009 §9，P2 实现）——**只更新规则内容，不自动升级 OWC 二进制**。
 *
 * <p>两种 feed：</p>
 * <ul>
 *   <li>{@code feed=url}（推荐 / 企业镜像）：{@code feedUrl} 返回 OWC Rule Feed v1 manifest JSON
 *       （{@code latest:{version,engineMin,url,sha256,size}}）；{@code verify=sha256+ed25519} 时另取
 *       {@code feedUrl + ".sig"}（Ed25519 detached，对 manifest 原始字节签名，JDK 内置）。包为 zip：
 *       只接受 {@code .../rules/*.conf}、{@code .../rules/*.data}、{@code LICENSE*}/{@code NOTICE*}；
 *       大小/解压比/文件数上限；路径穿越/符号链接拒绝。</li>
 *   <li>{@code feed=owasp-crs}：向 GitHub API 查询 OWASP CRS 发布版本（lts=4.25.x / latest）；只有版本
 *       sha256 在 OWC 内置已知清单（{@code rulesets/owasp-crs-known-sha256.json}）中才可自动应用；
 *       否则 report "available but unpinned"。实际下载 zip（GitHub archive zip），解包规则内容。</li>
 * </ul>
 *
 * <p>流程：check → download（HTTPS，仅 loopback 允许 http）→ 校验 sha256/签名 → 安全解包 staging →
 * RuleSetLoader 编译校验（跳过未支持/不支持项按 loader 规则）→ 自检（正/负样本）→ 写入
 * {@code rulesDir/rulesets/<name>-<version>/} → 切换 {@code state.ruleset} → 失败保留旧版并回滚。
 * 调度：{@code intervalHours}（jitter）+ 首次延迟；{@code autoApply=false} 只下载/校验不切换。</p>
 */
public final class RuleUpdater {

    private static final Logger LOG = LoggerFactory.getLogger(RuleUpdater.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CRS_RELEASES_API =
            "https://api.github.com/repos/coreruleset/coreruleset/releases?per_page=30";
    private static final String CRS_ZIP_URL = "https://github.com/coreruleset/coreruleset/archive/refs/tags/v%s.zip";
    private static final DateTimeFormatter TS = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Pattern SAFE_VERSION = Pattern.compile("[0-9A-Za-z._-]{1,40}");

    private final WafManager manager;
    private final WafConfig config;
    private final WafFeatureConfig.Update cfg;
    private final Scheduler scheduler;
    private final Path rulesDir;
    private final Path rulesetsDir;
    private final Path stagingDir;
    private final Path stateFile;
    private final HttpClient http;
    private volatile ScheduledFuture<?> future;

    private volatile String lastCheck;
    private volatile String lastError;
    private volatile String lastSuccess;
    private volatile String availableVersion;
    private volatile String availableSha;
    private volatile String availableUrl;
    private volatile String previousRuleset;
    private volatile List<String> installed = new ArrayList<>();

    public RuleUpdater(WafManager manager, WafConfig config, Scheduler scheduler) {
        this.manager = manager;
        this.config = config;
        this.cfg = config.features().update;
        this.scheduler = scheduler;
        this.rulesDir = config.rulesDir();
        this.rulesetsDir = rulesDir.resolve("rulesets");
        this.stagingDir = config.rulesDir().resolve("staging");
        this.stateFile = config.rulesDir().resolve("updater-state.json");
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        loadState();
    }

    // ------------------------------------------------------------------ 状态持久化

    @SuppressWarnings("unchecked")
    private void loadState() {
        if (!Files.isRegularFile(stateFile)) {
            return;
        }
        try {
            Map<String, Object> m = MAPPER.readValue(Files.readString(stateFile, StandardCharsets.UTF_8),
                    LinkedHashMap.class);
            lastCheck = str(m.get("lastCheck"));
            lastError = str(m.get("lastError"));
            lastSuccess = str(m.get("lastSuccess"));
            availableVersion = str(m.get("availableVersion"));
            availableSha = str(m.get("availableSha"));
            availableUrl = str(m.get("availableUrl"));
            previousRuleset = str(m.get("previousRuleset"));
            if (m.get("installed") instanceof List<?> l) {
                List<String> out = new ArrayList<>();
                for (Object o : l) {
                    out.add(String.valueOf(o));
                }
                installed = out;
            }
        } catch (Exception e) {
            LOG.debug("updater state load failed: {}", e.toString());
        }
    }

    private void saveState() {
        try {
            Files.createDirectories(rulesDir);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lastCheck", lastCheck);
            m.put("lastError", lastError);
            m.put("lastSuccess", lastSuccess);
            m.put("availableVersion", availableVersion);
            m.put("availableSha", availableSha);
            m.put("availableUrl", availableUrl);
            m.put("previousRuleset", previousRuleset);
            m.put("installed", installed);
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(m), StandardCharsets.UTF_8);
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            LOG.debug("updater state save failed: {}", e.toString());
        }
    }

    // ------------------------------------------------------------------ 调度

    public void start() {
        long intervalMs = Math.max(1L, cfg.intervalHours) * 3600_000L;
        long initialDelayMs = 60_000L;
        long jitterMs = Math.max(0, cfg.jitterSeconds) * 1000L;
        future = scheduler.scheduleAtFixedRate(this::scheduledRun, initialDelayMs, intervalMs + jitterMs,
                TimeUnit.MILLISECONDS);
    }

    public void stop() {
        ScheduledFuture<?> f = future;
        if (f != null) {
            f.cancel(false);
            future = null;
        }
    }

    private void scheduledRun() {
        try {
            Map<String, Object> r = checkNow();
            boolean avail = Boolean.TRUE.equals(r.get("available"));
            if (avail && cfg.autoApply) {
                Map<String, Object> u = updateNow(true);
                LOG.info("WAF scheduled rule update: ok={}, message={}", u.get("ok"), u.get("message"));
            } else if (avail) {
                LOG.info("WAF rule update available: {} (autoApply=false; not applied)", availableVersion);
            }
        } catch (Throwable t) {
            lastError = t.toString();
            LOG.warn("WAF scheduled rule update failed: {}", t.toString());
        }
    }

    // ------------------------------------------------------------------ 检查

    /** 检查可用更新（不下载包）。返回 {ok, available, latest, message, ...}。 */
    public synchronized Map<String, Object> checkNow() {
        Map<String, Object> out = new LinkedHashMap<>();
        lastCheck = OffsetDateTime.now().format(TS);
        try {
            if ("url".equalsIgnoreCase(cfg.feed)) {
                FeedManifest fm = fetchFeedUrlManifest();
                String current = currentVersion();
                boolean newer = compareVersions(fm.version, current) > 0
                        && (fm.engineMin == null || fm.engineMin.isBlank()
                        || WafRuleSetLoader.versionAtLeast(Version.VERSION, fm.engineMin));
                availableVersion = fm.version;
                availableSha = fm.sha256;
                availableUrl = fm.url;
                out.put("ok", true);
                out.put("available", newer);
                out.put("latest", fm.version);
                out.put("current", current);
                out.put("sha256", fm.sha256);
                out.put("url", fm.url);
                out.put("engineMin", fm.engineMin);
                out.put("feed", "url");
                if (!newer) {
                    out.put("message", "已是最新（" + current + "）");
                } else if (fm.engineMin != null && !WafRuleSetLoader.versionAtLeast(Version.VERSION, fm.engineMin)) {
                    out.put("message", "新版本要求 engineMin=" + fm.engineMin + "（当前 " + Version.VERSION + "）→ 跳过");
                    out.put("available", false);
                } else {
                    out.put("message", "发现新版本 " + fm.version + "（当前 " + current + "）");
                }
                lastError = null;
            } else if ("owasp-crs".equalsIgnoreCase(cfg.feed)) {
                out.putAll(checkOwaspCrs());
            } else {
                out.put("ok", false);
                out.put("available", false);
                out.put("message", "未知 waf.update.feed: " + cfg.feed + "（支持 owasp-crs | url）");
                lastError = "unknown feed " + cfg.feed;
            }
        } catch (Exception e) {
            lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            out.put("ok", false);
            out.put("available", false);
            out.put("message", "检查失败: " + lastError);
        }
        saveState();
        return out;
    }

    private Map<String, Object> checkOwaspCrs() throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        String current = currentVersion();
        String body = httpGetString(CRS_RELEASES_API, 2 * 1024 * 1024);
        List<Map<String, Object>> rels = MAPPER.readValue(body, List.class);
        List<String> versions = new ArrayList<>();
        for (Map<String, Object> rel : rels) {
            if (Boolean.TRUE.equals(rel.get("draft")) || Boolean.TRUE.equals(rel.get("prerelease"))) {
                continue;
            }
            String tag = str(rel.get("tag_name"));
            if (tag.startsWith("v")) {
                tag = tag.substring(1);
            }
            if (!tag.matches("\\d+\\.\\d+\\.\\d+")) {
                continue;
            }
            if ("lts".equalsIgnoreCase(cfg.channel) && !tag.startsWith("4.25.")) {
                continue;
            }
            versions.add(tag);
        }
        if (versions.isEmpty()) {
            out.put("ok", true);
            out.put("available", false);
            out.put("message", "未在 GitHub releases 发现匹配通道（" + cfg.channel + "）的 CRS 版本");
            out.put("current", current);
            return out;
        }
        versions.sort(RuleUpdater::compareVersions);
        String latest = versions.get(versions.size() - 1);
        boolean newer = compareVersions(latest, current) > 0;
        out.put("ok", true);
        out.put("available", false);
        out.put("latest", latest);
        out.put("current", current);
        out.put("feed", "owasp-crs");
        out.put("channel", cfg.channel);
        if (!newer) {
            out.put("message", "已是最新（" + current + "）");
            return out;
        }
        String sha = knownSha(latest);
        if (sha == null || sha.isBlank()) {
            out.put("message", "发现 " + latest + " 但未在 OWC 已知 SHA-256 清单（owasp-crs-known-sha256.json）中 → "
                    + "不自动应用；请用 feed=url 提供 sha256/Ed25519 签名的 manifest，或等待 OWC 版本更新");
            return out;
        }
        String url = String.format(CRS_ZIP_URL, latest);
        availableVersion = latest;
        availableSha = sha;
        availableUrl = url;
        out.put("available", true);
        out.put("sha256", sha);
        out.put("url", url);
        out.put("message", "发现新版本 " + latest + "（已收录 sha256，可自动应用）");
        return out;
    }

    private static String knownSha(String version) {
        try (InputStream in = RuleUpdater.class.getResourceAsStream(
                "/com/openweb/owc/waf/rulesets/owasp-crs-known-sha256.json")) {
            if (in == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = MAPPER.readValue(in.readAllBytes(), LinkedHashMap.class);
            return str(m.get(version));
        } catch (Exception e) {
            return null;
        }
    }

    private String currentVersion() {
        Map<String, Object> st = manager.status();
        Object rs = st.get("ruleset");
        if (rs instanceof Map<?, ?> m && m.get("version") instanceof String v && !v.isBlank()) {
            return v;
        }
        return "";
    }

    // ------------------------------------------------------------------ 更新

    /** 执行更新（下载/校验/自检/切换）。apply=false 只下载并校验（dry-run）。 */
    public synchronized Map<String, Object> updateNow(boolean apply) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> chk = checkNow();
            out.putAll(chk);
            if (!Boolean.TRUE.equals(chk.get("ok"))) {
                out.put("updated", false);
                return out;
            }
            if (!Boolean.TRUE.equals(chk.get("available"))) {
                out.put("updated", false);
                out.put("message", chk.get("message"));
                return out;
            }
            if (!"url".equalsIgnoreCase(cfg.feed) && !"owasp-crs".equalsIgnoreCase(cfg.feed)) {
                out.put("updated", false);
                return out;
            }
            String version = availableVersion;
            String sha = availableSha;
            String url = availableUrl;
            if (version == null || sha == null || url == null) {
                out.put("ok", false);
                out.put("updated", false);
                out.put("message", "缺少版本/sha/url 元数据");
                return out;
            }
            if (!SAFE_VERSION.matcher(version).matches()) {
                out.put("ok", false);
                out.put("updated", false);
                out.put("message", "非法版本号: " + version);
                return out;
            }
            // 1) 下载到 staging
            Files.createDirectories(stagingDir);
            Path pkg = stagingDir.resolve("owc-crs-" + version + ".zip");
            byte[] pkgBytes = httpGetBytes(url, (int) Math.min(cfg.maxPackageBytes, Integer.MAX_VALUE), sha);
            if (pkgBytes.length == 0) {
                throw new IOException("下载失败/超出大小上限");
            }
            // 2) sha256 校验
            String actualSha = sha256(pkgBytes);
            if (!actualSha.equalsIgnoreCase(sha)) {
                throw new IOException("sha256 校验失败（期望 " + sha + "，实际 " + actualSha + "）");
            }
            Files.write(pkg, pkgBytes);
            // 3) 安全解包
            Path stageDir = stagingDir.resolve("owc-crs-" + version);
            deleteRecursively(stageDir);
            Files.createDirectories(stageDir);
            Extracted ex = extractZip(pkgBytes, stageDir);
            if (ex.files.isEmpty()) {
                throw new IOException("包中没有可接受的规则文件（rules/*.conf|*.data|LICENSE）");
            }
            // 4) 写 manifest → 编译/自检
            String name = "owc-crs-" + version;
            writeManifest(stageDir, name, version, url, sha, ex);
            // 先移入 rulesDir/rulesets/<name> 再按 name 编译/自检（loader 会解析 rulesDir/rulesets/<name>）
            Path target = rulesetsDir.resolve(name);
            deleteRecursively(target);
            Files.createDirectories(rulesetsDir);
            Files.move(stageDir, target, StandardCopyOption.ATOMIC_MOVE);
            String selftestMsg;
            try {
                WafConfig loadCfg = config.withRuleset(name);
                WafRuleSet rs = WafRuleSetLoader.load(loadCfg);
                if (rs.includedCount() < 1) {
                    throw new IOException("新规则集编译后无可用规则（included=0）");
                }
                WafEngine eng = new WafEngine(rs, WafExclusions.empty(), config.paranoiaLevel(),
                        config.anomalyThreshold(), Math.max(config.scanBudgetMs(), 1000),
                        WafEngine.DEFAULT_MAX_VALUE_CHARS, -1L, WafEngine.DEFAULT_RULE_SOFT_TIMEOUT_MS,
                        config.crs());
                selftestMsg = selftest(eng, rs);
            } catch (Exception e) {
                // 自检失败：删除新目录（保留旧版）
                deleteRecursively(target);
                throw new IOException("新规则集自检失败（保留旧版）: " + e.getMessage(), e);
            }
            out.put("selftest", selftestMsg);
            if (!apply) {
                out.put("updated", false);
                out.put("downloaded", true);
                out.put("stagedRuleset", name);
                out.put("message", "已下载/校验/自检通过（dry-run；未切换）");
                return out;
            }
            // 5) 原子切换（state.ruleset）＋ 保留历史
            String prev = currentRulesetName();
            if (prev != null && !prev.equals(name) && !installed.contains(prev)) {
                installed.add(prev);
            }
            if (!installed.contains(name)) {
                installed.add(name);
            }
            previousRuleset = prev;
            lastSuccess = OffsetDateTime.now().format(TS);
            lastError = null;
            manager.activateRuleset(name);
            pruneOld();
            out.put("updated", true);
            out.put("ok", true);
            out.put("activeRuleset", name);
            out.put("previousRuleset", prev);
            out.put("message", "已更新到 " + version + " 并激活 " + name);
            saveState();
            return out;
        } catch (Exception e) {
            lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            out.put("ok", false);
            out.put("updated", false);
            out.put("message", "更新失败（保留旧版）: " + lastError);
            saveState();
            return out;
        }
    }

    /** 回滚到上一规则集（或指定版本目录名）。 */
    public synchronized Map<String, Object> rollback(String targetVersionOrNull) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            String target = targetVersionOrNull;
            if (target == null || target.isBlank()) {
                target = previousRuleset;
            }
            if (target == null || target.isBlank()) {
                out.put("ok", false);
                out.put("message", "没有可回滚的上一规则集");
                return out;
            }
            if (!SAFE_VERSION.matcher(target).matches()) {
                out.put("ok", false);
                out.put("message", "非法规则集名: " + target);
                return out;
            }
            // R9-WAF-03：拒绝目录逃逸/当前目录/路径分隔符；仅允许已安装版本、上一版本或内置规则集名。
            if (target.equals(".") || target.equals("..") || target.contains("..")) {
                out.put("ok", false);
                out.put("message", "非法规则集名: " + target);
                return out;
            }
            boolean builtin = target.equals(config.ruleset());
            boolean known = builtin || target.equals(previousRuleset) || installed.contains(target);
            if (!known) {
                out.put("ok", false);
                out.put("message", "未安装或非法的规则集版本: " + target);
                return out;
            }
            Path base = rulesetsDir.toAbsolutePath().normalize();
            Path dir = base.resolve(target).normalize();
            if (!dir.startsWith(base) || dir.equals(base)) {
                out.put("ok", false);
                out.put("message", "非法规则集路径: " + target);
                return out;
            }
            if (!Files.isDirectory(dir) && !builtin) {
                out.put("ok", false);
                out.put("message", "规则集目录不存在: " + target);
                return out;
            }
            // 允许回滚到内置 classpath 规则包（target == waf.ruleset 默认名，如 owc-crs）
            String cur = currentRulesetName();
            manager.activateRuleset(target);
            if (cur != null && !cur.equals(target)) {
                previousRuleset = cur;
            }
            out.put("ok", true);
            out.put("activeRuleset", target);
            out.put("previous", cur);
            out.put("message", "已回滚到 " + target);
            saveState();
            return out;
        } catch (Exception e) {
            out.put("ok", false);
            out.put("message", "回滚失败: " + e.getMessage());
            return out;
        }
    }

    private String currentRulesetName() {
        Object rs = manager.status().get("ruleset");
        if (rs instanceof Map<?, ?> m) {
            Object n = m.get("name");
            if (n instanceof String s && !s.isBlank()) {
                // 规则集名：优先 state 覆盖（ruleset name 即目录名）
                String dir = WafStateStore.load(config.stateFile()).ruleset();
                if (dir != null && !dir.isBlank()) {
                    return dir;
                }
                return s;
            }
        }
        return null;
    }

    private void pruneOld() {
        try {
            Files.createDirectories(rulesetsDir);
            List<Path> dirs;
            try (Stream<Path> s = Files.list(rulesetsDir)) {
                dirs = s.filter(Files::isDirectory)
                        .filter(p -> p.getFileName().toString().startsWith("owc-crs-"))
                        .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                        .toList();
            }
            int keep = Math.max(1, cfg.keepVersions);
            String active = currentRulesetName();
            int kept = 0;
            for (Path d : dirs) {
                String n = d.getFileName().toString();
                if (n.equals(active)) {
                    kept++;
                    continue;
                }
                if (kept < keep) {
                    kept++;
                    continue;
                }
                // 仅删除 updater 管理的版本目录（且不在 installed 的保留范围）
                deleteRecursively(d);
            }
        } catch (Exception e) {
            LOG.debug("prune old rulesets failed: {}", e.toString());
        }
    }

    private void writeManifest(Path dir, String name, String version, String url, String sha, Extracted ex)
            throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", "owc-crs");
        m.put("version", version);
        m.put("source", url);
        m.put("sourceSha256", sha);
        m.put("license", "Apache-2.0");
        m.put("engineMin", Version.VERSION);
        m.put("files", ex.confFiles);
        m.put("dataFiles", ex.dataFiles);
        m.put("importedAt", OffsetDateTime.now().format(TS));
        Files.writeString(dir.resolve("manifest.json"),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(m), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 自检

    /** 自检语料：正样本（SQLi/XSS）若规则集含对应规则族则必须命中；负样本必须不命中。 */
    static String selftest(WafEngine engine, WafRuleSet rs) throws IOException {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("localhost"));
        h.put("Content-Type", List.of("application/x-www-form-urlencoded"));
        WafRequestContext benign = WafRequestContext.forTest("GET", "/search", "q=hello+world&page=2", null, h,
                "127.0.0.1");
        WafRequestContext form = WafRequestContext.forTest("POST", "/login", null,
                "account=001&password=Abc%40123456&checkDigit=1234", h, "127.0.0.1");
        WafRequestContext sqli = WafRequestContext.forTest("GET", "/search", "id=1%27%20OR%20%271%27%3D%271", null, h,
                "127.0.0.1");
        WafRequestContext xss = WafRequestContext.forTest("GET", "/greet", "q=%3Cscript%3Ealert(1)%3C/script%3E",
                null, h, "127.0.0.1");
        if (engine.evaluate(benign).matched()) {
            throw new IOException("自检失败：正常请求被误报");
        }
        if (engine.evaluate(form).matched()) {
            throw new IOException("自检失败：正常登录表单被误报");
        }
        boolean hasSqli = false;
        boolean hasXss = false;
        for (WafRule r : rs.rules()) {
            if (r.id >= 942000 && r.id < 943000 || "owcSqli".equals(r.operator)) {
                hasSqli = true;
            }
            if (r.id >= 941000 && r.id < 942000 || "owcXss".equals(r.operator)) {
                hasXss = true;
            }
        }
        StringBuilder sb = new StringBuilder("ok");
        if (hasSqli) {
            if (!engine.evaluate(sqli).matched()) {
                throw new IOException("自检失败：SQLi 正样本未命中");
            }
            sb.append(";sqli=hit");
        }
        if (hasXss) {
            if (!engine.evaluate(xss).matched()) {
                throw new IOException("自检失败：XSS 正样本未命中");
            }
            sb.append(";xss=hit");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ HTTP / 包处理

    private record FeedManifest(String version, String sha256, String url, String engineMin, long size) {
    }

    @SuppressWarnings("unchecked")
    private FeedManifest fetchFeedUrlManifest() throws Exception {
        String feedUrl = cfg.feedUrl;
        if (feedUrl == null || feedUrl.isBlank()) {
            throw new IOException("waf.update.feed=url 但未配置 waf.update.feedUrl");
        }
        requireSafeUrl(feedUrl);
        byte[] raw = httpGetBytes(feedUrl, 1024 * 1024, null);
        if (cfg.verify != null && cfg.verify.toLowerCase(Locale.ROOT).contains("ed25519")) {
            verifyEd25519(feedUrl, raw);
        }
        Map<String, Object> root = MAPPER.readValue(raw, LinkedHashMap.class);
        Object lo = root.get("latest");
        if (!(lo instanceof Map<?, ?> latest)) {
            throw new IOException("feed manifest 缺少 latest");
        }
        String version = str(latest.get("version"));
        String sha = str(latest.get("sha256"));
        String url = str(latest.get("url"));
        String engineMin = str(latest.get("engineMin"));
        long size = latest.get("size") instanceof Number n ? n.longValue() : 0L;
        if (version.isEmpty() || sha.isEmpty() || url.isEmpty()) {
            throw new IOException("feed manifest latest 缺 version/sha256/url");
        }
        if (!sha.matches("[0-9a-fA-F]{64}")) {
            throw new IOException("feed manifest sha256 非法");
        }
        requireSafeUrl(url);
        return new FeedManifest(version, sha.toLowerCase(Locale.ROOT), url, engineMin, size);
    }

    private void verifyEd25519(String feedUrl, byte[] raw) throws Exception {
        String keyText = cfg.publicKey;
        if (keyText == null || keyText.isBlank()) {
            throw new IOException("waf.update.verify=sha256+ed25519 但未配置 publicKey");
        }
        String sigText = httpGetString(feedUrl + ".sig", 16 * 1024).trim();
        byte[] sig = Base64.getDecoder().decode(sigText.replaceAll("\\s+", ""));
        PublicKey pk = parsePublicKey(keyText);
        Signature s = Signature.getInstance("Ed25519");
        s.initVerify(pk);
        s.update(raw);
        if (!s.verify(sig)) {
            throw new IOException("feed manifest Ed25519 签名校验失败");
        }
    }

    private static PublicKey parsePublicKey(String text) throws Exception {
        String t = text.trim();
        if (t.contains("BEGIN PUBLIC KEY")) {
            t = t.replaceAll("-----BEGIN PUBLIC KEY-----", "").replaceAll("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
        }
        byte[] der = Base64.getDecoder().decode(t);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
    }

    /** 仅允许 https；loopback（127.0.0.1/localhost/::1）允许 http（本地镜像/测试）。 */
    static void requireSafeUrl(String url) throws IOException {
        URI u;
        try {
            u = URI.create(url);
        } catch (Exception e) {
            throw new IOException("非法 URL: " + url);
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        boolean loopback = host.equals("127.0.0.1") || host.equals("localhost") || host.equals("::1")
                || host.equals("[::1]");
        if (!scheme.equals("https") && !(scheme.equals("http") && loopback)) {
            throw new IOException("只允许 HTTPS（loopback 可 http）: " + url);
        }
    }

    private byte[] httpGetBytes(String url, int maxBytes, String expectSha) throws Exception {
        requireSafeUrl(url);
        URI uri = URI.create(url);
        String host = uri.getHost();
        URI current = uri;
        for (int redirect = 0; redirect < 4; redirect++) {
            HttpRequest req = HttpRequest.newBuilder(current).timeout(Duration.ofSeconds(60)).GET()
                    .header("User-Agent", "owc-waf-updater/" + Version.VERSION).build();
            HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            int code = resp.statusCode();
            if (code >= 300 && code < 400) {
                String loc = resp.headers().firstValue("Location").orElse(null);
                resp.body().close();
                if (loc == null) {
                    throw new IOException("HTTP " + code + " 无 Location");
                }
                URI next = current.resolve(loc);
                requireSafeUrl(next.toString());
                if (!next.getHost().equalsIgnoreCase(host)) {
                    throw new IOException("拒绝跨主机重定向: " + next.getHost());
                }
                current = next;
                continue;
            }
            if (code != 200) {
                resp.body().close();
                throw new IOException("HTTP " + code + " 下载失败: " + url);
            }
            try (InputStream in = resp.body()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > maxBytes) {
                        throw new IOException("下载超过大小上限 " + maxBytes + " 字节");
                    }
                    bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            }
        }
        throw new IOException("重定向次数过多");
    }

    private String httpGetString(String url, int maxBytes) throws Exception {
        return new String(httpGetBytes(url, maxBytes, null), StandardCharsets.UTF_8);
    }

    private static final class Extracted {
        final List<String> confFiles = new ArrayList<>();
        final List<String> dataFiles = new ArrayList<>();
        final List<String> files = new ArrayList<>();
        int totalBytes;
    }

    /**
     * 安全解包 zip：只接受 {@code .../rules/*.conf|*.data}、{@code LICENSE*}、{@code NOTICE*}；
     * 拒绝路径穿越/绝对路径/符号链接；解压总量 ≤ min(5×maxPackageBytes, 32MiB)；文件数 ≤ 300。
     */
    private Extracted extractZip(byte[] zipBytes, Path dest) throws IOException {
        Extracted ex = new Extracted();
        long limit = Math.min(cfg.maxPackageBytes * 5, 32L * 1024 * 1024);
        int count = 0;
        try (ZipInputStream zin = new ZipInputStream(new java.io.ByteArrayInputStream(zipBytes))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) {
                    continue;
                }
                if (++count > 300) {
                    throw new IOException("包内文件数超过上限");
                }
                String name = e.getName().replace('\\', '/');
                if (name.startsWith("/") || name.contains("..") || name.contains("\u0000")) {
                    throw new IOException("包内路径不安全: " + name);
                }
                String base = name.substring(name.lastIndexOf('/') + 1);
                String lower = base.toLowerCase(Locale.ROOT);
                boolean underRules = name.toLowerCase(Locale.ROOT).contains("/rules/")
                        || name.toLowerCase(Locale.ROOT).startsWith("rules/");
                boolean isConf = underRules && lower.endsWith(".conf");
                boolean isData = underRules && lower.endsWith(".data");
                boolean isLicense = lower.startsWith("license") || lower.startsWith("notice");
                if (!(isConf || isData || isLicense)) {
                    continue;
                }
                byte[] data = zin.readAllBytes();
                ex.totalBytes += data.length;
                if (ex.totalBytes > limit) {
                    throw new IOException("解压总量超过上限 " + limit);
                }
                Path target = dest.resolve(base).normalize();
                if (!target.startsWith(dest.normalize())) {
                    throw new IOException("包内路径逃逸: " + name);
                }
                Files.write(target, data);
                ex.files.add(base);
                if (isConf) {
                    ex.confFiles.add(base);
                } else if (isData) {
                    ex.dataFiles.add(base);
                }
            }
        }
        return ex;
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (p == null || !Files.exists(p)) {
            return;
        }
        try (Stream<Path> s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // ignore
                }
            });
        }
    }

    // ------------------------------------------------------------------ 状态 & 工具

    public Map<String, Object> status() {
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("implemented", true);
        u.put("enabled", cfg.enabled);
        u.put("channel", cfg.channel);
        u.put("feed", cfg.feed);
        u.put("feedUrl", cfg.feedUrl);
        u.put("autoApply", cfg.autoApply);
        u.put("verify", cfg.verify);
        u.put("intervalHours", cfg.intervalHours);
        u.put("lastCheck", lastCheck);
        u.put("lastError", lastError);
        u.put("lastSuccess", lastSuccess);
        u.put("availableVersion", availableVersion);
        u.put("availableSha256", availableSha);
        u.put("availableUrl", availableUrl);
        u.put("previousRuleset", previousRuleset);
        u.put("installed", installed);
        u.put("activeRuleset", currentRulesetName());
        u.put("scheduled", future != null && !future.isCancelled());
        return u;
    }

    // ---- 工具：版本比较/sha256/字符串 ----

    static int compareVersions(String a, String b) {
        int[] x = nums(a);
        int[] y = nums(b);
        for (int i = 0; i < 3; i++) {
            if (x[i] != y[i]) {
                return Integer.compare(x[i], y[i]);
            }
        }
        return 0;
    }

    private static int[] nums(String v) {
        int[] out = new int[3];
        if (v == null) {
            return out;
        }
        int k = 0;
        for (String p : v.split("[^0-9]+")) {
            if (p.isEmpty() || k >= 3) {
                continue;
            }
            try {
                out[k++] = Integer.parseInt(p);
            } catch (NumberFormatException ignored) {
                // ignore
            }
        }
        return out;
    }

    static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte x : d) {
                sb.append(String.format("%02x", x & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
