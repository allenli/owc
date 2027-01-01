/**
 * owc-session：会话管理模块。
 *
 * <p>会话安全默认：SecureRandom 16 字节 ID、HttpOnly+SameSite=Lax Cookie、
 * 登录轮换 ID（防固定攻击）、ID 解析校验（防伪造），见 docs/security/threat-model.md。</p>
 *
 * <p>实现状态：Phase 4 已交付（DefaultSessionManager/OwcpSession/SecureRandomSessionIdGenerator/SessionCookiePolicy），
 * Phase 6 交付 SessionStore 持久化实现（FileSessionStore）；JDBC 实现 {@link com.openweb.owc.session.JdbcSessionStore}
 * （{@code session.persistence=jdbc}，表 {@code owc_sessions}，驱动由部署方提供）。</p>
 */
package com.openweb.owc.session;
