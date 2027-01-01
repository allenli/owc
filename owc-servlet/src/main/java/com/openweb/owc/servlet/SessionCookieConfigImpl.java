package com.openweb.owc.servlet;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.SessionCookieConfig;

/**
 * {@link SessionCookieConfig} 实现（把 ServletContext 上的 Cookie 配置桥接到 owc-session 策略）。
 *
 * <p>支持 name/path/httpOnly/secure/maxAge/domain（经 {@link SessionCookiePolicy} 输出到 Set-Cookie）；
 * comment 仅记录。Servlet 规范：ServletContext 初始化（freeze）后所有 setter 必须抛
 * {@link IllegalStateException}（2026-12-26 R7-A4 / R6 S-13 修复）。</p>
 */
public final class SessionCookieConfigImpl implements SessionCookieConfig {

    private volatile boolean frozen;
    private String name = "JSESSIONID";
    private String domain;
    private String path;
    private String comment;
    private boolean httpOnly = true;
    private boolean secure;
    private int maxAge = -1;
    private final Map<String, String> attributes = new LinkedHashMap<>();

    /** ServletContext 初始化完成（freeze）后调用：此后所有 setter 抛 IllegalStateException。 */
    void freeze() {
        this.frozen = true;
    }

    private void checkNotFrozen() {
        if (frozen) {
            throw new IllegalStateException(
                    "SessionCookieConfig cannot be modified after the ServletContext has been initialized");
        }
    }

    @Override
    public void setName(String name) {
        checkNotFrozen();
        this.name = name;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public void setDomain(String domain) {
        checkNotFrozen();
        this.domain = domain;
    }

    @Override
    public String getDomain() {
        return domain;
    }

    @Override
    public void setPath(String path) {
        checkNotFrozen();
        this.path = path;
    }

    @Override
    public String getPath() {
        return path;
    }

    @Override
    public void setComment(String comment) {
        checkNotFrozen();
        this.comment = comment;
    }

    @Override
    public String getComment() {
        return comment;
    }

    @Override
    public void setHttpOnly(boolean httpOnly) {
        checkNotFrozen();
        this.httpOnly = httpOnly;
    }

    @Override
    public boolean isHttpOnly() {
        return httpOnly;
    }

    @Override
    public void setSecure(boolean secure) {
        checkNotFrozen();
        this.secure = secure;
    }

    @Override
    public boolean isSecure() {
        return secure;
    }

    @Override
    public void setMaxAge(int maxAge) {
        checkNotFrozen();
        this.maxAge = maxAge;
    }

    @Override
    public int getMaxAge() {
        return maxAge;
    }

    @Override
    public void setAttribute(String name, String value) {
        checkNotFrozen();
        if (name == null) {
            throw new IllegalArgumentException("attribute name must not be null");
        }
        if (value == null) {
            attributes.remove(name);
        } else {
            attributes.put(name, value);
        }
    }

    @Override
    public String getAttribute(String name) {
        return attributes.get(name);
    }

    @Override
    public Map<String, String> getAttributes() {
        return Collections.unmodifiableMap(attributes);
    }
}
