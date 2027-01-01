package com.openweb.owc.security;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.Base64;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * 管理 token 的 PBKDF2WithHmacSHA256 哈希与校验（JDK JCA，无第三方密码学库）。
 *
 * <p>存储格式：{@code pbkdf2$<iterations>$<base64 salt>$<base64 derivedKey>}；
 * 校验用常量时间比较（{@link MessageDigest#isEqual}）。</p>
 */
public final class Pbkdf2PasswordHash {

    public static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    public static final int DEFAULT_ITERATIONS = 210_000;
    public static final int SALT_BYTES = 16;
    public static final int KEY_BITS = 256;

    private final int iterations;
    private final SecureRandom random = new SecureRandom();

    public Pbkdf2PasswordHash() {
        this(DEFAULT_ITERATIONS);
    }

    public Pbkdf2PasswordHash(int iterations) {
        if (iterations < 1) {
            throw new IllegalArgumentException("iterations must be >= 1: " + iterations);
        }
        this.iterations = iterations;
    }

    public int iterations() {
        return iterations;
    }

    /** 对明文 token 生成带随机盐的哈希串（可直接写入 mgmt-users）。 */
    public String hash(String secret) {
        if (secret == null || secret.isEmpty()) {
            throw new IllegalArgumentException("secret must not be empty");
        }
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] derived = derive(secret, salt, iterations, KEY_BITS);
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        return "pbkdf2$" + iterations + "$" + encoder.encodeToString(salt) + "$"
                + encoder.encodeToString(derived);
    }

    /** 校验明文 token 是否匹配存储哈希（格式非法返回 false，不抛异常）。 */
    public boolean verify(String secret, String encoded) {
        if (secret == null || encoded == null) {
            return false;
        }
        try {
            String[] parts = encoded.split("\\$");
            if (parts.length != 4 || !"pbkdf2".equals(parts[0])) {
                return false;
            }
            int storedIterations = Integer.parseInt(parts[1]);
            if (storedIterations < 1) {
                return false;
            }
            Base64.Decoder decoder = Base64.getDecoder();
            byte[] salt = decoder.decode(parts[2]);
            byte[] expected = decoder.decode(parts[3]);
            byte[] actual = derive(secret, salt, storedIterations, expected.length * 8);
            return MessageDigest.isEqual(expected, actual);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static byte[] derive(String secret, byte[] salt, int iterationCount, int keyBits) {
        try {
            PBEKeySpec spec = new PBEKeySpec(secret.toCharArray(), salt, iterationCount, keyBits);
            SecretKeyFactory factory = SecretKeyFactory.getInstance(ALGORITHM);
            return factory.generateSecret(spec).getEncoded();
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            throw new IllegalStateException("PBKDF2 unavailable: " + e.getMessage(), e);
        }
    }
}
