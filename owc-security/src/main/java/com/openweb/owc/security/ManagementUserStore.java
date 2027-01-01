package com.openweb.owc.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 管理用户库（conf/mgmt-users）。
 *
 * <p>文件格式（每行一个用户，{@code #} 开头为注释）：</p>
 * <pre>username:role1,role2:pbkdf2$iterations$salt$hash</pre>
 *
 * <p>token 明文不落盘；认证时对每个用户执行 PBKDF2 校验（常量时间比较）。</p>
 */
public final class ManagementUserStore {

    public static final String DEFAULT_FILE = "conf/mgmt-users";

    private final Map<String, ManagementUser> users;

    private ManagementUserStore(Map<String, ManagementUser> users) {
        this.users = Collections.unmodifiableMap(users);
    }

    public static ManagementUserStore load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return new ManagementUserStore(Collections.emptyMap());
        }
        return parse(Files.readAllLines(file, StandardCharsets.UTF_8));
    }

    public static ManagementUserStore parse(List<String> lines) {
        Map<String, ManagementUser> map = new LinkedHashMap<>();
        int lineNumber = 0;
        for (String raw : lines) {
            lineNumber++;
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split(":", 3);
            if (parts.length != 3) {
                throw new IllegalArgumentException("mgmt-users line " + lineNumber + ": expected name:roles:hash");
            }
            String name = parts[0].trim();
            Set<Role> roles = EnumSet.noneOf(Role.class);
            for (String roleText : parts[1].split(",")) {
                Role role = Role.parse(roleText);
                if (role != null) {
                    roles.add(role);
                }
            }
            if (name.isEmpty() || roles.isEmpty() || parts[2].trim().isEmpty()) {
                throw new IllegalArgumentException("mgmt-users line " + lineNumber + ": incomplete entry");
            }
            map.put(name, new ManagementUser(name, roles, parts[2].trim()));
        }
        return new ManagementUserStore(map);
    }

    public boolean isEmpty() {
        return users.isEmpty();
    }

    public int size() {
        return users.size();
    }

    public Collection<ManagementUser> users() {
        return users.values();
    }

    public Optional<ManagementUser> forName(String name) {
        return Optional.ofNullable(users.get(name));
    }

    /**
     * 用明文 token 认证：返回匹配的用户（角色 + 名称）。
     * 遍历全部用户并逐一行 PBKDF2 校验（避免通过耗时差异枚举用户名）；无匹配返回 empty。
     */
    public Optional<ManagementUser> authenticate(String token, Pbkdf2PasswordHash hasher) {
        if (token == null || token.isEmpty() || users.isEmpty()) {
            return Optional.empty();
        }
        Pbkdf2PasswordHash effective = hasher == null ? new Pbkdf2PasswordHash() : hasher;
        ManagementUser matched = null;
        for (ManagementUser user : users.values()) {
            if (effective.verify(token, user.tokenHash()) && matched == null) {
                matched = user;
            }
        }
        return Optional.ofNullable(matched);
    }

    /** 测试/工具辅助：生成一行 mgmt-users 条目。 */
    public static String hashToken(String token, Pbkdf2PasswordHash hasher) {
        return (hasher == null ? new Pbkdf2PasswordHash() : hasher).hash(token);
    }

    /** 测试辅助：从 [name, roles, token] 生成一个可直接加载的 store（低迭代数，仅测试用）。 */
    public static ManagementUserStore forTests(Map<String, String> tokenToRoles, int iterations) {
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(iterations);
        List<String> lines = new ArrayList<>();
        tokenToRoles.forEach((name, roles) -> lines.add(name + ":" + roles + ":" + hasher.hash(name + "-token")));
        return parse(lines);
    }
}
