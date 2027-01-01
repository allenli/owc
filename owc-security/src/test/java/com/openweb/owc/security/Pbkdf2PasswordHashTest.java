package com.openweb.owc.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class Pbkdf2PasswordHashTest {

    @Test
    void hashVerifyRoundtripAndRejectWrongSecret() {
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        String hash = hasher.hash("my-admin-token");

        assertThat(hash).startsWith("pbkdf2$1000$");
        assertThat(hash.split("\\$")).hasSize(4);

        assertThat(hasher.verify("my-admin-token", hash)).isTrue();
        assertThat(hasher.verify("wrong-token", hash)).isFalse();
        assertThat(hasher.verify("my-admin-token", "not-a-hash")).isFalse();
        assertThat(hasher.verify("my-admin-token", null)).isFalse();
        assertThat(hasher.verify(null, hash)).isFalse();
        assertThat(hasher.verify("my-admin-token", "pbkdf2$0$AA$AA")).isFalse();
    }

    @Test
    void saltMakesHashesUnique() {
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        String first = hasher.hash("same-token");
        String second = hasher.hash("same-token");
        assertThat(first).isNotEqualTo(second);
        assertThat(hasher.verify("same-token", first)).isTrue();
        assertThat(hasher.verify("same-token", second)).isTrue();
    }

    @Test
    void storedIterationsAreUsedForVerification() {
        String lowIterationHash = new Pbkdf2PasswordHash(500).hash("token");
        // 默认迭代数的实例仍能校验低迭代数哈希（迭代数来自存储串）
        assertThat(new Pbkdf2PasswordHash().verify("token", lowIterationHash)).isTrue();
    }

    @Test
    void defaultIterationsMeetStrengthBaseline() {
        assertThat(new Pbkdf2PasswordHash().iterations()).isEqualTo(210_000);
        assertThat(Pbkdf2PasswordHash.DEFAULT_ITERATIONS).isGreaterThanOrEqualTo(100_000);
    }

    @Test
    void tamperedHashFails() {
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        String hash = hasher.hash("token");
        String tampered = hash.substring(0, hash.length() - 2) + "AA";
        assertThat(hasher.verify("token", tampered)).isFalse();
    }
}
