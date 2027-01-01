package com.openweb.owc.waf;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.openweb.owc.core.config.ConfigException;
import com.openweb.owc.core.config.ConfigNode;

/**
 * WAF P2/P3 功能配置（`waf.login.*` / `waf.upload.*` / `waf.update.*` / `waf.response.*` / `waf.blocklist.*` /
 * `waf.autoban.*`）。由 {@link WafConfig#features()} 暴露；缺省全部关闭（不改变 P1 行为）。
 */
public final class WafFeatureConfig {

    public final Login login;
    public final Upload upload;
    public final Update update;
    public final Response response;
    public final Blocklist blocklist;
    public final Autoban autoban;

    private WafFeatureConfig(Login login, Upload upload, Update update, Response response,
                             Blocklist blocklist, Autoban autoban) {
        this.login = login;
        this.upload = upload;
        this.update = update;
        this.response = response;
        this.blocklist = blocklist;
        this.autoban = autoban;
    }

    public static WafFeatureConfig defaults() {
        return new WafFeatureConfig(Login.defaults(), Upload.defaults(), Update.defaults(),
                Response.defaults(), Blocklist.defaults(), Autoban.defaults());
    }

    /** 从 {@code waf} 节点读取（缺省使用设计默认值；全部默认关闭）。 */
    public static WafFeatureConfig from(ConfigNode waf, Path baseDir) throws ConfigException {
        Path base = baseDir == null ? Path.of(".") : baseDir;
        return new WafFeatureConfig(Login.from(waf, base), Upload.from(waf, base), Update.from(waf, base),
                Response.from(waf, base), Blocklist.from(waf, base), Autoban.from(waf, base));
    }

    // ================================================================== LoginProtector

    public static final class Login {
        public final boolean enabled;
        public final List<String> paths;
        public final List<String> accountParams;
        public final int ipMaxAttempts;
        public final int ipWindowSeconds;
        public final int ipBlockSeconds;
        public final int accountMaxAttempts;
        public final int accountWindowSeconds;
        public final int accountBlockSeconds;
        public final int ipMaxDistinctAccounts;
        public final int ipDistinctWindowSeconds;
        public final int accountMaxDistinctIps;
        public final int accountDistinctWindowSeconds;
        public final String action; // block429 | block403 | log
        public final List<String> trustedProxies;
        public final int stateMaxKeys;

        private Login(boolean enabled, List<String> paths, List<String> accountParams,
                      int ipMaxAttempts, int ipWindowSeconds, int ipBlockSeconds,
                      int accountMaxAttempts, int accountWindowSeconds, int accountBlockSeconds,
                      int ipMaxDistinctAccounts, int ipDistinctWindowSeconds,
                      int accountMaxDistinctIps, int accountDistinctWindowSeconds,
                      String action, List<String> trustedProxies, int stateMaxKeys) {
            this.enabled = enabled;
            this.paths = paths;
            this.accountParams = accountParams;
            this.ipMaxAttempts = ipMaxAttempts;
            this.ipWindowSeconds = ipWindowSeconds;
            this.ipBlockSeconds = ipBlockSeconds;
            this.accountMaxAttempts = accountMaxAttempts;
            this.accountWindowSeconds = accountWindowSeconds;
            this.accountBlockSeconds = accountBlockSeconds;
            this.ipMaxDistinctAccounts = ipMaxDistinctAccounts;
            this.ipDistinctWindowSeconds = ipDistinctWindowSeconds;
            this.accountMaxDistinctIps = accountMaxDistinctIps;
            this.accountDistinctWindowSeconds = accountDistinctWindowSeconds;
            this.action = action;
            this.trustedProxies = trustedProxies;
            this.stateMaxKeys = stateMaxKeys;
        }

        static Login defaults() {
            return new Login(false, List.of(), List.of("account", "username", "loginName", "email", "mobile"),
                    20, 60, 300, 30, 300, 900, 20, 60, 10, 300, "block429", List.of(), 100_000);
        }

