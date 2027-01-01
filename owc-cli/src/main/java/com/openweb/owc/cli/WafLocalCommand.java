package com.openweb.owc.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;
import com.openweb.owc.waf.SecRuleParser;
import com.openweb.owc.waf.WafConfig;
import com.openweb.owc.waf.WafEngine;
import com.openweb.owc.waf.WafExclusions;
import com.openweb.owc.waf.WafMatch;
import com.openweb.owc.waf.WafRequestContext;
import com.openweb.owc.waf.WafRuleSet;
import com.openweb.owc.waf.WafRuleSetLoader;
import com.openweb.owc.waf.WafVerdict;

/**
 * 本地（离线）WAF 命令：{@code owc-cli waf verify} / {@code waf test}。
 * 不访问管理 API、不联网；使用本地 {@code conf/waf}（不存在则内置 owc-crs 规则包）求值。
 *
 * <p>配置来源：{@code <baseDir>/conf/server.json} 的 {@code waf.*}（存在时；含 paranoiaLevel/anomalyThreshold/
 * rulesDir/ruleset/exclusions），缺省按内置默认值。{@code --rulesDir} / {@code --ruleset} 可显式覆盖。</p>
 *
 * <p>退出码：0 成功；1 命令失败（加载/IO 错误，或 verify 发现规则解析/编译错误）；2 用法错误；
 * 3 {@code waf test --fail-on-block} 命中可阻断条件（或 {@code --fail-on-match} 命中任一规则）。</p>
 */
final class WafLocalCommand {

    static final int EXIT_OK = 0;
    static final int EXIT_ERROR = 1;
    static final int EXIT_USAGE = 2;
    static final int EXIT_BLOCKED = 3;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WafLocalCommand() {
    }

    private static Path baseDir(CliOptions options) {
        String b = options.option("baseDir", ".");
        return Path.of(b).toAbsolutePath().normalize();
    }

    /** 读取有效 WAF 配置：baseDir/conf/server.json 的 waf 段（存在且可解析）→ 默认值；再应用 --rulesDir/--ruleset。 */
    private static WafConfig config(CliOptions options, PrintStream err) {
        Path base = baseDir(options);
        WafConfig cfg = WafConfig.defaults(base);
        Path serverCfg = base.resolve("conf").resolve("server.json");
        if (Files.isRegularFile(serverCfg)) {
            try {
                ConfigNode root = JsonConfigManager.create(serverCfg).root();
                cfg = WafConfig.from(root, base);
            } catch (Exception e) {
                err.println("owc: warning: cannot read waf config from " + serverCfg + " (" + e.getMessage()
                        + "); using defaults");
            }
        }
        String rd = options.option("rulesDir", null);
        if (rd != null && !rd.isBlank()) {
            Path p = Path.of(rd);
            cfg = cfg.withRulesDir(p.isAbsolute() ? p.normalize() : base.resolve(p).normalize());
        }
        String rs = options.option("ruleset", null);
        if (rs != null && !rs.isBlank()) {
            cfg = cfg.withRuleset(rs.trim());
        }
        return cfg;
    }

    // ================================================================== waf verify

