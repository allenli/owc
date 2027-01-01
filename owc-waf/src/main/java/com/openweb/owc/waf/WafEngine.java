package com.openweb.owc.waf;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WAF 规则求值引擎（OWC 自研；CRS 兼容子集 + OWC 自研算子）。
 *
 * <p>语义要点：</p>
 * <ul>
 *   <li>phase 1（请求头/URI）→ phase 2（参数/body）；同一 {@link WafEvalState}（TX）贯穿两阶段；</li>
 *   <li>CRS 异常评分：规则以 {@code setvar:'tx.inbound_anomaly_score_plN=+...'} 累加；引擎在阶段结束后
 *       汇总 {@code tx.inbound_anomaly_score_pl1..paranoiaLevel} → {@code score}，{@code score >= anomalyThreshold}
 *       或规则 {@code deny} 直接命中 → 可阻断（对应 CRS 949 的原生等价实现，949 本身不导入）；</li>
 *   <li>{@code block} 动作按 CRS/ModSecurity 语义仅「标记为攻击候选」（不直接阻断，由异常评分决定）；</li>
 *   <li>{@code skipAfter} 跳到同名 {@link WafRule#marker}（跨 phase 按顺序定位）；</li>
 *   <li>排除/白名单：命中排除的规则不参与评分/日志；allowlist 请求直接跳过 WAF。</li>
 * </ul>
 */
public final class WafEngine {

    /** 引擎预算/内部错误（由 Valve 按 failMode 处理）。 */
    public static final class WafEngineException extends RuntimeException {
        public WafEngineException(String message) {
            super(message);
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(WafEngine.class);

    /** 单变量值检查默认上限（字符；超出截断后匹配）。 */
    public static final int DEFAULT_MAX_VALUE_CHARS = 1024;

    private final WafRuleSet ruleSet;
    private final WafExclusions exclusions;
    private final int paranoiaLevel;
    private final int anomalyThreshold;
    private final long scanBudgetMs;
    private final int maxValueChars;
    private final long responseScanBudgetMs;
    private final long ruleSoftTimeoutMs;
    private final long ruleTimeoutMs;
    /** CRS 运行时 TX 默认（参数限额含 total_arg_length / UTF-8 校验 / XML 属性检查；§18.10/§18.11）。 */
    private final WafConfig.CrsOptions crs;
    /** 已观测到慢（&gt; ruleSoftTimeoutMs）的规则 → 后续对长值启用可中断 CharSequence 软时间片。 */
    private final java.util.Set<Integer> costlyRules = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.LongAdder softTimeouts = new java.util.concurrent.atomic.LongAdder();
    /** 可选逐规则耗时 profiling（-Dowc.waf.profile=true；默认关，开销仅一个 boolean 判断）。 */
    private static final boolean PROFILE = Boolean.getBoolean("owc.waf.profile");
    private final java.util.concurrent.ConcurrentHashMap<Integer, java.util.concurrent.atomic.LongAdder> ruleNanos =
            PROFILE ? new java.util.concurrent.ConcurrentHashMap<>() : null;
    private final java.util.concurrent.ConcurrentHashMap<Integer, Integer> ruleCalls =
            PROFILE ? new java.util.concurrent.ConcurrentHashMap<>() : null;

    /** 单规则慢规则计数 / 已熔断规则（并发安全；随引擎实例生命周期，reload 后重置）。 */
    private final java.util.concurrent.ConcurrentHashMap<Integer, Integer> slowRuleHits =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<Integer> trippedRules = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** initcol 持久集合（2026-12-26 第五轮；进程内、有界、随引擎实例/reload 清空）。 */
    private final WafCollections collections = new WafCollections();

    /** 单规则软时间片默认值（ms；0 = 关闭）。 */
    public static final long DEFAULT_RULE_SOFT_TIMEOUT_MS = 2;

    public WafEngine(WafRuleSet ruleSet, WafExclusions exclusions, int paranoiaLevel, int anomalyThreshold,
                     long scanBudgetMs) {
        this(ruleSet, exclusions, paranoiaLevel, anomalyThreshold, scanBudgetMs, DEFAULT_MAX_VALUE_CHARS, -1L,
                DEFAULT_RULE_SOFT_TIMEOUT_MS);
    }

    public WafEngine(WafRuleSet ruleSet, WafExclusions exclusions, int paranoiaLevel, int anomalyThreshold,
                     long scanBudgetMs, int maxValueChars, long responseScanBudgetMs) {
        this(ruleSet, exclusions, paranoiaLevel, anomalyThreshold, scanBudgetMs, maxValueChars,
                responseScanBudgetMs, DEFAULT_RULE_SOFT_TIMEOUT_MS);
    }

    public WafEngine(WafRuleSet ruleSet, WafExclusions exclusions, int paranoiaLevel, int anomalyThreshold,
                     long scanBudgetMs, int maxValueChars, long responseScanBudgetMs, long ruleSoftTimeoutMs) {
        this(ruleSet, exclusions, paranoiaLevel, anomalyThreshold, scanBudgetMs, maxValueChars,
                responseScanBudgetMs, ruleSoftTimeoutMs, WafConfig.CrsOptions.defaults());
    }

    public WafEngine(WafRuleSet ruleSet, WafExclusions exclusions, int paranoiaLevel, int anomalyThreshold,
                     long scanBudgetMs, int maxValueChars, long responseScanBudgetMs, long ruleSoftTimeoutMs,
                     WafConfig.CrsOptions crs) {
        this.ruleSet = ruleSet;
        this.exclusions = exclusions == null ? WafExclusions.empty() : exclusions;
        this.paranoiaLevel = Math.max(1, Math.min(4, paranoiaLevel));
        this.anomalyThreshold = Math.max(1, anomalyThreshold);
        this.scanBudgetMs = Math.max(1, scanBudgetMs);
        this.maxValueChars = maxValueChars <= 0 ? Integer.MAX_VALUE : maxValueChars;
        this.responseScanBudgetMs = responseScanBudgetMs > 0 ? responseScanBudgetMs : this.scanBudgetMs;
        this.ruleSoftTimeoutMs = Math.max(0L, ruleSoftTimeoutMs);
        this.ruleTimeoutMs = Math.max(1000L, Math.max(this.scanBudgetMs, this.responseScanBudgetMs));
        this.crs = crs == null ? WafConfig.CrsOptions.defaults() : crs;
    }

    public WafRuleSet ruleSet() {
        return ruleSet;
    }

    public WafVerdict evaluate(WafRequestContext ctx) {
        return evaluatePhases(ctx, 1, 2, false);
    }

    /** 响应侧（P3）：phase 3（响应头）/ 4（响应体）；异常评分用 outbound_*。 */
    public WafVerdict evaluateResponse(WafRequestContext ctx) {
        return evaluatePhases(ctx, 3, 4, true);
    }

    private WafVerdict evaluatePhases(WafRequestContext ctx, int phaseFrom, int phaseTo, boolean outbound) {
        long startNanos = System.nanoTime();
        long budgetMs = outbound ? responseScanBudgetMs : scanBudgetMs;
        if (exclusions.allowRequest(ctx)) {
            return WafVerdict.clean();
        }
        WafEvalState st = new WafEvalState();
        st.setRequestContext(ctx);
        st.setCollections(collections);
        initTx(st);
        List<WafMatch> matches = new ArrayList<>();
        boolean directDeny = false;
        // 性能（2026-12-25 审计）：per-request 缓存变量收集结果与变换结果。
        // 同一请求内大量规则共享相同变量集与变换链（如 ARGS + t:none,urlDecodeUni → 数十条 CRS 规则）；
        // 缓存后每个 (spec, transformKey) 只收集/变换一次。TX（setvar 动态写入）不缓存。
        java.util.Map<String, List<WafRequestContext.Value>> rawCache = new java.util.HashMap<>();
        java.util.Map<String, List<WafRequestContext.Value>> transCache = new java.util.HashMap<>();
        // 值长度上限只用于请求侧输入（参数/头/体）；响应体已由 response.maxInspectBodyBytes 限定，不再按单值上限截断
        int valueCap = outbound ? Integer.MAX_VALUE : maxValueChars;
        for (int phase = phaseFrom; phase <= phaseTo; phase++) {
            String skipTarget = null;
            int skipRemaining = 0;
            for (WafRule r : ruleSet.rules()) {
                if (r.isMarker()) {
                    if (skipTarget != null && skipTarget.equals(r.marker)) {
                        skipTarget = null;
                    }
                    continue;
                }
                if (r.phase != phase) {
                    continue;
                }
                if (st.isEngineOff()) {
                    break; // ctl:ruleEngine=Off（2026-12-26 第五轮）：停用后续规则
                }
                if (st.isRuleRemoved(r)) {
                    continue; // ctl:ruleRemoveByTag / ruleRemoveById（2026-12-26 第五轮）
                }
                if (skipTarget != null || skipRemaining > 0) {
                    if (skipRemaining > 0) {
                        skipRemaining--;
                    }
                    continue;
                }
                if (trippedRules.contains(r.id)) {
                    continue; // 单规则超时熔断（临时停用；见 §18.7）
                }
                if (System.nanoTime() - startNanos > budgetMs * 1_000_000L) {
                    throw new WafEngineException("waf scan budget exceeded (" + budgetMs + "ms)");
                }
                if (exclusions.excludes(r, ctx)) {
                    continue;
                }
                // §18.11：当前规则上下文（%{RULE.*}；链式规则整个链节求值期间取链首，与 ModSecurity 一致）。
                st.setRuleContext(r);
                st.setControlContextRule(r);
                long ruleStart = System.nanoTime();
                st.deadlineHit = false;
                // 慢规则：启用单规则软时间片（值循环级）：耗时超过 ruleSoftTimeoutMs 即放弃该规则剩余值（§18.7）。
                // 不包装 CharSequence（避免失去 String 正则快速路径）；单值成本由 maxInspectValueChars 上限约束。
                long ruleDeadline = (ruleSoftTimeoutMs > 0 && costlyRules.contains(r.id) && !r.variables.isEmpty())
                        ? ruleStart + ruleSoftTimeoutMs * 1_000_000L : Long.MAX_VALUE;
                boolean hasChain = !r.chainRules.isEmpty();
                java.util.Map<String, String> txBefore = hasChain ? st.txSnapshot() : null;
                List<WafRequestContext.Value> matchedBefore = st.matchedValues();
                // ModSecurity 语义：带 capture+setvar 的链首对每个命中值都执行 capture 与 setvar
                // （如 920450 需要把每个受限请求头名都写入 tx.header_name_920450_<name>）；
                // 另：setvar 名称/值引用 %{MATCHED_VAR} / %{MATCHED_VAR_NAME} 的规则也逐命中值应用
                // （如 921170 为每个参数名累加 TX.paramcounter_<name>）；其余普通规则保持既有 first-match 行为。
                boolean perValueSetVars = !r.multiMatch && !r.setVars.isEmpty()
                        && ((hasChain && r.capture) || setVarsUseMatchedVar(r));
                RuleEval headEval = evaluateOne(r, ctx, st, rawCache, transCache, valueCap, ruleDeadline,
                        perValueSetVars);
                boolean matched = headEval.matched;
                String matchedVar = headEval.matchedVar;
                List<WafRequestContext.Value> hits = headEval.hits;
                List<List<WafRequestContext.Value>> childHits = hasChain ? new ArrayList<>() : List.of();
                boolean ruleDeny = r.deny;
                boolean ruleBlock = r.blockMark;
                if (matched && hasChain) {
                    // 链式规则：首规则命中后按顺序匹配每个子规则（capture/TX 对后续链节可见；
                    // MATCHED_VARS 走上一节命中的变量值）；任一子规则不命中 → 整条链不命中。
                    st.setMatchedValues(hits);
                    for (WafRule child : r.chainRules) {
                        RuleEval ce = evaluateOne(child, ctx, st, rawCache, transCache, valueCap, Long.MAX_VALUE,
                                false);
                        if (!ce.matched) {
                            matched = false;
                            break;
                        }
                        hits = ce.hits;
                        st.setMatchedValues(hits);
                        childHits.add(ce.hits);
                        ruleDeny |= child.deny;
                        ruleBlock |= child.blockMark;
                    }
                }
                if (!matched) {
                    if (hasChain) {
                        // 链未整体命中：回滚链内 capture 写入的 TX（不留半截状态）+ 恢复 MATCHED_VARS。
                        st.restoreTx(txBefore);
                        st.setMatchedValues(matchedBefore);
                    } else {
                        st.setMatchedValues(List.of());
                    }
                    recordRuleCost(r, ruleStart, st);
                    continue;
                }
                // 动作仅在整条链（或普通规则）命中后应用：首规则 → 各子规则（setvar 按顺序）。
                // 每个规则的 setvar 应用时，MATCHED_VAR / MATCHED_VAR_NAME 取**该规则自己**命中值
                // （链首 942130/931130 的 tx.*_matched_var_name 要拿到原始参数名，而不是链尾的 TX:1）。
                if (!headEval.appliedSetVars) {
                    st.setMatchedValues(headEval.hits);
                    applyInitCols(r, st);
                    applySetVars(r, st);
                } else {
                    applyInitCols(r, st);
                }
                applyCtls(r, st, ctx);
                for (int i = 0; i < r.chainRules.size(); i++) {
                    st.setMatchedValues(i < childHits.size() ? childHits.get(i) : List.of());
                    applyInitCols(r.chainRules.get(i), st);
                    applySetVars(r.chainRules.get(i), st);
                    applyCtls(r.chainRules.get(i), st, ctx);
                }
                if (st.consumeRequestContextChanged()) {
                    // ctl:requestBodyProcessor 改写 → 丢弃 phase1 缓存的旧 REQBODY_PROCESSOR/ARGS 等原始值
                    rawCache.clear();
                    transCache.clear();
                }
                // 整条规则/链的「最近命中」：链为最后一个链节，普通规则为自身命中值（msg 宏与后续
                // MATCHED_VAR(S) 规则沿用既有语义；如 920450 的 msg 显示链尾的 /content-encoding/）。
                st.setMatchedValues(hits);
                // 仅「攻击/阻断候选」规则进入 matches：CRS 的 block 动作（异常评分候选）或 deny；
                // 纯 pass/setvar 的初始化/归一化规则（如 901 的默认值设置）不算命中。
                if (ruleDeny || ruleBlock) {
                    String msg = st.expand(r.msg == null ? "" : r.msg);
                    matches.add(new WafMatch(r.id, msg, r.severity, r.tags, r.phase, matchedVar, ruleDeny,
                            r.family()));
                }
                if (ruleDeny) {
                    directDeny = true;
                }
                if (r.skipAfter != null && !r.skipAfter.isEmpty()) {
                    skipTarget = r.skipAfter;
                }
                if (r.skipNext > 0) {
                    skipRemaining = r.skipNext;
                }
                recordRuleCost(r, ruleStart, st);
            }
        }
        int score = 0;
        String prefix = outbound ? "outbound_anomaly_score_pl" : "inbound_anomaly_score_pl";
        for (int i = 1; i <= paranoiaLevel; i++) {
            score += intVal(st.tx(prefix + i));
        }
        // ctl:ruleEngine=DetectionOnly（2026-12-26 第五轮）：继续求值/记录但不再阻断
        boolean detectionOnly = st.isDetectionOnly();
        boolean blocked = !detectionOnly && (directDeny || score >= anomalyThreshold);
        return new WafVerdict(matches, score, blocked, detectionOnly ? false : directDeny);
    }

    /** 单规则超时熔断（硬） + 慢规则标记（软时间片）：耗时 &gt; 阈值即计数，累计 3 次临时停用（跳过并告警），防 ReDoS。 */
    private void recordRuleCost(WafRule r, long ruleStartNanos, WafEvalState st) {
        long ns = System.nanoTime() - ruleStartNanos;
        if (st != null && st.deadlineHit) {
            softTimeouts.increment();
        }
        if (ruleSoftTimeoutMs > 0 && ns >= ruleSoftTimeoutMs * 1_000_000L) {
            costlyRules.add(r.id);
        }
        if (PROFILE) {
            ruleNanos.computeIfAbsent(r.id, k -> new java.util.concurrent.atomic.LongAdder()).add(ns);
            ruleCalls.merge(r.id, 1, Integer::sum);
        }
        if (ns < ruleTimeoutMs * 1_000_000L) {
            return;
        }
        int n = slowRuleHits.merge(r.id, 1, Integer::sum);
        LOG.warn("WAF slow rule id={} ({} ms, hit {}/3) — 超时阈值 {}ms", r.id, ns / 1_000_000L, n, ruleTimeoutMs);
        if (n >= 3 && trippedRules.add(r.id)) {
            LOG.warn("WAF rule id={} 触发单规则熔断：临时停用（至下次 reload/重启）；请检查该规则正则是否回溯型", r.id);
        }
    }

    public List<Integer> trippedRuleIds() {
        return new ArrayList<>(trippedRules);
    }

    /** 已标记为「慢规则」（启用软时间片）的规则 id。 */
    public List<Integer> costlyRuleIds() {
        return new ArrayList<>(costlyRules);
    }

    /** 软时间片触发累计次数（单规则超时放弃匹配，非整请求失败）。 */
    public long softTimeoutCount() {
        return softTimeouts.sum();
    }

    /** 单条规则（或链的一节）求值：命中值列表供 MATCHED_VARS / 链上下文使用；capture 由算子即时写 TX。 */
    private RuleEval evaluateOne(WafRule r, WafRequestContext ctx, WafEvalState st,
                                 java.util.Map<String, List<WafRequestContext.Value>> rawCache,
                                 java.util.Map<String, List<WafRequestContext.Value>> transCache,
                                 int valueCap, long ruleDeadline, boolean perValueSetVars) {
        // §18.11：xmlns 命名空间绑定按当前正在求值的规则节取（链子规则可为自身声明）。
        st.setEvaluatingRule(r);
        RuleEval out = new RuleEval();
        if (r.variables.isEmpty()) {
            boolean hit = WafOperators.evaluate(r, "", st, ctx);
            if (r.negated) {
                hit = !hit;
            }
            if (hit) {
                out.matched = true;
                out.hits.add(new WafRequestContext.Value("", ""));
            }
            return out;
        }
        java.util.Set<String> excludedNames = java.util.Collections.emptySet();
        if (!r.excludeVariables.isEmpty()) {
            excludedNames = new java.util.HashSet<>();
            for (String exSpec : r.excludeVariables) {
                for (WafRequestContext.Value ev : rawFor(exSpec, ctx, st, rawCache, valueCap)) {
                    if (ev.name() != null && !ev.name().isEmpty()) {
                        excludedNames.add(ev.name().toLowerCase(Locale.ROOT));
                    }
                    if (ev.value() != null && !ev.value().isEmpty()) {
                        excludedNames.add(ev.value().toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        outer:
        for (String spec : r.variables) {
            if (st.isTargetRemoved(spec)) {
                continue; // ctl:ruleRemoveTargetByTag/ById（2026-12-26 第五轮）
            }
            List<WafRequestContext.Value> values = valuesFor(spec, r, ctx, st, rawCache, transCache, valueCap);
            String coll = collectionName(spec);
            for (WafRequestContext.Value val : values) {
                if (ruleDeadline != Long.MAX_VALUE && System.nanoTime() > ruleDeadline) {
                    st.deadlineHit = true;
                    break outer; // 软时间片到：放弃该规则剩余值（其它规则继续；预算/熔断兜底）
                }
                if (!excludedNames.isEmpty() && val.name() != null
                        && excludedNames.contains(val.name().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                boolean hit = WafOperators.evaluate(r, val.value(), st, ctx);
                if (r.negated) {
                    hit = !hit;
                }
                if (hit) {
                    out.matched = true;
                    // MATCHED_VAR_NAME 为完整变量名（collection[:name]，如 ARGS:id / TX:1）。
                    String varName = coll + (val.name() == null || val.name().isEmpty() ? "" : ":" + val.name());
                    if (out.matchedVar == null) {
                        out.matchedVar = varName;
                    }
                    WafRequestContext.Value hitValue = new WafRequestContext.Value(varName, val.value());
                    out.hits.add(hitValue);
                    if (perValueSetVars) {
                        // 对每个命中值执行 setvar（capture 已由算子即时写 TX.0..；名称中的宏在 applySetVars 展开）
                        st.setMatchedValues(List.of(hitValue));
                        applySetVars(r, st);
                        out.appliedSetVars = true;
                    } else if (!r.multiMatch) {
                        break outer;
                    }
                    // multiMatch：继续对所有值求值（capture/TX 最后匹配生效）
                }
            }
        }
        return out;
    }

    /** setvar 的名称/值是否引用 %{MATCHED_VAR} / %{MATCHED_VAR_NAME}（含 MATCHED_VARS）。 */
    private static boolean setVarsUseMatchedVar(WafRule r) {
        for (WafRule.SetVar sv : r.setVars) {
            if (containsMatchedVarMacro(sv.name) || containsMatchedVarMacro(sv.value)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsMatchedVarMacro(String s) {
        return s != null && s.contains("%{")
                && s.toLowerCase(Locale.ROOT).contains("%{matched_var");
    }

    /** 单条规则求值结果。 */
    private static final class RuleEval {
        boolean matched;
        String matchedVar;
        /** 链首已按「逐命中值」应用过 setvar（主流程不再重复应用）。 */
        boolean appliedSetVars;
        final List<WafRequestContext.Value> hits = new ArrayList<>();
    }

    /** profiling 快照：规则 id → [总耗时 ms, 调用次数]（仅 -Dowc.waf.profile=true 时有数据）。 */
    public Map<Integer, double[]> profileSnapshot() {
        Map<Integer, double[]> out = new java.util.LinkedHashMap<>();
        if (ruleNanos == null) {
            return out;
        }
        for (var e : ruleNanos.entrySet()) {
            out.put(e.getKey(), new double[] {e.getValue().sum() / 1e6, ruleCalls.getOrDefault(e.getKey(), 0)});
        }
        return out;
    }

    /** TX 等动态变量不走缓存（setvar 会写入）；其余变量按 spec 缓存原始值、按 (spec, 变换链) 缓存变换值。 */
    private List<WafRequestContext.Value> rawFor(String spec, WafRequestContext ctx, WafEvalState st,
                                                 java.util.Map<String, List<WafRequestContext.Value>> rawCache,
                                                 int valueCap) {
        if (isDynamicCollection(collectionName(spec))) {
            return collect(spec, ctx, st);
        }
        String key = cacheKey(spec, st);
        List<WafRequestContext.Value> cached = rawCache.get(key);
        if (cached != null) {
            return cached;
        }
        List<WafRequestContext.Value> raw = capValues(collect(spec, ctx, st), valueCap);
        rawCache.put(key, raw);
        return raw;
    }

    private List<WafRequestContext.Value> valuesFor(String spec, WafRule r, WafRequestContext ctx, WafEvalState st,
                                                    java.util.Map<String, List<WafRequestContext.Value>> rawCache,
                                                    java.util.Map<String, List<WafRequestContext.Value>> transCache,
                                                    int valueCap) {
        boolean dynamic = isDynamicCollection(collectionName(spec));
        if (dynamic) {
            return transformValues(r.transforms, capValues(collect(spec, ctx, st), valueCap));
        }
        String tk = r.transformKey;
        if (tk == null || (tk.isEmpty() && !r.transforms.isEmpty())) {
            tk = String.join("\u0001", r.transforms);
        }
        String key = cacheKey(spec, st) + '\u0000' + tk;
        List<WafRequestContext.Value> hit = transCache.get(key);
        if (hit != null) {
            return hit;
        }
        List<WafRequestContext.Value> out = transformValues(r.transforms, rawFor(spec, ctx, st, rawCache, valueCap));
        transCache.put(key, out);
        return out;
    }

    /** 每次规则求值/链节都会变化的伪集合（不能跨规则缓存）。 */
    private static boolean isDynamicCollection(String coll) {
        return "TX".equals(coll) || "MATCHED_VARS".equals(coll) || "MATCHED_VAR".equals(coll)
                || "MATCHED_VAR_NAME".equals(coll);
    }

    /**
     * per-request 变量缓存键（§18.11）：XML 目标的 XPath 语义依赖当前规则的 {@code xmlns} 命名空间绑定，
     * 因此带命名空间声明的规则使用「spec + 绑定签名」作为键（避免同一 selector 在不同 xmlns 下串缓存）；
     * 其余变量仍以 spec 为键。CRS 规则无 xmlns → 键与既有完全一致。
     */
    private static String cacheKey(String spec, WafEvalState st) {
        boolean xml = "XML".equals(collectionName(spec));
        WafRule er = st == null ? null : st.evaluatingRule();
        boolean xmlns = xml && er != null && !er.namespaces.isEmpty();
        // R7-R1-01：值级 target 过滤依赖当前规则上下文（controlContextRule 的 id/tags + targetRemovals）。
        // 把当前规则「适用的 target-removal 签名」并入缓存键：无适用移除的规则共享未过滤基础缓存；
        // 目标规则使用 keyed 缓存；不同 target 上下文互不污染（byId/byTag/&计数/正则/trans 全覆盖）。
        String removalSig = st == null ? "" : st.targetRemovalSignature();
        if (!xmlns && removalSig.isEmpty()) {
            return spec;
        }
        StringBuilder sb = new StringBuilder(spec);
        if (xmlns) {
            sb.append('\u0000').append("xmlns=");
            for (Map.Entry<String, String> e : er.namespaces.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append(';');
            }
        }
        if (!removalSig.isEmpty()) {
            sb.append('\u0000').append("rm=").append(removalSig);
        }
        return sb.toString();
    }

    private static boolean isIdentityTransforms(List<String> transforms) {
        if (transforms == null || transforms.isEmpty()) {
            return true;
        }
        for (String t : transforms) {
            if (!"none".equalsIgnoreCase(t)) {
                return false;
            }
        }
        return true;
    }

    private static List<WafRequestContext.Value> transformValues(List<String> transforms,
                                                                 List<WafRequestContext.Value> raw) {
        if (raw.isEmpty() || isIdentityTransforms(transforms)) {
            return raw;
        }
        List<WafRequestContext.Value> out = new ArrayList<>(raw.size());
        for (WafRequestContext.Value v : raw) {
            out.add(new WafRequestContext.Value(v.name(), WafTransforms.applyAll(transforms, v.value())));
        }
        return out;
    }

    /** 单值检查长度上限（字符）：超长值截断后再变换/匹配，避免 O(规则数 × 值长) 失控（§18.7）。 */
    private List<WafRequestContext.Value> capValues(List<WafRequestContext.Value> raw, int cap) {
        if (cap <= 0 || cap == Integer.MAX_VALUE || raw.isEmpty()) {
            return raw;
        }
        boolean need = false;
        for (WafRequestContext.Value v : raw) {
            String s = v.value();
            if (s != null && s.length() > cap) {
                need = true;
                break;
            }
        }
        if (!need) {
            return raw;
        }
        List<WafRequestContext.Value> out = new ArrayList<>(raw.size());
        for (WafRequestContext.Value v : raw) {
            String s = v.value();
            if (s != null && s.length() > cap) {
                out.add(new WafRequestContext.Value(v.name(), s.substring(0, cap)));
            } else {
                out.add(v);
            }
        }
        return out;
    }

    private void initTx(WafEvalState st) {
        String pl = String.valueOf(paranoiaLevel);
        // 这些键由 OWC 配置驱动；预先写入 → 901 的「&TX:... @eq 0」默认值规则不会覆盖
        st.setTx("blocking_paranoia_level", pl);
        st.setTx("detection_paranoia_level", pl);
        st.setTx("early_blocking", "0");
        st.setTx("reporting_level", "2");
        st.setTx("sampling_percentage", "100");
        st.setTx("crs_setup_version", "4");
        st.setTx("critical_anomaly_score", "5");
        st.setTx("error_anomaly_score", "4");
        st.setTx("warning_anomaly_score", "3");
        st.setTx("notice_anomaly_score", "2");
        st.setTx("inbound_anomaly_score_threshold", String.valueOf(anomalyThreshold));
        st.setTx("outbound_anomaly_score_threshold", "4");
        for (int i = 1; i <= 4; i++) {
            st.setTx("inbound_anomaly_score_pl" + i, "0");
            st.setTx("outbound_anomaly_score_pl" + i, "0");
        }
        st.setTx("blocking_inbound_anomaly_score", "0");
        st.setTx("detection_inbound_anomaly_score", "0");
        st.setTx("blocking_outbound_anomaly_score", "0");
        st.setTx("detection_outbound_anomaly_score", "0");
        st.setTx("anomaly_score", "0");
        // crs-setup（§18.10/§18.11）：参数限额（max_num_args/arg_name_length/arg_length/total_arg_length）/
        // UTF-8 校验 / XML 属性检查的 TX 默认。
        // 注意：限额 <=0 时**不写**对应 TX → 920360/920370/920380/920390 的 `&TX:* @eq 1` 门控不成立
        // （保持惰性，即 CRS 的 unlimited 默认）；0 值写入会让 `@gt 0` 命中所有请求，绝不能写。
        for (Map.Entry<String, String> e : crs.txDefaults().entrySet()) {
            st.setTx(e.getKey(), e.getValue());
        }
    }

    private static int intVal(String s) {
        if (s == null || s.isBlank()) {
            return 0;
        }
        try {
            return (int) Math.round(Double.parseDouble(s.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void applySetVars(WafRule r, WafEvalState st) {
        for (WafRule.SetVar sv : r.setVars) {
            String name = sv.name;
            // 名称里的 TX 宏（如 tx.header_name_920450_%{tx.0}）先展开；非 TX 宏原样保留（既有行为）。
            if (name != null && name.contains("%{")) {
                name = st.expand(name);
            }
            if (sv.delete) {
                if (st.isCollectionVar(name)) {
                    continue; // 集合变量删除未支持（CRS 未使用；保持集合条目）
                }
                st.removeTx(name);
                continue;
            }
            String expanded = st.expand(sv.value == null ? "" : sv.value).trim();
            if (st.isCollectionVar(name)) {
                st.writeCollectionVar(name, sv.op, expanded);
                continue;
            }
            switch (sv.op) {
                case "+" -> st.setTx(name, String.valueOf(intVal(st.tx(name)) + intVal(expanded)));
                case "-" -> st.setTx(name, String.valueOf(intVal(st.tx(name)) - intVal(expanded)));
                default -> st.setTx(name, expanded);
            }
        }
    }

    /** initcol 动作（2026-12-26 第五轮）：在 setvar 之前应用（同一规则内 setvar:<collection>.<key> 可用）。 */
    private void applyInitCols(WafRule r, WafEvalState st) {
        for (WafRule.InitCol ic : r.initCols) {
            st.initCollection(ic.collection, st.expand(ic.keyTemplate));
        }
    }

    /** ctl 动作（2026-12-26 第五轮）：规则/链命中后应用，只影响后续规则（setvar 之后；MATCHED_VAR 仍为本规则命中值）。 */
    private void applyCtls(WafRule r, WafEvalState st, WafRequestContext ctx) {
        for (WafRule.Ctl c : r.ctls) {
            switch (c.action) {
                case "ruleremovetargetbytag" -> st.removeTargetByTag(c.arg, c.target);
                case "ruleremovetargetbyid" -> st.removeTargetById(Integer.parseInt(c.arg), c.target);
                case "ruleremovebytag" -> st.removeRulesByTag(c.arg);
                case "ruleremovebyid" -> st.removeRulesById(Integer.parseInt(c.arg));
                case "ruleengine" -> st.setRuleEngine(c.arg);
                case "requestbodyprocessor" -> {
                    ctx.overrideRequestBodyProcessor(c.arg);
                    st.markRequestContextChanged();
                }
                case "forcerequestbodyvariable" -> {
                    // OWC 的 REQUEST_BODY / REQUEST_BODY_LENGTH 始终可用（不受 Content-Type 处理器影响）→ 语义已满足
                }
                default -> {
                    // parser 已拒绝未知 ctl 动作；不静默吞掉未知（防御性：忽略）
                }
            }
        }
    }

    // ------------------------------------------------------------------ 变量收集

    static String collectionName(String spec) {
        String s = spec.trim();
        if (s.startsWith("&")) {
            s = s.substring(1);
        }
        int c = s.indexOf(':');
        return (c < 0 ? s : s.substring(0, c)).toUpperCase(Locale.ROOT);
    }

    private static String selector(String spec) {
        String s = spec.trim();
        if (s.startsWith("&")) {
            s = s.substring(1);
        }
        int c = s.indexOf(':');
        return c < 0 ? null : s.substring(c + 1);
    }

    private static boolean isRegexSelector(String sel) {
        return sel != null && sel.length() >= 2 && sel.startsWith("/") && sel.endsWith("/");
    }

    private static Pattern selectorPattern(String sel) {
        String inner = sel.substring(1, sel.length() - 1);
        try {
            return Pattern.compile(inner);
        } catch (PatternSyntaxException e) {
            return null;
        }
    }

    /** 收集一个变量 spec 的值（值为原始/未变换前的字符串；变换在调用处按规则应用）。 */
    static List<WafRequestContext.Value> collect(String spec, WafRequestContext ctx, WafEvalState st) {
        String s = spec.trim();
        boolean count = s.startsWith("&");
        if (count) {
            s = s.substring(1).trim();
        }
        int c = s.indexOf(':');
        String coll = (c < 0 ? s : s.substring(0, c)).toUpperCase(Locale.ROOT);
        String sel = c < 0 ? null : s.substring(c + 1);
        List<WafRequestContext.Value> out = new ArrayList<>();
        switch (coll) {
            case "ARGS" -> out.addAll(ctx.allArgs());
            case "ARGS_GET" -> out.addAll(ctx.argsGet());
            case "ARGS_POST" -> out.addAll(ctx.argsPost());
            case "ARGS_COMBINED_SIZE" -> out.add(new WafRequestContext.Value("",
                    String.valueOf(ctx.argsCombinedSize())));
            case "ARGS_NAMES" -> forEachArgName(ctx.allArgs(), out);
            case "ARGS_GET_NAMES" -> forEachArgName(ctx.argsGet(), out);
            case "ARGS_POST_NAMES" -> forEachArgName(ctx.argsPost(), out);
            // §18.12：multipart 元数据（只读；不存文件内容）。FILES=客户端文件名、FILES_NAMES=表单字段名、
            // FILES_SIZES=内容原始字节数、FILES_COMBINED_SIZE=总字节数（单值）；FILES_TMPNAMES 恒空。
            case "FILES" -> out.addAll(ctx.files());
            case "FILES_NAMES" -> out.addAll(ctx.filesNames());
            case "FILES_SIZES" -> out.addAll(ctx.filesSizes());
            case "FILES_TMPNAMES" -> out.addAll(ctx.filesTmpNames());
            case "FILES_COMBINED_SIZE" -> out.add(new WafRequestContext.Value("",
                    String.valueOf(ctx.filesCombinedSize())));
            case "REQBODY_PROCESSOR" -> out.add(new WafRequestContext.Value("",
                    ctx.requestBodyProcessor()));
            case "REQUEST_URI" -> out.add(new WafRequestContext.Value("", ctx.requestUri()));
            case "REQUEST_URI_RAW" -> out.add(new WafRequestContext.Value("", ctx.requestUriRaw()));
            case "REQUEST_FILENAME" -> out.add(new WafRequestContext.Value("", ctx.path()));
            case "REQUEST_BASENAME" -> out.add(new WafRequestContext.Value("", ctx.basename()));
            case "QUERY_STRING" -> {
                if (!ctx.query().isEmpty()) {
                    out.add(new WafRequestContext.Value("", ctx.query()));
                }
            }
            case "REQUEST_METHOD" -> out.add(new WafRequestContext.Value("", ctx.method()));
            case "REQUEST_PROTOCOL" -> out.add(new WafRequestContext.Value("", ctx.protocol()));
            case "REQUEST_LINE" -> out.add(new WafRequestContext.Value("", ctx.requestLine()));
            case "REMOTE_ADDR" -> out.add(new WafRequestContext.Value("", ctx.remoteAddr()));
            case "SERVER_NAME" -> out.add(new WafRequestContext.Value("", ctx.serverName()));
            case "REQUEST_BODY" -> {
                if (ctx.body().length > 0) {
                    out.add(new WafRequestContext.Value("", ctx.bodyText()));
                }
            }
            case "REQUEST_BODY_LENGTH" -> out.add(new WafRequestContext.Value("", String.valueOf(ctx.body().length)));
            case "REQUEST_HEADERS" -> {
                for (var e : ctx.headers().entrySet()) {
                    for (String v : e.getValue()) {
                        out.add(new WafRequestContext.Value(e.getKey(), v));
                    }
                }
            }
            case "REQUEST_HEADERS_NAMES" -> {
                for (var e : ctx.headers().entrySet()) {
                    out.add(new WafRequestContext.Value(e.getKey(), e.getKey()));
                }
            }
            case "REQUEST_COOKIES" -> {
                for (var e : ctx.cookies().entrySet()) {
                    out.add(new WafRequestContext.Value(e.getKey(), e.getValue()));
                }
            }
            case "REQUEST_COOKIES_NAMES" -> {
                for (var e : ctx.cookies().entrySet()) {
                    out.add(new WafRequestContext.Value(e.getKey(), e.getKey()));
                }
            }
            case "MATCHED_VARS" -> out.addAll(st.matchedValues());
            case "MATCHED_VAR" -> {
                if (!st.matchedValues().isEmpty()) {
                    WafRequestContext.Value mv = st.matchedValues().get(0);
                    out.add(new WafRequestContext.Value("", mv.value()));
                }
            }
            case "MATCHED_VAR_NAME" -> {
                if (!st.matchedValues().isEmpty()) {
                    WafRequestContext.Value mv = st.matchedValues().get(0);
                    out.add(new WafRequestContext.Value("", mv.name() == null ? "" : mv.name()));
                }
            }
            case "RESPONSE_BODY" -> {
                if (ctx.responseBody() != null && ctx.responseBody().length > 0) {
                    out.add(new WafRequestContext.Value("", ctx.responseBodyText()));
                }
            }
            case "RESPONSE_BODY_LENGTH" -> out.add(new WafRequestContext.Value("",
                    String.valueOf(ctx.responseBody() == null ? 0 : ctx.responseBody().length)));
            case "RESPONSE_STATUS" -> out.add(new WafRequestContext.Value("", String.valueOf(ctx.responseStatus())));
            case "RESPONSE_HEADERS" -> {
                for (var e : ctx.responseHeaders().entrySet()) {
                    for (String v : e.getValue()) {
                        out.add(new WafRequestContext.Value(e.getKey(), v));
                    }
                }
            }
            case "RESPONSE_HEADERS_NAMES" -> {
                for (var e : ctx.responseHeaders().entrySet()) {
                    out.add(new WafRequestContext.Value(e.getKey(), e.getKey()));
                }
            }
            case "RESPONSE_CONTENT_TYPE" -> {
                String ct = ctx.responseContentType();
                if (ct != null) {
                    out.add(new WafRequestContext.Value("", ct));
                }
            }
            case "XML" -> out.addAll(xmlValues(ctx, st, sel));
            case "TX" -> collectTx(st, sel, out);
            default -> {
                // 其它已知但不支持的集合（REQBODY_ERROR 等）→ 空；带 selector 的 headers/cookies/args 在下文处理
            }
        }
        // 带选择器的集合：REQUEST_HEADERS:x / REQUEST_COOKIES:x / ARGS:x / ARGS_NAMES:x ...
        // XML 已在上面按 XPath 求值（选择器不是「名字过滤」），不再走这里的名字过滤。
        if (sel != null && !coll.equals("TX") && !coll.equals("XML")) {
            List<WafRequestContext.Value> filtered = new ArrayList<>();
            Pattern rx = isRegexSelector(sel) ? selectorPattern(sel) : null;
            String exact = isRegexSelector(sel) ? null : sel;
            switch (coll) {
                case "REQUEST_HEADERS" -> {
                    for (var e : ctx.headers().entrySet()) {
                        if (nameMatches(e.getKey(), exact, rx)) {
                            for (String v : e.getValue()) {
                                filtered.add(new WafRequestContext.Value(e.getKey(), v));
                            }
                        }
                    }
                }
                case "RESPONSE_HEADERS" -> {
                    for (var e : ctx.responseHeaders().entrySet()) {
                        if (nameMatches(e.getKey(), exact, rx)) {
                            for (String v : e.getValue()) {
                                filtered.add(new WafRequestContext.Value(e.getKey(), v));
                            }
                        }
                    }
                }
                case "REQUEST_COOKIES" -> {
                    for (var e : ctx.cookies().entrySet()) {
                        if (nameMatches(e.getKey(), exact, rx)) {
                            filtered.add(new WafRequestContext.Value(e.getKey(), e.getValue()));
                        }
                    }
                }
                case "ARGS" -> {
                    for (WafRequestContext.Value v : ctx.allArgs()) {
                        if (nameMatches(v.name(), exact, rx)) {
                            filtered.add(v);
                        }
                    }
                }
                case "ARGS_GET" -> {
                    for (WafRequestContext.Value v : ctx.argsGet()) {
                        if (nameMatches(v.name(), exact, rx)) {
                            filtered.add(v);
                        }
                    }
                }
                case "ARGS_POST" -> {
                    for (WafRequestContext.Value v : ctx.argsPost()) {
                        if (nameMatches(v.name(), exact, rx)) {
                            filtered.add(v);
                        }
                    }
                }
                case "ARGS_NAMES", "ARGS_GET_NAMES", "ARGS_POST_NAMES" -> {
                    List<WafRequestContext.Value> names = new ArrayList<>();
                    switch (coll) {
                        case "ARGS_NAMES" -> forEachArgName(ctx.allArgs(), names);
                        case "ARGS_GET_NAMES" -> forEachArgName(ctx.argsGet(), names);
                        default -> forEachArgName(ctx.argsPost(), names);
                    }
                    for (WafRequestContext.Value v : names) {
                        if (nameMatches(v.name(), exact, rx)) {
                            filtered.add(v);
                        }
                    }
                }
                case "FILES", "FILES_NAMES", "FILES_SIZES", "FILES_TMPNAMES" -> {
                    // FILES:field / FILES:/regex/：按字段名（key）过滤（§18.12；ModSecurity 的 key 选择器语义）
                    List<WafRequestContext.Value> names = switch (coll) {
                        case "FILES" -> ctx.files();
                        case "FILES_NAMES" -> ctx.filesNames();
                        case "FILES_SIZES" -> ctx.filesSizes();
                        default -> ctx.filesTmpNames();
                    };
                    for (WafRequestContext.Value v : names) {
                        if (nameMatches(v.name(), exact, rx)) {
                            filtered.add(v);
                        }
                    }
                }
                default -> {
                    // 未知 selector 的集合：保持空
                }
            }
            out = filtered;
        }
        // 2026-12-26 R6 审查 F-M1（Major）：ctl:ruleRemoveTargetBy* 的按参数 target（ARGS:secret / ARGS:/re/ 等）
        // 在值层过滤（含 *_NAMES 与 & 计数）；整 selector 的移除仍由 evaluateOne 的 isTargetRemoved 提前跳过。
        if (st != null && st.hasTargetRemovals() && !"TX".equals(coll) && !"XML".equals(coll)) {
            List<WafRequestContext.Value> kept = new ArrayList<>(out.size());
            for (WafRequestContext.Value v : out) {
                if (!st.isValueRemoved(coll, v.name())) {
                    kept.add(v);
                }
            }
            out = kept;
        }
        if (count) {
            int n;
            if ("TX".equals(coll)) {
                n = sel == null ? st.txMap().size() : (isRegexSelector(sel) ? countTxRegex(st, sel) : st.txCount(sel));
            } else {
                n = out.size();
            }
            return List.of(new WafRequestContext.Value("", String.valueOf(n)));
        }
        return out;
    }

    /**
     * XML 集合（§18.10）：解析/取值由 {@link WafRequestContext#xmlValues} 负责；这里实现 CRS 4.25.2 的
     * {@code tx.crs_xml_attr_inspect} 门控——选择器带 {@code @}（属性轴，如 {@code //@*}）时要求该 TX 为 1，
     * 否则返回空。CRS 原实现由 901181 用 {@code ctl:ruleRemoveTargetByTag=...;XML://@*} 移除目标；OWC 不支持
     * ctl，故在收集层做等价门控（OWC 默认 {@code waf.crs.xmlAttrInspect=true} → TX=1，关闭属性注入绕过）。
     */
    private static List<WafRequestContext.Value> xmlValues(WafRequestContext ctx, WafEvalState st, String sel) {
        if (sel != null && sel.indexOf('@') >= 0 && !"1".equals(st.tx("crs_xml_attr_inspect"))) {
            return List.of();
        }
        // §18.11：规则 xmlns 动作声明的命名空间绑定（链节自身优先，见 evaluateOne）。
        WafRule er = st.evaluatingRule();
        return ctx.xmlValues(sel, er == null ? null : er.namespaces);
    }

    private static void forEachArgName(List<WafRequestContext.Value> args, List<WafRequestContext.Value> out) {
        for (WafRequestContext.Value v : args) {
            out.add(new WafRequestContext.Value(v.name(), v.name()));
        }
    }

    private static boolean nameMatches(String name, String exact, Pattern rx) {
        if (name == null) {
            return false;
        }
        if (rx != null) {
            return rx.matcher(name).find();
        }
        return exact != null && name.equalsIgnoreCase(exact);
    }

    private static void collectTx(WafEvalState st, String sel, List<WafRequestContext.Value> out) {
        if (sel == null) {
            for (var e : st.txMap().entrySet()) {
                out.add(new WafRequestContext.Value(e.getKey(), e.getValue()));
            }
            return;
        }
        if (isRegexSelector(sel)) {
            Pattern rx = selectorPattern(sel);
            if (rx != null) {
                for (var e : st.txMap().entrySet()) {
                    if (rx.matcher(e.getKey()).find()) {
                        out.add(new WafRequestContext.Value(e.getKey(), e.getValue()));
                    }
                }
            }
            return;
        }
        String v = st.tx(sel);
        if (v != null) {
            out.add(new WafRequestContext.Value(sel, v));
        }
    }

    private static int countTxRegex(WafEvalState st, String sel) {
        Pattern rx = selectorPattern(sel);
        if (rx == null) {
            return 0;
        }
        int n = 0;
        for (String k : st.txMap().keySet()) {
            if (rx.matcher(k).find()) {
                n++;
            }
        }
        return n;
    }
}
