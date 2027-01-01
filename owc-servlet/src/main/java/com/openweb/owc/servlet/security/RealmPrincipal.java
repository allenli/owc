package com.openweb.owc.servlet.security;

import java.io.Serializable;
import java.security.Principal;
import java.util.Objects;

/**
 * 已认证用户的 {@link Principal}（`getName()` = 用户名）：OWC 的<b>唯一</b> canonical name-only
 * Principal 实现（容器管理认证路径与 JASPIC {@code CallerPrincipalCallback(String)} 路径共用）。
 * 子类仅允许作为兼容别名（如已废弃的 {@code com.openweb.owc.authentication.SimplePrincipal}），
 * {@link #equals(Object)} 按 {@code RealmPrincipal} 类型 + name 比较 → 别名实例与规范实例相等。
 */
public class RealmPrincipal implements Principal, Serializable {

    private static final long serialVersionUID = 1L;

    private final String name;

    public RealmPrincipal(String name) {
        this.name = Objects.requireNonNull(name, "name");
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof RealmPrincipal other && name.equals(other.name);
    }

    @Override
    public int hashCode() {
        return name.hashCode();
    }

    @Override
    public String toString() {
        return "RealmPrincipal[" + name + "]";
    }
}
