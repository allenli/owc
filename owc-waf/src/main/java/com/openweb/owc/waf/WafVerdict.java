package com.openweb.owc.waf;

import java.util.List;

/** 一次 WAF 求值结果。 */
public final class WafVerdict {

    private final List<WafMatch> matches;
    private final int score;
    private final boolean blocked;
    private final boolean directDeny;

    public WafVerdict(List<WafMatch> matches, int score, boolean blocked, boolean directDeny) {
        this.matches = matches == null ? List.of() : List.copyOf(matches);
        this.score = score;
        this.blocked = blocked;
        this.directDeny = directDeny;
    }

    public static WafVerdict clean() {
        return new WafVerdict(List.of(), 0, false, false);
    }

    public List<WafMatch> matches() { return matches; }
    public int score() { return score; }
    /** 是否达到阻断条件（异常评分 ≥ 阈值 或 直接 deny 规则命中）。 */
    public boolean blocked() { return blocked; }
    public boolean directDeny() { return directDeny; }
    public boolean matched() { return !matches.isEmpty(); }

    public String topRuleIds() {
        if (matches.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(5, matches.size()); i++) {
            if (i > 0) sb.append(',');
            sb.append(matches.get(i).ruleId());
        }
        return sb.toString();
    }
}
