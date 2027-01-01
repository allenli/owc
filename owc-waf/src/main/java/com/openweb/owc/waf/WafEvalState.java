package com.openweb.owc.waf;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 单请求求值状态：TX 变量（大小写不敏感）+ 宏展开 + 当前规则/请求上下文（§18.11）。
 *
 * <p>宏：{@code %{tx.*}}、{@code %{MATCHED_VAR}} / {@code %{MATCHED_VAR_NAME}}（§18.10）、
 * {@code %{RULE.*}}（ModSecurity RULE 集合字段 + OWC 扩展 tags）、{@code %{ARGS_COMBINED_SIZE}}、
 * {@code %{FILES}} / {@code %{FILES_NAMES}} / {@code %{FILES_SIZES}} / {@code %{FILES_TMPNAMES}} /
 * {@code %{FILES_COMBINED_SIZE}} / {@code %{REQBODY_PROCESSOR}}（§18.12）。</p>
 */
public final class WafEvalState {

    private final Map<String, String> tx = new LinkedHashMap<>();
    /** 最近一次规则求值命中的变量值（MATCHED_VAR / MATCHED_VARS / MATCHED_VAR_NAME；链式规则上下文用）。 */
    private List<WafRequestContext.Value> matchedValues = List.of();
    /** 当前规则上下文（{@code %{RULE.*}}）：链式规则按 ModSecurity 语义取链首（§18.11）。 */
    private WafRule ruleContext;
    /** 当前正在求值的规则节（链子规则时为其自身）：{@code xmlns} 命名空间绑定按它取（§18.11）。 */
    private WafRule evaluatingRule;
    /** 当前请求上下文（{@code %{ARGS_COMBINED_SIZE}} 宏；响应侧 phase 也可以有同一请求视图）。 */
    private WafRequestContext requestContext;

    // ---- ctl / initcol（2026-12-26 第五轮） ----
    /** ctl:ruleRemoveByTag/ById 的后续规则跳过集合。 */
    private final Set<String> removedRuleTags = new HashSet<>();
    private final Set<Integer> removedRuleIds = new HashSet<>();
    /** ctl:ruleRemoveTargetByTag/ById：后续规则中移除指定变量 target。 */
    private final List<TargetRemoval> targetRemovals = new ArrayList<>();
    /** ctl 作用对象（整条规则/链 = 链首）：target 移除按该规则的 tags / id 匹配。 */
    private WafRule controlContextRule;
    /** ctl:ruleEngine：0=On，1=DetectionOnly，2=Off。 */
    private int ruleEngineMode;
    /** initcol 持久集合（引擎级共享）+ 本次请求已 init 的集合（collection → key）。 */
    private WafCollections collections;
    private final Map<String, String> activeCollections = new LinkedHashMap<>();
    /** ctl:requestBodyProcessor 改写后置位 → 引擎清空本请求 raw/trans 变量缓存（REQBODY_PROCESSOR/ARGS 等需重读）。 */
    private boolean requestContextChanged;

    /** 本次规则求值是否触发软时间片（超时放弃该规则剩余值匹配）。 */
    public boolean deadlineHit;

    private record TargetRemoval(boolean byId, String key, String target) {
    }

    void setCollections(WafCollections collections) {
        this.collections = collections;
    }

    /** ctl:ruleRemoveByTag —— 后续规则（含链首）带该 tag → 跳过。 */
    public void removeRulesByTag(String tag) {
        if (tag != null && !tag.isEmpty()) {
            removedRuleTags.add(tag);
        }
    }

    /** ctl:ruleRemoveById —— 后续规则 id 命中 → 跳过。 */
    public void removeRulesById(int id) {
        removedRuleIds.add(id);
    }

    /** ctl:ruleRemoveTargetByTag —— 后续带该 tag 的规则移除指定变量 selector。 */
    public void removeTargetByTag(String tag, String target) {
        if (tag != null && target != null && !target.isEmpty()) {
            targetRemovals.add(new TargetRemoval(false, tag, target.trim()));
            requestContextChanged = true; // F-M1：值层过滤依赖 target 集合 → 清 raw/trans 缓存
        }
    }

