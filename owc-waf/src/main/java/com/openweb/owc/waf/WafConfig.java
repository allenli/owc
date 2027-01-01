package com.openweb.owc.waf;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import com.openweb.owc.core.config.ConfigException;
import com.openweb.owc.core.config.ConfigNode;

/**
 * WAF 配置（server.json 的 {@code waf.*}，OWC-DESIGN-009 §7.1 P1 键）。
 *
 * <p>全部为启动期读取的不可变快照；运行期开关/模式由 {@link WafStateStore}（conf/waf/state.json）覆盖，
 * 由 {@link WafManager} 组合为 {@link WafPolicy}。默认 {@code waf.enabled=false}（不改变既有行为）。</p>
 */
public final class WafConfig {

    /**
     * CRS 运行时 TX 默认值（§18.10）：参数限额与可选检查。
     *
     * <p>CRS 4.25.2 的 crs-setup.conf 中参数限额默认是「unlimited（注释掉）」，示例值为
     * {@code max_num_args=255 / arg_name_length=100 / arg_length=400 / total_arg_length=64000}；OWC 默认启用
     * 这四条（配合 920360/920370/920380/920390 四条 TX 门控 chain），可分别设为 0 关闭（不写 TX → 规则保持
     * 惰性，回到 CRS 默认语义）。{@code total_arg_length} 对应 {@code ARGS_COMBINED_SIZE}（§18.11）。
     * {@code max_file_size}/{@code combined_file_sizes} 对应 920400/920410（§18.12）：CRS 4.25.2 的
     * crs-setup 示例值均为 1048576（1 MiB；默认注释/unlimited），OWC 与参数限额一致默认启用该示例值；
     * 设为 0 关闭（不写 TX → 门控规则惰性）。注意 920400 按 CRS 原语义比较的是请求 {@code Content-Length}
     * （整包长度）而非真实单文件大小；920410 才比较真实 {@code FILES_COMBINED_SIZE}。
     * {@code crs_validate_utf8_encoding} 按 CRS 默认 0（920250 需显式开启）；{@code xmlAttrInspect} 对应
     * CRS 的 {@code tx.crs_xml_attr_inspect}（CRS LTS 默认 0；OWC 因不支持 ctl:ruleRemoveTargetByTag 而自行
     * 实现该门控，默认 true 以关闭 XML 属性注入绕过，可设 false 回到 CRS 旧行为）。</p>
     */
    public record CrsOptions(int maxNumArgs, int argNameLength, int argLength, int totalArgLength,
                             int maxFileSize, int combinedFileSizes,
                             boolean validateUtf8Encoding, boolean xmlAttrInspect) {
        /** 兼容构造器（§18.11 及之前调用点）：文件限额取默认 1 MiB（920400/920410 默认生效，§18.12）。 */
        public CrsOptions(int maxNumArgs, int argNameLength, int argLength, int totalArgLength,
                          boolean validateUtf8Encoding, boolean xmlAttrInspect) {
            this(maxNumArgs, argNameLength, argLength, totalArgLength,
                    1_048_576, 1_048_576, validateUtf8Encoding, xmlAttrInspect);
        }

        public static CrsOptions defaults() {
            return new CrsOptions(255, 100, 400, 64_000, 1_048_576, 1_048_576, false, true);
        }

        /** 由 OWC 预写入 TX 的默认值（不启用的限额不写 TX，门控规则保持惰性）。 */
        public Map<String, String> txDefaults() {
            Map<String, String> m = new LinkedHashMap<>();
            if (maxNumArgs > 0) {
                m.put("max_num_args", String.valueOf(maxNumArgs));
            }
            if (argNameLength > 0) {
                m.put("arg_name_length", String.valueOf(argNameLength));
            }
            if (argLength > 0) {
                m.put("arg_length", String.valueOf(argLength));
            }
            if (totalArgLength > 0) {
                m.put("total_arg_length", String.valueOf(totalArgLength));
            }
            if (maxFileSize > 0) {
                m.put("max_file_size", String.valueOf(maxFileSize));
            }
            if (combinedFileSizes > 0) {
                m.put("combined_file_sizes", String.valueOf(combinedFileSizes));
            }
            m.put("crs_validate_utf8_encoding", validateUtf8Encoding ? "1" : "0");
            m.put("crs_xml_attr_inspect", xmlAttrInspect ? "1" : "0");
            return m;
        }

        /** 当前配置下默认生效的 TX 门控规则 id（用于 status/verify 说明；未启用的不在列表中）。 */
        public java.util.List<Integer> activeTxGatedRules() {
            java.util.List<Integer> ids = new java.util.ArrayList<>();
            if (argNameLength > 0) {
                ids.add(920360);
            }
            if (argLength > 0) {
                ids.add(920370);
            }
            if (maxNumArgs > 0) {
                ids.add(920380);
            }
            if (totalArgLength > 0) {
                ids.add(920390);
            }
            if (maxFileSize > 0) {
                ids.add(920400);
            }
            if (combinedFileSizes > 0) {
                ids.add(920410);
            }
            if (validateUtf8Encoding) {
                ids.add(920250);
            }
            return ids;
        }

        /** status / verify 展示用（配置值 + 实际写入的 TX 默认 + 默认生效的 TX 门控规则）。 */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("maxNumArgs", maxNumArgs);
            m.put("argNameLength", argNameLength);
            m.put("argLength", argLength);
            m.put("totalArgLength", totalArgLength);
            m.put("maxFileSize", maxFileSize);
            m.put("combinedFileSizes", combinedFileSizes);
            m.put("validateUtf8Encoding", validateUtf8Encoding);
            m.put("xmlAttrInspect", xmlAttrInspect);
            m.put("activeTxGatedRules", activeTxGatedRules());
            m.put("txDefaults", txDefaults());
            return m;
        }
    }

    private final boolean enabled;
    private final WafMode mode;
    private final int paranoiaLevel;
    private final int anomalyThreshold;
    private final WafFailMode failMode;
    private final Path rulesDir;
    private final String ruleset;
    private final Path exclusionsFile;
    private final Path stateFile;
    private final long maxInspectBodyBytes;
    private final int maxArgs;
    private final long scanBudgetMs;
    private final int maxInspectValueChars;
    private final long ruleSoftTimeoutMs;
    private final int blockStatus;
    private final Path blockResponseFile;
    private final boolean addHeader;
    private final boolean defaultExclusions;
    private final boolean logEnabled;
    private final Path logFile;
    private final boolean logIncludeQuery;
    private final int logIncludeBodyBytes;
    private final long logMaxBytes;
    private final int logKeepFiles;
    private final CrsOptions crs;
    private final WafFeatureConfig features;

    private WafConfig(Builder b) {
        this.enabled = b.enabled;
        this.mode = b.mode;
        this.paranoiaLevel = b.paranoiaLevel;
        this.anomalyThreshold = b.anomalyThreshold;
        this.failMode = b.failMode;
        this.rulesDir = b.rulesDir;
        this.ruleset = b.ruleset;
        this.exclusionsFile = b.exclusionsFile;
        this.stateFile = b.stateFile;
        this.maxInspectBodyBytes = b.maxInspectBodyBytes;
        this.maxArgs = b.maxArgs;
        this.scanBudgetMs = b.scanBudgetMs;
        this.maxInspectValueChars = b.maxInspectValueChars;
        this.ruleSoftTimeoutMs = b.ruleSoftTimeoutMs;
        this.blockStatus = b.blockStatus;
        this.blockResponseFile = b.blockResponseFile;
        this.addHeader = b.addHeader;
        this.defaultExclusions = b.defaultExclusions;
        this.logEnabled = b.logEnabled;
        this.logFile = b.logFile;
        this.logIncludeQuery = b.logIncludeQuery;
        this.logIncludeBodyBytes = b.logIncludeBodyBytes;
        this.logMaxBytes = b.logMaxBytes;
        this.logKeepFiles = b.logKeepFiles;
        this.crs = b.crs == null ? CrsOptions.defaults() : b.crs;
        this.features = b.features == null ? WafFeatureConfig.defaults() : b.features;
    }

    /** 从配置根读取 {@code waf.*}；缺省按设计默认值。 */
    public static WafConfig from(ConfigNode root, Path baseDir) throws ConfigException {
        ConfigNode waf = root.child("waf");
        Path base = baseDir == null ? Path.of(".") : baseDir;
        Builder b = new Builder();
        b.enabled = waf.flag("enabled", false);
        b.mode = WafMode.parse(waf.text("mode", "detect"), WafMode.DETECT);
        int pl = waf.number("paranoiaLevel", 1);
        b.paranoiaLevel = Math.max(1, Math.min(4, pl));
        int th = waf.number("anomalyThreshold", 5);
        b.anomalyThreshold = th < 1 ? 1 : th;
        b.failMode = WafFailMode.parse(waf.text("failMode", "open"), WafFailMode.OPEN);
        String rulesDirText = waf.text("rulesDir", "conf/waf");
        b.rulesDir = base.resolve(rulesDirText).normalize();
        b.ruleset = waf.text("ruleset", "owc-crs");
        String exc = waf.text("exclusionsFile", null);
        b.exclusionsFile = exc == null || exc.isBlank()
                ? b.rulesDir.resolve("exclusions.json")
                : base.resolve(exc).normalize();
        b.stateFile = b.rulesDir.resolve("state.json");
        long body = waf.longNumber("maxInspectBodyBytes", 131_072L);
        b.maxInspectBodyBytes = body <= 0 ? 131_072L : Math.min(body, 10L * 1024 * 1024);
        // R9-WAF-04：默认与容器 maxParameterCount 默认值（10,000）对齐，避免第 1001 个参数过 WAF 进应用。
        int args = waf.number("maxArgs", 10_000);
        b.maxArgs = args <= 0 ? 10_000 : args;
        long budget = waf.longNumber("scanBudgetMs", 50L);
        b.scanBudgetMs = budget <= 0 ? 50L : budget;
        int maxValue = waf.number("maxInspectValueChars", 1024);
        b.maxInspectValueChars = maxValue <= 0 ? 1024 : Math.min(maxValue, 1_048_576);
        long soft = waf.longNumber("ruleSoftTimeoutMs", 2L);
        b.ruleSoftTimeoutMs = soft < 0 ? 0 : Math.min(soft, 10_000);
        int status = waf.number("block.status", 403);
        b.blockStatus = status >= 400 && status <= 599 ? status : 403;
        String blockFile = waf.text("block.responseFile", null);
        b.blockResponseFile = blockFile == null || blockFile.isBlank() ? null : base.resolve(blockFile).normalize();
        b.addHeader = waf.flag("addHeader", true);
        b.defaultExclusions = waf.flag("defaultExclusions", true);
        b.logEnabled = waf.flag("log.enabled", true);
        b.logFile = base.resolve(waf.text("log.file", "logs/waf.log")).normalize();
        b.logIncludeQuery = waf.flag("log.includeQuery", false);
        int incBody = waf.number("log.includeBodyBytes", 0);
        b.logIncludeBodyBytes = Math.max(0, incBody);
        // 日志轮转（waf.log.maxBytes / waf.log.keepFiles）：默认 10 MiB × 5 份（有界，防日志无界增长）。
        // maxBytes<=0 → 默认（不关闭轮转）；keepFiles=0 → 轮转时丢弃旧文件（只保留当前文件）。
        long logMax = waf.longNumber("log.maxBytes", WafEventLogger.DEFAULT_MAX_BYTES);
        b.logMaxBytes = logMax <= 0 ? WafEventLogger.DEFAULT_MAX_BYTES : Math.min(logMax, 1024L * 1024 * 1024);
        int keep = waf.number("log.keepFiles", WafEventLogger.DEFAULT_KEEP_FILES);
        b.logKeepFiles = keep < 0 ? WafEventLogger.DEFAULT_KEEP_FILES : Math.min(keep, 1000);
        // CRS 运行时 TX 默认（§18.10/§18.11）：waf.crs.*；限额 <=0 表示不启用（不写 TX，对应 CRS 的 unlimited）。
        // totalArgLength：CRS 4.25.2 示例值 64000（CRS 默认注释/unlimited；OWC 与其他三条示例限额一致默认启用；
        // 上限 1e8 防误配）；对应 ARGS_COMBINED_SIZE 与 920390。
        ConfigNode crs = waf.child("crs");
        int maxNumArgs = crs.number("maxNumArgs", 255);
        int argNameLength = crs.number("argNameLength", 100);
        int argLength = crs.number("argLength", 400);
        int totalArgLength = crs.number("totalArgLength", 64_000);
        // §18.12：文件限额（CRS 4.25.2 crs-setup 示例值 1048576；<=0 不启用；上限 1 GiB 防误配）。
        int maxFileSize = crs.number("maxFileSize", 1_048_576);
        int combinedFileSizes = crs.number("combinedFileSizes", 1_048_576);
        b.crs = new CrsOptions(
                maxNumArgs <= 0 ? 0 : Math.min(maxNumArgs, 1_000_000),
                argNameLength <= 0 ? 0 : Math.min(argNameLength, 1_000_000),
                argLength <= 0 ? 0 : Math.min(argLength, 1_000_000),
                totalArgLength <= 0 ? 0 : Math.min(totalArgLength, 100_000_000),
                maxFileSize <= 0 ? 0 : Math.min(maxFileSize, 1_073_741_824),
                combinedFileSizes <= 0 ? 0 : Math.min(combinedFileSizes, 1_073_741_824),
                crs.flag("validateUtf8Encoding", false),
                crs.flag("xmlAttrInspect", true));
        b.features = WafFeatureConfig.from(waf, base);
        return new WafConfig(b);
    }

    /** 测试/嵌入式构造：默认值 + 指定开关（不读 ConfigNode）。 */
    public static WafConfig defaults(Path baseDir) {
        Path base = baseDir == null ? Path.of(".") : baseDir;
        Builder b = new Builder();
        b.rulesDir = base.resolve("conf/waf").normalize();
        b.exclusionsFile = b.rulesDir.resolve("exclusions.json");
        b.stateFile = b.rulesDir.resolve("state.json");
        b.logFile = base.resolve("logs/waf.log").normalize();
        return new WafConfig(b);
    }

    public WafConfig withEnabled(boolean v) {
        Builder b = toBuilder();
        b.enabled = v;
        return new WafConfig(b);
    }

    public WafConfig withMode(WafMode m) {
        Builder b = toBuilder();
        b.mode = m;
        return new WafConfig(b);
    }

    /** 指定生效规则集名（对应 rulesDir/rulesets/<name>/ 或内置/classpath 规则包）。 */
    public WafConfig withRuleset(String name) {
        Builder b = toBuilder();
        b.ruleset = name;
        return new WafConfig(b);
    }

    public WafConfig withRulesDir(Path dir) {
        Builder b = toBuilder();
        b.rulesDir = dir;
        b.exclusionsFile = dir.resolve("exclusions.json");
        b.stateFile = dir.resolve("state.json");
        return new WafConfig(b);
    }

    public WafConfig withLogFile(Path file) {
        Builder b = toBuilder();
        b.logFile = file;
        return new WafConfig(b);
    }

    public WafConfig withLogEnabled(boolean v) {
        Builder b = toBuilder();
        b.logEnabled = v;
        return new WafConfig(b);
    }

    public WafConfig withBlockStatus(int status) {
        Builder b = toBuilder();
        b.blockStatus = status;
        return new WafConfig(b);
    }

    /** 覆盖请求侧扫描预算（ms）；用于程序化配置/测试，避免依赖默认 50ms 的时序窗口。 */
    public WafConfig withScanBudgetMs(long ms) {
        Builder b = toBuilder();
        b.scanBudgetMs = ms;
        return new WafConfig(b);
    }

    private Builder toBuilder() {
        Builder b = new Builder();
        b.enabled = enabled; b.mode = mode; b.paranoiaLevel = paranoiaLevel; b.anomalyThreshold = anomalyThreshold;
        b.failMode = failMode; b.rulesDir = rulesDir; b.ruleset = ruleset; b.exclusionsFile = exclusionsFile;
        b.stateFile = stateFile; b.maxInspectBodyBytes = maxInspectBodyBytes; b.maxArgs = maxArgs;
        b.scanBudgetMs = scanBudgetMs; b.maxInspectValueChars = maxInspectValueChars;
        b.ruleSoftTimeoutMs = ruleSoftTimeoutMs;
        b.blockStatus = blockStatus; b.blockResponseFile = blockResponseFile;
        b.addHeader = addHeader; b.defaultExclusions = defaultExclusions; b.logEnabled = logEnabled; b.logFile = logFile;
        b.logIncludeQuery = logIncludeQuery; b.logIncludeBodyBytes = logIncludeBodyBytes;
        b.logMaxBytes = logMaxBytes; b.logKeepFiles = logKeepFiles;
        b.crs = crs;
        b.features = features;
        return b;
    }

    public boolean enabled() { return enabled; }
    public WafMode mode() { return mode; }
    public int paranoiaLevel() { return paranoiaLevel; }
    public int anomalyThreshold() { return anomalyThreshold; }
    public WafFailMode failMode() { return failMode; }
    public Path rulesDir() { return rulesDir; }
    public String ruleset() { return ruleset; }
    public Path exclusionsFile() { return exclusionsFile; }
    public Path stateFile() { return stateFile; }
    public long maxInspectBodyBytes() { return maxInspectBodyBytes; }
    public int maxArgs() { return maxArgs; }
    public long scanBudgetMs() { return scanBudgetMs; }
    /** 单变量值检查上限（字符；超出截断后再变换/匹配；默认 8192；0/负 → 默认）。 */
    public int maxInspectValueChars() { return maxInspectValueChars; }
    /** 单规则软时间片（ms；默认 2；0=关闭）：慢规则对长值启用可中断正则，超时放弃该规则本次匹配。 */
    public long ruleSoftTimeoutMs() { return ruleSoftTimeoutMs; }
    public int blockStatus() { return blockStatus; }
    public Path blockResponseFile() { return blockResponseFile; }
    public boolean addHeader() { return addHeader; }
    /** 内置默认排除（当前：920350 Host 为 IP 字面量，按 IP:port 访问是 OWC 常见部署形态）；默认 true。 */
    public boolean defaultExclusions() { return defaultExclusions; }
    public boolean logEnabled() { return logEnabled; }
    public Path logFile() { return logFile; }
    public boolean logIncludeQuery() { return logIncludeQuery; }
    public int logIncludeBodyBytes() { return logIncludeBodyBytes; }
    /** waf.log 单文件大小上限（字节；默认 10 MiB；达到后按大小轮转）。 */
    public long logMaxBytes() { return logMaxBytes; }
    /** waf.log 轮转保留的历史份数（默认 5；0 = 不保留备份，只保留当前文件）。 */
    public int logKeepFiles() { return logKeepFiles; }
    /** CRS 运行时 TX 默认/开关（参数限额、文件限额、UTF-8 校验、XML 属性检查；§18.10–§18.12）。 */
    public CrsOptions crs() { return crs; }
    /** P2/P3 功能配置（登录防护/上传检测/更新/响应侧/威胁情报/自动封禁）。 */
    public WafFeatureConfig features() { return features; }

    private static final class Builder {
        boolean enabled;
        WafMode mode = WafMode.DETECT;
        int paranoiaLevel = 1;
        int anomalyThreshold = 5;
        WafFailMode failMode = WafFailMode.OPEN;
        Path rulesDir;
        String ruleset = "owc-crs";
        Path exclusionsFile;
        Path stateFile;
        long maxInspectBodyBytes = 131_072L;
        int maxArgs = 10_000;
        long scanBudgetMs = 50L;
        int maxInspectValueChars = 1024;
        long ruleSoftTimeoutMs = 2;
        int blockStatus = 403;
        Path blockResponseFile;
        boolean addHeader = true;
        boolean defaultExclusions = true;
        boolean logEnabled = true;
        Path logFile;
        boolean logIncludeQuery;
        int logIncludeBodyBytes;
        long logMaxBytes = WafEventLogger.DEFAULT_MAX_BYTES;
        int logKeepFiles = WafEventLogger.DEFAULT_KEEP_FILES;
        CrsOptions crs = CrsOptions.defaults();
        WafFeatureConfig features;
    }
}
