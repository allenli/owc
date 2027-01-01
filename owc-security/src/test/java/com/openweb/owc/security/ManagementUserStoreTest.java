package com.openweb.owc.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagementUserStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void parsesUsersAndAuthenticatesBearerTokens() {
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(500);
        List<String> lines = List.of(
                "# comment line",
                "",
                "admin:admin:" + hasher.hash("admin-token"),
                "viewer:viewer:" + hasher.hash("viewer-token"),
                "ops:operator,viewer:" + hasher.hash("op-token"));

        ManagementUserStore store = ManagementUserStore.parse(lines);
        assertThat(store.size()).isEqualTo(3);

        ManagementUser admin = store.authenticate("admin-token", hasher).orElseThrow();
        assertThat(admin.name()).isEqualTo("admin");
        assertThat(admin.hasRole(Role.ADMIN)).isTrue();
        assertThat(admin.hasRole(Role.OPERATOR)).isTrue();
        assertThat(admin.hasRole(Role.VIEWER)).isTrue();

        ManagementUser viewer = store.authenticate("viewer-token", hasher).orElseThrow();
        assertThat(viewer.hasRole(Role.VIEWER)).isTrue();
        assertThat(viewer.hasRole(Role.OPERATOR)).isFalse();
        assertThat(viewer.hasRole(Role.ADMIN)).isFalse();

        ManagementUser ops = store.authenticate("op-token", hasher).orElseThrow();
        assertThat(ops.rolesText()).contains("operator").contains("viewer");

        assertThat(store.authenticate("unknown-token", hasher)).isEmpty();
        assertThat(store.authenticate("", hasher)).isEmpty();
        assertThat(store.authenticate(null, hasher)).isEmpty();
    }

    @Test
    void plaintextTokenIsNeverStoredInFile() throws Exception {
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(500);
        Path file = tempDir.resolve("mgmt-users");
        Files.writeString(file, "admin:admin:" + hasher.hash("super-secret-token") + "\n");

        String content = Files.readString(file);
        assertThat(content).doesNotContain("super-secret-token");

        ManagementUserStore store = ManagementUserStore.load(file);
        assertThat(store.authenticate("super-secret-token", hasher)).isPresent();
    }

    @Test
    void missingFileYieldsEmptyStore() throws Exception {
        ManagementUserStore store = ManagementUserStore.load(tempDir.resolve("nope"));
        assertThat(store.isEmpty()).isTrue();
        assertThat(store.authenticate("anything", new Pbkdf2PasswordHash(500))).isEmpty();
    }

    @Test
    void malformedLinesAreRejected() {
        assertThatThrownBy(() -> ManagementUserStore.parse(List.of("bad-line")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ManagementUserStore.parse(List.of("user::pbkdf2$x$y$z")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roleRanking() {
        assertThat(Role.ADMIN.atLeast(Role.VIEWER)).isTrue();
        assertThat(Role.VIEWER.atLeast(Role.ADMIN)).isFalse();
        assertThat(Role.OPERATOR.atLeast(Role.OPERATOR)).isTrue();
        assertThat(Role.parse("Admin")).isEqualTo(Role.ADMIN);
        assertThat(Role.parse("bogus")).isNull();
    }
}
