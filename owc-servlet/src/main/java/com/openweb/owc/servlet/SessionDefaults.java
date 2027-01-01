package com.openweb.owc.servlet;

/**
 * 会话默认配置（{@code server.json} 的 {@code session.*} 键；2026-12-26 第四轮接线）。
 *
 * <p>作为每个 Context 的会话默认值，在 web.xml {@code <session-config><session-timeout>} 之前应用；
 * web.xml 显式声明时覆盖默认值（Tomcat 语义）。</p>
 *
 * @param timeoutMin 会话超时（分钟；1..1440；默认 30）
 * @param cookieName 会话 Cookie 名（默认 JSESSIONID）
 * @param httpOnly 会话 Cookie HttpOnly（默认 true）
 * @param sameSite 会话 Cookie SameSite（Lax/Strict/None；默认 Lax）
 * @param maxSessionsPerContext 每 Context 活动会话上限（默认 10000；达到上限且无失效会话可清理 → 创建会话抛 IllegalStateException）
 */
public record SessionDefaults(int timeoutMin, String cookieName, boolean httpOnly, String sameSite,
                              int maxSessionsPerContext) {
}
