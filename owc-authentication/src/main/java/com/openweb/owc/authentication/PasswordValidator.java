package com.openweb.owc.authentication;

/**
 * {@code PasswordValidationCallback} 的容器侧口令校验回调（由 OWC 容器用配置的 Realm 实现）。
 */
@FunctionalInterface
public interface PasswordValidator {

    /**
     * @param username 用户名
     * @param password 明文口令（调用方随后会 clearPassword）
     * @return 是否校验通过
     */
    boolean validate(String username, char[] password);
}