        static Login from(ConfigNode waf, Path base) throws ConfigException {
            ConfigNode l = waf.child("login");
            Login d = defaults();
            return new Login(
                    l.flag("enabled", d.enabled),
                    strList(l, "paths", d.paths),
                    strList(l, "accountParams", d.accountParams),
                    pos(l.number("ip.maxAttempts", d.ipMaxAttempts), d.ipMaxAttempts),
                    pos(l.number("ip.windowSeconds", d.ipWindowSeconds), d.ipWindowSeconds),
                    pos(l.number("ip.blockSeconds", d.ipBlockSeconds), d.ipBlockSeconds),
                    pos(l.number("account.maxAttempts", d.accountMaxAttempts), d.accountMaxAttempts),
                    pos(l.number("account.windowSeconds", d.accountWindowSeconds), d.accountWindowSeconds),
                    pos(l.number("account.blockSeconds", d.accountBlockSeconds), d.accountBlockSeconds),
                    pos(l.number("ip.maxDistinctAccounts", d.ipMaxDistinctAccounts), d.ipMaxDistinctAccounts),
                    pos(l.number("ip.distinctWindowSeconds", d.ipDistinctWindowSeconds), d.ipDistinctWindowSeconds),
                    pos(l.number("account.maxDistinctIps", d.accountMaxDistinctIps), d.accountMaxDistinctIps),
                    pos(l.number("account.distinctWindowSeconds", d.accountDistinctWindowSeconds),
                            d.accountDistinctWindowSeconds),
                    normalizeAction(l.text("action", d.action)),
                    strList(l, "trustedProxies", d.trustedProxies),
                    pos(l.number("stateMaxKeys", d.stateMaxKeys), d.stateMaxKeys));
        }
    }

    // ================================================================== UploadInspector

    public static final class Upload {
        public final boolean enabled;
        public final List<String> paths;
        public final List<String> blockExtensions;
        public final List<String> allowExtensions;
        public final boolean contentSniff;
        public final boolean webshellHeuristics;

        private Upload(boolean enabled, List<String> paths, List<String> blockExtensions,
                       List<String> allowExtensions, boolean contentSniff, boolean webshellHeuristics) {
            this.enabled = enabled;
            this.paths = paths;
            this.blockExtensions = blockExtensions;
            this.allowExtensions = allowExtensions;
            this.contentSniff = contentSniff;
            this.webshellHeuristics = webshellHeuristics;
        }

        static Upload defaults() {
            return new Upload(false, List.of(),
                    List.of(".jsp", ".jspx", ".jspf", ".php", ".php5", ".phtml", ".asp", ".aspx", ".ashx",
                            ".asmx", ".cgi", ".pl", ".py", ".rb", ".exe", ".dll", ".so", ".sh", ".bat", ".cmd",
                            ".ps1", ".vbs", ".jar", ".war", ".class", ".htaccess"),
                    List.of(), true, true);
        }

        static Upload from(ConfigNode waf, Path base) throws ConfigException {
            ConfigNode u = waf.child("upload");
            Upload d = defaults();
            List<String> ext = new ArrayList<>();
            for (String e : strList(u, "blockExtensions", d.blockExtensions)) {
                ext.add(e.trim().toLowerCase(java.util.Locale.ROOT));
            }
            List<String> allow = new ArrayList<>();
            for (String e : strList(u, "allowExtensions", d.allowExtensions)) {
                allow.add(e.trim().toLowerCase(java.util.Locale.ROOT));
            }
            return new Upload(u.flag("enabled", d.enabled), strList(u, "paths", d.paths), ext, allow,
                    u.flag("contentSniff", d.contentSniff), u.flag("webshellHeuristics", d.webshellHeuristics));
        }
    }

    // ================================================================== RuleUpdater

    /**
     * 规则更新配置。更新失败固定保留旧版规则集（等价 rollback），不提供 {@code onFailure} 开关；
     * 人工回退使用 {@link RuleUpdater#rollback(String)}（CLI {@code owc-cli waf rollback}）。
     */
    public static final class Update {
        public final boolean enabled;
        public final String channel;
        public final String feed;
        public final String feedUrl;
        public final int intervalHours;
        public final boolean autoApply;
        public final String verify;
        public final String publicKey;
        public final long maxPackageBytes;
        public final int keepVersions;
        public final int jitterSeconds;

        private Update(boolean enabled, String channel, String feed, String feedUrl, int intervalHours,
                       boolean autoApply, String verify, String publicKey, long maxPackageBytes,
                       int keepVersions, int jitterSeconds) {
            this.enabled = enabled;
            this.channel = channel;
            this.feed = feed;
            this.feedUrl = feedUrl;
            this.intervalHours = intervalHours;
            this.autoApply = autoApply;
            this.verify = verify;
            this.publicKey = publicKey;
            this.maxPackageBytes = maxPackageBytes;
            this.keepVersions = keepVersions;
            this.jitterSeconds = jitterSeconds;
        }

