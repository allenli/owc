package com.openweb.owc.session;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * 默认会话 ID 生成器：SecureRandom 128 位 → Base64URL（无填充，22 字符）。
 *
 * <p>安全默认（docs/security/threat-model.md）：128 位熵；ID 解析强制字符集与长度校验。</p>
 */
public final class SecureRandomSessionIdGenerator implements SessionIdGenerator {

    private static final int ID_BYTES = 16;
    private static final int ID_LENGTH = 22;

    private final SecureRandom random = new SecureRandom();

    @Override
    public String generateId() {
        byte[] bytes = new byte[ID_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Override
    public boolean isValid(String id) {
        if (id == null || id.length() != ID_LENGTH) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
