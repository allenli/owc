package com.openweb.owc.security;

/**
 * 一条安全检查结果。
 */
public record CheckResult(String id, String title, Severity severity, boolean passed, String detail) {

    /** 是否构成阻断（ERROR 且未通过）。 */
    public boolean blocking() {
        return !passed && severity == Severity.ERROR;
    }

    /** 是否产生告警（WARN 且未通过）。 */
    public boolean warning() {
        return !passed && severity == Severity.WARN;
    }
}
