package com.openweb.owc.session;

/**
 * 会话 Cookie 策略（安全默认：HttpOnly=true，SameSite=Lax，Secure 随 HTTPS 自动）。
 */
public final class SessionCookiePolicy {

    private final String name;
    private final String path;
    private final boolean httpOnly;
    private final String sameSite;
    private final boolean secure;
    /** {@code <cookie-config><domain>}（null = 未配置）。 */
    private final String domain;
    /** {@code <cookie-config><max-age>}（-1 = 会话 Cookie）。 */
    private final int maxAge;

    public SessionCookiePolicy(String name, String path, boolean httpOnly, String sameSite, boolean secure) {
        this(name, path, httpOnly, sameSite, secure, null, -1);
    }

    public SessionCookiePolicy(String name, String path, boolean httpOnly, String sameSite, boolean secure,
                               String domain, int maxAge) {
        this.name = name == null || name.isEmpty() ? "JSESSIONID" : name;
        this.path = path;
        this.httpOnly = httpOnly;
        this.sameSite = sameSite;
        this.secure = secure;
        this.domain = domain;
        this.maxAge = maxAge;
    }

    /** 安全默认策略（path 由容器在设置 Cookie 时按 Context 路径补齐）。 */
    public static SessionCookiePolicy defaults() {
        return new SessionCookiePolicy("JSESSIONID", null, true, "Lax", false);
    }

    public SessionCookiePolicy withPath(String contextPath) {
        String p = (contextPath == null || contextPath.isEmpty()) ? "/" : contextPath;
        return new SessionCookiePolicy(name, p, httpOnly, sameSite, secure, domain, maxAge);
    }

    public String name() {
        return name;
    }

    public String path() {
        return path;
    }

    public boolean httpOnly() {
        return httpOnly;
    }

    public String sameSite() {
        return sameSite;
    }

    public boolean secure() {
        return secure;
    }

    public String domain() {
        return domain;
    }

    public int maxAge() {
        return maxAge;
    }
}
