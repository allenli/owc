package com.openweb.owc.authentication;

import java.io.Serializable;
import java.security.Principal;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import com.openweb.owc.servlet.security.JaspicSessionStore;

/**
 * 通过 {@code jakarta.servlet.http.registerSession} 注册到 HttpSession 的认证会话状态。
 *
 * <p>P2-7：本类是 {@link JaspicSessionStore} 的唯一会话身份快照实现（{@link JaspicSessionStore.Snapshot}，
 * 可 Java 序列化持久化）；读写/清除/属性键统一由 {@code JaspicSessionStore} 负责，{@code SecurityContext}
 * 只保存请求期视图。</p>
 *
 * <p>保存 SAM 给出的原始 Principal 对象（含自定义类型）、角色集合与 authType。后续请求在
 * {@code validateRequest} 之前由容器恢复到请求上（SAM 可经 {@code request.getUserPrincipal()}
 * 读取并决定是否 {@code continueSession}），最终身份仍由本次回调结果决定。</p>
 */
public final class AuthSessionState implements Serializable, JaspicSessionStore.Snapshot {

    private static final long serialVersionUID = 1L;

    private final Principal principal;
    private final Set<String> roles;
    private final String authType;

    public AuthSessionState(Principal principal, Set<String> roles, String authType) {
        this.principal = principal;
        this.roles = roles == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(roles));
        this.authType = authType;
    }

    public Principal principal() {
        return principal;
    }

    public Set<String> roles() {
        return roles;
    }

    public String authType() {
        return authType;
    }

    @Override
    public String toString() {
        return "AuthSessionState[principal=" + principal + ", roles=" + roles + ", authType=" + authType + "]";
    }
}
