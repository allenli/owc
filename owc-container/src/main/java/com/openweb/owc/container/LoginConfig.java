package com.openweb.owc.container;

import java.util.Locale;

/**
 * {@code <login-config>} 运行时模型（OWC-DESIGN-014）：{@code auth-method}（BASIC / DIGEST / FORM）+ {@code realm-name}
 * + FORM 的 {@code form-login-page}/{@code form-error-page}（2026-12-25 认证后续）。
 */
public record LoginConfig(String authMethod, String realmName, String formLoginPage, String formErrorPage) {

    public LoginConfig {
        authMethod = authMethod == null ? "" : authMethod.trim().toUpperCase(Locale.ROOT);
        realmName = realmName == null ? "" : realmName.trim();
        formLoginPage = formLoginPage == null ? "" : formLoginPage.trim();
        formErrorPage = formErrorPage == null ? "" : formErrorPage.trim();
    }

    /** 兼容构造：无 FORM 表单配置（BASIC / DIGEST）。 */
    public LoginConfig(String authMethod, String realmName) {
        this(authMethod, realmName, "", "");
    }
}
