package com.openweb.owc.session;

import java.util.List;

/**
 * 会话内部视图（容器/请求层使用；应用侧经 jakarta.servlet.http.HttpSession 访问）。
 */
public interface Session {

    String id();

    long creationTime();

    long lastAccessedTime();

    int maxInactiveInterval();

    void setMaxInactiveInterval(int seconds);

    boolean isValid();

    void invalidate();

    /**
     * 是否由应用代码通过 {@link jakarta.servlet.http.HttpSession#invalidate()} 显式失效
     * （区别于容器后台过期/淘汰）。请求层用它决定是否清除同一请求里的缓存会话：
     * 显式失效后 {@code getSession(false)} 必须返回 null、{@code getSession(true)} 必须新建；
     * 而后台超时（{@code invalidateByContainer()}）不标记，保留 TCK {@code sessionTimeoutTest}
     * 所需的“当前请求中途不丢已缓存会话”语义。
     */
    default boolean invalidatedByApplication() {
        return false;
    }

    /** 容器内部失效（后台过期/淘汰/关闭）；不视为应用显式 invalidate。默认兼容直接调用 invalidate()。 */
    default void invalidateByContainer() {
        invalidate();
    }

    Object getAttribute(String name);

    void setAttribute(String name, Object value);

    void removeAttribute(String name);

    List<String> attributeNames();

    void access();
}
