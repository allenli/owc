package com.openweb.owc.session;

import jakarta.servlet.ServletContext;

/**
 * 会话管理器（每 Context 一个）。
 */
public interface SessionManager extends com.openweb.owc.core.lifecycle.Lifecycle {

    /** 按 ID 查找有效会话（校验 ID 格式；过期则销毁并返回 null）。 */
    Session findSession(String id);

    /** 创建新会话（生成唯一 ID，触发 sessionCreated）。 */
    Session createSession();

    void removeSession(String id);

    /** 轮换会话 ID（防会话固定攻击），触发 HttpSessionIdListener。 */
    void changeSessionId(Session session);

    /** 过期清理（由容器后台任务周期调用）。 */
    void backgroundProcess();

    SessionCookiePolicy cookiePolicy();

    SessionIdGenerator idGenerator();

    int activeSessions();

    void setListenerSupport(SessionListenerSupport support);

    void setServletContext(ServletContext servletContext);

    void setDefaultMaxInactiveInterval(int seconds);

    int defaultMaxInactiveInterval();
}
