package com.openweb.owc.servlet.security;

import java.io.IOException;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;

/**
 * OWC Servlet 层到 Jakarta Authentication 运行时的桥（由 owc-container 的 JaspicSupport 实现）。
 *
 * <p>{@code SecurityContext} 持有当前请求的 bridge；存在 bridge 即表示该 Context 配置了
 * JASPIC provider（容器管理认证 BASIC/DIGEST/FORM/CLIENT-CERT 不再生效）。</p>
 */
public interface JaspicHandler {

    /**
     * {@code HttpServletRequest.authenticate(response)} 的 JASPIC 子协议（规范 §3.10）：
     * 以 isMandatory=true + isAuthenticationRequest=true 调 validateRequest；SUCCESS 且建立身份 → true。
     * 若当前正处于 SAM 的 validateRequest 调用内 → 不得重入 validateRequest。
     */
    boolean authenticate(HttpServletResponse response) throws IOException, ServletException;

    /**
     * {@code HttpServletRequest.logout()} 的 JASPIC 子协议：对当前请求的 ServerAuthContext 调
     * {@code cleanSubject}（同一 MessageInfo / Subject），随后由容器清理身份与会话。
     */
    void logout() throws ServletException;
}