    /** ctl:ruleRemoveTargetById —— 后续该 id 规则移除指定变量 selector。 */
    public void removeTargetById(int id, String target) {
        if (target != null && !target.isEmpty()) {
            targetRemovals.add(new TargetRemoval(true, String.valueOf(id), target.trim()));
            requestContextChanged = true; // F-M1：值层过滤依赖 target 集合 → 清 raw/trans 缓存
        }
    }

    public boolean isRuleRemoved(WafRule r) {
        if (r == null) {
            return false;
        }
        if (removedRuleIds.contains(r.id)) {
            return true;
        }
        for (String tag : removedRuleTags) {
            if (r.tags.contains(tag)) {
                return true;
            }
        }
        return false;
    }

    void setControlContextRule(WafRule r) {
        this.controlContextRule = r;
    }

    /** 是否有任何 ctl:ruleRemoveTargetBy* 注册（供值层过滤快速跳过）。 */
    public boolean hasTargetRemovals() {
        return !targetRemovals.isEmpty();
    }

    /**
     * R7-R1-01：当前规则上下文适用的 target-removal 签名（按注册顺序；仅包含 {@link #appliesTo} 的条目）。
     * WafEngine 把该签名并入 raw/trans 缓存键：同一 spec 被不同规则复用时，值级过滤结果不再互相污染；
     * 无适用移除的规则仍共享「未过滤」基础缓存。targetRemovals 注册/变更时引擎清空缓存。
     */
    public String targetRemovalSignature() {
        if (targetRemovals.isEmpty() || controlContextRule == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (TargetRemoval tr : targetRemovals) {
            if (!appliesTo(tr)) {
                continue;
            }
            sb.append(tr.byId ? 'i' : 't').append('=').append(tr.key).append(':')
                    .append(tr.target).append('\u0001');
        }
        return sb.toString();
    }

    private boolean appliesTo(TargetRemoval tr) {
        if (controlContextRule == null) {
            return false;
        }
        return tr.byId ? controlContextRule.id == Integer.parseInt(tr.key)
                : controlContextRule.tags.contains(tr.key);
    }

    /** 变量/目标名的 collection 部分（大写；去前导 & 与 selector）。 */
    private static String targetCollection(String spec) {
        String s = spec.trim();
        if (s.startsWith("&")) {
            s = s.substring(1).trim();
        }
        int c = s.indexOf(':');
        return (c < 0 ? s : s.substring(0, c)).toUpperCase(Locale.ROOT);
    }

    /** 变量/目标名的 selector 部分（无 → null；保留原始大小写）。 */
    private static String targetSelector(String spec) {
        String s = spec.trim();
        if (s.startsWith("&")) {
            s = s.substring(1).trim();
        }
        int c = s.indexOf(':');
        return c < 0 ? null : s.substring(c + 1);
    }

    /**
     * 按参数 target 的家族匹配（2026-12-26 R6 审查 F-M1）：`ARGS:secret` 对规则目标 `ARGS` 与 `ARGS_NAMES`
     * 都生效；`REQUEST_HEADERS:x` 同时适用于 `REQUEST_HEADERS_NAMES`（FILES 同理）。更具体的 ARGS_GET/POST
     * 只匹配自身及 *NAMES（不扩散到合并的 ARGS，避免误移除同名 POST/GET 参数）。
     */
    private static boolean targetFamilyMatches(String removedColl, String specColl) {
        if (removedColl.equals(specColl)) {
            return true;
        }
        return switch (removedColl) {
            case "ARGS" -> specColl.equals("ARGS_NAMES") || specColl.equals("ARGS_GET")
                    || specColl.equals("ARGS_POST") || specColl.equals("ARGS_GET_NAMES")
                    || specColl.equals("ARGS_POST_NAMES");
            case "ARGS_GET" -> specColl.equals("ARGS_GET_NAMES");
            case "ARGS_POST" -> specColl.equals("ARGS_POST_NAMES");
            case "REQUEST_HEADERS" -> specColl.equals("REQUEST_HEADERS_NAMES");
            case "REQUEST_COOKIES" -> specColl.equals("REQUEST_COOKIES_NAMES");
            case "RESPONSE_HEADERS" -> specColl.equals("RESPONSE_HEADERS_NAMES");
            case "FILES" -> specColl.equals("FILES_NAMES") || specColl.equals("FILES_SIZES")
                    || specColl.equals("FILES_TMPNAMES");
            default -> false;
        };
    }

    /** selector 是否匹配值名（`/re/` → find；否则大小写不敏感相等）。 */
    private static boolean targetSelectorMatches(String name, String selector) {
        if (name == null || selector == null || selector.isEmpty()) {
            return false;
        }
        if (selector.length() >= 2 && selector.startsWith("/") && selector.endsWith("/")) {
            try {
                return java.util.regex.Pattern.compile(selector.substring(1, selector.length() - 1))
                        .matcher(name).find();
            } catch (java.util.regex.PatternSyntaxException e) {
                return false;
            }
        }
        return name.equalsIgnoreCase(selector);
    }

    /**
     * 当前规则/链上下文下，变量 spec 是否整体被 ctl:ruleRemoveTargetBy* 移除：
     *  - 整 selector 相等（如 `XML://@*` / `REQUEST_FILENAME` / `ARGS:secret`）；
     *  - 无 selector 的集合移除（如 `ARGS`）适用于同 collection 的带 selector 目标（`ARGS:secret`）。
     * 按参数 target（`ARGS:secret` 对规则目标 `ARGS`）不整条跳过，而是在 {@link #isValueRemoved} 处逐值过滤。
     */
    public boolean isTargetRemoved(String spec) {
        if (spec == null || controlContextRule == null || targetRemovals.isEmpty()) {
            return false;
        }
        String s = spec.trim();
        String scoll = targetCollection(s);
        for (TargetRemoval tr : targetRemovals) {
            if (!appliesTo(tr)) {
                continue;
            }
            String t = tr.target;
            if (s.equalsIgnoreCase(t)) {
                return true;
            }
            String tsel = targetSelector(t);
            if (tsel == null && targetCollection(t).equals(scoll)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 2026-12-26 R6 审查 F-M1（Major）：当前规则上下文下，collection 中名为 valueName 的值是否被
     * ctl:ruleRemoveTargetByTag/ById 的按参数 target（`ARGS:secret`、`ARGS:/^x/`、`REQUEST_HEADERS:X` 等）移除。
     * 仅在 {@link #isTargetRemoved} 未整条跳过时（集合/带 selector 的 spec）逐值过滤。
     */
    public boolean isValueRemoved(String coll, String valueName) {
        if (coll == null || controlContextRule == null || targetRemovals.isEmpty()) {
            return false;
        }
        String scoll = coll.toUpperCase(Locale.ROOT);
        for (TargetRemoval tr : targetRemovals) {
            if (!appliesTo(tr)) {
                continue;
            }
            String tsel = targetSelector(tr.target);
            if (tsel == null) {
                continue; // 无 selector 的整集合移除由 isTargetRemoved 处理
            }
            if (!targetFamilyMatches(targetCollection(tr.target), scoll)) {
                continue;
            }
            if (targetSelectorMatches(valueName, tsel)) {
                return true;
            }
        }
        return false;
    }

    /** ctl:ruleEngine=On|DetectionOnly|Off。 */
    public void setRuleEngine(String mode) {
        String m = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        switch (m) {
            case "off" -> ruleEngineMode = 2;
            case "detectiononly" -> ruleEngineMode = 1;
            default -> ruleEngineMode = 0;
        }
    }

    public boolean isEngineOff() {
        return ruleEngineMode == 2;
    }

    public boolean isDetectionOnly() {
        return ruleEngineMode == 1;
    }

    /**
     * initcol：初始化持久集合键并标记本次请求可读写该集合。键长度上限 256（超长忽略）；集合满 → false。
     */
    public boolean initCollection(String collection, String key) {
        if (collections == null || collection == null || key == null || key.isEmpty() || key.length() > 256) {
            return false;
        }
        if (!collections.init(collection, key)) {
            return false;
        }
        activeCollections.put(collection, key);
        return true;
    }

    /** setvar 名称是否为集合变量（{@code <collection>.<key>} 且该集合已在本次请求 initcol）。 */
    public boolean isCollectionVar(String name) {
        if (name == null || collections == null) {
            return false;
        }
        int dot = name.indexOf('.');
        if (dot <= 0) {
            return false;
        }
        return activeCollections.containsKey(name.substring(0, dot).toLowerCase(Locale.ROOT));
    }

    /** 写集合变量（{@code =}/{@code +}/{@code -}；语义同 TX setvar）。 */
    public void writeCollectionVar(String name, String op, String value) {
        int dot = name.indexOf('.');
        if (dot <= 0 || collections == null) {
            return;
        }
        String coll = name.substring(0, dot).toLowerCase(Locale.ROOT);
        if (!activeCollections.containsKey(coll)) {
            return;
        }
        String key = name.substring(dot + 1);
        if (key.isEmpty() || key.length() > WafCollections.MAX_KEY_LENGTH) {
            return; // 2026-12-26 R6 审查 F-m4：动态键长度上限
        }
        String cur = collections.get(coll, key);
        String nv;
        switch (op == null ? "=" : op) {
            case "+" -> nv = String.valueOf(asInt(cur) + asInt(value));
            case "-" -> nv = String.valueOf(asInt(cur) - asInt(value));
            default -> nv = value == null ? "" : value;
        }
        if (nv.length() > WafCollections.MAX_VALUE_LENGTH) {
            nv = nv.substring(0, WafCollections.MAX_VALUE_LENGTH); // F-m4：集合值长度上限（与 WafCollections.set 一致）
        }
        collections.set(coll, key, nv);
    }

    /** 标记请求上下文已由 ctl 改写（引擎在规则动作后清缓存）。 */
    public void markRequestContextChanged() {
        this.requestContextChanged = true;
    }

    /** 取出并清除「请求上下文已改写」标记。 */
    public boolean consumeRequestContextChanged() {
        boolean v = requestContextChanged;
        requestContextChanged = false;
        return v;
    }

    private static int asInt(String s) {
        if (s == null) {
            return 0;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public String tx(String name) {
        return tx.get(norm(name));
    }

    public boolean hasTx(String name) {
        return tx.containsKey(norm(name));
    }

    public void setTx(String name, String value) {
        tx.put(norm(name), value == null ? "" : value);
    }

    public void removeTx(String name) {
        tx.remove(norm(name));
    }

    /** TX 值数量（ModSecurity &TX:var 语义；OWC 每键单值 → 0/1）。 */
    public int txCount(String name) {
        return tx.containsKey(norm(name)) ? 1 : 0;
    }

    public Map<String, String> txMap() {
        return tx;
    }

    /** 最近一次命中（含链式规则当前链节）的变量值；供子规则 MATCHED_VARS / MATCHED_VAR 使用。 */
    public List<WafRequestContext.Value> matchedValues() {
        return matchedValues;
    }

    public void setMatchedValues(List<WafRequestContext.Value> values) {
        this.matchedValues = values == null ? List.of() : List.copyOf(values);
    }

    /** 当前规则上下文（{@code %{RULE.*}} 的数据源；链式规则为链首）。 */
    public WafRule ruleContext() {
        return ruleContext;
    }

    public void setRuleContext(WafRule rule) {
        this.ruleContext = rule;
    }

    /** 当前正在求值的规则节（链子规则时为其自身；用于 xmlns 命名空间绑定）。 */
    public WafRule evaluatingRule() {
        return evaluatingRule;
    }

    public void setEvaluatingRule(WafRule rule) {
        this.evaluatingRule = rule;
    }

    /** 当前请求视图（{@code %{ARGS_COMBINED_SIZE}} 宏用）。 */
    public WafRequestContext requestContext() {
        return requestContext;
    }

    public void setRequestContext(WafRequestContext ctx) {
        this.requestContext = ctx;
    }

    /** TX 快照（链式规则失败时回滚 capture 写入的 TX.0.. 等）。 */
    public Map<String, String> txSnapshot() {
        return new LinkedHashMap<>(tx);
    }

    /** 回滚 TX 到快照（链式规则未整体命中：不留下半截 capture/setvar 状态）。 */
    public void restoreTx(Map<String, String> snapshot) {
        tx.clear();
        if (snapshot != null) {
            tx.putAll(snapshot);
        }
    }

    private static String norm(String name) {
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (n.startsWith("tx.")) {
            n = n.substring(3);
        }
        return n;
    }

    /**
     * 展开宏（大小写不敏感）：
     * <ul>
     *   <li>{@code %{tx.name}} / {@code %{TX.name}}；未知 → 空串；</li>
     *   <li>{@code %{MATCHED_VAR}} / {@code %{MATCHED_VAR_NAME}}（§18.10：最近一次规则/链节命中的值 / 完整变量名）；</li>
     *   <li>{@code %{RULE.id|rev|severity|msg|logdata|ver|maturity|accuracy|tags}}（§18.11）；</li>
     *   <li>{@code %{ARGS_COMBINED_SIZE}}（§18.11）；</li>
     *   <li>{@code %{FILES}} / {@code %{FILES_NAMES}} / {@code %{FILES_SIZES}}（多值以 {@code ,} 连接；
     *       OWC 扩展，§18.12）、{@code %{FILES_TMPNAMES}}（恒空）、{@code %{FILES_COMBINED_SIZE}}、
     *       {@code %{REQBODY_PROCESSOR}}；</li>
     *   <li>其它 {@code %{...}} 原样保留。</li>
     * </ul>
     * 用于 msg / setvar 名称与值 / 算子参数。
     */
    public String expand(String template) {
        if (template == null || !template.contains("%{")) {
            return template == null ? "" : template;
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < template.length()) {
            int start = template.indexOf("%{", i);
            if (start < 0) {
                out.append(template, i, template.length());
                break;
            }
            out.append(template, i, start);
            int end = template.indexOf('}', start + 2);
            if (end < 0) {
                out.append(template, start, template.length());
                break;
            }
            String name = template.substring(start + 2, end).trim();
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.startsWith("tx.")) {
                String v = tx.get(lower.substring(3));
                out.append(v == null ? "" : v);
            } else if ("matched_var".equals(lower)) {
                out.append(matchedValue());
            } else if ("matched_var_name".equals(lower)) {
                out.append(matchedName());
            } else if (lower.startsWith("rule.")) {
                out.append(ruleField(lower.substring("rule.".length())));
            } else if (collections != null && lower.indexOf('.') > 0
                    && activeCollections.containsKey(lower.substring(0, lower.indexOf('.')))) {
                // initcol 集合宏：%{global.<key>} / %{ip.<key>}（仅本次请求 initcol 过的集合）
                int dot = lower.indexOf('.');
                String coll = lower.substring(0, dot);
                String key = name.substring(dot + 1);
                String v = collections.get(coll, key);
                out.append(v == null ? "" : v);
            } else if ("args_combined_size".equals(lower)) {
                out.append(requestContext == null ? "" : String.valueOf(requestContext.argsCombinedSize()));
            } else if ("files".equals(lower)) {
                out.append(requestContext == null ? "" : joinValues(requestContext.files()));
            } else if ("files_names".equals(lower)) {
                out.append(requestContext == null ? "" : joinValues(requestContext.filesNames()));
            } else if ("files_sizes".equals(lower)) {
                out.append(requestContext == null ? "" : joinValues(requestContext.filesSizes()));
            } else if ("files_tmpnames".equals(lower)) {
                out.append(requestContext == null ? "" : joinValues(requestContext.filesTmpNames()));
            } else if ("files_combined_size".equals(lower)) {
                out.append(requestContext == null ? "" : String.valueOf(requestContext.filesCombinedSize()));
            } else if ("reqbody_processor".equals(lower)) {
                out.append(requestContext == null ? "" : requestContext.requestBodyProcessor());
            } else {
                out.append(template, start, end + 1);
            }
            i = end + 1;
        }
        return out.toString();
    }

    /** 集合宏值：按值出现顺序以 {@code ,} 连接（§18.12 OWC 扩展）；空集合 → 空串。 */
    private static String joinValues(List<WafRequestContext.Value> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String v = values.get(i).value();
            if (v != null) {
                sb.append(v);
            }
        }
        return sb.toString();
    }

    /**
     * {@code %{RULE.<field>}}：ModSecurity RULE 集合字段（{@code id/rev/severity/msg/logdata/ver/maturity/accuracy}）
     * + OWC 扩展 {@code tags}（按规则声明顺序以 {@code ,} 连接）。链式规则取链首；未设置/未知字段 → 空串。
     *
     * <p>与 ModSecurity 一致：{@code severity}/{@code maturity}/{@code accuracy} 输出<strong>数字</strong>
     * （EMERGENCY=0、ALERT=1、CRITICAL=2、ERROR=3、WARNING=4、NOTICE=5、INFO=6、DEBUG=7）；已是数字/未知名称
     * 则原样输出。未显式指定 severity 的规则按 OWC 默认 {@code NOTICE}（→ {@code 5}）。</p>
     */
    private String ruleField(String field) {
        WafRule r = ruleContext;
        if (r == null) {
            return "";
        }
        return switch (field) {
            case "id" -> r.id >= 0 ? String.valueOf(r.id) : "";
            case "rev" -> r.rev == null ? "" : r.rev;
            case "severity" -> severityNumber(r.severity);
            case "msg" -> r.msg == null ? "" : r.msg;
            case "logdata" -> r.logdata == null ? "" : r.logdata;
            case "ver" -> r.ver == null ? "" : r.ver;
            case "maturity" -> r.maturity == null ? "" : r.maturity;
            case "accuracy" -> r.accuracy == null ? "" : r.accuracy;
            case "tags" -> r.tags == null ? "" : String.join(",", r.tags);
            default -> "";
        };
    }

    /** severity 名称 → ModSecurity 数字等级（EMERGENCY=0 … DEBUG=7）；数字/未知名称原样返回。 */
    static String severityNumber(String severity) {
        if (severity == null || severity.isBlank()) {
            return "";
        }
        String s = severity.trim();
        return switch (s.toUpperCase(Locale.ROOT)) {
            case "EMERGENCY" -> "0";
            case "ALERT" -> "1";
            case "CRITICAL" -> "2";
            case "ERROR" -> "3";
            case "WARNING" -> "4";
            case "NOTICE" -> "5";
            case "INFO" -> "6";
            case "DEBUG" -> "7";
            default -> s;
        };
    }

    /** {@code %{MATCHED_VAR}}：最近一次命中的变量值（无命中 → 空串）。 */
    private String matchedValue() {
        if (matchedValues.isEmpty()) {
            return "";
        }
        String v = matchedValues.get(0).value();
        return v == null ? "" : v;
    }

    /** {@code %{MATCHED_VAR_NAME}}：最近一次命中的完整变量名（如 {@code ARGS:id} / {@code TX:1}）。 */
    private String matchedName() {
        if (matchedValues.isEmpty()) {
            return "";
        }
        String n = matchedValues.get(0).name();
        return n == null ? "" : n;
    }
}
