package com.openweb.owc.servlet.security;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * 容器认证 Realm SPI（BASIC / DIGEST 共用的用户与角色来源；OWC-DESIGN-014，2026-12-25）。
 *
 * <p>实现可来自 `conf/realm.properties`（{@link PropertiesRealm}）、内存（{@link MemoryRealm}）
 * 或应用自定义实现；通过 {@code StandardContext.setRealm(...)} / {@code ServletContainer.setRealm(...)} 注入。</p>
 */
public interface Realm {

    /** 按用户名查找；不存在返回 null。 */
    User find(String username);

    /**
     * 枚举 Realm 的全部用户（2026-12-26 第三轮 G：DIGEST {@code userhash=true} 需按
     * {@code H(username:realm)} 查找用户）。默认返回空集合 → 自定义 Realm 未覆写时 userhash 认证
     * 一律 401（不支持），其它认证方式不受影响。
     */
    default Collection<User> users() {
        return List.of();
    }

    /** Realm 用户：用户名 + 口令 + 角色。 */
    record User(String name, String password, Set<String> roles) {
        public User {
            roles = roles == null ? Set.of() : Set.copyOf(roles);
        }
    }
}
