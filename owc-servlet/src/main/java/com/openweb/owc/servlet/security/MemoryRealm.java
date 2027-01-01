package com.openweb.owc.servlet.security;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 内存 Realm（测试 / 程序化配置用）：`builder().user("alice", "secret", "admin", "user").build()`。
 */
public final class MemoryRealm implements Realm {

    private final Map<String, User> users;

    private MemoryRealm(Map<String, User> users) {
        this.users = Map.copyOf(users);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public User find(String username) {
        return username == null ? null : users.get(username);
    }

    @Override
    public Collection<User> users() {
        return users.values();
    }

    public int size() {
        return users.size();
    }

    public static final class Builder {
        private final Map<String, User> users = new LinkedHashMap<>();

        public Builder user(String name, String password, String... roles) {
            users.put(name, new User(name, password, roles == null ? java.util.Set.of() : java.util.Set.of(roles)));
            return this;
        }

        public MemoryRealm build() {
            return new MemoryRealm(users);
        }
    }
}
