package com.openweb.owc.waf;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * CRS 兼容子集规则解析器（OWC 自研；无外部实现依赖）。
 *
 * <p>解析 OWASP CRS 的 {@code SecRule}/{@code SecAction}/{@code SecMarker} 文本（规则内容）。
 * 支持 {@code chain} 链式规则：链首（带 id/phase）与其后连续的 SecRule 子规则组成一个 {@link WafRule}
 * （{@link WafRule#chainRules}）；子规则不单独进入规则集，由 {@link WafEngine} 按顺序全部匹配才命中。
 * 链中任一环节使用不支持的算子/变换/动作/变量时，<strong>整条链</strong>跳过并在 skipped 中给出原因
 * （如「chain 子规则: 不支持的算子 @detectSQLi」「chain 子规则: ctl: 动作（P1 不支持运行期规则改写）」）；不静默降级。
 * 其它不支持的构造（{@code ctl:}、{@code @detectSQLi/@detectXSS}、未知算子/变换/动作、非法正则等）
 * 同样在解析期**显式 skip 并给原因**（不静默）；结果由 {@link WafRuleSetLoader} 汇报。</p>
 */
public final class SecRuleParser {

    /** 数据文件解析器（@pmFromFile）：按文件名返回行列表（不含注释/空行）；null = 不可用。 */
    public interface DataResolver {
        List<String> lines(String name);
    }

    public record Skipped(String id, String file, String reason) {
    }

    public static final class Result {
        public final List<WafRule> rules = new ArrayList<>();
        public final List<Skipped> skipped = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();
        public int ruleCount;        // SecRule 语句总数（含 skipped 与 chain 子规则）
        public int actionCount;      // SecAction 总数

        void skip(String id, String file, String reason) {
            String sid = id == null || id.isBlank() ? "?" : id;
            skipped.add(new Skipped(sid, file, reason));
        }
    }

    private static final Set<String> SUPPORTED_OPERATORS = Set.of(
            "rx", "pm", "pmFromFile", "contains", "containsWord", "beginsWith", "endsWith", "streq", "eq",
            "ge", "gt", "le", "lt", "within", "ipMatch", "validateByteRange", "validateUtf8Encoding",
            "validateUrlEncoding", "unconditionalMatch", "owcSqli", "owcXss");

    /**
     * 链式规则可用的变量集合（引擎可收集/求值）。{@code XML} 在 var 列表中允许出现（引擎不解析 XML →
     * 贡献空值，其它变量照常匹配，与非链规则一致）；{@code MATCHED_VAR*}/TX 为动态伪集合；
     * {@code ARGS_COMBINED_SIZE}（§18.11，920390）与 {@code FILES}/{@code FILES_NAMES}/{@code FILES_SIZES}/
     * {@code FILES_COMBINED_SIZE}/{@code FILES_TMPNAMES}/{@code REQBODY_PROCESSOR}（§18.12）已在支持范围内。
     * 出现其它集合 → 整条链跳过并报告。
     */
    private static final Set<String> CHAIN_SUPPORTED_COLLECTIONS = Set.of(
            "ARGS", "ARGS_GET", "ARGS_POST", "ARGS_NAMES", "ARGS_GET_NAMES", "ARGS_POST_NAMES",
            "ARGS_COMBINED_SIZE",
            "FILES", "FILES_NAMES", "FILES_SIZES", "FILES_COMBINED_SIZE", "FILES_TMPNAMES",
            "REQBODY_PROCESSOR",
            "REQUEST_URI", "REQUEST_URI_RAW", "REQUEST_FILENAME", "REQUEST_BASENAME", "QUERY_STRING",
            "REQUEST_METHOD", "REQUEST_PROTOCOL", "REQUEST_LINE", "REMOTE_ADDR", "SERVER_NAME",
            "REQUEST_BODY", "REQUEST_BODY_LENGTH", "REQUEST_HEADERS", "REQUEST_HEADERS_NAMES",
            "REQUEST_COOKIES", "REQUEST_COOKIES_NAMES", "RESPONSE_BODY", "RESPONSE_BODY_LENGTH",
            "RESPONSE_STATUS", "RESPONSE_HEADERS", "RESPONSE_HEADERS_NAMES", "RESPONSE_CONTENT_TYPE",
            "TX", "MATCHED_VARS", "MATCHED_VAR", "MATCHED_VAR_NAME", "XML");

    private SecRuleParser() {
    }

    /** 一条逻辑语句（已合并续行）。 */
    private record Logical(int lineNo, String text) {
    }

    /** 单条 SecRule 解析结果：rule 或 error 二选一。 */
    private static final class ParsedStmt {
        WafRule rule;
        String error;
    }

    public static Result parse(String fileName, String content, DataResolver dataResolver) {
        Result res = new Result();
        WafRule chainHead = null;
        String chainId = null;
        String chainError = null;
        List<WafRule> chainChildren = null;
        for (Logical ls : logicalStatements(content)) {
            String stmt = ls.text();
            int lineNo = ls.lineNo();
            try {
                if (stmt.startsWith("SecRule ")) {
                    res.ruleCount++;
                    boolean chainStatement = hasChainAction(stmt);
                    if (chainChildren != null) {
                        // 上一条 chain 首规则未结束：本条是链子规则（链内错误时仍吞到链尾，只记一条 skipped）
                        if (chainError == null) {
                            ParsedStmt p = parseRuleStatement(fileName, stmt, lineNo, dataResolver, true);
                            if (p.error != null) {
                                chainError = "chain 子规则: " + p.error;
                            } else {
                                chainChildren.add(p.rule);
                            }
                        }
                        if (!chainStatement) {
                            if (chainError != null) {
                                res.skip(chainId == null ? "?" : chainId, fileName, chainError);
                            } else {
                                chainHead.chainRules = chainChildren;
                                for (WafRule child : chainChildren) {
                                    child.phase = chainHead.phase;
                                }
                                res.rules.add(chainHead);
                            }
                            chainHead = null;
                            chainId = null;
                            chainError = null;
                            chainChildren = null;
                        }
                        continue;
                    }
                    if (chainStatement) {
                        // 链首：解析后等待子规则；链首失败也要吞完整条链（不把无 id 的子规则当独立规则报错）
                        chainChildren = new ArrayList<>();
                        chainId = idOf(stmt, res);
                        ParsedStmt p = parseRuleStatement(fileName, stmt, lineNo, dataResolver, false);
                        if (p.error != null) {
                            chainHead = null;
                            chainError = p.error;
                        } else {
                            chainHead = p.rule;
                            chainId = String.valueOf(chainHead.id);
                        }
                        continue;
                    }
                    ParsedStmt p = parseRuleStatement(fileName, stmt, lineNo, dataResolver, false);
                    if (p.error != null) {
                        res.skip(idOf(stmt, res), fileName, p.error);
                    } else {
                        res.rules.add(p.rule);
                    }
                } else {
                    if (chainChildren != null) {
                        if (chainError == null) {
                            chainError = "chain 子规则必须是 SecRule: " + firstWord(stmt);
                        }
                        continue;
                    }
                    if (stmt.startsWith("SecAction ")) {
                        res.actionCount++;
                        parseSecAction(fileName, stmt, dataResolver, res);
                    } else if (stmt.startsWith("SecMarker ")) {
                        WafRule m = new WafRule();
                        m.marker = unquote(stmt.substring("SecMarker".length()).trim());
                        m.file = fileName;
                        res.rules.add(m);
                    } else if (stmt.startsWith("SecDefaultAction")) {
                        res.warnings.add(fileName + ": SecDefaultAction 已忽略（OWC 固定语义：pass/异常评分）");
                    } else if (stmt.startsWith("SecRuleUpdateTargetById") || stmt.startsWith("SecRuleUpdateActionById")
                            || stmt.startsWith("SecRuleRemoveById") || stmt.startsWith("SecRuleRemoveByTag")
                            || stmt.startsWith("SecRuleRemoveByMsg") || stmt.startsWith("SecRuleUpdateTargetByTag")
                            || stmt.startsWith("SecRuleUpdateTargetByMsg")) {
                        res.skipped.add(new Skipped("directive", fileName,
                                "指令不支持（P1 不处理运行期规则排除/改写）：" + firstWord(stmt)));
                    } else if (stmt.startsWith("Include") || stmt.startsWith("SecInclude")) {
                        res.warnings.add(fileName + ": Include 已忽略（OWC 规则包自包含）");
                    } else {
                        res.skipped.add(new Skipped("directive", fileName, "未知指令/忽略：" + firstWord(stmt)));
                    }
                }
            } catch (RuntimeException e) {
                if (chainChildren != null) {
                    if (chainError == null) {
                        chainError = "chain 解析异常：" + e;
                    }
                } else {
                    res.skipped.add(new Skipped(idOf(stmt, res), fileName, "解析异常：" + e));
                }
            }
        }
        // 文件结束仍在链中（链首/子规则带 chain 但缺终止子规则）→ 整条链跳过
        if (chainChildren != null) {
            res.skip(chainId == null ? "?" : chainId, fileName,
                    chainError != null ? chainError : "chain 规则不完整（缺少终止子规则）");
        }
        return res;
    }

    /** 把规则文本拆成逻辑语句（去掉续行反斜杠；跳过空行/注释/非指令行）。 */
    private static List<Logical> logicalStatements(String content) {
        List<Logical> out = new ArrayList<>();
        List<String> lines = content.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (!looksLikeDirective(trimmed)) {
                continue;
            }
            StringBuilder sb = new StringBuilder(raw);
            int lineNo = i + 1;
            while (endsWithContinuation(sb)) {
                sb.setLength(sb.length() - 1);
                i++;
                if (i >= lines.size()) {
                    break;
                }
                sb.append(lines.get(i));
            }
            out.add(new Logical(lineNo, sb.toString().trim()));
        }
        return out;
    }

    private static boolean looksLikeDirective(String s) {
        return s.startsWith("SecRule") || s.startsWith("SecAction") || s.startsWith("SecMarker")
                || s.startsWith("SecDefaultAction") || s.startsWith("Include") || s.startsWith("SecInclude")
                || s.startsWith("SecRuleUpdate") || s.startsWith("SecRuleRemove")
                || s.startsWith("SecAudit") || s.startsWith("SecRequestBody") || s.startsWith("SecResponseBody")
                || s.startsWith("SecRuleEngine");
    }

    private static boolean endsWithContinuation(StringBuilder sb) {
        int n = 0;
        for (int i = sb.length() - 1; i >= 0 && sb.charAt(i) == '\\'; i--) {
            n++;
        }
        return (n & 1) == 1;
    }

    private static String firstWord(String s) {
        int sp = s.indexOf(' ');
        return sp < 0 ? s : s.substring(0, sp);
    }

    /** 粗略从语句文本里取 id（用于 skipped 记录）。 */
    private static String idOf(String stmt, Result res) {
        int idx = stmt.indexOf("id:");
        if (idx < 0) {
            return "?";
        }
        int j = idx + 3;
        while (j < stmt.length() && (Character.isDigit(stmt.charAt(j)) || stmt.charAt(j) == ' ')) {
            j++;
        }
        String s = stmt.substring(idx + 3, j).replace(" ", "");
        return s.isEmpty() ? "?" : s;
    }

    /** 仅当动作串里含独立 token {@code chain} 时判为链式规则（不误判正则内容）。 */
    static boolean hasChainAction(String stmt) {
        String rest = stmt.substring("SecRule".length()).trim();
        int sp = firstWhitespace(rest);
        if (sp < 0) {
            return false;
        }
        rest = rest.substring(sp).trim();
        if (!rest.startsWith("\"")) {
            return false;
        }
        int[] e = new int[1];
        readQuoted(rest, 0, e);
        String after = rest.substring(e[0]).trim();
        if (after.isEmpty()) {
            return false;
        }
        String actions;
        if (after.startsWith("\"")) {
            int[] e2 = new int[1];
            actions = readQuoted(after, 0, e2);
        } else {
            actions = after;
        }
        for (String t : splitActions(actions)) {
            if ("chain".equalsIgnoreCase(t.trim())) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------

    private static void parseSecAction(String fileName, String stmt, DataResolver dataResolver, Result res) {
        String rest = stmt.substring("SecAction".length()).trim();
        String actionStr = rest;
        if (rest.startsWith("\"")) {
            int[] end = new int[1];
            actionStr = readQuoted(rest, 0, end);
        }
        WafRule r = new WafRule();
        r.file = fileName;
        r.operator = "unconditionalMatch";
        String reason = parseActions(actionStr, r, true);
        if (reason != null) {
            res.skipped.add(new Skipped(r.id < 0 ? "action" : String.valueOf(r.id), fileName, reason));
            return;
        }
        res.rules.add(r);
    }

    /**
     * 解析一条 SecRule（不做 chain 分组；由 {@link #parse} 组链）。
     *
     * @param chainChild true = 链子规则（不要求 id/phase；变量必须在链支持集合内）
     */
    private static ParsedStmt parseRuleStatement(String fileName, String stmt, int lineNo,
                                                 DataResolver dataResolver, boolean chainChild) {
        ParsedStmt out = new ParsedStmt();
        String rest = stmt.substring("SecRule".length()).trim();
        int sp = firstWhitespace(rest);
        if (sp < 0) {
            out.error = "SecRule 缺少变量/算子";
            return out;
        }
        String vars = rest.substring(0, sp);
        rest = rest.substring(sp).trim();
        if (!rest.startsWith("\"")) {
            out.error = "SecRule 算子必须为引号形式";
            return out;
        }
        int[] end = new int[1];
        String opStr = readQuoted(rest, 0, end);
        String actionsStr = rest.substring(end[0]).trim();
        if (actionsStr.isEmpty()) {
            out.error = "SecRule 缺少动作串";
            return out;
        }
        String actionStr;
        if (actionsStr.startsWith("\"")) {
            int[] e2 = new int[1];
            actionStr = readQuoted(actionsStr, 0, e2);
        } else {
            actionStr = actionsStr;
        }
        WafRule r = new WafRule();
        r.file = fileName;
        r.lineNo = lineNo;
        // operator
        String op = opStr;
        if (op.startsWith("!")) {
            r.negated = true;
            op = op.substring(1);
        }
        int at = op.indexOf('@');
        if (at < 0) {
            out.error = "算子缺少 @ 前缀: " + opStr.substring(0, Math.min(40, opStr.length()));
            return out;
        }
        op = op.substring(at + 1);
        int ow = firstWhitespace(op);
        String opName = ow < 0 ? op : op.substring(0, ow);
        String opArg = ow < 0 ? "" : op.substring(ow).stripLeading();
        if (!SUPPORTED_OPERATORS.contains(opName)) {
            out.error = "不支持的算子 @" + opName;
            return out;
        }
        r.operator = opName;
        r.operatorArg = opArg;
        // actions
        String reason = parseActions(actionStr, r, false);
        if (reason != null) {
            out.error = reason;
            return out;
        }
        if (!chainChild) {
            if (r.id < 0) {
                out.error = "SecRule 缺少 id";
                return out;
            }
            if (r.phase < 1 || r.phase > 4) {
                out.error = "不支持的 phase " + r.phase + "（仅入站 1/2 与响应 3/4）";
                return out;
            }
        }
        // 变量列表（按 | 分割，但尊重 selector 中的 /regex/ 内的 |）
        for (String v : splitVariables(vars)) {
            String spec = v.trim();
            if (spec.isEmpty()) {
                continue;
            }
            if (spec.startsWith("!")) {
                r.excludeVariables.add(spec.substring(1).trim());
            } else {
                r.variables.add(spec);
            }
        }
        if (r.variables.isEmpty()) {
            out.error = "空变量列表";
            return out;
        }
        // 链式规则：变量集合须在引擎可求值范围内（不支持 → 整条链 skip 并给出明确原因，不静默降级）
        if (chainChild || r.chain) {
            String varErr = chainUnsupportedVariables(r);
            if (varErr != null) {
                out.error = varErr;
                return out;
            }
        }
        // operator 预编译/数据文件
        switch (opName) {
            case "rx" -> {
                String unsafe = WafRegexSafety.check(opArg);
                if (unsafe != null) {
                    String excerpt = opArg.length() > 110 ? opArg.substring(0, 110) + "…" : opArg;
                    out.error = "正则安全审查未通过: " + unsafe + " [" + excerpt + "]";
                    return out;
                }
                try {
                    r.pattern = Pattern.compile(opArg);
                } catch (PatternSyntaxException e) {
                    out.error = "正则不兼容/非法: " + shortReason(e.getMessage());
                    return out;
                }
            }
            case "pm" -> r.phrases = List.of(opArg.split("[\\s,]+"));
            case "pmFromFile" -> {
                if (dataResolver == null) {
                    out.error = "@pmFromFile 数据文件不可用: " + opArg;
                    return out;
                }
                List<String> lines = dataResolver.lines(opArg.trim());
                if (lines == null) {
                    out.error = "@pmFromFile 数据文件缺失: " + opArg;
                    return out;
                }
                r.phrases = lines;
            }
            default -> {
            }
        }
        // 性能：短语预小写、变换链缓存键（每请求重复使用，避免逐值/逐短语 toLowerCase）
        if (r.phrases != null && !r.phrases.isEmpty()) {
            List<String> lo = new ArrayList<>(r.phrases.size());
            for (String ph : r.phrases) {
                if (ph != null) {
                    lo.add(ph.toLowerCase(Locale.ROOT));
                }
            }
            r.phrasesLower = lo;
        }
        r.transformKey = String.join("\u0001", r.transforms);
        out.rule = r;
        return out;
    }

    /** 链式规则变量集合检查；返回 null = 全部可求值。 */
    private static String chainUnsupportedVariables(WafRule r) {
        for (String spec : r.variables) {
            String coll = variableCollection(spec);
            if (!CHAIN_SUPPORTED_COLLECTIONS.contains(coll)) {
                return "chain 使用不支持的变量: " + coll;
            }
        }
        for (String spec : r.excludeVariables) {
            String coll = variableCollection(spec);
            if (!CHAIN_SUPPORTED_COLLECTIONS.contains(coll)) {
                return "chain 使用不支持的变量: " + coll;
            }
        }
        return null;
    }

    private static String variableCollection(String spec) {
        String s = spec == null ? "" : spec.trim();
        if (s.startsWith("&")) {
            s = s.substring(1).trim();
        }
        if (s.startsWith("!")) {
            s = s.substring(1).trim();
        }
        int c = s.indexOf(':');
        return (c < 0 ? s : s.substring(0, c)).toUpperCase(Locale.ROOT);
    }

    /** 变量列表按 {@code |} 分割；selector 里的 {@code /regex/} 内部 {@code |} 不切（REGEX 不误断）。 */
    static List<String> splitVariables(String vars) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inRegex = false;
        boolean afterColon = false;
        boolean esc = false;
        for (int i = 0; i < vars.length(); i++) {
            char c = vars.charAt(i);
            if (esc) {
                cur.append(c);
                esc = false;
                continue;
            }
            // §18.11：XPath union 的 `|` 用 `\|` 转义（未转义的 `|` 仍是 SecRule 变量分隔符；
            // 如 `XML:/*|XML://@*` 是 CRS 的两个变量，而 `XML://a\|XML://b` 是单个 selector `//a|//b`）。
            if (!inRegex && c == '\\' && i + 1 < vars.length() && vars.charAt(i + 1) == '|') {
                cur.append('|');
                i++;
                continue;
            }
            if (c == '\\' && inRegex) {
                cur.append(c);
                esc = true;
                continue;
            }
            if (!inRegex) {
                if (c == '|') {
                    out.add(cur.toString());
                    cur.setLength(0);
                    afterColon = false;
                    continue;
                }
                cur.append(c);
                if (c == ':') {
                    afterColon = true;
                } else if (afterColon && c == '/') {
                    // 只有「/regex/」形态（下一个未转义 `/` 之后是 `|` 或串尾）才按 regex selector 处理。
                    // XML 的 XPath selector 以 `/` 开头（`XML:/*`、`XML://@*`），不能被当成 regex：
                    // 否则 `XML:/*|XML://@*` 里的 `|` 会被吞进 selector，导致整个 XML 目标变成非法 XPath。
                    inRegex = regexSelectorEndsAtDelimiter(vars, i);
                    afterColon = false;
                } else {
                    afterColon = false;
                }
            } else {
                cur.append(c);
                if (c == '/') {
                    inRegex = false;
                }
            }
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    /**
     * 从 openingSlash 开始的 `/.../` 是否为 regex selector：找到下一个未转义 `/`，其后（跳过空白）是 `|` 或串尾。
     * 例：`TX:/paramcounter_.../`、`TX:/a/|ARGS` → true；`XML:/*|XML://@*`、`XML://@*` → false（XPath）。
     */
    private static boolean regexSelectorEndsAtDelimiter(String vars, int openingSlash) {
        for (int j = openingSlash + 1; j < vars.length(); j++) {
            char c = vars.charAt(j);
            if (c == '\\') {
                j++;
                continue;
            }
            if (c == '/') {
                int k = j + 1;
                while (k < vars.length() && Character.isWhitespace(vars.charAt(k))) {
                    k++;
                }
                return k >= vars.length() || vars.charAt(k) == '|';
            }
        }
        return false;
    }

    private static String shortReason(String s) {
        if (s == null) {
            return "";
        }
        int nl = s.indexOf('\n');
        s = nl < 0 ? s : s.substring(0, nl);
        return s.length() > 100 ? s.substring(0, 100) : s;
    }

    /**
     * 解析动作串。返回 null = 成功；否则为跳过原因。
     *
     * @param actionOnly SecAction：允许无 id
     */
    static String parseActions(String actionStr, WafRule r, boolean actionOnly) {
        for (String token : splitActions(actionStr)) {
            if (token.isEmpty()) {
                continue;
            }
            int colon = token.indexOf(':');
            String rawName = (colon < 0 ? token : token.substring(0, colon)).trim();
            String name = rawName.toLowerCase(Locale.ROOT);
            String value = colon < 0 ? "" : token.substring(colon + 1);
            switch (name) {
                case "id" -> {
                    try {
                        r.id = Integer.parseInt(unquote(value).trim());
                    } catch (NumberFormatException e) {
                        return "id 非数字: " + value;
                    }
                }
                case "phase" -> {
                    try {
                        r.phase = Integer.parseInt(unquote(value).trim());
                    } catch (NumberFormatException e) {
                        return "phase 非数字: " + value;
                    }
                }
                case "deny", "drop" -> r.deny = true;
                case "block" -> r.blockMark = true;
                case "pass", "log", "nolog", "auditlog", "noauditlog", "multimatch" -> {
                    if ("multimatch".equals(name)) r.multiMatch = true;
                }
                case "capture" -> r.capture = true;
                case "msg" -> r.msg = unquote(value);
                case "logdata" -> r.logdata = unquote(value);
                case "tag" -> r.tags.add(unquote(value));
                case "severity" -> r.severity = unquote(value).trim().toUpperCase(Locale.ROOT);
                case "ver" -> r.ver = unquote(value);
                // §18.11：规则元数据（%{RULE.rev|maturity|accuracy}）
                case "rev" -> r.rev = unquote(value).trim();
                case "maturity" -> r.maturity = unquote(value).trim();
                case "accuracy" -> r.accuracy = unquote(value).trim();
                // §18.11：XPath 命名空间绑定（xmlns:prefix=uri；ModSecurity xmlns 动作）
                case "xmlns" -> {
                    String v = value.trim();
                    int eq = v.indexOf('=');
                    if (eq <= 0 || eq >= v.length() - 1) {
                        return "xmlns 动作格式无效（应为 xmlns:prefix=uri）: " + value;
                    }
                    String prefix = unquote(v.substring(0, eq).trim());
                    String uri = unquote(v.substring(eq + 1).trim());
                    if (prefix.isEmpty() || uri.isEmpty()) {
                        return "xmlns 动作格式无效（应为 xmlns:prefix=uri）: " + value;
                    }
                    r.namespaces.put(prefix, uri);
                }
                case "status", "expirevar", "blocking" -> {
                    // 忽略无害动作
                }
                case "t" -> {
                    String tr = unquote(value).trim();
                    if ("none".equals(tr)) {
                        r.transforms.clear();
                    } else if (!WafTransforms.SUPPORTED.contains(tr)) {
                        return "不支持的变换 t:" + tr;
                    } else {
                        r.transforms.add(tr);
                    }
                }
                case "setvar" -> {
                    WafRule.SetVar sv = parseSetVar(unquote(value));
                    if (sv == null) {
                        return "无法解析 setvar: " + value;
                    }
                    r.setVars.add(sv);
                }
                case "skipafter" -> r.skipAfter = unquote(value).trim();
                case "skip" -> {
                    try {
                        r.skipNext = Integer.parseInt(unquote(value).trim());
                    } catch (NumberFormatException ignored) {
                        // ignore
                    }
                }
                case "chain" -> r.chain = true;
                case "ctl" -> {
                    String reason = parseCtl(unquote(value), r);
                    if (reason != null) {
                        return reason;
                    }
                }
                case "initcol" -> {
                    String reason = parseInitCol(unquote(value), r);
                    if (reason != null) {
                        return reason;
                    }
                }
                case "exec", "redirect", "proxy", "append", "prepend", "setenv", "setuid", "logdata2" -> {
                    return "不支持的动作: " + rawName;
                }
                default -> {
                    if (actionOnly && ("log".equals(name) || "pass".equals(name) || "nolog".equals(name))) {
                        continue;
                    }
                    return "不支持的动作: " + rawName;
                }
            }
        }
        return null;
    }

    /**
     * 解析 {@code ctl:action=value[;target]}（2026-12-26 第五轮）。支持 CRS 4.25.2 实际用到的子集：
     * ruleRemoveTargetByTag / ruleRemoveTargetById / ruleRemoveByTag / ruleRemoveById / ruleEngine /
     * requestBodyProcessor（URLENCODED|JSON|XML）/ forceRequestBodyVariable（On|Off）。未知动作/非法值 →
     * skip 原因（不静默降级）。
     */
    private static String parseCtl(String raw, WafRule r) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            return "ctl: 动作缺少参数";
        }
        int semi = s.indexOf(';');
        String head = semi < 0 ? s : s.substring(0, semi);
        String target = semi < 0 ? null : s.substring(semi + 1).trim();
        int eq = head.indexOf('=');
        if (eq <= 0 || eq >= head.length() - 1) {
            return "ctl 动作格式无效（应为 ctl:action=value[;target]）: " + raw;
        }
        String actionRaw = head.substring(0, eq).trim();
        String action = actionRaw.toLowerCase(Locale.ROOT);
        String value = unquote(head.substring(eq + 1).trim());
        switch (action) {
            case "ruleremovetargetbytag" -> {
                if (value.isEmpty() || target == null || target.isEmpty()) {
                    return "ctl:ruleRemoveTargetByTag 需要 tag;target: " + raw;
                }
                r.ctls.add(new WafRule.Ctl(action, value, target));
            }
            case "ruleremovetargetbyid" -> {
                String id = value.trim();
                try {
                    Integer.parseInt(id);
                } catch (NumberFormatException e) {
                    return "ctl:ruleRemoveTargetById id 非数字: " + raw;
                }
                if (target == null || target.isEmpty()) {
                    return "ctl:ruleRemoveTargetById 需要 id;target: " + raw;
                }
                r.ctls.add(new WafRule.Ctl(action, id, target));
            }
            case "ruleremovebytag" -> {
                if (value.isEmpty()) {
                    return "ctl:ruleRemoveByTag tag 为空";
                }
                r.ctls.add(new WafRule.Ctl(action, value, null));
            }
            case "ruleremovebyid" -> {
                try {
                    Integer.parseInt(value.trim());
                } catch (NumberFormatException e) {
                    return "ctl:ruleRemoveById id 非数字: " + raw;
                }
                r.ctls.add(new WafRule.Ctl(action, value.trim(), null));
            }
            case "ruleengine" -> {
                String v = value.trim().toLowerCase(Locale.ROOT);
                if (!v.equals("on") && !v.equals("off") && !v.equals("detectiononly")) {
                    return "ctl:ruleEngine 仅支持 On|Off|DetectionOnly: " + raw;
                }
                r.ctls.add(new WafRule.Ctl(action, v, null));
            }
            case "requestbodyprocessor" -> {
                String v = value.trim().toUpperCase(Locale.ROOT);
                if (!v.equals("URLENCODED") && !v.equals("JSON") && !v.equals("XML")) {
                    return "ctl:requestBodyProcessor 仅支持 URLENCODED|JSON|XML: " + raw;
                }
                r.ctls.add(new WafRule.Ctl(action, v, null));
            }
            case "forcerequestbodyvariable" -> {
                String v = value.trim().toLowerCase(Locale.ROOT);
                if (!v.equals("on") && !v.equals("off")) {
                    return "ctl:forceRequestBodyVariable 仅支持 On|Off: " + raw;
                }
                r.ctls.add(new WafRule.Ctl(action, v, null));
            }
            default -> {
                return "不支持的 ctl 动作: ctl:" + raw;
            }
        }
        return null;
    }

    /** 解析 {@code initcol:<collection>=<key 模板>}（2026-12-26 第五轮）：集合名为 [a-z][a-z0-9_]*；键模板非空。 */
    private static String parseInitCol(String raw, WafRule r) {
        String s = raw == null ? "" : raw.trim();
        int eq = s.indexOf('=');
        if (eq <= 0 || eq >= s.length() - 1) {
            return "initcol 格式无效（应为 initcol:collection=key）: " + raw;
        }
        String coll = s.substring(0, eq).trim().toLowerCase(Locale.ROOT);
        String key = s.substring(eq + 1).trim();
        if (!coll.matches("[a-z][a-z0-9_]{0,31}")) {
            return "initcol 集合名非法: " + coll;
        }
        if (key.isEmpty() || key.length() > 160) {
            return "initcol 键为空或过长: " + raw;
        }
        r.initCols.add(new WafRule.InitCol(coll, key));
        return null;
    }

    private static WafRule.SetVar parseSetVar(String raw) {
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.startsWith("!")) {
            String name = s.substring(1).trim().toLowerCase(Locale.ROOT);
            return name.isEmpty() ? null : new WafRule.SetVar(name, "=", "", true);
        }
        int eq = s.indexOf('=');
        if (eq <= 0) {
            return null;
        }
        String name = s.substring(0, eq).trim().toLowerCase(Locale.ROOT);
        String rhs = s.substring(eq + 1);
        String op = "=";
        if (rhs.startsWith("+")) {
            op = "+";
            rhs = rhs.substring(1);
        } else if (rhs.startsWith("-")) {
            op = "-";
            rhs = rhs.substring(1);
        }
        return new WafRule.SetVar(name, op, rhs, false);
    }

    private static String unquote(String v) {
        if (v == null) {
            return "";
        }
        String s = v.trim();
        if (s.length() >= 2 && ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\"")))) {
            char q = s.charAt(0);
            s = s.substring(1, s.length() - 1);
            if (q == '\'') {
                s = s.replace("\\'", "'");
            } else {
                s = s.replace("\\\"", "\"");
            }
        }
        return s;
    }

    /** 读一个双引号字符串（处理反斜杠转义）；返回内容，end[0] 设为闭合引号后的下标。 */
    static String readQuoted(String s, int start, int[] end) {
        if (start >= s.length() || s.charAt(start) != '"') {
            end[0] = start;
            return "";
        }
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '"') {
                int bs = 0;
                for (int k = i - 1; k >= start && s.charAt(k) == '\\'; k--) {
                    bs++;
                }
                if ((bs & 1) == 0) {
                    end[0] = i + 1;
                    return s.substring(start + 1, i);
                }
            }
            i++;
        }
        end[0] = s.length();
        return s.substring(start + 1);
    }

    /** 按逗号切分动作串（尊重单/双引号与反斜杠转义）。 */
    static List<String> splitActions(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inS = false;
        boolean inD = false;
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                cur.append(c);
                esc = false;
                continue;
            }
            if (c == '\\') {
                cur.append(c);
                esc = true;
                continue;
            }
            if (c == '\'' && !inD) {
                inS = !inS;
                cur.append(c);
                continue;
            }
            if (c == '"' && !inS) {
                inD = !inD;
                cur.append(c);
                continue;
            }
            if (c == ',' && !inS && !inD) {
                out.add(cur.toString().trim());
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        if (cur.length() > 0) {
            out.add(cur.toString().trim());
        }
        return out;
    }

    private static int firstWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return i;
            }
        }
        return -1;
    }
}
