package com.openweb.owc.waf;

import java.util.List;

/** 一条规则命中记录（用于 verdict / 日志 / 状态统计）。 */
public record WafMatch(int ruleId, String msg, String severity, List<String> tags, int phase,
                       String matchedVar, boolean directDeny, String family) {
}
