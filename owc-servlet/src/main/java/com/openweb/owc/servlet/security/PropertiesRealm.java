package com.openweb.owc.servlet.security;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/**
 * 属性文件 Realm（OWC-DESIGN-014）：默认从 {@code <OWC_HOME>/conf/realm.properties} 载入。
 *
 * <p>格式（Java properties，UTF-8）：</p>
 * <pre>
 * # 用户名=口令,角色1,角色2
 * alice=s3cret,admin,user
 * bob=readonly,user
 * </pre>
 *
 * <p>口令为明文（与 Tomcat `MemoryRealm` / `tomcat-users.xml` 同风格）；文件权限请自行限制。
 * 空行与 {@code #} 注释忽略；无角色 → 空集合；角色名区分大小写。</p>
 */
public final class PropertiesRealm implements Realm {

    private final Map<String, User> users;

    private PropertiesRealm(Map<String, User> users) {
        this.users = Map.copyOf(users);
    }

    /** 默认相对路径（相对 OWC baseDir）：{@code conf/realm.properties}。 */
    public static final String DEFAULT_RELATIVE_PATH = "conf/realm.properties";

    /** 载入属性文件；不存在返回 null（= 未配置 Realm）。 */
    public static PropertiesRealm loadIfExists(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        return load(file);
    }

    public static PropertiesRealm load(Path file) throws IOException {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return parse(reader);
        }
    }

    public static PropertiesRealm parse(String content) throws IOException {
        return parse(new StringReader(content == null ? "" : content));
    }

    private static PropertiesRealm parse(Reader reader) throws IOException {
        Properties props = new Properties();
        props.load(reader);
        Map<String, User> users = new TreeMap<>();
        for (String name : props.stringPropertyNames()) {
            String value = props.getProperty(name, "");
            String[] tokens = value.split(",", -1);
            String password = tokens.length > 0 ? tokens[0].trim() : "";
            Set<String> roles = new LinkedHashSet<>();
            for (int i = 1; i < tokens.length; i++) {
                String role = tokens[i].trim();
                if (!role.isEmpty()) {
                    roles.add(role);
                }
            }
            users.put(name.trim(), new User(name.trim(), password, roles));
        }
        return new PropertiesRealm(new LinkedHashMap<>(users));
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
}