    /** 校验本地规则包：加载/编译并打印 included/skipped/规则数/错误摘要（规则集错误 → 退出码 1）。 */
    static int verify(CliOptions options, PrintStream out, PrintStream err) {
        WafConfig cfg = config(options, err);
        try {
            WafRuleSet rs = WafRuleSetLoader.load(cfg);
            List<Map<String, Object>> errors = new ArrayList<>();
            List<Map<String, Object>> sk = new ArrayList<>();
            for (SecRuleParser.Skipped s : rs.skipped()) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", s.id());
                sm.put("file", s.file());
                sm.put("reason", s.reason());
                sk.add(sm);
                if (isHardError(s.reason())) {
                    errors.add(sm);
                }
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", errors.isEmpty());
            m.put("name", rs.name());
            m.put("version", rs.version());
            m.put("builtin", rs.builtin());
            m.put("rulesDir", String.valueOf(cfg.rulesDir()));
            m.put("files", rs.files().size());
            m.put("included", rs.includedCount());
            m.put("skipped", rs.skippedCount());
            m.put("markers", rs.markerCount());
            // 编译进规则集的总条目数 = included + markers；skipped 不计入（未加载，显式列出）。
            m.put("rules", rs.rules().size());
            m.put("errorCount", errors.size());
            m.put("errors", errors);
            m.put("skippedByReason", rs.skippedByReason());
            m.put("warnings", rs.warnings());
            m.put("skippedDetail", sk);
            // CRS 运行时 TX 默认（§18.10/§18.11）：参数限额（含 total_arg_length → 920390；920360/920370/
            // 920380/920390 默认生效）、UTF-8 校验（920250 需显式开启）、XML 属性检查。
            m.put("crs", cfg.crs().toMap());
            out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(m));
            return errors.isEmpty() ? EXIT_OK : EXIT_ERROR;
        } catch (Exception e) {
            err.println("owc: waf verify failed: " + e.getMessage());
            return EXIT_ERROR;
        }
    }

    /**
     * skipped 原因是否属于「规则本身有错」（解析异常 / 非法或不安全的正则 / 缺少必要字段 / 数据文件缺失）——
     * 这类错误会让 verify 失败；而「不支持的特性」（chain、ctl、@detectSQLi 等）属于已声明的子集边界，
     * 只报告 skipped、不算错误。类别名称与 SecRuleParser / WafRegexSafety 的 reason 前缀保持一致。
     */
    static boolean isHardError(String reason) {
        if (reason == null || reason.isEmpty()) {
            return false;
        }
        // chain 子规则里的硬错误（非法正则/缺数据文件/解析异常）同样算规则错误；不支持的算子/动作/变量不算。
        String r = reason.startsWith("chain 子规则: ")
                ? reason.substring("chain 子规则: ".length()) : reason;
        return r.startsWith("chain 解析异常")
                || r.startsWith("chain 规则不完整")
                || r.startsWith("解析异常")
                || r.startsWith("正则不兼容")
                || r.startsWith("正则安全审查未通过")
                || r.startsWith("SecRule 缺少")
                || r.startsWith("SecRule 算子必须为引号形式")
                || r.startsWith("算子缺少 @ 前缀")
                || r.startsWith("空变量列表")
                || r.startsWith("id 非数字")
                || r.startsWith("phase 非数字")
                || r.startsWith("无法解析 setvar")
                || r.startsWith("@pmFromFile 数据文件不可用")
                || r.startsWith("@pmFromFile 数据文件缺失")
                || r.startsWith("数据文件缺失");
    }

    // ================================================================== waf test

    /** 离线回放请求（可变；由 --file 或命令行参数填充，显式选项覆盖文件中的对应字段）。 */
    static final class ReplayRequest {
        String method = "GET";
        String path = "/";
        String query = "";
        final Map<String, List<String>> headers = new LinkedHashMap<>();
        byte[] body = new byte[0];
    }

    /**
     * 离线回放单个请求：按当前规则/排除项求值并打印命中/动作/分数/是否可阻断（不写日志、不改状态）。
     * 支持直接参数（--method/--path/--query/--header/--ua/--cookie/--body/--content-type）或
     * {@code --file request.txt}（原始 HTTP/1.x 请求文本，可含多值/多行头；参数可覆盖其中字段）。
     */
    static int test(CliOptions options, PrintStream out, PrintStream err) {
        ReplayRequest rq;
        try {
            rq = new ReplayRequest();
            if (options.has("file")) {
                Path f = Path.of(options.option("file", ""));
                if (!Files.isRegularFile(f)) {
                    err.println("owc: waf test: request file not found: " + f);
                    return EXIT_ERROR;
                }
                try {
                    rq = parseRawRequest(Files.readAllBytes(f));
                } catch (IllegalArgumentException e) {
                    err.println("owc: waf test: invalid request file [" + f + "]: " + e.getMessage());
                    return EXIT_USAGE;
                }
            }
            // 显式参数覆盖（--file 也适用）
            if (options.has("method")) {
                rq.method = requireNonBlank(options.option("method", "GET"), "--method", err);
                if (rq.method == null) {
                    return EXIT_USAGE;
                }
                rq.method = rq.method.toUpperCase(Locale.ROOT);
            }
            if (options.has("path")) {
                rq.path = options.option("path", "/");
            }
            if (options.has("query")) {
                rq.query = options.option("query", "");
            }
            boolean bodyFromOption = options.has("body");
            if (bodyFromOption) {
                rq.body = options.option("body", "").getBytes(StandardCharsets.UTF_8);
            }
            String hv = options.option("header", null);
            if (hv != null) {
                int i = hv.indexOf(':');
                if (i <= 0) {
                    err.println("owc: waf test: --header must be 'Name: value' (got: " + hv + ")");
                    return EXIT_USAGE;
                }
                setHeader(rq.headers, hv.substring(0, i).trim(), hv.substring(i + 1).trim());
            }
            String ua = options.option("ua", null);
            if (ua != null) {
                setHeader(rq.headers, "User-Agent", ua);
            }
            String cookie = options.option("cookie", null);
            if (cookie != null) {
                setHeader(rq.headers, "Cookie", cookie);
            }
            String ctype = options.option("content-type", null);
            if (ctype != null) {
                setHeader(rq.headers, "Content-Type", ctype);
            }
            // 兼容原行为：--body 形如 a=b 且未指定 Content-Type → 默认 application/x-www-form-urlencoded
            // （--file 是原样回放，不自动补 Content-Type，避免改写文件里明确给定的请求）。
            if (bodyFromOption && !hasHeader(rq.headers, "Content-Type")
                    && options.option("body", "").contains("=")) {
                setHeader(rq.headers, "Content-Type", "application/x-www-form-urlencoded");
            }

            WafConfig cfg = config(options, err);
            WafRuleSet rs = WafRuleSetLoader.load(cfg);
            WafExclusions ex = WafExclusions.load(cfg.exclusionsFile(), cfg.defaultExclusions());
            WafEngine engine = new WafEngine(rs, ex, cfg.paranoiaLevel(), cfg.anomalyThreshold(),
                    Math.max(cfg.scanBudgetMs(), 500), cfg.maxInspectValueChars(), -1L,
                    cfg.ruleSoftTimeoutMs(), cfg.crs());
            WafRequestContext ctx = WafRequestContext.forTestBytes(rq.method, rq.path,
                    rq.query.isEmpty() ? null : rq.query, rq.body, rq.headers, "127.0.0.1");
            WafVerdict v = engine.evaluate(ctx);

            String action = !v.matched() ? "allow" : (v.blocked() ? "block" : "detect");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("matched", v.matched());
            m.put("blocked", v.blocked());
            m.put("action", action);
            m.put("directDeny", v.directDeny());
            m.put("score", v.score());
            m.put("anomalyThreshold", cfg.anomalyThreshold());
            m.put("paranoiaLevel", cfg.paranoiaLevel());
            m.put("ruleset", rs.name());
            m.put("ruleVersion", rs.version());
            m.put("rulesLoaded", rs.includedCount());
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("method", rq.method);
            req.put("path", rq.path);
            req.put("query", rq.query);
            req.put("bodyBytes", rq.body.length);
            req.put("headers", rq.headers);
            m.put("request", req);
            List<Map<String, Object>> list = new ArrayList<>();
            for (WafMatch mt : v.matches()) {
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("ruleId", mt.ruleId());
                mm.put("family", mt.ruleId() >= 980000 ? "OWC" : String.valueOf(mt.ruleId() / 1000));
                mm.put("severity", mt.severity());
                mm.put("phase", mt.phase());
                mm.put("msg", mt.msg());
                mm.put("matchedVar", mt.matchedVar());
                mm.put("directDeny", mt.directDeny());
                mm.put("tags", mt.tags());
                list.add(mm);
            }
            m.put("matches", list);
            out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(m));

            // 退出码（默认 0 = 回放成功，保持兼容；显式 --fail-on-block/--fail-on-match 时用于 CI 门禁）
            if (options.hasFlag("fail-on-block") && v.blocked()) {
                return EXIT_BLOCKED;
            }
            if (options.hasFlag("fail-on-match") && v.matched()) {
                return EXIT_BLOCKED;
            }
            return EXIT_OK;
        } catch (Exception e) {
            err.println("owc: waf test failed: " + e.getMessage());
            return EXIT_ERROR;
        }
    }

    private static String requireNonBlank(String v, String name, PrintStream err) {
        if (v == null || v.isBlank()) {
            err.println("owc: waf test: " + name + " requires a non-empty value");
            return null;
        }
        return v.trim();
    }

    /** 解析原始 HTTP/1.x 请求文本（请求行 + 头 + 空行 + body；CRLF/LF 均可）。 */
    static ReplayRequest parseRawRequest(byte[] data) {
        byte[] crlf = "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
        byte[] lf = "\n\n".getBytes(StandardCharsets.ISO_8859_1);
        int crlfPos = indexOf(data, crlf);
        int lfPos = indexOf(data, lf);
        int sep;
        int sepLen;
        // 取两者中最早出现者（LF 头 + body 内含 \r\n\r\n 时不能误把 body 当头部）
        if (crlfPos >= 0 && (lfPos < 0 || crlfPos <= lfPos)) {
            sep = crlfPos;
            sepLen = 4;
        } else if (lfPos >= 0) {
            sep = lfPos;
            sepLen = 2;
        } else {
            sep = -1;
            sepLen = 0;
        }
        String head = new String(sep < 0 ? data : Arrays.copyOfRange(data, 0, sep), StandardCharsets.UTF_8);
        byte[] body = sep < 0 ? new byte[0] : Arrays.copyOfRange(data, sep + sepLen, data.length);
        if (head.startsWith("\uFEFF")) {
            head = head.substring(1);
        }
        String[] lines = head.split("\r?\n");
        if (lines.length == 0 || lines[0].isBlank()) {
            throw new IllegalArgumentException("missing request line");
        }
        String[] parts = lines[0].trim().split("\\s+");
        if (parts.length < 2) {
            throw new IllegalArgumentException("invalid request line: " + lines[0]);
        }
        ReplayRequest rq = new ReplayRequest();
        rq.method = parts[0].toUpperCase(Locale.ROOT);
        String target = parts[1];
        String targetPath;
        String targetQuery;
        if (target.startsWith("http://") || target.startsWith("https://")) {
            try {
                URI u = URI.create(target);
                targetPath = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
                targetQuery = u.getRawQuery() == null ? "" : u.getRawQuery();
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("invalid request target: " + target);
            }
        } else {
            int q = target.indexOf('?');
            targetPath = q < 0 ? target : target.substring(0, q);
            targetQuery = q < 0 ? "" : target.substring(q + 1);
        }
        rq.path = targetPath.isEmpty() ? "/" : targetPath;
        rq.query = targetQuery;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException("invalid header line: " + line);
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            rq.headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
        rq.body = body;
        return rq;
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** 设置（替换）一个请求头（大小写不敏感；保证只保留给定值）。 */
    private static void setHeader(Map<String, List<String>> headers, String name, String value) {
        headers.keySet().removeIf(k -> k.equalsIgnoreCase(name));
        headers.put(name, List.of(value == null ? "" : value));
    }

    private static boolean hasHeader(Map<String, List<String>> headers, String name) {
        for (String k : headers.keySet()) {
            if (k.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }
}
