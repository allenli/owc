package com.openweb.owc.security;

import java.util.Locale;

/**
 * 管理面 RBAC 角色：viewer（只读） &lt; operator（应用与运行操作） &lt; admin（全部，含配置与关闭）。
 */
public enum Role {

    VIEWER(1),
    OPERATOR(2),
    ADMIN(3);

    private final int rank;

    Role(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }

    public boolean atLeast(Role required) {
        return this.rank >= required.rank;
    }

    /** 解析角色名（忽略大小写）；未知返回 null。 */
    public static Role parse(String text) {
        if (text == null) {
            return null;
        }
        try {
            return Role.valueOf(text.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