        static Update defaults() {
            return new Update(false, "lts", "owasp-crs", "", 24, true, "sha256", "", 10 * 1024 * 1024L,
                    3, 300);
        }

        static Update from(ConfigNode waf, Path base) throws ConfigException {
            ConfigNode u = waf.child("update");
            Update d = defaults();
            return new Update(
                    u.flag("enabled", d.enabled),
                    u.text("channel", d.channel),
                    u.text("feed", d.feed),
                    u.text("feedUrl", d.feedUrl),
                    pos(u.number("intervalHours", d.intervalHours), d.intervalHours),
                    u.flag("autoApply", d.autoApply),
                    u.text("verify", d.verify),
                    u.text("publicKey", d.publicKey),
                    posLong(u.longNumber("maxPackageBytes", d.maxPackageBytes), d.maxPackageBytes),
                    pos(u.number("keepVersions", d.keepVersions), d.keepVersions),
                    Math.max(0, u.number("jitterSeconds", d.jitterSeconds)));
        }
    }

    // ================================================================== 响应侧（CRS 950–980 / CSP / 钓鱼）

    public static final class Response {
        public final boolean enabled;
        public final boolean crs;
        public final boolean phishing;
        public final int maxInspectBodyBytes;
        /**
         * R7-CROSS-01：WAF 响应侧有界缓冲上限（字节）。超过上限（或应用显式 flush）时先扫描已缓冲前缀，
         * 随后切回 h2 应用层流式并跳过后段扫描（记事件）；避免整包无界缓冲/OOM，同时保留前缀的 block/detect。
         * 默认 {@code max(1MiB, 2*maxInspectBodyBytes)}；可用 {@code waf.response.maxBufferedBytes} 或
         * 系统属性 {@code -Dowc.waf.response.maxBufferedBytes=...} 覆盖。
         */
        public final int maxBufferedBytes;
        /** 响应侧扫描预算（ms；默认 100；<=0 → 沿用 waf.scanBudgetMs）。 */
        public final int scanBudgetMs;
        public final boolean cspEnabled;
        public final String cspPolicy;
        public final boolean cspReportOnly;
        public final List<String> phishingAllowedDomains;

        private Response(boolean enabled, boolean crs, boolean phishing, int maxInspectBodyBytes,
                         int maxBufferedBytes, int scanBudgetMs, boolean cspEnabled, String cspPolicy,
                         boolean cspReportOnly, List<String> phishingAllowedDomains) {
            this.enabled = enabled;
            this.crs = crs;
            this.phishing = phishing;
            this.maxInspectBodyBytes = maxInspectBodyBytes;
            this.maxBufferedBytes = maxBufferedBytes;
            this.scanBudgetMs = scanBudgetMs;
            this.cspEnabled = cspEnabled;
            this.cspPolicy = cspPolicy;
            this.cspReportOnly = cspReportOnly;
            this.phishingAllowedDomains = phishingAllowedDomains;
        }

        static Response defaults() {
            return new Response(false, true, true, 65_536, 1_048_576, 100, false, "default-src 'self'", true,
                    List.of());
        }

        static Response from(ConfigNode waf, Path base) throws ConfigException {
            ConfigNode r = waf.child("response");
            Response d = defaults();
            ConfigNode csp = r.child("csp");
            // R8-CROSS-03：统一且可文档化的公式：
            //   maxInspectBodyBytes 钳制到 [1024, 64MiB]（扫描上限也不能超过缓冲硬上限）；
            //   maxBufferedBytes 默认 max(1MiB, 2*maxInspect)（并与 64MiB 取小，避免默认超出硬上限）；
            //   最终 maxBufferedBytes 钳制到 [maxInspectBodyBytes, 64MiB]（硬上限恒 ≤64MiB）。
            long hardCap = 64L * 1024 * 1024;
            int rawInspect = pos(r.number("maxInspectBodyBytes", d.maxInspectBodyBytes), d.maxInspectBodyBytes);
            int maxInspect = (int) Math.max(1024L, Math.min(rawInspect, hardCap));
            int bufDefault = (int) Math.max(1_048_576L, Math.min(2L * maxInspect, hardCap));
            long bufProp = Long.getLong("owc.waf.response.maxBufferedBytes", -1L);
            long bufVal = r.exists("maxBufferedBytes") ? r.number("maxBufferedBytes", bufDefault)
                    : (bufProp > 0 ? bufProp : bufDefault);
            int maxBuffered = (int) Math.min(hardCap, Math.max(maxInspect, Math.min(bufVal, hardCap)));
            return new Response(
                    r.flag("enabled", d.enabled),
                    r.flag("crs", d.crs),
                    r.flag("phishing", d.phishing),
                    maxInspect,
                    maxBuffered,
                    r.number("scanBudgetMs", d.scanBudgetMs) <= 0 ? d.scanBudgetMs : r.number("scanBudgetMs", d.scanBudgetMs),
                    csp.flag("enabled", d.cspEnabled),
                    csp.text("policy", d.cspPolicy),
                    csp.flag("reportOnly", d.cspReportOnly),
                    strList(r, "allowedDomains", d.phishingAllowedDomains));
        }
    }

