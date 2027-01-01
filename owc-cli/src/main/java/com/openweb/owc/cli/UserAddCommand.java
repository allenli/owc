package com.openweb.owc.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

import com.openweb.owc.security.ManagementUserStore;
import com.openweb.owc.security.Pbkdf2PasswordHash;
import com.openweb.owc.security.Role;

/**
 * {@code owc user-add}：为管理面生成用户条目并写入 mgmt-users（600），一次性打印随机 token。
 *
 * <p>用法：{@code owc-cli user-add --name admin --roles admin [--file conf/mgmt-users] [--baseDir DIR]}。
 * 仅写入 PBKDF2 哈希（210k 迭代）；明文 token 只在标准输出显示一次，不落盘。</p>
 */
final class UserAddCommand {

    private static final int TOKEN_BYTES = 24;

    private UserAddCommand() {
    }

    static int run(CliOptions options, PrintStream out, PrintStream err) {
        String name = options.option("name", null);
        if (name == null || !name.matches("[A-Za-z0-9_.-]{1,64}")) {
            err.println("owc: user-add requires --name <user> (letters/digits/_.- ; 1..64)");
            return 2;
        }
        String rolesText = options.option("roles", "admin");
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (String part : rolesText.split(",")) {
            Role role = Role.parse(part);
            if (role == null) {
                err.println("owc: unknown role '" + part.trim() + "' (allowed: viewer, operator, admin)");
                return 2;
            }
            roles.add(role);
        }
        if (roles.isEmpty()) {
            err.println("owc: at least one role required");
            return 2;
        }

        Path baseDir = Path.of(options.option("baseDir", ".")).toAbsolutePath().normalize();
        Path usersFile = options.has("file")
                ? Path.of(options.option("file")).toAbsolutePath().normalize()
                : baseDir.resolve(ManagementUserStore.DEFAULT_FILE);

        byte[] raw = new byte[TOKEN_BYTES];
        new SecureRandom().nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String hash = new Pbkdf2PasswordHash().hash(token);
        String rolesCsv = String.join(",", roles.stream().map(r -> r.name().toLowerCase(Locale.ROOT)).toList());
        String line = name + ":" + rolesCsv + ":" + hash + "\n";

        try {
            Files.createDirectories(usersFile.getParent());
            Files.writeString(usersFile, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            restrictPermissions(usersFile);
        } catch (IOException e) {
            err.println("owc: cannot write " + usersFile + ": " + e.getMessage());
            return 1;
        }

        out.println("Added user '" + name + "' with roles [" + rolesCsv + "] -> " + usersFile);
        out.println("Token (shown once; store securely): " + token);
        out.println("Use it as:  --token <token>   or env OWC_TOKEN=<token>");
        return 0;
    }

    private static void restrictPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统（Windows）：跳过；权限由 NTFS ACL 管理
        }
    }
}
