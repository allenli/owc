package com.openweb.owc.session;

import jakarta.servlet.http.HttpSession;

/**
 * 会话事件回调（由容器实现并转发到已注册的 HttpSessionListener / HttpSessionAttributeListener /
 * HttpSessionIdListener）。
 */
public interface SessionListenerSupport {

    default void sessionCreated(HttpSession session) {
    }

    default void sessionDestroyed(HttpSession session) {
    }

    default void sessionIdChanged(HttpSession session, String oldId) {
    }

    default void attributeAdded(HttpSession session, String name, Object value) {
    }

    default void attributeReplaced(HttpSession session, String name, Object value) {
    }

    default void attributeRemoved(HttpSession session, String name, Object value) {
    }

    SessionListenerSupport NOOP = new SessionListenerSupport() {
    };
}
