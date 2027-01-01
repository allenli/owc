package com.openweb.owc.security;

/**
 * 安全检查清单条目的严重级别。
 */
public enum Severity {
    /** 违规 → 拒绝启动（owc check 以非零退出）。 */
    ERROR,
    /** 违规 → 告警（允许继续但记录）。 */
    WARN
}
