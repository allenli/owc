package com.openweb.owc.security;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 管理用户（token 仅以 PBKDF2 哈希保存）。
 */
public record ManagementUser(String name, Set<Role> roles, String tokenHash) {

    public ManagementUser {
        roles = roles == null || roles.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(roles));
    }

    /** 是否具备至少 required 级别的角色。 */
    public boolean hasRole(Role required) {
        if (required == null) {
            return true;
        }
        for (Role role : roles) {
            if (role.atLeast(required)) {
                return true;
            }
        }
        return false;
    }

    public String rolesText() {
        StringBuilder sb = new StringBuilder();
        for (Role role : roles) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(role.name().toLowerCase(java.util.Locale.ROOT));
        }
        return sb.toString();
    }
}
