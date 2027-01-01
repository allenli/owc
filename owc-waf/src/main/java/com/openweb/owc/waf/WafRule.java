package com.openweb.owc.waf;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 一条 WAF 规则（CRS SecRule 子集 / OWC 自研规则共用模型；由 {@link SecRuleParser} 构造）。
 * 字段在解析完成后为只读（不可变使用）。
 */
public final class WafRule {

    /** setvar 动作：{@code tx.name = value} / {@code += value} / {@code -= value} / {@code !tx.name}。 */
    public static final class SetVar {
        public final String name;   // 小写，如 tx.inbound_anomaly_score_pl1
        public final String op;     // "=", "+", "-"
        public final String value;  // 原始值（可能含 %{tx.xxx} 宏）
        public final boolean delete;

        public SetVar(String name, String op, String value, boolean delete) {
            this.name = name;
            this.op = op;
            this.value = value;
            this.delete = delete;
        }
    }

    /** ctl 动作（小写 action）：{@code ruleRemovetargetbytag|...}; {@code arg} = tag/id/枚举值；{@code target} = 变量 selector。 */
    public static final class Ctl {
        public final String action;
        public final String arg;
        public final String target;

        public Ctl(String action, String arg, String target) {
            this.action = action;
            this.arg = arg;
            this.target = target;
        }
    }

    /** initcol：{@code collection = keyTemplate}（key 模板可含 %{remote_addr}/%{MATCHED_VAR} 等宏）。 */
    public static final class InitCol {
        public final String collection;
        public final String keyTemplate;

        public InitCol(String collection, String keyTemplate) {
            this.collection = collection;
            this.keyTemplate = keyTemplate;
        }
    }

    public int id = -1;
    public int phase = 2;
    public String msg = "";
    public String severity = "NOTICE";
    public List<String> tags = new ArrayList<>();
    public List<String> transforms = new ArrayList<>();
    public List<String> variables = new ArrayList<>();
    /** 变量取反（!var）：从其它变量集合中排除同名/同值目标（ModSecurity 语义）。 */
    public List<String> excludeVariables = new ArrayList<>();
    public String operator = "unconditionalMatch";
    public String operatorArg = "";
    public Pattern pattern;
    public List<String> phrases;
    /** @pm/@pmFromFile 短语的小写拷贝（性能：避免每个值/每条短语重复 toLowerCase；parser 填充）。 */
    public List<String> phrasesLower;
    /** 变换链的缓存键（parser 预计算，供 WafEngine per-request 变换缓存）。 */
    public String transformKey = "";
    public boolean negated;
    public boolean deny;
    public boolean blockMark;
    public boolean capture;
    public boolean multiMatch;
    public List<SetVar> setVars = new ArrayList<>();
    /**
     * ctl 动作（2026-12-26 第五轮）：整条规则/链命中后按声明顺序应用到本次请求求值（仅影响后续规则）；
     * 支持 {@code ruleRemoveTargetByTag/ById}、{@code ruleRemoveByTag/ById}、{@code ruleEngine}、
     * {@code requestBodyProcessor}（URLENCODED/JSON/XML）、{@code forceRequestBodyVariable}（OWC 的
     * REQUEST_BODY 始终可用，语义等价）。
     */
    public List<Ctl> ctls = new ArrayList<>();
    /**
     * initcol 动作（2026-12-26 第五轮）：初始化持久集合键（{@code <collection>=<key 模板>}；键模板在命中时
     * 展开 {@code %{...}} 宏）。集合随引擎实例（reload 重建）进程内有界存储；CRS 仅 901320 使用（global/ip）。
     */
    public List<InitCol> initCols = new ArrayList<>();
    public String skipAfter;
    public int skipNext;
    public String logdata = "";
    public String ver = "";
    public String file = "";
    public int lineNo;
    /** 规则元数据（{@code %{RULE.*}} 宏用；§18.11）：{@code rev}/{@code maturity}/{@code accuracy} 动作。 */
    public String rev = "";
    public String maturity = "";
    public String accuracy = "";
    /** {@code xmlns:prefix=uri} 动作声明的 XPath 命名空间绑定（前缀 → URI；§18.11）。 */
    public final Map<String, String> namespaces = new LinkedHashMap<>();

    /** 非 null 表示 SecMarker 伪规则（name）；不参与匹配，仅用于 skipAfter 定位。 */
    public String marker;

    /** 链式规则（chain）标记：本规则动作中含 {@code chain}（由 parser 消费并组链，引擎不依赖该字段）。 */
    public boolean chain;
    /**
     * 链式规则的子规则（按顺序；空 = 非链）。由 {@link SecRuleParser} 收集；子规则不单独进入
     * {@link WafRuleSet#rules()}，仅当首规则与全部子规则依次匹配时整条链才算命中；链命中时才应用
     * 首规则/子规则的 setvar，失败则回滚 TX（capture）状态。
     */
    public List<WafRule> chainRules = new ArrayList<>();

    public boolean isMarker() {
        return marker != null;
    }

    public String family() {
        return operator != null && operator.startsWith("owc") ? "OWC" : "CRS";
    }

    @Override
    public String toString() {
        return isMarker() ? "SecMarker " + marker : "WafRule[id=" + id + ",phase=" + phase + ",op=" + operator + "]";
    }
}