    // ================================================================== 威胁情报 blocklist

    public static final class Blocklist {
        public final boolean enabled;
        public final Path file;

        private Blocklist(boolean enabled, Path file) {
            this.enabled = enabled;
            this.file = file;
        }

        static Blocklist defaults() {
            return new Blocklist(false, null);
        }

        static Blocklist from(ConfigNode waf, Path base) throws ConfigException {
            ConfigNode b = waf.child("blocklist");
            String f = b.text("file", "conf/waf/blocklist.json");
            return new Blocklist(b.flag("enabled", false), base.resolve(f).normalize());
        }
    }

    // ================================================================== 自动封禁

    public static final class Autoban {
        public final boolean enabled;
        public final int threshold;
        public final int windowSeconds;
        public final int banSeconds;
        public final boolean countInDetect;
        public final int maxKeys;

        private Autoban(boolean enabled, int threshold, int windowSeconds, int banSeconds,
                        boolean countInDetect, int maxKeys) {
            this.enabled = enabled;
            this.threshold = threshold;
            this.windowSeconds = windowSeconds;
            this.banSeconds = banSeconds;
            this.countInDetect = countInDetect;
            this.maxKeys = maxKeys;
        }

        static Autoban defaults() {
            return new Autoban(false, 5, 60, 600, false, 50_000);
        }

        static Autoban from(ConfigNode waf, Path base) throws ConfigException {
            ConfigNode a = waf.child("autoban");
            Autoban d = defaults();
            return new Autoban(a.flag("enabled", d.enabled),
                    pos(a.number("threshold", d.threshold), d.threshold),
                    pos(a.number("windowSeconds", d.windowSeconds), d.windowSeconds),
                    pos(a.number("banSeconds", d.banSeconds), d.banSeconds),
                    a.flag("countInDetect", d.countInDetect),
                    pos(a.number("maxKeys", d.maxKeys), d.maxKeys));
        }
    }

    // ================================================================== helpers

    /** 读取字符串数组（JSON array）；也接受逗号分隔字符串（便于 env/单行配置）。 */
    static List<String> strList(ConfigNode node, String path, List<String> def) throws ConfigException {
        List<ConfigNode> children = node.children(path);
        List<String> out = new ArrayList<>();
        if (!children.isEmpty()) {
            for (ConfigNode c : children) {
                String v = c.text("", null);
                if (v != null && !v.isBlank()) {
                    out.add(v.trim());
                }
            }
            return out;
        }
        if (node.exists(path)) {
            try {
                String single = node.text(path, null);
                if (single != null) {
                    for (String p : single.split(",")) {
                        if (!p.isBlank()) {
                            out.add(p.trim());
                        }
                    }
                }
                return out;
            } catch (ConfigException emptyOrStructuredArray) {
                // children() 为空但键存在：空数组（如默认 server.json 的 "paths": []）或非文本结构。
                // 空数组必须视为空列表——此前落到 node.text() 会抛 "expected text but was ARRAY"，
                // 导致发行包默认配置下 WAF 初始化失败（整块 WAF 被静默禁用）。非文本结构同样按空列表处理。
                return out;
            }
        }
        return def;
    }

    private static int pos(int v, int def) {
        return v > 0 ? v : def;
    }

    private static long posLong(long v, long def) {
        return v > 0 ? v : def;
    }

    private static String normalizeAction(String a) {
        if (a == null) {
            return "block429";
        }
        String l = a.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (l) {
            case "block429", "block403", "log" -> l;
            default -> "block429";
        };
    }
}
