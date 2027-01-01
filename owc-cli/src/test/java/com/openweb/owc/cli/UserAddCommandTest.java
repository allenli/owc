package com.openweb.owc.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.security.Pbkdf2PasswordHash;

/**
 * Phase 8：`owc user-add`（生成管理用户 + 一次性 token + mgmt-users 600）。
 */
class UserAddCommandTest {

    @TempDir
    Path tempDir;

    private record Result(int code, String out, String err) {
    }

    private Result run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = CliMain.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void createsUserWithHashedOneTimeTokenAndRestrictivePermissions() throws Exception {
        Result r = run("user-add", "--name", "admin", "--roles", "admin,operator", "--baseDir", tempDir.toString());
        assertThat(r.code).isZero();
        Matcher m = Pattern.compile("Token \\(shown once; store securely\\): (\\S+)").matcher(r.out);
        assertThat(m.find()).as("token printed: " + r.out).isTrue();
        String token = m.group(1);

        Path users = tempDir.resolve("conf").resolve("mgmt-users");
        assertThat(users).isRegularFile();
        String content = Files.readString(users, StandardCharsets.UTF_8);
        assertThat(content).startsWith("admin:");
        assertThat(content).contains("pbkdf2$");
        assertThat(content).doesNotContain(token); // 明文 token 不落盘

        String hash = content.trim().split(":", 3)[2];
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash();
        assertThat(hasher.verify(token, hash)).isTrue();
        assertThat(hasher.verify("wrong-token", hash)).isFalse();
        assertThat(content).contains("admin").contains("operator");

        Set<PosixFilePermission> perms = Files.getPosixFilePermissions(users);
        assertThat(perms).containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

        // 追加第二个用户保留已有条目
        Result r2 = run("user-add", "--name", "viewer1", "--roles", "viewer", "--baseDir", tempDir.toString());
        assertThat(r2.code).isZero();
        String after = Files.readString(users, StandardCharsets.UTF_8);
        assertThat(after.split("\n")).hasSize(2);
        assertThat(after).contains("viewer1:viewer:");
    }

    @Test
    void rejectsInvalidArgumentsWithExitCode2() {
        assertThat(run("user-add", "--roles", "admin", "--baseDir", tempDir.toString()).code()).isEqualTo(2);
        assertThat(run("user-add", "--name", "bad name", "--baseDir", tempDir.toString()).code()).isEqualTo(2);
        assertThat(run("user-add", "--name", "x", "--roles", "root", "--baseDir", tempDir.toString()).code()).isEqualTo(2);
        assertThat(tempDir.resolve("conf").resolve("mgmt-users")).doesNotExist();
    }

    @Test
    void supportsCustomUsersFile() throws Exception {
        Path custom = tempDir.resolve("custom-users");
        Result r = run("user-add", "--name", "ops", "--roles", "operator", "--file", custom.toString());
        assertThat(r.code).isZero();
        assertThat(custom).isRegularFile();
        assertThat(Files.readString(custom)).startsWith("ops:operator:pbkdf2$");
    }
}
