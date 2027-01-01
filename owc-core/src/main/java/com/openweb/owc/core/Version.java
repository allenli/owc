package com.openweb.owc.core;

/**
 * OWC 版本信息。
 *
 * <p>版本策略：0.x 无 API 兼容承诺（docs/API.md 第 3 节）；
 * 本文件为版本唯一权威来源，发行构建可经 manifest 覆盖。</p>
 */
public final class Version {

    public static final int MAJOR = 0;
    public static final int MINOR = 9;
    public static final int PATCH = 0;
    /** 空 = 正式版（不再拼接 "-"）；0.9.0 为正式发布版本（R7.1 收尾后全量联动；正式版无后缀）。 */
    public static final String SUFFIX = "";

    public static final String VERSION = MAJOR + "." + MINOR + "." + PATCH + versionSuffix();

    /** 空 SUFFIX → 正式版（无尾部 "-"）；非空 → "-<SUFFIX>"（避免在字段初始化式直接拼接后缀，见 check-version）。 */
    private static String versionSuffix() {
        return SUFFIX == null || SUFFIX.isEmpty() ? "" : "-".concat(SUFFIX);
    }

    public static final String SERVER_INFO = "OpenWeb Container/" + VERSION;

    /** 进程内唯一实例。 */
    public static final Version INSTANCE = new Version();

    private Version() {
    }

    public static String serverInfo() {
        return SERVER_INFO;
    }

    @Override
    public String toString() {
        return SERVER_INFO;
    }
}
