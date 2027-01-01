package com.openweb.owc.authentication;

import com.openweb.owc.servlet.security.RealmPrincipal;

/**
 * {@code CallerPrincipalCallback(Subject, String)} 的容器侧 principal 实现 —— <b>兼容别名</b>。
 *
 * <p>R4 去重：name-only Principal 的唯一实现已收敛为 {@link RealmPrincipal}（容器管理认证与 JASPIC
 * 用户名回调共用）。本类保留为 {@code @Deprecated} 的零字段/零逻辑别名，继承 equals/hashCode
 * （按 {@link RealmPrincipal} + name）→ {@code new SimplePrincipal("alice").equals(new RealmPrincipal("alice"))}
 * 为 true；仅为已有源码/二进制兼容，新代码请直接使用 {@link RealmPrincipal}。</p>
 *
 * @deprecated use {@link RealmPrincipal} instead
 */
@Deprecated
public final class SimplePrincipal extends RealmPrincipal {

    private static final long serialVersionUID = 1L;

    public SimplePrincipal(String name) {
        super(name);
    }
}
